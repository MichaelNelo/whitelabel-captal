package whitelabel.captal.mcp

import io.opentelemetry.api.metrics.Meter
import io.opentelemetry.api.trace.SpanKind
import whitelabel.captal.cdc.feed.ChangeFeedQueue
import whitelabel.captal.mcp.access.{Auth, OauthMetadata, Tokens}
import whitelabel.captal.mcp.apps.{RunFeed, RunRoutes, ScriptDelivery, UiRoutes}
import whitelabel.captal.core.application.queries.management.DispatchQuery
import whitelabel.captal.mcp.aws.{DeployTargets, DispatchRules, InfraSteps, InfraStore}
import whitelabel.captal.mcp.protocol.{Skills, SkillsExtension}
import whitelabel.captal.mcp.flows.{
  AssetFlows,
  ContentFlows,
  LocationFlows,
  OperationFlows,
  Queries,
  VideoFlows
}
import whitelabel.captal.mcp.jobs.{OperationRunner, VideoFileCollector}
import whitelabel.captal.mcp.resources.Readiness
import whitelabel.captal.mcp.tools.{
  AdvertiserTools,
  AssetTools,
  DeployTools,
  I18nTools,
  LocationTools,
  PreviewTools,
  RecoveryTools,
  SkillTools,
  SurveyTools,
  TermsTools,
  TokenTools,
  UnifiTools,
  VideoTools
}
import whitelabel.captal.platform.OperatorContext
import whitelabel.captal.platform.aws.AssetStore
import whitelabel.captal.platform.locks.{DistributedLock, Redlock}
import whitelabel.captal.platform.operations.OperationQueue
import whitelabel.captal.platform.schema.{QuillSqlite, RqliteDataSource, TracedSqlite}
import whitelabel.captal.platform.traces.Traces
import com.typesafe.config.ConfigFactory
import whitelabel.captal.telemetry.{Polled, RedisMetrics, RqliteMetrics, Telemetry}
import zio.*
import zio.http.{Handler, Method, Middleware, Request, Response, Routes, Server, handler}
import whitelabel.captal.telemetry.Tracing

/** Entry point for the backoffice MCP server.
  *
  * Stateless routes, so it can sit behind an ALB with more than one task and no sticky sessions.
  * [[McpMigrate]] lays down every schema it needs, the API's included, before it serves.
  */
