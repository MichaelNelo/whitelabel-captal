package whitelabel.captal.api

import whitelabel.captal.api.Phases.*
import whitelabel.captal.api.session.CurrentLocation
import whitelabel.captal.core.application.commands.*
import whitelabel.captal.core.application.commands.portal.*
import whitelabel.captal.core.application.{Event, EventHandler, Flow, NextStep}
import whitelabel.captal.core.infrastructure.{
  DeviceRepository,
  RecoveryRepository,
  SessionData,
  SurveyRepository,
  TermsRepository,
  UserRepository,
  VideoRepository
}
import whitelabel.captal.core.device.Mac
import whitelabel.captal.core.recovery.WaitPolicy
import whitelabel.captal.platform.LocationRecovery
import whitelabel.captal.platform.eventhandlers.{
  EventLogHandler,
  RecoveryHandler,
  TransactionalEventHandler,
  adaptError
}
import whitelabel.captal.platform.eventhandlers.portal.{
  AnswerPersistenceHandler,
  DevicePersistenceHandler,
  PlaybackHandler,
  SessionExpirationHandler,
  SessionPersistenceHandler,
  SessionPhaseHandler,
  SessionSurveyHandler,
  SessionVideoHandler,
  SurveyProgressHandler,
  UnifiAccessHandler,
  UserPersistenceHandler
}
import whitelabel.captal.platform.repositories.{EntryRepositoriesQuill, LocationRepositoryQuill}
import whitelabel.captal.platform.schema.QuillSqlite
import whitelabel.captal.platform.services.LocationService
import whitelabel.captal.platform.session.{JobQueue, SessionContext, SessionService}
import whitelabel.captal.platform.traces.Traces
import whitelabel.captal.platform.traces.traceSchemas.given
import whitelabel.captal.platform.unifi.{UnifiAccess, UnifiClient}
import zio.*
import zio.interop.catz.*
import zio.schema.Schema

/** One layer per command the portal can execute, plus the handler chain they all write through.
  *
  * Every entry is a `Flow` pairing one command handler with the event handler, traced ([[Traces]]);
  * what varies is which repositories the handler reads and which `Phases` value it emits.
  */
