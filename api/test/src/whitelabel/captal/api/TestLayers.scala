package whitelabel.captal.api

import javax.sql.DataSource

import com.typesafe.config.ConfigFactory
import io.getquill.jdbczio.Quill
import whitelabel.captal.api.routes.{
  AdvertiserSurveyRoutes,
  FinishRoutes,
  LocaleRoutes,
  RecoveryRoutes,
  SurveyRoutes,
  TermsRoutes,
  VideoRoutes
}
import whitelabel.captal.api.session.{CurrentLocation, SessionCookieConfig, UserCookieConfig}
import whitelabel.captal.core.application.commands.*
import whitelabel.captal.core.application.commands.portal.*
import whitelabel.captal.core.application.{
  Event,
  EventHandler,
  FallbackPhase,
  Flow,
  NextStep,
  Phase
}
import whitelabel.captal.core.infrastructure.{SurveyRepository, UserRepository, VideoRepository}
import whitelabel.captal.platform.eventhandlers.*
import whitelabel.captal.platform.eventhandlers.portal.*
import whitelabel.captal.core.recovery.Manifest
import whitelabel.captal.platform.repositories.{
  DeviceRepositoryQuill,
  RecoveryRepositoryQuill,
  SurveyRepositoryQuill,
  TermsRepositoryQuill,
  UserRepositoryQuill,
  VideoRepositoryQuill
}
import whitelabel.captal.platform.BundleManifest
import whitelabel.captal.platform.schema.{QuillSqlite, RqliteDataSource}
import whitelabel.captal.platform.services.LocaleService
import whitelabel.captal.platform.session.{JobQueue, JobRunner, SessionContext, SessionService}
import whitelabel.captal.platform.traces.Traces
import whitelabel.captal.platform.unifi.UnifiAccess
import zio.*
import zio.interop.catz.*