object Main extends ZIOAppDefault:
  private val DefaultPort = 8081

  private def port: UIO[Int] = System
    .env("MCP_PORT")
    .orDie
    .map(_.flatMap(_.toIntOption).getOrElse(DefaultPort))

  /** `MCP_ADMIN_TOKEN`, trimmed and non-empty. Refuses to start without it rather than generating
    * one: it is also the recovery path after this database loses data.
    */
  private def adminToken: ZIO[Any, Throwable, String] = System
    .env("MCP_ADMIN_TOKEN")
    .orDie
    .map(_.map(_.trim).filter(_.nonEmpty))
    .someOrFail(
      new IllegalStateException(
        "MCP_ADMIN_TOKEN is not set. It seeds the token every other one is issued from; operators get theirs from create_token, not from the environment."))

  /** Scheme, host and port of the address clients reach this server at, derived from
    * `MCP_RESOURCE_URI` rather than configured again.
    */
  private def originOf(resourceUri: String): String =
    val parsed = java.net.URI.create(resourceUri)
    val port =
      if parsed.getPort < 0 then
        ""
      else
        s":${parsed.getPort}"
    s"${parsed.getScheme}://${parsed.getHost}$port"

  /** Follows the `video_playbacks` topic for the collector and the `mcp_deploy_runs` one for the
    * run pages ([[RunFeed]]), for as long as the server runs, on a queue of this task's own (see
    * [[ChangeFeedQueue]]), where `CDC_TOPIC_PREFIX` and `CDC_QUEUE_PREFIX` are set. A warning and
    * not a failure without them: the collector still runs at startup and on every replacement, and
    * playbacks open at startup still expire, but playbacks that start or end afterwards go unheard;
    * and a run page reads its run again only when its heartbeat would have gone stale.
    */
  private def followChanges(
      collector: VideoFileCollector.Running): URIO[Scope & Tracing & RunFeed, Unit] =
    ChangeFeedQueue
      .fromEnv
      .flatMap:
        case Some(settings) =>
          ZIO.serviceWithZIO[RunFeed]: runs =>
            ZIO.logInfo(
              "Following the playbacks' and the runs' change feed on a queue of this task's own") *>
              VideoFileCollector
                .follow(
                  collector,
                  ChangeFeedQueue
                    .follow(settings, "mcp", List("video_playbacks", RunFeed.Table), FeedRetention)
                    .tap(event => ZIO.foreachDiscard(RunFeed.signalsOf(event))(runs.publish))
                )
                .forkScoped
                .unit
        case None =>
          ZIO.logWarning(
            "No CDC_TOPIC_PREFIX or CDC_QUEUE_PREFIX: playbacks that start or end from now on are not heard of until the next restart, and a run page reads its run again only once its heartbeat would have gone stale")

  /** How long a change set waits on this task's queue before it is dropped: far longer than the
    * collector could fall behind while it runs, and a task that stopped rebuilds as it starts.
    */
  private val FeedRetention = 1.hour

  /** The load balancer's health check, `GET /health` answering `ok`: served once the server is, so
    * a task still migrating or one that failed to start is not sent requests.
    */
  private val health = Routes(Method.GET / "health" -> handler(Response.text("ok")))

  /** Every request in a server span named by its method and path, continuing the trace a W3C
    * `traceparent` header carries, or starting one. The API has its own: the two are built against
    * different zio-http versions, and in this one a handler runs in the request's `Scope`, which
    * `Handler.scoped` hands on.
    */
  private val tracingMiddleware: Middleware[Tracing] =
    new Middleware[Tracing]:
      def apply[Env1 <: Tracing, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] = routes
        .transform[Env1]: handler =>
          Handler.scoped[Env1]:
            Handler.fromFunctionZIO[Request]: request =>
              val headers =
                request
                  .headers
                  .toList
                  .map(header => header.headerName.toLowerCase -> header.renderedValue)
                  .toMap
              Telemetry.continuing(
                headers,
                s"${request.method} ${request.url.path}",
                SpanKind.SERVER)(
                handler(request).tap: response =>
                  Telemetry.setAttribute("http.response.status_code", response.status.code.toLong))

  def run: ZIO[Any, Throwable, Unit] =
    for
      p        <- port
      admin    <- adminToken
      resource <- Auth.resourceUri
      // Validated before the server is assembled: a registry that fails to build would otherwise
      // become a server that starts and answers every call synchronously.
      extensions <- CaptalMcp.extensions
      _          <- SkillsExtension.logSkipped
      // Where this server is reached. Its pages post there and declare it in their CSP, so it has
      // to be the address a browser sees rather than the port we bound — behind an ALB those
      // differ, and a guess that is close but wrong fails only when the operator presses Save.
      uiOrigin = originOf(resource.toString)
      // Counted rather than carrying a literal, so the number tracks the lists.
      tools =
        LocationTools.all.size + I18nTools.all.size + AdvertiserTools.all.size +
          SurveyTools.all.size + AssetTools.all.size + UnifiTools.all(uiOrigin).size +
          RecoveryTools.all.size + TermsTools.all.size + TokenTools.all.size + SkillTools.all.size +
          VideoTools.all.size + PreviewTools.all.size + Readiness.all.size
      // The API's schema and its own. Before anything is served: the first request would otherwise
      // arrive at a tokens table that is not there.
      _ <- McpMigrate.run
      _ <- ZIO
        // `Option[InfraStore]`: a deployment that only edits content has no cluster configured and
        // no clients to build, so the layer answers `None` and the deploy tools are not registered.
        .environment[QuillSqlite & AssetStore & Option[InfraStore] & Tracing & Queries.All]
        .flatMap: env =>
          val infra = env.get[Option[InfraStore]]
          // A warning and not a failure: the published script belongs to `client.publish`, and a
          // new environment reaches here before that has ever run.
          val checkScript = ScriptDelivery
            .verify(env.get[AssetStore])
            // Its own client, scoped to the check; a failure to build one is news to report rather
            // than a reason not to serve.
            .provide(zio.http.Client.default)
            .catchAll(e => ZIO.succeed(Some(s"could not be checked: ${e.getMessage}")))
            .flatMap:
              case Some(problem) =>
                ZIO.logWarning(s"The MCP App pages' script $problem")
              case None =>
                ZIO.logInfo("MCP App script reachable with CORS")
          val seeded = Tokens
            .seedAdmin(admin, "admin")
            .mapError(new IllegalStateException(_))
            .flatMap: rotated =>
              ZIO.logInfo(
                if rotated then
                  "Admin token seeded from MCP_ADMIN_TOKEN"
                else
                  "Admin token already current")
          val serve = ZIO
            .serviceWithZIO[AssetStore](_.uploadOrigin)
            // Startup, not a request: a server that cannot name the origin its own upload page
            // must reach would serve a page whose PUT the browser blocks, and nothing would say so.
            .mapError(new IllegalStateException(_))
            .zipLeft(VideoFileCollector.runner.flatMap(followChanges))
            .zipLeft(startRunner(infra))
            .zipLeft(watchDependencies)
            .flatMap: origin =>
              // Read off the same store, so the origin the pages declare and the URL they name
              // cannot disagree.
              val scriptOrigin = env.get[AssetStore].scriptOrigin
              Server.serve(
                (
                  health ++ UiRoutes.routes ++ RunRoutes.routes ++ OauthMetadata.routes(uiOrigin) ++
                    CaptalMcp
                      .server(
                        Auth.mcpAuth(resource),
                        env,
                        origin,
                        scriptOrigin,
                        uiOrigin,
                        infra,
                        extensions)
                      .statelessRoutes
                ) @@ tracingMiddleware)
          // Added here rather than to `tools` above because whether the deploy tools exist depends
          // on `infra`, which is only known inside this block.
          val registered = tools + DeployTools.all(infra, uiOrigin).size
          seeded *> checkScript *>
            ZIO.logInfo(
              s"MCP backoffice on :$p as $resource — ${Skills.all.size} skills, ${CaptalMcp
                  .resources
                  .size} resources, $registered tools${
                  if infra.isDefined then
                    ""
                  else
                    " (no ECS_CLUSTER, so the deploy, pause and destroy tools are not registered)"
                }") *> ZIO.scoped(serve)
        .provideLayer(layers(p))
    yield ()

  /** The runner that takes the runs the operation tools start, for as long as the server runs: none
    * without the deploy configuration, where those tools are not registered either. Every access
    * point's dispatch rule is written once as it starts, in the background: one a write missed
    * meanwhile, or one for a MAC no location holds any more, is put right.
    */
  private def startRunner(infra: Option[InfraStore]): ZIO[
    Scope & QuillSqlite & AssetStore & OperatorContext & OperationQueue & OperationFlows.Complete &
      DistributedLock & DispatchRules,
    Nothing,
    Unit] =
    ZIO.foreachDiscard(infra): store =>
      for
        queue     <- ZIO.service[OperationQueue]
        quill     <- ZIO.service[QuillSqlite]
        assets    <- ZIO.service[AssetStore]
        operators <- ZIO.service[OperatorContext]
        complete  <- ZIO.service[OperationFlows.Complete]
        locks     <- ZIO.service[DistributedLock]
        dispatch  <- ZIO.service[DispatchRules]
        _         <- OperationRunner.start(
          queue,
          quill,
          InfraSteps(store, assets),
          complete,
          operators,
          locks,
          dispatch)
        _ <- ZIO.logInfo("Operation runner started")
        _ <- dispatch.write(DispatchQuery.All).forkScoped
      yield ()

  /** rqlite's and Redis's own numbers, which neither sends, read every minute by a daemon each and
    * sent as `captal-rqlite`'s and `captal-redis`'s: the backoffice is the one task that reaches
    * both. Only where it exports its telemetry (`OTEL_EXPORTER_OTLP_ENDPOINT`), as anywhere else
    * the reading would go nowhere.
    */
  private val watchDependencies: URIO[Scope, Unit] =
    ZIO
      .when(sys.env.get("OTEL_EXPORTER_OTLP_ENDPOINT").exists(_.trim.nonEmpty)):
        val database = ZIO
          .attempt(ConfigFactory.load().getString("database.jdbcUrl"))
          .option
          .map(_.flatMap(RqliteMetrics.baseOf))
        val locks = System
          .env("REDIS_LOCK_ADDRESSES")
          .orDie
          .map(_.toList.flatMap(RedisMetrics.addressesOf))
        // Each as the service it measures, not as the backoffice that reads it.
        def watched(service: String)(read: Meter => URIO[Scope, Unit]) = Telemetry
          .meterFor(service)
          .flatMap(ZIO.foreachDiscard(_)(read))
        for
          base      <- database
          addresses <- locks
          _         <-
            ZIO.foreachDiscard(base)(node =>
              watched("captal-rqlite")(
                Polled.every(_, 1.minute, "rqlite's metrics")(RqliteMetrics.reader(node))))
          _ <-
            ZIO.when(addresses.nonEmpty)(
              watched("captal-redis")(
                Polled.every(_, 1.minute, "Redis's metrics")(RedisMetrics.reader(addresses))))
          _ <- ZIO.logInfo("Reading rqlite's and Redis's metrics every minute")
        yield ()
      .unit

  type Layers =
    CaptalMcp.Env & Option[InfraStore] & Server & OperationQueue & OperationFlows.Complete &
      DistributedLock & RunFeed & DispatchRules

  /** Everything the server runs on, built against a declared type, as the API's `appLayers` is: the
    * flows' refined types meet in one intersection, which only a declared target splits back into
    * the layers that make them.
    */
  private def layers(port: Int): ZLayer[Any, Throwable, Layers] = ZLayer.make[Layers](
    Server.defaultWithPort(port),
    RqliteDataSource.layer,
    AssetStore.layer,
    // Read at startup like the bucket and the distribution: a cluster name that turns out to be
    // wrong should stop the server rather than surface on the first deploy.
    DeployTargets.layer,
    InfraStore.layer,
    Telemetry.layer("captal-mcp"),
    Traces.layer,
    TracedSqlite.layer,
    // The queries, built once.
    Queries.layer,
    // The flows, composed once; each call publishes who it runs for.
    OperatorContext.make,
    LocationFlows.create,
    LocationFlows.requireFingerprint,
    LocationFlows.registerAccessPoint,
    LocationFlows.updateAccessPoint,
    LocationFlows.removeAccessPoint,
    LocationFlows.updateController,
    LocationFlows.removeController,
    ContentFlows.changeRecoveryPolicyLayer,
    ContentFlows.publishTermsVersionLayer,
    ContentFlows.setTermsTranslationLayer,
    ContentFlows.removeTermsTranslationLayer,
    ContentFlows.setTranslationsLayer,
    ContentFlows.removeTranslationLayer,
    ContentFlows.createAdvertiserLayer,
    ContentFlows.updateAdvertiserLayer,
    ContentFlows.retireAdvertiserLayer,
    ContentFlows.reinstateAdvertiserLayer,
    ContentFlows.createSurveyLayer,
    ContentFlows.addQuestionLayer,
    ContentFlows.updateQuestionLayer,
    ContentFlows.retireQuestionLayer,
    ContentFlows.reinstateQuestionLayer,
    ContentFlows.reorderQuestionsLayer,
    AssetFlows.changeStylesLayer,
    AssetFlows.changeIconLayer,
    VideoFlows.registerVideoLayer,
    VideoFlows.confirmVideoFileLayer,
    VideoFlows.startFileReplacementLayer,
    VideoFlows.updateVideoLayer,
    VideoFlows.retireVideoLayer,
    VideoFlows.reinstateVideoLayer,
    VideoFlows.collectReplacedFilesLayer,
    VideoFlows.expirePlaybackLayer,
    OperationQueue.layer,
    OperationFlows.startLayer,
    OperationFlows.completeLayer,
    // What the run pages hear of their runs, fed from the change feed (`followChanges`).
    RunFeed.layer,
    // The access points' rules on the load balancer, written after what decides them changes.
    DispatchRules.layer,
    // The locations' locks, on the Redis instances at `REDIS_LOCK_ADDRESSES`, connected on first use;
    // the server does not start without them.
    Redlock.layer
  )
end Main