private[api] object Flows:

  /** Each handler in a span of its own, named after it, when one of the events concerns it: a trace
    * shows which one wrote what, and from which events.
    */
  val eventHandlerLayer: ZLayer[
    QuillSqlite & SessionContext & CurrentLocation & SessionService & UnifiClient & JobQueue &
      PlaybackHolds & Traces,
    Nothing,
    EventHandler[Task, Event]] = ZLayer.fromFunction:
    (
        quill: QuillSqlite,
        ctx: SessionContext,
        currentLocation: CurrentLocation,
        sessionService: SessionService,
        unifiClient: UnifiClient,
        jobQueue: JobQueue,
        holds: PlaybackHolds,
        traces: Traces) =>
      val dbHandler = traces
        .dbEvents("EventLog")(EventLogHandler(ctx))
        .andThen(traces.dbEvents("AnswerPersistence")(AnswerPersistenceHandler(ctx)))
        .andThen(traces.dbEvents("UserPersistence")(UserPersistenceHandler(ctx)))
        .andThen(
          traces.dbEvents("SessionPhase")(
            SessionPhaseHandler(ctx, nextAfterIdentification.phase, nextAfterVideo.phase)))
        .andThen(traces.dbEvents("SessionSurvey")(SessionSurveyHandler(ctx)))
        .andThen(traces.dbEvents("SessionVideo")(SessionVideoHandler(ctx)))
        .andThen(traces.dbEvents("SessionExpiration")(SessionExpirationHandler()))
        .andThen(traces.dbEvents("SurveyProgress")(SurveyProgressHandler()))
        .andThen(traces.dbEvents("Recovery")(RecoveryHandler()))
        .andThen(traces.dbEvents("Playback")(PlaybackHandler()))
      val transactional = TransactionalEventHandler(dbHandler, quill).adaptError(
        PlaybackHandler.stale)
      val unifiAccess = UnifiAccessHandler(
        unifiFor(quill, currentLocation),
        unifiEnabled(quill, currentLocation),
        ctx,
        sessionService,
        unifiClient,
        jobQueue)
      // A start the dev endpoints held waits ahead of the transaction; nothing else ever does.
      // After the commit: a UniFi call failing must not undo the chain.
      holds.handler.andThen(transactional).andThen(traces.events("UnifiAccess")(unifiAccess))

  /** The UniFi controller of the served location's access point a session came through, read on
    * every call. Without a location (dev, standalone), or a session without an AP, there is none.
    */
  private[api] def unifiFor(
      quill: QuillSqlite,
      location: CurrentLocation): Option[Mac] => Task[Option[UnifiAccess]] =
    ap =>
      (location.id, ap) match
        case (Some(id), Some(mac)) =>
          LocationService(quill).unifiFor(id, mac)
        case _ =>
          ZIO.none

  /** The UniFi switch of the served location's access point a session came through, read from its
    * row on every call. Without a location (dev, standalone) or an AP there is no switch, and the
    * UniFi config alone decides.
    */
  private[api] def unifiEnabled(
      quill: QuillSqlite,
      location: CurrentLocation): Option[Mac] => Task[Boolean] =
    ap =>
      (location.id, ap) match
        case (Some(id), Some(mac)) =>
          LocationService(quill).unifiEnabled(id, mac)
        case _ =>
          ZIO.succeed(true)

  val answerEmailFlowLayer: ZLayer[
    SurveyRepository[Task] & UserRepository[Task] & EventHandler[Task, Event] & Traces,
    Nothing,
    Flow.Aux[Task, AnswerEmailCommand, NextStep]] = ZLayer.fromFunction:
    (
        surveyRepo: SurveyRepository[Task],
        userRepo: UserRepository[Task],
        eventHandler: EventHandler[Task, Event],
        traces: Traces) =>
      traces(AnswerEmailHandler(surveyRepo, userRepo, nextAfterIdentification), eventHandler)

  val answerProfilingFlowLayer: ZLayer[
    SurveyRepository[Task] & UserRepository[Task] & EventHandler[Task, Event] & Traces,
    Nothing,
    Flow.Aux[Task, AnswerProfilingCommand, NextStep]] = ZLayer.fromFunction:
    (
        surveyRepo: SurveyRepository[Task],
        userRepo: UserRepository[Task],
        eventHandler: EventHandler[Task, Event],
        traces: Traces) =>
      traces(AnswerProfilingHandler(surveyRepo, userRepo, nextAfterIdentification), eventHandler)

  val answerLocationFlowLayer: ZLayer[
    SurveyRepository[Task] & UserRepository[Task] & EventHandler[Task, Event] & Traces,
    Nothing,
    Flow.Aux[Task, AnswerLocationCommand, NextStep]] = ZLayer.fromFunction:
    (
        surveyRepo: SurveyRepository[Task],
        userRepo: UserRepository[Task],
        eventHandler: EventHandler[Task, Event],
        traces: Traces) =>
      traces(AnswerLocationHandler(surveyRepo, userRepo, nextAfterIdentification), eventHandler)

  val nextSurveyFlowLayer: ZLayer[
    SurveyRepository[Task] & UserRepository[Task] & EventHandler[Task, Event] & Traces,
    Nothing,
    Flow.Aux[
      Task,
      ProvideNextIdentificationSurveyCommand,
      ProvideNextIdentificationSurveyHandler.Response]
  ] = ZLayer.fromFunction:
    (
        surveyRepo: SurveyRepository[Task],
        userRepo: UserRepository[Task],
        eventHandler: EventHandler[Task, Event],
        traces: Traces) =>
      traces(
        ProvideNextIdentificationSurveyHandler(
          surveyRepo,
          userRepo,
          fallbackFromIdentification,
          unidentifiableFallback),
        eventHandler)

  val nextVideoFlowLayer: ZLayer[
    VideoRepository[Task] & UserRepository[Task] & EventHandler[Task, Event] & Traces,
    Nothing,
    Flow.Aux[Task, ProvideNextVideoCommand, ProvideNextVideoHandler.Response]
  ] = ZLayer.fromFunction:
    (
        videoRepo: VideoRepository[Task],
        userRepo: UserRepository[Task],
        eventHandler: EventHandler[Task, Event],
        traces: Traces) =>
      traces(ProvideNextVideoHandler(videoRepo, userRepo, fallbackFromVideo), eventHandler)

  val nextAdvertiserSurveyFlowLayer: ZLayer[
    SurveyRepository[Task] & UserRepository[Task] & EventHandler[Task, Event] & Traces,
    Nothing,
    Flow.Aux[Task, ProvideNextAdvertiserSurveyCommand, ProvideNextAdvertiserSurveyHandler.Response]
  ] = ZLayer.fromFunction:
    (
        surveyRepo: SurveyRepository[Task],
        userRepo: UserRepository[Task],
        eventHandler: EventHandler[Task, Event],
        traces: Traces) =>
      traces(
        ProvideNextAdvertiserSurveyHandler(surveyRepo, userRepo, fallbackFromAdvertiserSurvey),
        eventHandler)

  val answerAdvertiserFlowLayer: ZLayer[
    SurveyRepository[Task] & UserRepository[Task] & EventHandler[Task, Event] & Traces,
    Nothing,
    Flow.Aux[Task, AnswerAdvertiserCommand, NextStep]] = ZLayer.fromFunction:
    (
        surveyRepo: SurveyRepository[Task],
        userRepo: UserRepository[Task],
        eventHandler: EventHandler[Task, Event],
        traces: Traces) =>
      traces(AnswerAdvertiserHandler(surveyRepo, userRepo, nextAfterAdvertiserSurvey), eventHandler)

  /** Entering the portal. Built once rather than per session, since there may be none yet: it needs
    * no session in the context — it reads the one there only to spare reading it again — and writes
    * through a chain of its own, which names the session from its events. The device is written
    * before the session, which points to it, and an expired session is reset before its welcome is
    * resolved.
    */
  def enterPortalFlow(
      quill: QuillSqlite,
      sessions: SessionService,
      ctx: SessionContext,
      traces: Traces): Flow.Aux[Task, EnterPortalCommand, Entered] =
    val entry = EntryRepositoriesQuill(quill, sessions, sessions.matching, ctx)
    val events = TransactionalEventHandler(
      traces
        .dbEvents("DevicePersistence")(DevicePersistenceHandler())
        .andThen(traces.dbEvents("SessionExpiration")(SessionExpirationHandler()))
        .andThen(traces.dbEvents("SessionPersistence")(SessionPersistenceHandler()))
        .andThen(traces.dbEvents("Recovery")(RecoveryHandler()))
        .andThen(traces.dbEvents("EventLog")(EventLogHandler.forEntry)),
      quill
    )
    traces(EnterPortalHandler[Task](LocationRepositoryQuill(quill), entry, entry, entry), events)

  val enterPortalFlowLayer: ZLayer[
    QuillSqlite & SessionService & SessionContext & Traces,
    Nothing,
    Flow.Aux[Task, EnterPortalCommand, Entered]] = ZLayer.fromFunction(enterPortalFlow)

  val startFlowLayer: ZLayer[
    DeviceRepository[Task] & SessionContext & EventHandler[Task, Event] & Traces,
    Nothing,
    Flow.Aux[Task, StartCommand, NextStep]] = ZLayer.fromFunction:
    (
        devices: DeviceRepository[Task],
        ctx: SessionContext,
        eventHandler: EventHandler[Task, Event],
        traces: Traces) =>
      perSession(ctx, eventHandler, traces)(StartHandler.withSession(devices, _))

  val acceptTermsFlowLayer: ZLayer[
    TermsRepository[Task] & DeviceRepository[Task] & SessionContext & EventHandler[Task, Event] &
      Traces,
    Nothing,
    Flow.Aux[Task, AcceptTermsCommand, NextStep]] = ZLayer.fromFunction:
    (
        terms: TermsRepository[Task],
        devices: DeviceRepository[Task],
        ctx: SessionContext,
        eventHandler: EventHandler[Task, Event],
        traces: Traces) =>
      perSession(ctx, eventHandler, traces)(AcceptTermsHandler.withSession(terms, devices, _))

  /** Built per request: what `finish` requires depends on the session's phase. */
  val finishFlowLayer: ZLayer[
    UserRepository[Task] & SessionContext & EventHandler[Task, Event] & Traces,
    Nothing,
    Flow.Aux[Task, FinishCommand, Unit]] = ZLayer.fromFunction:
    (
        userRepo: UserRepository[Task],
        ctx: SessionContext,
        eventHandler: EventHandler[Task, Event],
        traces: Traces) =>
      perSession(ctx, eventHandler, traces)(FinishHandler.withSession(userRepo, _))

  /** Counterpart of [[finishFlowLayer]]: executed by the `JobRunner` when an access expires, not by
    * an endpoint, with the session it read in the context.
    */
  val expireAccessFlowLayer: ZLayer[
    SessionContext & EventHandler[Task, Event] & Traces,
    Nothing,
    Flow.Aux[Task, ExpireAccessCommand, Unit]] = ZLayer.fromFunction:
    (ctx: SessionContext, eventHandler: EventHandler[Task, Event], traces: Traces) =>
      perSession(ctx, eventHandler, traces)(ExpireAccessHandler.withSession(_))

  /** Built per request: `MarkVideoWatchedHandler.withSession` needs the session. */
  val markVideoWatchedFlowLayer: ZLayer[
    VideoRepository[Task] & SessionContext & EventHandler[Task, Event] & Traces,
    Nothing,
    Flow.Aux[Task, MarkVideoWatchedCommand, NextStep]] = ZLayer.fromFunction:
    (
        videoRepo: VideoRepository[Task],
        ctx: SessionContext,
        eventHandler: EventHandler[Task, Event],
        traces: Traces) =>
      perSession(ctx, eventHandler, traces)(
        MarkVideoWatchedHandler.withSession(videoRepo, _, nextAfterVideo))

  /** Built per request for the same reason as [[markVideoWatchedFlowLayer]]: the handler needs the
    * session.
    */
  val startPlaybackFlowLayer: ZLayer[
    VideoRepository[Task] & SessionContext & EventHandler[Task, Event] & Traces,
    Nothing,
    Flow.Aux[Task, StartPlaybackCommand, Unit]] = ZLayer.fromFunction:
    (
        videoRepo: VideoRepository[Task],
        ctx: SessionContext,
        eventHandler: EventHandler[Task, Event],
        traces: Traces) =>
      perSession(ctx, eventHandler, traces)(StartPlaybackHandler.withSession(videoRepo, _))

  val endPlaybackFlowLayer: ZLayer[
    SessionContext & EventHandler[Task, Event] & Traces,
    Nothing,
    Flow.Aux[Task, EndPlaybackCommand, Unit]] = ZLayer.fromFunction:
    (ctx: SessionContext, eventHandler: EventHandler[Task, Event], traces: Traces) =>
      perSession(ctx, eventHandler, traces)(EndPlaybackHandler.withSession[Task](_))

  /** The recovery flows, per request like the others here, under the served location's wait policy.
    */
  val requestRecoveryFlowLayer: ZLayer[
    RecoveryRepository[Task] & SessionContext & EventHandler[Task, Event] & QuillSqlite &
      CurrentLocation & Traces,
    Nothing,
    Flow.Aux[Task, RequestRecoveryCommand, RecoveryOutcome]
  ] = ZLayer.fromFunction:
    (
        repo: RecoveryRepository[Task],
        ctx: SessionContext,
        eventHandler: EventHandler[Task, Event],
        quill: QuillSqlite,
        location: CurrentLocation,
        traces: Traces) =>
      perSessionUnder(ctx, eventHandler, traces, waitPolicy(quill, location))(
        RequestRecoveryHandler.withSession(repo, _, _))

  val redeemRecoveryFlowLayer: ZLayer[
    RecoveryRepository[Task] & SessionContext & EventHandler[Task, Event] & QuillSqlite &
      CurrentLocation & Traces,
    Nothing,
    Flow.Aux[Task, RedeemRecoveryCommand, Unit]
  ] = ZLayer.fromFunction:
    (
        repo: RecoveryRepository[Task],
        ctx: SessionContext,
        eventHandler: EventHandler[Task, Event],
        quill: QuillSqlite,
        location: CurrentLocation,
        traces: Traces) =>
      perSessionUnder(ctx, eventHandler, traces, waitPolicy(quill, location))(
        RedeemRecoveryHandler.withSession(repo, _, _))

  val checkRecoveryFlowLayer: ZLayer[
    RecoveryRepository[Task] & SessionContext & EventHandler[Task, Event] & QuillSqlite &
      CurrentLocation & Traces,
    Nothing,
    Flow.Aux[Task, CheckRecoveryCommand, RecoveryOutcome]
  ] = ZLayer.fromFunction:
    (
        repo: RecoveryRepository[Task],
        ctx: SessionContext,
        eventHandler: EventHandler[Task, Event],
        quill: QuillSqlite,
        location: CurrentLocation,
        traces: Traces) =>
      perSessionUnder(ctx, eventHandler, traces, waitPolicy(quill, location))(
        CheckRecoveryHandler.withSession(repo, _, _))

  /** The served location's wait policy, read from its row on every call like the UniFi switch.
    * Without a location (dev, standalone) it is `core`'s default.
    */
  private[api] def waitPolicy(quill: QuillSqlite, location: CurrentLocation): Task[WaitPolicy] =
    location.id match
      case Some(id) =>
        LocationRecovery.waitPolicyOf(quill, id)
      case None =>
        ZIO.succeed(WaitPolicy.Default)

  private def perSession[C: Schema, R](
      ctx: SessionContext,
      eventHandler: EventHandler[Task, Event],
      traces: Traces)(build: SessionData => Handler.Aux[Task, C, R]): Flow.Aux[Task, C, R] =
    perSessionUnder(ctx, eventHandler, traces, ZIO.unit)((_, session) => build(session))

  /** A flow whose handler is built for each command, from the session in the context and what
    * `load` reads, both read inside the command's span like the handler's own reads.
    */
  private def perSessionUnder[A, C: Schema, R](
      ctx: SessionContext,
      eventHandler: EventHandler[Task, Event],
      traces: Traces,
      load: Task[A])(build: (A, SessionData) => Handler.Aux[Task, C, R]): Flow.Aux[Task, C, R] =
    val handler =
      new Handler[Task, C]:
        type Result = R
        def handle(command: C): Task[Op[R]] =
          for
            session  <- ctx.getOrFail
            loaded   <- load
            opResult <- build(loaded, session).handle(command)
          yield opResult
    traces(handler, eventHandler)
end Flows
