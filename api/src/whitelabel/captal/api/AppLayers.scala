package whitelabel.captal.api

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
import whitelabel.captal.platform.repositories.{
  DeviceRepositoryQuill,
  RecoveryRepositoryQuill,
  SurveyRepositoryQuill,
  TermsRepositoryQuill,
  UserRepositoryQuill,
  VideoRepositoryQuill
}
import whitelabel.captal.platform.BundleManifest
import whitelabel.captal.platform.schema.{QuillSqlite, RqliteDataSource, TracedSqlite}
import whitelabel.captal.platform.services.{LocaleService, LocaleServiceQuill, LocationService}
import whitelabel.captal.platform.session.{JobQueue, JobRunner, SessionContext, SessionService}
import whitelabel.captal.platform.traces.Traces
import whitelabel.captal.platform.unifi.UnifiClient
import whitelabel.captal.telemetry.Telemetry
import zio.*
import zio.http.{Client, Server}
import whitelabel.captal.telemetry.Tracing

/** What the application is made of, and in what order it can be built: the layers needing
  * `ServerSettings` to resolve a location, the plain wiring, `appLayers` composing them all, and
  * `FullEnv` — what that composition produces.
  */
private[api] object AppLayers:

  /** Everything a request handler can ask for. `JobRunner` is deliberately absent: `Main.run`
    * consumes it to start the scheduler fibers, and no endpoint needs it.
    */
  type FullEnv =
    SessionContext & SessionService & LocaleService & QuillSqlite & SessionCookieConfig & ApiBase &
      CurrentLocation & UserCookieConfig & SurveyRoutes & LocaleRoutes & VideoRoutes &
      AdvertiserSurveyRoutes & FinishRoutes & SurveyRoutes.AnswerEmailFlowType &
      SurveyRoutes.AnswerProfilingFlowType & SurveyRoutes.AnswerLocationFlowType &
      SurveyRoutes.NextSurveyFlowType & SurveyRoutes.EnterPortalFlowType &
      VideoRoutes.NextVideoFlowType & VideoRoutes.MarkVideoWatchedFlowType &
      VideoRoutes.StartPlaybackFlowType & VideoRoutes.EndPlaybackFlowType &
      AdvertiserSurveyRoutes.NextAdvertiserSurveyFlowType &
      AdvertiserSurveyRoutes.AnswerAdvertiserFlowType & FinishRoutes.FinishFlowType &
      RecoveryRoutes & RecoveryRoutes.RequestRecoveryFlowType &
      RecoveryRoutes.CheckRecoveryFlowType & RecoveryRoutes.RedeemRecoveryFlowType & RecoveryFeed &
      TermsRoutes & TermsRoutes.StartFlowType & TermsRoutes.AcceptTermsFlowType & Tracing & Traces

  /** The location's bundle manifest, read over HTTP when `BUNDLE_MANIFEST_URL` names it. */
  private val bundleManifestLayer: ZLayer[ServerSettings, Nothing, BundleManifest] = ZLayer.fromZIO:
    ZIO.serviceWithZIO[ServerSettings]: settings =>
      settings.bundleManifestUrl.fold(ZIO.succeed(BundleManifest.absent))(BundleManifest.fromUrl(_))

  // ─── Location-aware ───────────────────────────────────────────────────────────

  private def resolveLocationId: ZIO[ServerSettings & LocationService, Throwable, Option[String]] =
    ZIO.serviceWithZIO[ServerSettings]: settings =>
      settings.locationSlug match
        case None =>
          ZIO.succeed(None)
        case Some(slug) =>
          LocationService
            .resolveSlug(slug)
            .tapError(e => ZIO.logError(s"Configuration error: ${e.getMessage}"))
            .tap(id => ZIO.logInfo(s"Resolved location slug '$slug' -> $id"))
            .map(Some(_))

  private val sessionServiceLayer
      : ZLayer[QuillSqlite & LocationService & ServerSettings, Throwable, SessionService] = ZLayer
    .fromZIO:
      for
        quill      <- ZIO.service[QuillSqlite]
        locationId <- resolveLocationId
        settings   <- ZIO.service[ServerSettings]
      yield SessionService(quill, locationId, settings.deviceMatching)

  private val localeServiceLayer
      : ZLayer[QuillSqlite & LocationService & ServerSettings, Throwable, LocaleService] = ZLayer
    .fromZIO:
      for
        quill      <- ZIO.service[QuillSqlite]
        locationId <- resolveLocationId
      yield LocaleServiceQuill(quill, locationId)

  /** Per-location cookie naming and path, so two locations on one domain stay isolated. */
  private val sessionCookieConfigLayer: ZLayer[ServerSettings, Nothing, SessionCookieConfig] =
    ZLayer.fromFunction((s: ServerSettings) => SessionCookieConfig.fromSlug(s.locationSlug))

  /** Trust-all TLS plus an optional proxy, for reaching a UniFi controller. */
  private val unifiHttpClientLayer: ZLayer[ServerSettings, Throwable, Client] = ZLayer
    .service[ServerSettings]
    .flatMap(env => UnifiClient.trustAllClientLayer(env.get.unifiProxyUrl))

  /** Which location this task serves. */
  private val currentLocationLayer
      : ZLayer[ServerSettings & LocationService, Throwable, CurrentLocation] = ZLayer
    .service[ServerSettings]
    .flatMap(settings => CurrentLocation.make(settings.get.locationSlug))

  // ─── Composition ──────────────────────────────────────────────────────────────

  /** Reads the locations the backoffice writes, and provisions nothing: starting a container is
    * never a write to the database. `LOCATION_SLUG` names which location this task serves.
    */
  private val locationServiceLayer: ZLayer[QuillSqlite, Nothing, LocationService] = ZLayer.fromZIO:
    ZIO.serviceWith[QuillSqlite](LocationService(_))

  val appLayers: ZLayer[ServerSettings, Throwable, FullEnv & Server.Config & JobRunner] = ZLayer
    .makeSome[ServerSettings, FullEnv & Server.Config & JobRunner](
      SessionContext.make,
      RqliteDataSource.layer,
      Telemetry.layer("captal-api"),
      Traces.layer,
      TracedSqlite.layer,
      locationServiceLayer,
      sessionServiceLayer,
      localeServiceLayer,
      sessionCookieConfigLayer,
      ApiBase.layer,
      currentLocationLayer,
      UserCookieConfig.layer,
      SurveyRoutes.layer,
      LocaleRoutes.layer,
      VideoRoutes.layer,
      AdvertiserSurveyRoutes.layer,
      FinishRoutes.layer,
      RecoveryRoutes.layer,
      TermsRoutes.layer,
      bundleManifestLayer,
      RecoveryRepositoryQuill.layer,
      TermsRepositoryQuill.layer,
      DeviceRepositoryQuill.layer,
      SurveyRepositoryQuill.layer,
      UserRepositoryQuill.layer,
      VideoRepositoryQuill.layer,
      unifiHttpClientLayer,
      UnifiClient.layer,
      Flows.eventHandlerLayer,
      Flows.answerEmailFlowLayer,
      Flows.answerProfilingFlowLayer,
      Flows.answerLocationFlowLayer,
      Flows.nextSurveyFlowLayer,
      Flows.nextVideoFlowLayer,
      Flows.markVideoWatchedFlowLayer,
      Flows.startPlaybackFlowLayer,
      Flows.endPlaybackFlowLayer,
      Flows.nextAdvertiserSurveyFlowLayer,
      Flows.answerAdvertiserFlowLayer,
      Flows.enterPortalFlowLayer,
      Flows.startFlowLayer,
      Flows.acceptTermsFlowLayer,
      Flows.finishFlowLayer,
      Flows.requestRecoveryFlowLayer,
      Flows.checkRecoveryFlowLayer,
      Flows.redeemRecoveryFlowLayer,
      Flows.expireAccessFlowLayer,
      RecoveryFeed.layer,
      PlaybackHolds.layer,
      JobQueue.layer,
      JobRunner.layer,
      ZLayer.fromFunction((s: ServerSettings) => s.config)
    )

end AppLayers