object TestLayers:
  // ─── Phase pipeline (mirrors Main.scala) ──────────────────────────────────────

  private val nextAfterIdentification: NextStep = NextStep(Phase.AdvertiserVideo)
  private val nextAfterVideo: NextStep = NextStep(Phase.AdvertiserVideoSurvey)
  private val nextAfterAdvertiserSurvey: NextStep = NextStep(Phase.Ready)

  private val fallbackFromIdentification: FallbackPhase = FallbackPhase(Phase.AdvertiserVideo)
  private val fallbackFromVideo: FallbackPhase = FallbackPhase(Phase.Ready)
  private val fallbackFromAdvertiserSurvey: FallbackPhase = FallbackPhase(Phase.Ready)

  private val testConfig = ConfigFactory.load("test.conf")

  private val quillLayer = Quill.Sqlite.fromNamingStrategy(io.getquill.SnakeCase)

  private val dataSourceLayer: ZLayer[Any, Throwable, DataSource] = ZLayer.fromZIO:
    ZIO.attempt:
      val url = testConfig.getString("database.jdbcUrl")
      RqliteDataSource.create(url)

  private val sessionServiceLayer = SessionService.layer

  private val localeServiceLayer = LocaleService.layer

  private val surveyRepoLayer = SurveyRepositoryQuill.layer

  private val userRepoLayer = UserRepositoryQuill.layer

  private val videoRepoLayer = VideoRepositoryQuill.layer

  private val eventHandlerLayer: ZLayer[
    QuillSqlite & SessionContext & SessionService & CurrentLocation & TestUnifiClient &
      TestUnifiSwitch & JobQueue,
    Nothing,
    EventHandler[Task, Event]] = ZLayer.fromFunction:
    (
        quill: QuillSqlite,
        ctx: SessionContext,
        sessionService: SessionService,
        currentLocation: CurrentLocation,
        unifiClient: TestUnifiClient,
        unifiSwitch: TestUnifiSwitch,
        jobQueue: JobQueue) =>
      val dbHandler = EventLogHandler(ctx)
        .andThen(AnswerPersistenceHandler(ctx))
        .andThen(UserPersistenceHandler(ctx))
        .andThen(SessionPhaseHandler(ctx, nextAfterIdentification.phase, nextAfterVideo.phase))
        .andThen(SessionSurveyHandler(ctx))
        .andThen(SessionVideoHandler(ctx))
        .andThen(SessionExpirationHandler())
        .andThen(SurveyProgressHandler())
        .andThen(RecoveryHandler())
        .andThen(PlaybackHandler())
      val transactional = TransactionalEventHandler(dbHandler, quill).adaptError(
        PlaybackHandler.stale)
      // The production handler, with its HTTP transport swapped for TestUnifiClient.
      val unifiAccess = UnifiAccessHandler(
        _ => ZIO.some(testUnifi),
        _ => unifiSwitch.enabled,
        ctx,
        sessionService,
        unifiClient,
        jobQueue)
      transactional.andThen(unifiAccess)

  private val answerEmailFlowLayer: ZLayer[
    SurveyRepository[Task] & UserRepository[Task] & EventHandler[Task, Event],
    Nothing,
    Flow.Aux[Task, AnswerEmailCommand, NextStep]] = ZLayer.fromFunction:
    (
        surveyRepo: SurveyRepository[Task],
        userRepo: UserRepository[Task],
        eventHandler: EventHandler[Task, Event]) =>
      Flow(AnswerEmailHandler(surveyRepo, userRepo, nextAfterIdentification), eventHandler)

  private val answerProfilingFlowLayer: ZLayer[
    SurveyRepository[Task] & UserRepository[Task] & EventHandler[Task, Event],
    Nothing,
    Flow.Aux[Task, AnswerProfilingCommand, NextStep]] = ZLayer.fromFunction:
    (
        surveyRepo: SurveyRepository[Task],
        userRepo: UserRepository[Task],
        eventHandler: EventHandler[Task, Event]) =>
      Flow(AnswerProfilingHandler(surveyRepo, userRepo, nextAfterIdentification), eventHandler)

  private val answerLocationFlowLayer: ZLayer[
    SurveyRepository[Task] & UserRepository[Task] & EventHandler[Task, Event],
    Nothing,
    Flow.Aux[Task, AnswerLocationCommand, NextStep]] = ZLayer.fromFunction:
    (
        surveyRepo: SurveyRepository[Task],
        userRepo: UserRepository[Task],
        eventHandler: EventHandler[Task, Event]) =>
      Flow(AnswerLocationHandler(surveyRepo, userRepo, nextAfterIdentification), eventHandler)

  private val nextSurveyFlowLayer: ZLayer[
    SurveyRepository[Task] & UserRepository[Task] & EventHandler[Task, Event],
    Nothing,
    Flow.Aux[
      Task,
      ProvideNextIdentificationSurveyCommand,
      ProvideNextIdentificationSurveyHandler.Response]
  ] = ZLayer.fromFunction:
    (
        surveyRepo: SurveyRepository[Task],
        userRepo: UserRepository[Task],
        eventHandler: EventHandler[Task, Event]) =>
      Flow(
        ProvideNextIdentificationSurveyHandler(
          surveyRepo,
          userRepo,
          fallbackFromIdentification,
          FallbackPhase(Phase.Ready)),
        eventHandler)

  private val nextVideoFlowLayer: ZLayer[
    VideoRepository[Task] & UserRepository[Task] & EventHandler[Task, Event],
    Nothing,
    Flow.Aux[Task, ProvideNextVideoCommand, ProvideNextVideoHandler.Response]] = ZLayer
    .fromFunction:
      (
          videoRepo: VideoRepository[Task],
          userRepo: UserRepository[Task],
          eventHandler: EventHandler[Task, Event]) =>
        Flow(ProvideNextVideoHandler(videoRepo, userRepo, fallbackFromVideo), eventHandler)

  private val nextAdvertiserSurveyFlowLayer: ZLayer[
    SurveyRepository[Task] & UserRepository[Task] & EventHandler[Task, Event],
    Nothing,
    Flow.Aux[Task, ProvideNextAdvertiserSurveyCommand, ProvideNextAdvertiserSurveyHandler.Response]
  ] = ZLayer.fromFunction:
    (
        surveyRepo: SurveyRepository[Task],
        userRepo: UserRepository[Task],
        eventHandler: EventHandler[Task, Event]) =>
      Flow(
        ProvideNextAdvertiserSurveyHandler(surveyRepo, userRepo, fallbackFromAdvertiserSurvey),
        eventHandler)

  private val answerAdvertiserFlowLayer: ZLayer[
    SurveyRepository[Task] & UserRepository[Task] & EventHandler[Task, Event],
    Nothing,
    Flow.Aux[Task, AnswerAdvertiserCommand, NextStep]] = ZLayer.fromFunction:
    (
        surveyRepo: SurveyRepository[Task],
        userRepo: UserRepository[Task],
        eventHandler: EventHandler[Task, Event]) =>
      Flow(AnswerAdvertiserHandler(surveyRepo, userRepo, nextAfterAdvertiserSurvey), eventHandler)

  private val markVideoWatchedFlowLayer: ZLayer[
    VideoRepository[Task] & SessionContext & EventHandler[Task, Event],
    Nothing,
    Flow.Aux[Task, MarkVideoWatchedCommand, NextStep]] = ZLayer.fromFunction:
    (
        videoRepo: VideoRepository[Task],
        ctx: SessionContext,
        eventHandler: EventHandler[Task, Event]) =>
      import zio.interop.catz.given
      new Flow[Task, MarkVideoWatchedCommand]:
        type Result = NextStep

        def execute(command: MarkVideoWatchedCommand): Task[NextStep] =
          for
            session <- ctx.getOrFail
            handler = MarkVideoWatchedHandler.withSession(videoRepo, session, nextAfterVideo)
            opResult <- handler.handle(command)
            result   <- ZIO.fromEither(
              whitelabel.captal.core.Op.run(opResult).left.map(Flow.HandlerError(_)))
            (events, value) = result
            _ <- eventHandler.handle(events)
          yield value

  val quill: ZLayer[Any, Throwable, QuillSqlite] = dataSourceLayer >>> quillLayer

  // No slug in tests → SessionCookieConfig produces name="captal_session", path="/"
  private val sessionCookieConfigLayer: ULayer[SessionCookieConfig] = ZLayer.succeed(
    SessionCookieConfig.fromSlug(None))

  /** And so the routes mount at `/api/...`, unprefixed. The slug form has no coverage here; it is
    * checked by starting the dev server.
    */
  private val apiBaseLayer: ULayer[ApiBase] = ZLayer.succeed(ApiBase.none)

  /** Tests have no location row nor access points, but they do need a UniFi controller so
    * `UnifiAccessHandler` walks the real path: every session's AP resolves to this one.
    * `TestUnifiClient` intercepts the transport, so these values never reach the network.
    *
    * `defaultDurationMinutes = 0` makes `expiresAt == occurredAt`: the expiration is already due at
    * the very instant access is granted, so the scheduler processes it as soon as it starts. The
    * test clock stays frozen and `/api/status` checks with `isBefore(now)`.
    */
  private val testUnifi = UnifiAccess(
    host = "unifi.test",
    apiToken = "test-token",
    port = 443,
    siteId = "test-site",
    defaultDurationMinutes = 0)

  /** The tests' API serves no location, so `/api/status` checks no access point either. */
  private val currentLocationLayer: ULayer[CurrentLocation] = ZLayer.succeed(CurrentLocation.empty)

  type TestEnv =
    SessionContext & SessionService & LocaleService & SurveyRoutes.AnswerEmailFlowType &
      SurveyRoutes.AnswerProfilingFlowType & SurveyRoutes.AnswerLocationFlowType &
      SurveyRoutes.NextSurveyFlowType & SurveyRoutes.EnterPortalFlowType &
      VideoRoutes.NextVideoFlowType & VideoRoutes.MarkVideoWatchedFlowType &
      VideoRoutes.StartPlaybackFlowType & VideoRoutes.EndPlaybackFlowType &
      AdvertiserSurveyRoutes.NextAdvertiserSurveyFlowType &
      AdvertiserSurveyRoutes.AnswerAdvertiserFlowType & FinishRoutes.FinishFlowType & QuillSqlite &
      SessionCookieConfig & ApiBase & CurrentLocation & UserCookieConfig & SurveyRoutes &
      LocaleRoutes & VideoRoutes & AdvertiserSurveyRoutes & FinishRoutes & RecoveryRoutes &
      RecoveryRoutes.RequestRecoveryFlowType & RecoveryRoutes.CheckRecoveryFlowType &
      RecoveryRoutes.RedeemRecoveryFlowType & RecoveryFeed & TestUnifiClient & TestUnifiSwitch &
      JobQueue & JobRunner.ExpireFlow & JobRunner & TermsRoutes & TermsRoutes.StartFlowType &
      TermsRoutes.AcceptTermsFlowType & Traces

  /** The bundle the suite's location serves, so a report can be found consistent with it or not. */
  val TestBundle: Manifest = Manifest(
    "test-1",
    Map("main.js" -> Vector(120, 40000), "chunk-video.js" -> Vector(900)))

  val testEnv: ZLayer[Any, Throwable, TestEnv] = ZLayer.make[TestEnv](
    SessionContext.make,
    // The flows are traced; the tests record nothing.
    Traces.noop,
    dataSourceLayer,
    quillLayer,
    sessionServiceLayer,
    localeServiceLayer,
    surveyRepoLayer,
    userRepoLayer,
    videoRepoLayer,
    TestUnifiClient.layer,
    TestUnifiSwitch.layer,
    JobQueue.layer,
    PlaybackHolds.layer,
    Flows.expireAccessFlowLayer,
    JobRunner.layer,
    eventHandlerLayer,
    answerEmailFlowLayer,
    answerProfilingFlowLayer,
    answerLocationFlowLayer,
    nextSurveyFlowLayer,
    nextVideoFlowLayer,
    markVideoWatchedFlowLayer,
    Flows.startPlaybackFlowLayer,
    Flows.endPlaybackFlowLayer,
    nextAdvertiserSurveyFlowLayer,
    answerAdvertiserFlowLayer,
    Flows.finishFlowLayer,
    sessionCookieConfigLayer,
    apiBaseLayer,
    currentLocationLayer,
    UserCookieConfig.layer,
    SurveyRoutes.layer,
    LocaleRoutes.layer,
    VideoRoutes.layer,
    AdvertiserSurveyRoutes.layer,
    FinishRoutes.layer,
    RecoveryRoutes.layer,
    TermsRoutes.layer,
    TermsRepositoryQuill.layer,
    DeviceRepositoryQuill.layer,
    Flows.enterPortalFlowLayer,
    Flows.startFlowLayer,
    Flows.acceptTermsFlowLayer,
    ZLayer.succeed[BundleManifest](
      new BundleManifest:
        def current: UIO[Option[Manifest]] = ZIO.some(TestBundle)),
    RecoveryRepositoryQuill.layer,
    Flows.requestRecoveryFlowLayer,
    Flows.checkRecoveryFlowLayer,
    Flows.redeemRecoveryFlowLayer,
    // Following nothing: the suites publish what the relay would deliver.
    ZLayer(RecoveryFeed.make)
  )
end TestLayers
