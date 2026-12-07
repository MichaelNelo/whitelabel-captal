package whitelabel.captal.mcp

import scala.io.Source
import scala.jdk.CollectionConverters.*

import com.jamesward.ziohttp.mcp.client.{McpClient, McpClientConfig, McpClientExtensions}
import com.jamesward.ziohttp.mcp.{McpApps, McpAppsClientSettings}
import io.getquill.*
import io.getquill.jdbczio.Quill
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.cloudwatchlogs.model.DescribeLogGroupsRequest
import software.amazon.awssdk.services.ecs.model.{
  DescribeServicesRequest,
  DescribeTaskDefinitionRequest
}
import software.amazon.awssdk.services.elasticloadbalancingv2.model.{
  DescribeRulesRequest,
  DescribeTargetGroupsRequest,
  RedirectActionConfig,
  RedirectActionStatusCodeEnum
}
import software.amazon.awssdk.services.s3.model.{
  DeleteObjectRequest,
  GetObjectRequest,
  ListObjectsV2Request,
  NoSuchKeyException,
  PutObjectRequest
}
import whitelabel.captal.core.i18n.{I18n, I18nSchema}
import whitelabel.captal.core.operation.Step as CoreStep
import whitelabel.captal.mcp.access.{Auth, Tokens}
import whitelabel.captal.mcp.apps.{RunFeed, RunRoutes}
import whitelabel.captal.core.device.Mac
import whitelabel.captal.mcp.aws.{DeployTargets, DispatchRules, InfraSteps, InfraStore}
import whitelabel.captal.platform.locks.Redlock
import whitelabel.captal.platform.operations.OperationQueue
import whitelabel.captal.platform.queries.{DispatchRoutes, Playbacks}
import whitelabel.captal.mcp.flows.{
  AssetFlows,
  ContentFlows,
  LocationFlows,
  OperationFlows,
  Queries,
  VideoFlows
}
import whitelabel.captal.mcp.jobs.{OperationRunner, PlaybackExpiry, VideoFileCollector}
import whitelabel.captal.mcp.resources.Readiness
import whitelabel.captal.mcp.tools.{
  AdvertiserTools,
  AnswerFormat,
  AssetTools,
  DeployTools,
  I18nTools,
  IdentificationCategory,
  LocalizedText,
  LocationTools,
  SurveyTools,
  TermsTools,
  VideoTools
}
import whitelabel.captal.core.{user, video}
import whitelabel.captal.platform.aws.{Asset, AssetStore}
import whitelabel.captal.platform.schema.core.given
import whitelabel.captal.platform.schema.{QuillSqlite, RqliteDataSource}
import whitelabel.captal.platform.traces.Traces
import whitelabel.captal.telemetry.{Telemetry, Tracing}
import whitelabel.captal.platform.schema.given
import whitelabel.captal.platform.{
  AccessPointRow,
  AdvertiserRow,
  AdvertiserVideoRow,
  LocalizedTextRow,
  LocationAccessPointRow,
  LocationRow,
  OperatorContext as Operators,
  QuestionOptionRow,
  QuestionRow,
  QuestionRuleRow,
  SurveyRow,
  UnifiControllerRow,
  VideoFileRow,
  VideoFiles,
  VideoPlaybackRow,
  VideoStatus
}
import zio.*
import zio.http.{Body, Client, Form, FormField, Header, Headers, Request, Status, TestClient, URL}
import zio.json.ast.Json
import zio.schema.Schema
import zio.schema.codec.JsonCodec
import zio.test.*

/** One location taken from an empty database to a portal standing up in AWS, driven as a client.
  *
  * Every other spec here covers one tool against one store. This covers the sequence an operator
  * actually performs, and the joins between halves that no single-tool test can see: that the
  * content a dozen calls wrote is what `get_location_readiness` reads as finished, and that the
  * infrastructure `deploy_location` creates is attached to the location those calls described.
  *
  * It speaks the protocol rather than calling handlers. `TestClient` serves this server's own
  * `statelessRoutes` to a real [[McpClient]] with no socket between them, which is what brings the
  * layers a handler call skips into scope: JSON-RPC dispatch, the auth middleware and its scopes,
  * decoding from the raw JSON a client actually sends rather than from a codec round trip, and the
  * deploy tools' runs, which answer at once and are then followed through `get_deploy_status` the
  * way a model follows them.
  *
  * The database is created and migrated outside this test, by the build, which is the arrangement
  * production has: a location does not provision its own database, and `DB_URL` is a value the
  * server knows in advance and injects into every task definition it registers. Nothing here
  * creates or drops a schema.
  *
  * AWS is LocalStack, licensed — ECS, ELBv2 and CloudFront are not in the free tier's registry at
  * all. The shared infrastructure a deploy attaches to is the build's `localStackInfra` fixture,
  * and the whole spec skips when no cluster is configured, which is the same signal the server uses
  * to decide the deploy tools exist. A machine without a licence runs the rest of the suite and
  * passes this, rather than failing for a reason that has nothing to do with the change under test.
  *
  * Two of the aspects are load-bearing rather than hygiene, and both are consequences of using the
  * real thing instead of a hand-built one:
  *
  *   - `withLiveSystem`, because `ZIOSpecDefault` swaps in `TestSystem`, whose environment is
  *     empty. `AssetStore.layer` and `DeployTargets.layer` read `System.env`, so without it they
  *     fail with "ASSETS_BUCKET is not set" however carefully the build sets it. The other specs
  *     avoid this by building their stores by hand; this one wants the layers.
  *   - `withLiveClock`, because both this client and the server's runs wait between polls, and
  *     `TestClock` does not advance unless a test tells it to. Without it a run waits for a clock
  *     that will never move, and the symptom is not a failure but a run that never ends.
  *
  * The timeout is there because that is the second time a wait in here hung rather than failed, and
  * a spec that polls should say so itself rather than take the suite's wall clock with it.
  */
object DeployE2ESpec extends ZIOSpecDefault:
  private val Slug = "e2e-cafe"
  private val Locale = "es"

  /** The location's one access point. */
  private val ApMac = Mac.parse("1c:6a:1b:ee:5c:be").get

  /** Seeded into this spec's own database and presented as a bearer token on every call.
    *
    * The admin, so it carries every scope — including `infra:deploy`, without which the deploy is
    * refused by the middleware before any handler runs. That refusal is one of the things speaking
    * the protocol is here to be able to observe at all.
    */
  private val Token = "e2e-admin-token"

  /** This spec's own database, named by `E2E_DB_URL` and migrated by the build.
    *
    * Not `RqliteDataSource.layer`, which resolves `DB_URL` through `application.conf` and would put
    * this run back on the database every other spec shares. Three kinds of row here are
    * deployment-wide rather than this location's — advertisers, the identification surveys, and now
    * the operator tokens — so a shared database both makes `get_location_readiness` count what
    * other suites wrote and lets them delete what this one just created. Both were observed:
    * `SurveyToolsSpec` removing a survey between two of these calls, and `AuthSpec` leaving the
    * token this one had seeded unusable.
    *
    * Fails loudly when unset rather than falling back: a silent fallback is how a test that looks
    * isolated stops being so, and the symptom would be an intermittent failure in whichever suite
    * happened to be running beside it.
    */
  private val e2eDatabase: ZLayer[Any, Throwable, javax.sql.DataSource] = ZLayer:
    System
      .env("E2E_DB_URL")
      .orDie
      .someOrFail(
        new IllegalStateException(
          "E2E_DB_URL is not set. The build provides it from `mcp.test.migratedE2eUrl`; running this spec outside Mill needs an rqlite of its own."))
      .map(RqliteDataSource.create)

  /** The arguments as JSON, from the typed request.
    *
    * Encoded from the typed request rather than hand-written JSON: the compiler checks the fields,
    * and the discriminator an `AnswerFormat` travels under is derived by the codec — writing
    * `"kind": "input"` would be a guess at the one field whose mismatch this repo has already paid
    * for once. The client decodes the reply the same way, from its own `Schema`.
    */
  private def args[A](value: A)(using schema: Schema[A]): Json.Obj = Json
    .decoder
    .decodeJson(JsonCodec.jsonEncoder(schema).encodeJson(value, None))
    .toOption
    .flatMap(_.asObject)
    .getOrElse(Json.Obj())

  extension (client: McpClient)
    /** One call, with a failure reported as the tool's own words.
      *
      * `callToolAs` fails with an `McpClientError`, whose `toString` is the whole of what went
      * wrong — a refusal, a decode mismatch, a 401 from the middleware. Labelled, because a
      * sequence of twenty calls that fails at one of them should say which.
      */
    private def tool[A: Schema, B: Schema](name: String, in: A): ZIO[Any, Throwable, B] = client
      .callToolAs[B](name, args(in))
      .mapError(error => new AssertionError(s"$name: $error"))

    /** Follows a run through `get_deploy_status` until it is no longer running, as a model would.
      */
    private def awaitRun(started: DeployTools.RunView): ZIO[Any, Throwable, DeployTools.RunView] =
      client
        .tool[DeployTools.StatusRequest, DeployTools.RunView](
          "get_deploy_status",
          DeployTools.StatusRequest(Some(started.runId), None))
        .repeat(Schedule.spaced(2.seconds) *> Schedule.recurWhile(_.status == "running"))
        .timeoutFail(
          new AssertionError(
            s"The ${started.operation} of ${started.slug} was still running after 10 minutes"))(
          10.minutes)
  end extension

  /** A run's stream, read the way the run page reads it: the ticket posted urlencoded, the run back
    * as events. Collected whole, which ends because the stream does once the run has finished.
    */
  private def readStream(url: String, ticket: String): ZIO[Client, Throwable, (Status, String)] =
    for
      target   <- ZIO.fromEither(URL.decode(url))
      response <- ZIO.serviceWithZIO[Client](
        _.batched(
          Request.post(
            target,
            Body.fromURLEncodedForm(Form(FormField.simpleField("ticket", ticket))))))
      body <- response.body.asString
    yield (response.status, body)

  /** A finished run that succeeded, or a failure saying where it stopped. */
  private def succeeded(run: DeployTools.RunView): DeployTools.RunView =
    if run.status == "succeeded" then
      run
    else
      throw new AssertionError(
        s"The ${run.operation} of ${run.slug} ended ${run.status}: ${run
            .error
            .getOrElse("no error recorded")}. Steps: ${run
            .steps
            .map(step => s"${step.name}=${step.state}")
            .mkString(", ")}")

  /** What the step `step` of a run found, as the run's page shows it. */
  private def noteOf(run: DeployTools.RunView, step: CoreStep): Option[String] = run
    .steps
    .find(_.name == step.description)
    .flatMap(_.detail)

  private def text(value: String) = LocalizedText(Locale, value)

  private def identificationQuestion(category: IdentificationCategory, surveyId: String) =
    SurveyTools.CreateQuestionRequest(
      surveyId = surveyId,
      text = List(text(s"¿${category.stored}?")),
      answer = AnswerFormat.Input(None),
      description = None,
      placeholder = None,
      required = Some(true),
      points = None,
      hierarchyLevel = None
    )

  /** Every content row, deleted before the run rather than after, wholesale not scoped.
    *
    * Advertisers and the identification surveys are deployment-wide, so deletion must be wholesale
    * to ensure "from zero" means zero.
    *
    * Children first: nothing here relies on a cascade, and SQLite would not give one anyway with
    * foreign keys off.
    */
  private def clearContent: ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[QuillSqlite]:
    quill =>
      import quill.*
      quill.run(query[QuestionRuleRow].delete) *> quill.run(query[QuestionOptionRow].delete) *>
        quill.run(query[QuestionRow].delete) *> quill.run(query[SurveyRow].delete) *>
        quill.run(query[VideoPlaybackRow].delete) *> quill.run(query[VideoFileRow].delete) *>
        quill.run(query[AdvertiserVideoRow].delete) *> quill.run(query[LocalizedTextRow].delete) *>
        quill.run(query[AdvertiserRow].delete) *> quill.run(query[AccessPointRow].delete) *>
        quill.run(query[LocationRow].delete).unit

  /** Something under `bundle/`, so the copy has work to do.
    *
    * Published by `client.publishS3` in a real deployment. Three objects, one of them the default
    * `brand-icon.svg` the bundle really does carry — which is what makes the copy's one special
    * case reachable from here: this location sets an icon of its own, so two objects should be
    * copied and the third skipped.
    */
  private def publishBundle: ZIO[AssetStore, Throwable, Unit] = ZIO.serviceWithZIO[AssetStore]:
    assets =>
      ZIO.attemptBlocking:
        // A neighbour whose slug starts with this one, so the teardown's prefix delete has something
        // to get wrong. Written here rather than in a fixture because it is one object.
        assets
          .s3
          .putObject(
            PutObjectRequest
              .builder()
              .bucket(assets.bucket)
              .key(s"$Slug-centro/index.html")
              .contentType("text/html")
              .build(),
            RequestBody.fromString("neighbour")
          )
        // Cleared first, because the count this asserts is of what the copy found. A previous
        // version of this fixture published `assets/app.js`, and that one object survived into the
        // next run and made the copy report one more than there was.
        assets
          .s3
          .listObjectsV2(
            ListObjectsV2Request.builder().bucket(assets.bucket).prefix("bundle/").build())
          .contents()
          .forEach(obj =>
            assets
              .s3
              .deleteObject(
                DeleteObjectRequest.builder().bucket(assets.bucket).key(obj.key()).build()))
        // The real bundle's shape, including both HTML files and their relative script references —
        // which is what the pause relies on: swapping `index.html` works because the maintenance
        // page asks for `./maintenance.js` and that file is already under the slug.
        List(
          "bundle/index.html" ->
            ("text/html", """<html><script type="module" src="./main.js"></script></html>"""),
          "bundle/maintenance.html" -> (
            "text/html",
            """<html><script type="module" src="./maintenance.js"></script></html>"""),
          "bundle/main.js"        -> ("application/javascript", "// portal"),
          "bundle/maintenance.js" -> ("application/javascript", "// maintenance"),
          "bundle/brand-icon.svg" -> ("image/svg+xml", "<svg>default</svg>")
        ).foreach: (key, meta) =>
          val (contentType, body) = meta
          assets
            .s3
            .putObject(
              PutObjectRequest
                .builder()
                .bucket(assets.bucket)
                .key(key)
                .contentType(contentType)
                .build(),
              RequestBody.fromString(body))

  /** Any key as text, or `None` when it is not there.
    *
    * `AssetStore.get` is typed to the two assets an operator can override, and what this needs to
    * read is the page the edge serves — which is a bundle object, not one of those.
    */
  /** The redirect the dispatch rule for `mac` answers on the configuration's HTTP listener, if
    * there is one.
    */
  private def dispatchRuleOf(store: InfraStore, mac: Mac): Task[Option[RedirectActionConfig]] = ZIO
    .attemptBlocking:
      store
        .targets
        .dispatchListenerArn
        .toList
        .flatMap(listener =>
          store
            .elb
            .describeRules(DescribeRulesRequest.builder().listenerArn(listener).build())
            .rules()
            .asScala)
        .find(rule => DispatchRules.macOf(rule).contains(mac))
        .flatMap(_.actions().asScala.headOption)
        .flatMap(action => Option(action.redirectConfig()))

  private def objectText(key: String): ZIO[AssetStore, Throwable, Option[String]] = ZIO
    .serviceWithZIO[AssetStore]: assets =>
      ZIO
        .attemptBlocking(
          Some(
            new String(
              assets
                .s3
                .getObject(GetObjectRequest.builder().bucket(assets.bucket).key(key).build())
                .readAllBytes(),
              "UTF-8")))
        .catchSome { case _: NoSuchKeyException =>
          ZIO.none
        }

  /** This server's own routes, served to a client with nothing between them.
    *
    * Declares Apps and not Tasks, which is what Claude declares. The deploy tools have to work for
    * a host that cannot follow a task, and a client declaring it would let them depend on it
    * unseen.
    */
  private def connect(infra: Option[InfraStore])
      : ZIO[QuillSqlite & AssetStore & TestClient & Client & Scope, Throwable, McpClient] =
    for
      _          <- Tokens.seedAdmin(Token, "e2e").mapError(new IllegalStateException(_))
      resource   <- Auth.resourceUri
      env        <- ZIO.environment[QuillSqlite & AssetStore]
      tracing    <- Telemetry.noop.build.map(_.get[Tracing])
      traces     <- Traces.noop.build.map(_.get[Traces])
      operators  <- Operators.make.build.map(_.get)
      extensions <- CaptalMcp.extensions
      // The runs the operation tools start, taken by a runner as `Main` starts one, under the locks
      // at `REDIS_LOCK_ADDRESSES`.
      queue <- OperationQueue.layer.build.map(_.get)
      locks <- Redlock.layer.build.map(_.get)
      start = OperationFlows.start(env.get[QuillSqlite], operators, queue, locks, traces)
      // The access points' dispatch rules, written on the configuration's HTTP listener as `Main`
      // writes them.
      dispatch <- DispatchRules
        .layer
        .build
        .provideSome[Scope](
          ZLayer.succeed(infra) ++
            ZLayer.succeed[Queries.Dispatch](DispatchRoutes(env.get[QuillSqlite])))
        .map(_.get[DispatchRules])
      _ <-
        ZIO.foreachDiscard(infra)(store =>
          OperationRunner.start(
            queue,
            env.get[QuillSqlite],
            InfraSteps(store, env.get[AssetStore]),
            OperationFlows.complete(env.get[QuillSqlite], operators, locks, traces),
            operators,
            locks,
            dispatch
          ))
      queries =
        Queries.database(env.get[QuillSqlite]) ++
          Queries.assets(env.get[QuillSqlite], env.get[AssetStore])
      routes = CaptalMcp
        .server(
          Auth.mcpAuth(resource),
          env ++ queries,
          "https://bucket.e2e.test",
          "https://cdn.e2e.test",
          resource.toString.stripSuffix("/mcp"),
          infra,
          extensions)
        .statelessRoutes
        .provideEnvironment(
          env.add(tracing).add[Operators](operators).add[OperationFlows.Start](start) ++
            LocationFlows.environment(env.get[QuillSqlite], operators, locks, traces, dispatch) ++
            ContentFlows.environment(env.get[QuillSqlite], operators, traces) ++
            AssetFlows.environment(env.get[QuillSqlite], operators, env.get[AssetStore], traces) ++
            VideoFlows.environment(env.get[QuillSqlite], operators, env.get[AssetStore], traces) ++
            queries)
      _ <- TestClient.addRoutes(routes)
      // The run page's stream, which lives beside the protocol rather than inside it. Read once the
      // run is over, so its first read is its last and the feed has nothing to tell it.
      runs <- RunFeed.make
      _    <- TestClient.addRoutes(
        RunRoutes.routes.provideEnvironment(env ++ queries ++ ZEnvironment(runs)))
      declared <- ZIO
        .fromEither(McpClientExtensions(McpApps.clientExtension(McpAppsClientSettings.Html)))
        .mapError(error => new IllegalStateException(s"Client extensions: $error"))
      // How this client answers an `elicitation/create`, which `destroy_location` uses to ask about
      // the one irreversible step. Declines the first and accepts every one after, so a single run
      // of this spec covers both branches — and the decline is what proves the objects survive a
      // teardown that was not told to remove them.
      asked  <- Ref.make(0)
      client <- McpClient
        .connect(
          McpClientConfig(
            serverUrl = resource.toString,
            headers = Headers(Header.Authorization.Bearer(Token)),
            onInputRequest = Some(_ =>
              asked
                .getAndUpdate(_ + 1)
                .map: seen =>
                  Json.Obj(
                    "action" ->
                      Json.Str(
                        if seen == 0 then
                          "decline"
                        else
                          "accept"),
                    "content" -> Json.Obj("deleteAssets" -> Json.Bool(true))))
          ),
          declared
        )
        .mapError(error => new AssertionError(s"connect: $error"))
    yield client

  /** The content half: everything `get_location_readiness` asks for, in the order it asks. */
  private def buildContent(
      client: McpClient): ZIO[QuillSqlite & AssetStore, Throwable, VideoTools.CreateVideoResponse] =
    for
      _ <- client.tool[LocationTools.CreateRequest, LocationTools.CreateResponse](
        "create_location",
        LocationTools.CreateRequest(Slug, "Café E2E"))

      advertiser <- client
        .tool[AdvertiserTools.CreateRequest, AdvertiserTools.CreateResponse](
          "create_advertiser",
          AdvertiserTools.CreateRequest("Anunciante E2E", 10))
        .map(_.id)

      // All three, because `missingIdentificationSurveys` lists each by name and a guest cannot be
      // identified without the email one. Created outright rather than ensured: this database is
      // this spec's and was just emptied, so there is nothing to find.
      _ <-
        ZIO.foreachDiscard(IdentificationCategory.values.toList): category =>
          client
            .tool[SurveyTools.CreateIdentificationSurveyRequest, SurveyTools.CreateSurveyResponse](
              "create_identification_survey",
              SurveyTools.CreateIdentificationSurveyRequest(
                category,
                Some(s"${category.stored} e2e")))
            .flatMap: survey =>
              // A survey with no active question is as unusable as a missing one: the query that
              // serves identification joins questions, so it returns nothing.
              client.tool[SurveyTools.CreateQuestionRequest, SurveyTools.CreateQuestionResponse](
                "create_identification_question",
                identificationQuestion(category, survey.surveyId))

      // The terms of service, in the location's locale: `deploy_location` refuses without a
      // version, and the portal offers only the locales they are written in.
      _ <- client.tool[TermsTools.CreateRequest, TermsTools.TermsView](
        "create_terms_version",
        TermsTools.CreateRequest(List(TermsTools.Translation(Locale, "Terms e2e"))))

      // An advertiser's video, created together with the survey it is followed by — a video whose
      // survey has nothing left to ask is never drawn.
      created <- client.tool[VideoTools.CreateVideoRequest, VideoTools.CreateVideoResponse](
        "create_advertiser_video",
        VideoTools.CreateVideoRequest(
          slug = Slug,
          advertiserId = advertiser,
          title = List(text("Spot E2E")),
          description = None,
          minWatchSeconds = Some(5),
          priority = Some(1),
          questions = List(
            VideoTools.VideoQuestion(
              text = List(text("¿Te gustó?")),
              answer = AnswerFormat.Input(None),
              required = Some(false),
              points = Some(1))),
          productCampaignId = Some("campaign-e2e")
        )
      )

      // The file, PUT to the presigned URL the tool just handed out, then confirmed. Until that
      // happens the video is `pending` and out of rotation, which is what `pendingVideos` counts.
      _ <- putFile(created.uploadUrl, "fake-mp4-bytes")
      _ <- client.tool[VideoTools.ConfirmUploadRequest, VideoTools.ConfirmUploadResponse](
        "confirm_video_upload",
        VideoTools.ConfirmUploadRequest(created.videoId, 30))

      // Branding. Readiness reports both as something left to do, and the icon is also what makes
      // the bundle copy's exception apply: an icon the operator set must survive the deploy.
      _ <- client.tool[AssetTools.SetStylesRequest, AssetTools.SetResponse](
        "set_location_styles",
        AssetTools.SetStylesRequest(Slug, ":root { --color-primary: #0a0; }"))
      _ <- client.tool[AssetTools.SetIconRequest, AssetTools.SetResponse](
        "set_location_icon",
        AssetTools.SetIconRequest(
          Slug,
          """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 8 8"><rect width="8" height="8"/></svg>""")
      )

      // Every key the portal requires, derived from the type rather than listed — which is how the
      // tool advertises them and the only way this stays right when a key is added.
      _ <- client.tool[I18nTools.SetTranslationsRequest, I18nTools.SetTranslationsResponse](
        "set_translations",
        I18nTools.SetTranslationsRequest(
          slug = Slug,
          locale = Locale,
          entries = I18nSchema.keys[I18n].map(key => I18nTools.Translation(key, s"texto $key")))
      )
    yield created

  /** What the upload page does with the URL a tool hands it. */
  private def putFile(uploadUrl: String, body: String): ZIO[Any, Throwable, Unit] = ZIO
    .attemptBlocking:
      val connection = java
        .net
        .URI
        .create(uploadUrl)
        .toURL
        .openConnection()
        .asInstanceOf[java.net.HttpURLConnection]
      connection.setRequestMethod("PUT")
      connection.setDoOutput(true)
      connection.getOutputStream.write(body.getBytes("UTF-8"))
      connection.getOutputStream.close()
      val status = connection.getResponseCode
      if status / 100 != 2 then
        throw new AssertionError(s"The presigned PUT was refused with $status")

  private def videoStatus(videoId: String): ZIO[QuillSqlite, Throwable, Option[String]] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      quill.run(query[AdvertiserVideoRow]).map(_.find(_.id.toString == videoId).map(_.status))

  /** The file a video plays, as the portal finds it. */
  private def currentFileOf(videoId: String): ZIO[QuillSqlite, Throwable, Option[VideoFileRow]] =
    ZIO.serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      quill.run(VideoFiles.currentQuery(lift(video.Id.unsafe(videoId)))).map(_.headOption)

  /** A guest's playback of `fileId`, as the portal records one; ended by `endPlayback`. */
  private def openPlayback(fileId: String, startedAt: java.time.Instant)
      : ZIO[QuillSqlite, Throwable, String] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    import quill.*
    val id = java.util.UUID.randomUUID.toString
    val session = user.SessionId.unsafe(java.util.UUID.randomUUID.toString)
    val row = VideoPlaybackRow(id, session, fileId, VideoFiles.stamp(startedAt), None)
    quill.run(query[VideoPlaybackRow].insertValue(lift(row))).as(id)

  private def playback(id: String): ZIO[QuillSqlite, Throwable, Option[VideoPlaybackRow]] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      quill.run(query[VideoPlaybackRow].filter(_.id == lift(id))).map(_.headOption)

  /** What the timers did with an abandoned playback and a live one. */
  final private case class TimerOutcome(
      abandoned: Option[VideoPlaybackRow],
      timedBeforeCancel: Set[String],
      timedAfterCancel: Set[String])

  /** What the background jobs run with, composed as `Main` composes it. */
  private def upkeep: ZIO[QuillSqlite & AssetStore & Scope, Nothing, ZEnvironment[
    Operators & VideoFlows.Upkeep & Queries.OpenPlaybacks]] =
    for
      quill     <- ZIO.service[QuillSqlite]
      store     <- ZIO.service[AssetStore]
      operators <- Operators.make.build.map(_.get)
      traces    <- Traces.noop.build.map(_.get)
    yield ZEnvironment[Operators](operators)
      .add[VideoFlows.CollectReplacedFiles](
        VideoFlows.collectReplacedFiles(quill, operators, store, traces))
      .add[VideoFlows.ExpirePlayback](VideoFlows.expirePlayback(quill, operators, traces))
      .add[Queries.OpenPlaybacks](Playbacks.open(quill))

  /** Starts the timers as the server does at startup, waits for `abandoned`'s to close it, then
    * cancels `live`'s as an ended playback does.
    */
  private def timers(
      abandoned: String,
      live: String): ZIO[QuillSqlite & AssetStore, Throwable, TimerOutcome] = ZIO.scoped:
    for
      jobs   <- upkeep
      asked  <- Queue.sliding[Unit](1)
      timers <- PlaybackExpiry.make(asked).provideSomeEnvironment[Scope](_ ++ jobs)
      row    <- playback(abandoned)
        .repeat(
          Schedule.recurUntil[Option[VideoPlaybackRow]](_.exists(_.endedAt.isDefined)) &&
            Schedule.spaced(200.millis) && Schedule.recurs(50))
        .map(_._1)
      before <- timers.pending
      _      <- timers.cancel(live)
      after  <- timers
        .pending
        .repeat(
          Schedule.recurUntil[Set[String]](_.isEmpty) && Schedule.spaced(100.millis) &&
            Schedule.recurs(20))
        .map(_._1)
    yield TimerOutcome(row, before, after)

  private def endPlayback(id: String): ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[
    QuillSqlite]: quill =>
    import quill.*
    quill
      .run(
        query[VideoPlaybackRow]
          .filter(_.id == lift(id))
          .update(_.endedAt -> lift(Option("2026-01-01T00:01:00.000000000Z"))))
      .unit

  /** A new file for a video already in rotation, as an operator replaces one, while a guest is
    * still playing the old one.
    *
    * Run before readiness is read, so the readiness assertions also say the video never left: one
    * active, none pending.
    */
  private def replaceFile(
      client: McpClient,
      videoId: String): ZIO[QuillSqlite & AssetStore, Throwable, TestResult] =
    for
      old <- currentFileOf(videoId).someOrFail(new AssertionError("the video has no current file"))
      oldKey <- ZIO.serviceWith[AssetStore](_.keyOf(old.url))
      opened <- client.tool[VideoTools.ReplaceFileRequest, VideoTools.ResumeUploadResponse](
        "replace_video_file",
        VideoTools.ReplaceFileRequest(videoId))
      during <- videoStatus(videoId)
      // Again before uploading: the same new file, not a second one.
      again <- client.tool[VideoTools.ReplaceFileRequest, VideoTools.ResumeUploadResponse](
        "replace_video_file",
        VideoTools.ReplaceFileRequest(videoId))
      now      <- Clock.instant
      watching <- openPlayback(old.id, now)
      // A page that died without saying so, long past its file's length plus the grace.
      abandoned <- openPlayback(old.id, now.minus(java.time.Duration.ofDays(1)))
      _         <- putFile(opened.uploadUrl, "lighter-mp4-bytes")
      confirmed <- client.tool[VideoTools.ConfirmUploadRequest, VideoTools.ConfirmUploadResponse](
        "confirm_video_upload",
        VideoTools.ConfirmUploadRequest(videoId, 20))
      after     <- videoStatus(videoId)
      newKey    <- ZIO.serviceWith[AssetStore](_.keyOf(confirmed.videoUrl))
      stored    <- objectText(newKey)
      kept      <- objectText(oldKey)
      timed     <- timers(abandoned, watching)
      current   <- playback(watching)
      stillKept <- objectText(oldKey)
      _         <- endPlayback(watching)
      collected <- ZIO.scoped(
        upkeep.flatMap(VideoFileCollector.collect(None).provideEnvironment(_)))
      gone <- objectText(oldKey)
    yield assertTrue(
      opened.videoId == videoId,
      during.contains(VideoStatus.Active),
      again.uploadUrl.takeWhile(_ != '?') == opened.uploadUrl.takeWhile(_ != '?'),
      confirmed.replaced,
      confirmed.active,
      confirmed.durationSeconds == 20,
      // Asked for 5 when the video was created, and still within the new length.
      confirmed.minWatchSeconds == 5,
      after.contains(VideoStatus.Active),
      newKey != oldKey,
      stored.contains("lighter-mp4-bytes"),
      // Still played, so kept through the confirm...
      confirmed.filesDeleted == 0,
      kept.contains("fake-mp4-bytes"),
      // ...the abandoned playback closed by its timer, the live one left alone...
      timed.abandoned.exists(p => p.endedAt.isDefined && p.expired == 1),
      current.exists(_.endedAt.isEmpty),
      // The live one had a timer until it was cancelled, and none is left after.
      timed.timedBeforeCancel.contains(watching),
      timed.timedAfterCancel.isEmpty,
      stillKept.contains("fake-mp4-bytes"),
      // ...and deleted once the live one ended.
      collected == 1,
      gone.isEmpty
    )

  /** The whole lifecycle, as one sequence, extracted from the test it is the body of.
    *
    * Not for readability: inline, the typer overflowed its stack on it. Five phases of calls and
    * reads in one for-comprehension inside a `ZIO.scoped` inside a `test` is more nesting than it
    * will carry, and the error says only "Stack overflow in the compiler".
    */
  private def lifecycle(store: InfraStore, infra: Option[InfraStore])
      : ZIO[QuillSqlite & AssetStore & TestClient & Client & Scope, Throwable, TestResult] =
    for
      _      <- clearContent
      _      <- publishBundle
      client <- connect(infra)

      // Discovery, which a handler-level run cannot do at all: the server builds this
      // list per request and the auth middleware decides what the token may see.
      tools <- client.listTools.mapError(error => new AssertionError(s"tools/list: $error"))

      video       <- buildContent(client)
      replacement <- replaceFile(client, video.videoId)
      // An access point, which a deploy needs: written as the UniFi page's save would, since that
      // page posts under a ticket rather than through a tool. The controller and the access point
      // are the system's, kept from an earlier run when there was one.
      _ <- ZIO.serviceWithZIO[QuillSqlite]: quill =>
        import quill.*
        for
          location <- quill.run(query[LocationRow].filter(_.slug == lift(Slug))).map(_.head)
          now        = java.time.Instant.now.toString
          controller = UnifiControllerRow(
            id = s"$Slug-controller",
            host = "unifi.e2e.test",
            port = None,
            siteId = "default",
            apiToken = "token",
            createdAt = now,
            updatedAt = now)
          point = AccessPointRow(
            id = ApMac.show,
            mac = ApMac.show,
            controllerId = controller.id,
            createdAt = now,
            updatedAt = now)
          _ <- quill.run(query[UnifiControllerRow].insertValue(lift(controller)).onConflictIgnore)
          _ <- quill.run(query[AccessPointRow].insertValue(lift(point)).onConflictIgnore)
          _ <- quill.run(
            query[LocationAccessPointRow].insertValue(
              lift(
                LocationAccessPointRow(
                  locationId = location.id,
                  accessPointId = point.id,
                  createdAt = now,
                  updatedAt = now))))
        yield ()
        end for

      // The content half, read back through the tool an operator would call.
      ready <- client.tool[Readiness.ReadinessRequest, Readiness.LocationReadiness](
        "get_location_readiness",
        Readiness.ReadinessRequest(Slug))

      // Answered at once with a run that is still going, which is what lets a host with no
      // Tasks extension and a cap on how long it holds a call deploy at all.
      deployRun <- client.tool[DeployTools.DeployRequest, DeployTools.RunView](
        "deploy_location",
        DeployTools.DeployRequest(Slug))
      deployDone <- client.awaitRun(deployRun)
      deployed = succeeded(deployDone)
      // Written once the run has ended, so looked for until it is there.
      dispatchedOnDeploy <-
        dispatchRuleOf(store, ApMac).repeatUntil(_.isDefined).timeout(30.seconds) *>
          dispatchRuleOf(store, ApMac)
      // What the run page does with the same answer: follow the run through its own stream, which
      // a ticket for another run, or for nothing, does not open.
      watch <- ZIO
        .fromOption(deployRun.watch)
        .orElseFail(new AssertionError("deploy_location answered without what the run page needs"))
      streamed <- readStream(watch.streamUrl, watch.ticket)
      forged   <- readStream(watch.streamUrl, watch.ticket + "x")

      // Again, which a deployed location refuses: new images and bundles reach it through the
      // release, so a deploy has nothing to do.
      redeploy <-
        client
          .callToolAs[DeployTools.RunView]("deploy_location", args(DeployTools.DeployRequest(Slug)))
          .either
      revision <- store.latestRevision(Slug).mapError(new AssertionError(_))

      // What AWS actually has, asked of AWS rather than read back from the response
      // that claimed to have created it.
      services <- ZIO.attemptBlocking:
        store
          .ecs
          .describeServices(
            DescribeServicesRequest
              .builder()
              .cluster(store.targets.cluster)
              .services(store.targets.serviceName(Slug))
              .build())
          .services()
      // The environment the location's own task runs with, which is the only place a forwarded
      // variable is visible.
      taskEnv <- ZIO.attemptBlocking:
        store
          .ecs
          .describeTaskDefinition(
            DescribeTaskDefinitionRequest.builder().taskDefinition(revision).build())
          .taskDefinition()
          .containerDefinitions()
          .get(0)
          .environment()
          .asScala
          .map(pair => pair.name() -> pair.value())
          .toMap
      targetGroups <- ZIO.attemptBlocking:
        store
          .elb
          .describeTargetGroups(
            DescribeTargetGroupsRequest
              .builder()
              .names(store.targets.targetGroupName(Slug))
              .build())
          .targetGroups()
      rules <- ZIO.attemptBlocking:
        store
          .elb
          .describeRules(
            DescribeRulesRequest.builder().listenerArn(store.targets.listenerArn).build())
          .rules()

      // And the database, which the deploy must not have touched at all.
      rows <- ZIO.serviceWithZIO[QuillSqlite]: quill =>
        import quill.*
        quill.run(query[AdvertiserVideoRow]).map(_.filter(_.id.toString == video.videoId))

      // ── Paused ───────────────────────────────────────────────────────────────────
      // The page the edge serves before any of this, so the swap can be told apart
      // from a location that was always serving maintenance.
      liveBefore <- objectText(AssetStore.indexKey(Slug))
      // A run as well: it waits out a CloudFront invalidation before it stops the API.
      pauseRun <- client.tool[DeployTools.PauseRequest, DeployTools.RunView](
        "pause_location",
        DeployTools.PauseRequest(Slug))
      paused <- client.awaitRun(pauseRun).map(succeeded)
      // Paused, its guests still reach its page, which is the maintenance page now.
      dispatchedOnPause <- dispatchRuleOf(store, ApMac)
      // What the edge now serves for this location, and what it does not.
      pausedIndex <- objectText(AssetStore.indexKey(Slug))
      savedPage   <- objectText(AssetStore.savedPageKey(Slug))
      // The swap once more, as finishing an interrupted pause runs it: the page it kept stays the
      // portal's, not the maintenance page now at the index.
      _ <- ZIO.serviceWithZIO[AssetStore](_.pausePage(Slug)).mapError(new AssertionError(_))
      savedAgain         <- objectText(AssetStore.savedPageKey(Slug))
      perSlugMaintenance <- ZIO
        .serviceWithZIO[AssetStore](_.exists(AssetStore.maintenanceKey(Slug)))
        .mapError(new AssertionError(_))
      pausedCount <- store.desiredCount(Slug).mapError(new AssertionError(_))
      pausedRule  <- store.ruleIsPaused(Slug).mapError(new AssertionError(_))
      // The body itself, because this is the contract the portal reads to tell a pause
      // from an outage. Read off the rule rather than from the response that claimed to
      // have set it.
      pausedRules <- ZIO.attemptBlocking:
        store
          .elb
          .describeRules(
            DescribeRulesRequest.builder().listenerArn(store.targets.listenerArn).build())
          .rules()
          .stream()
          .filter(rule =>
            rule
              .conditions()
              .stream()
              .anyMatch(condition => condition.values().contains(store.targets.pathPattern(Slug))))
          .toList()
      pausedBody = pausedRules
        .stream()
        .flatMap(rule => rule.actions().stream())
        .filter(action => action.fixedResponseConfig() != null)
        .map(action => Option(action.fixedResponseConfig().messageBody()))
        .findFirst()
        .orElse(None)
      // And the forward rule is still there under it, so the target group stays associated
      // with the load balancer: ECS refuses a release's new deployment to a service whose
      // target group no rule forwards to.
      pausedForwards = pausedRules
        .stream()
        .flatMap(rule => rule.actions().stream())
        .anyMatch(action => action.targetGroupArn() == targetGroups.get(0).targetGroupArn())
      // Paused writes nothing: the location is still there and still active.
      pausedRows <- ZIO.serviceWithZIO[QuillSqlite]: quill =>
        import quill.*
        quill.run(query[LocationRow]).map(_.filter(_.slug == Slug))

      // ── Resumed ──────────────────────────────────────────────────────────────────
      resumeRun <- client.tool[DeployTools.PauseRequest, DeployTools.RunView](
        "resume_location",
        DeployTools.PauseRequest(Slug))
      resumed      <- client.awaitRun(resumeRun).map(succeeded)
      resumedIndex <- objectText(AssetStore.indexKey(Slug))
      savedGone    <- ZIO
        .serviceWithZIO[AssetStore](_.exists(AssetStore.savedPageKey(Slug)))
        .mapError(new AssertionError(_))
      resumedCount <- store.desiredCount(Slug).mapError(new AssertionError(_))
      resumedRule  <- store.ruleIsPaused(Slug).mapError(new AssertionError(_))

      // ── Destroyed ────────────────────────────────────────────────────────────────
      // Refused first, because the confirmation is the only thing standing between a
      // typo and a teardown.
      refused <-
        client
          .callToolAs[DeployTools.RunView](
            "destroy_location",
            args(DeployTools.DestroyRequest(Slug, "not-the-slug")))
          .either
      // Twice, because the question about the S3 objects is answered differently each time — see
      // `connect`. The first run proves the safe default and the second proves the delete, and
      // together they prove a teardown can follow a teardown. The question is asked in the call,
      // before the command; only the teardown is a run.
      declinedRun <- client.tool[DeployTools.DestroyRequest, DeployTools.RunView](
        "destroy_location",
        DeployTools.DestroyRequest(Slug, Slug))
      declined <- client.awaitRun(declinedRun).map(succeeded)
      iconKept <- ZIO
        .serviceWithZIO[AssetStore](_.get(Slug, Asset.BrandIcon))
        .mapError(new AssertionError(_))
      destroyedRun <- client.tool[DeployTools.DestroyRequest, DeployTools.RunView](
        "destroy_location",
        DeployTools.DestroyRequest(Slug, Slug))
      destroyed <- client.awaitRun(destroyedRun).map(succeeded)
      // Destroyed, nothing holds the access point that has a portal: its rule goes.
      dispatchedOnDestroy <-
        dispatchRuleOf(store, ApMac).repeatUntil(_.isEmpty).timeout(30.seconds) *>
          dispatchRuleOf(store, ApMac)
      // A deleted service lingers as INACTIVE rather than vanishing, which is the state
      // `upsertService` already knows to create over.
      servicesAfter <- ZIO.attemptBlocking:
        store
          .ecs
          .describeServices(
            DescribeServicesRequest
              .builder()
              .cluster(store.targets.cluster)
              .services(store.targets.serviceName(Slug))
              .build())
          .services()
      rulesAfter <- ZIO.attemptBlocking:
        store
          .elb
          .describeRules(
            DescribeRulesRequest.builder().listenerArn(store.targets.listenerArn).build())
          .rules()
      targetGroupAfter <- ZIO
        .attemptBlocking:
          store
            .elb
            .describeTargetGroups(
              DescribeTargetGroupsRequest
                .builder()
                .names(store.targets.targetGroupName(Slug))
                .build())
            .targetGroups()
            .size()
        // Gone is an exception rather than an empty list, which is also why
        // `ensureTargetGroup` catches it on the way in.
        .catchAll(_ => ZIO.succeed(0))
      // Kept on purpose: the log group holds why the thing was torn down.
      logGroupsAfter <- ZIO.attemptBlocking:
        store
          .logs
          .describeLogGroups(
            DescribeLogGroupsRequest
              .builder()
              .logGroupNamePrefix(store.targets.logGroup(Slug))
              .build())
          .logGroups()
          .size()
      // And the whole point: a destroyed location is still a location.
      rowsAfter <- ZIO.serviceWithZIO[QuillSqlite]: quill =>
        import quill.*
        quill.run(query[LocationRow]).map(_.filter(_.slug == Slug))
      videosAfter <- ZIO.serviceWithZIO[QuillSqlite]: quill =>
        import quill.*
        quill.run(query[AdvertiserVideoRow]).map(_.filter(_.id.toString == video.videoId))
      // And the bucket, which a teardown now empties: the icon and the page go, while the rows
      // that describe them stay.
      iconAfter <- ZIO
        .serviceWithZIO[AssetStore](_.get(Slug, Asset.BrandIcon))
        .mapError(new AssertionError(_))
      indexAfter <- objectText(AssetStore.indexKey(Slug))
      // The neighbour, which must not have gone with it.
      neighbour <- objectText(s"$Slug-centro/index.html")
    yield
      val service = services.get(0)
      val targetGroup = targetGroups.get(0).targetGroupArn()
      val pattern = store.targets.pathPattern(Slug)
      replacement &&
      assertTrue(
        // Discovery: the deploy tool is advertised because a cluster is configured, and
        // the token's scopes let this caller see it.
        tools.exists(_.name.value == "deploy_location"),
        tools.exists(_.name.value == "create_location"),
        // Content: nothing left, the access point included. Asserted exactly rather than as a
        // count, so anything appearing here fails with its own text.
        ready.nextSteps == Nil,
        ready.unifiConfigured,
        ready.active,
        ready.hasStyles,
        ready.hasIcon,
        ready.advertisers == 1,
        ready.requiredKeys == 45,
        ready.activeVideos == 1,
        ready.pendingVideos == 0,
        ready.adVideos == 1,
        ready.advertiserSurveys == 1,
        ready.strandedAdVideos == 0,
        ready.missingIdentificationSurveys == Nil,
        ready.locales.exists(gap => gap.locale == Locale && gap.missing == 0)
      ) &&
      assertTrue(
        // Answered while still going, and finished with every step done.
        deployRun.status == "running",
        deployRun.steps.forall(_.state == "pending"),
        deployDone.steps.forall(_.state == "done"),
        deployDone.finishedAt.isDefined,
        // The stream of a finished run is one event, the finished run, and then it ends.
        streamed._1 == Status.Ok,
        streamed._2.startsWith("data: "),
        streamed._2.contains("\"status\":\"succeeded\""),
        forged._1 == Status.Forbidden,
        // The bundle copy, which is what makes the portal's own page exist. Three of the five
        // published: the bundle's default icon is skipped because this location set one, and
        // `maintenance.html` is never copied per location — it would be a public URL at every slug
        // serving a maintenance page to guests of a perfectly healthy portal.
        noteOf(deployed, CoreStep.CopyBundle).contains("3 objects"),
        // A deployed location refuses a second deploy rather than rolling it again.
        redeploy.isLeft,
        redeploy.left.exists(_.toString.contains("deployed already"))
      ) &&
      assertTrue(
        // Infrastructure, as AWS reports it.
        service.serviceName() == store.targets.serviceName(Slug),
        // The access point's dispatch rule: written once the deploy ended, to the location's
        // portal with UniFi's query kept; kept through the pause, its page being the maintenance
        // page; gone with the destroy. `PUBLIC_BASE_URL` here is `https://portal.test`.
        dispatchedOnDeploy.exists(redirect =>
          redirect.protocol == "HTTPS" && redirect.host == "portal.test" &&
            redirect.path == s"/$Slug/" && redirect.query == "#{query}" &&
            redirect.statusCode == RedirectActionStatusCodeEnum.HTTP_302),
        dispatchedOnPause.exists(_.path == s"/$Slug/"),
        dispatchedOnDestroy.isEmpty,
        // Forwarded from this server's own environment, the way `DB_URL` is. The first clause keeps
        // the second from passing on `None == None`.
        store.targets.unifiProxyUrl.nonEmpty,
        taskEnv.get("UNIFI_PROXY_URL") == store.targets.unifiProxyUrl,
        store.targets.cdcFeed.nonEmpty,
        taskEnv.get("CDC_TOPIC_PREFIX") == store.targets.cdcFeed.map(_.topicPrefix),
        taskEnv.get("CDC_QUEUE_PREFIX") == store.targets.cdcFeed.map(_.queuePrefix),
        taskEnv.get("CDC_DEAD_LETTER_ARN") == store.targets.cdcFeed.flatMap(_.deadLetterArn),
        taskEnv.get("LOCATION_SLUG").contains(Slug),
        // The JVM told its task's memory, which LocalStack does not limit the container to.
        taskEnv.get("JDK_JAVA_OPTIONS").contains("-XX:MaxRAM=512m"),
        // The location's own copy of the manifest, under this server's `PUBLIC_BASE_URL`.
        taskEnv.get("BUNDLE_MANIFEST_URL").contains(s"https://portal.test/$Slug/manifest.json"),
        service.desiredCount() == 1,
        targetGroups.size() == 1,
        // The service is attached to the target group the rule forwards to. Asserted
        // separately because a service created without one is never repaired — a bug
        // the CLI had and never fixed.
        service.loadBalancers().size() == 1,
        service.loadBalancers().get(0).targetGroupArn() == targetGroup,
        // A rule for this location's path, pointing at that same target group. Without
        // it a guest gets the SPA and a 403 from the load balancer on every API call.
        rules
          .stream()
          .anyMatch(rule =>
            rule
              .conditions()
              .stream()
              .anyMatch(condition => condition.values().contains(pattern)) &&
              rule.actions().stream().anyMatch(action => action.targetGroupArn() == targetGroup))
        // The deploy wrote nothing: the video is exactly as the content half left it.
      ) &&
      assertTrue(
        rows.size == 1,
        rows.head.status == VideoStatus.Active,
        rows.head.productCampaignId.contains("campaign-e2e"),

        // Paused: no tasks asked for, and the rule answering rather than forwarding.
        // Both halves matter — at zero tasks a forward rule returns an empty 503, which
        // the portal cannot tell from an outage.
        paused.steps.forall(_.state == "done"),
        pausedCount == Some(0),
        pausedRule,
        // The exact body, and that it parses the way the SPA parses it. The two sides
        // have no schema between them: one is a string in a load balancer rule, the
        // other is `ApiClient.isPaused`.
        pausedBody == Some(InfraStore.PausedBody),
        pausedBody
          .flatMap(body => Json.decoder.decodeJson(body).toOption)
          .flatMap(_.asObject)
          .flatMap(_.get("status"))
          .flatMap(_.asString) == Some("paused"),
        pausedForwards
      ) &&
      assertTrue(
        // And it wrote nothing of the content: still one location, still active.
        pausedRows.size == 1,
        pausedRows.head.isActive == 1,

        // The edge: the maintenance page is what `index.html` now is, the location's own
        // page is kept outside its prefix, and no per-slug `maintenance.html` exists for
        // anyone to request by name.
        pausedIndex.exists(_.contains("maintenance.js")),
        savedPage == liveBefore,
        savedAgain == liveBefore,
        liveBefore.exists(_.contains("main.js")),
        !perSlugMaintenance,

        // Resumed: the page that was live is back, the saved copy is gone, and the API
        // is forwarding again with one task asked for.
        noteOf(resumed, CoreStep.RestorePage).isEmpty,
        resumedIndex == liveBefore,
        !savedGone,
        resumedCount == Some(1),
        !resumedRule,

        // Destroyed, but only after the confirmation matched.
        refused.isLeft,
        // The first run took the infrastructure and declined the objects — the safe default, and it
        // is a default rather than a special case: an unanswered elicitation decodes as `decline`,
        // so a host that cannot ask keeps them too.
        noteOf(declined, CoreStep.Teardown).exists(note =>
          note.startsWith("Service deleted") && note.contains("1 rule(s)") &&
            note.contains("target group deleted")),
        noteOf(declined, CoreStep.AwaitDrained).isEmpty,
        declined.steps.exists(_.name == CoreStep.KeepAssets.description),
        iconKept.exists(_.contains("<rect")),
        // The second finds the infrastructure gone, which is what makes a teardown safe to re-run,
        // and this time accepts.
        noteOf(destroyed, CoreStep.Teardown).exists(note =>
          note.startsWith("Service already gone") && note.contains("0 rule(s)") &&
            note.contains("target group already gone")),
        destroyed.steps.exists(_.name == CoreStep.DeleteAssets.description),
        // As AWS reports it: no live service, no rule for this path, no target group.
        !servicesAfter.stream().anyMatch(service => service.status() != "INACTIVE"),
        !rulesAfter
          .stream()
          .anyMatch(rule =>
            rule.conditions().stream().anyMatch(condition => condition.values().contains(pattern))),
        targetGroupAfter == 0,
        // The log group survives, because it says why this happened.
        logGroupsAfter == 1,
        noteOf(destroyed, CoreStep.Teardown).exists(
          _.endsWith(s"${store.targets.logGroup(Slug)} kept")),
        // The database survives all of it, which is what keeps a teardown reversible: the location,
        // its translations and its surveys are there and `deploy_location` can stand the portal
        // back up.
        rowsAfter.size == 1,
        videosAfter.size == 1,
        // The bucket does not, and this is the half the rows cannot tell you about — the video rows
        // just asserted still say `active` and their files are gone.
        noteOf(destroyed, CoreStep.DeleteAssets).exists(note => !note.startsWith("0 ")),
        iconAfter.isEmpty,
        indexAfter.isEmpty,
        // A slug that merely starts with this one keeps everything. `cafe/` matching `cafe-centro`
        // is the `familyPrefix` bug in another service, and the trailing slash is the whole defence.
        neighbour.contains("neighbour")
      )
  end lifecycle

  /** Every action LocalStack's policy evaluation refused during this run, as `service:Action`.
    *
    * Read from the container's log because that is where soft mode puts it: `IAM_SOFT_MODE`
    * evaluates each request against the policy and logs the outcome without denying, so without
    * reading this back the evaluation happens and nobody is told. The line is
    * `User: <arn> is not authorized to perform: <service>:<Action> because ...`.
    */
  private val Denial = """is not authorized to perform: ([A-Za-z0-9]+:[A-Za-z0-9]+)""".r

  /** When this suite started: the container outlives it, and its log holds every earlier run's
    * denials, which say nothing of this one's.
    */
  private val startedAt = java.time.Instant.now()

  private val deniedActions: ZIO[Any, Nothing, Set[String]] = ZIO
    .attemptBlocking:
      // `ProcessBuilder` rather than os-lib, which is Mill's and not a dependency of this module.
      val process =
        new ProcessBuilder("docker", "logs", "--since", startedAt.toString, "localstack-dev")
          .redirectErrorStream(true)
          .start()
      val output = Source.fromInputStream(process.getInputStream).mkString
      process.waitFor()
      Denial.findAllMatchIn(output).map(_.group(1)).toSet
    // A machine with no container, or no licence, has nothing to report rather than a failure —
    // the deploy half of this spec has already skipped itself in that case.
    .orElseSucceed(Set.empty)

  /** Denials that fall outside LocalStack's IAM coverage, rather than a policy missing a
    * permission.
    *
    * Not a shrug: its coverage page enumerates the condition keys it supports — global, tag-based,
    * and service-specific for EC2 and RAM only — and lists the services with enforcement coverage,
    * which does not include ECS. Everything here is gated on a key outside that list, `ecs:cluster`
    * for the service calls and `iam:PassedToService` for `PassRole`, and its own
    * `simulate-principal-policy` shows the consequence directly: each flips from `implicitDeny` to
    * `allowed` purely by supplying the key the real request already carries. `Deploy` does pass
    * `.cluster(...)` on every one of these, and an unconditioned action in the same policy,
    * `ecs:RegisterTaskDefinition`, is allowed either way as the control.
    *
    * This is the set to delete when that coverage grows: at that point `CAPTAL_IAM_SOFT=0` passes
    * and the build stops needing soft mode at all.
    */
  private val KnownEmulationGaps = Set(
    "ecs:CreateService",
    "ecs:UpdateService",
    "ecs:DescribeServices",
    "ecs:DeleteService",
    "ecs:ListServices",
    "ecs:ListTasks",
    "ecs:DescribeTasks",
    "iam:PassRole"
  )

  /** The action [[provokeDenial]] asks for, which has to be refused for any of this to mean
    * anything.
    */
  private val ProvokedDenial = "s3:ListAllMyBuckets"

  /** Asks for something the policy deliberately withholds, so the absence of denials can be told
    * apart from the absence of evaluation.
    *
    * Without this, every assertion here passes just as well with `ENFORCE_IAM=0`: no evaluation
    * produces no denials, and a list that is empty for the wrong reason reads exactly like one
    * empty for the right one. That hole already bit one level down — a container started before
    * enforcement was asked for allowed everything and the suite stayed green, which is why the
    * reuse check in the build compares the IAM settings — and it exists here too unless something
    * is required to fail.
    *
    * `ListBuckets` because it has no effect even when soft mode lets it through: the policy grants
    * the object actions on one bucket and the listing of that bucket, never an account-wide
    * listing. An S3 call rather than an ECS one because S3 is in LocalStack's documented IAM
    * coverage and ECS is not, which is what the gaps above are.
    */
  private val provokeDenial: ZIO[Any, Nothing, Unit] =
    System
      .env("AWS_ENDPOINT_URL")
      .flatMap: endpoint =>
        ZIO.attemptBlocking:
          AssetStore.s3ClientFor(endpoint).listBuckets()
          ()
      .ignore

  def spec =
    suite("a location from zero")(
      test("content, infrastructure, pause, resume, teardown — and the content outlives all of it"):
        ZIO.scoped:
          for
            infra  <- ZIO.service[Option[InfraStore]]
            result <- infra.fold(ZIO.succeed(assertCompletes))(store => lifecycle(store, infra))
          yield result
      ,
      test("the deploy needed no permission the backoffice's IAM policy withholds"):
        // Last, and in this spec rather than one of its own, because what it reports on is what the
        // test above just did. All of it ran as the IAM user `modules/mcp` creates, carrying the
        // same policy the deployed task role carries, so a permission that policy withholds shows
        // up here even though soft mode let the call through.
        //
        // This is the point of enforcing IAM locally at all. Before it the suite passed dummy
        // credentials, LocalStack allowed everything, and this test would have passed against an
        // empty policy.
        for
          _      <- provokeDenial
          denied <- deniedActions
        yield
          val unexpected = denied.diff(KnownEmulationGaps + ProvokedDenial).toSeq.sorted
          assertTrue(denied.contains(ProvokedDenial)) ??
            s"$ProvokedDenial was not refused, so nothing here was being evaluated. The policy does not grant it, which means enforcement is off: check ENFORCE_IAM on the container and that the suite is running as the IAM user rather than a dummy pair." &&
            assertTrue(unexpected.isEmpty) ??
            s"denied and not a known emulation gap: ${unexpected.mkString(
                ", ")}. Either `aws_iam_policy.mcp` under `terraform/` withholds it, or the request is reaching a resource the policy does not cover — settle which with `awslocal iam simulate-principal-policy` before widening anything."
    ).provideShared(
      e2eDatabase >>> Quill.Sqlite.fromNamingStrategy(io.getquill.SnakeCase),
      AssetStore.layer,
      DeployTargets.layer,
      InfraStore.layer,
      TestClient.layer) @@ TestAspect.sequential @@ TestAspect.withLiveSystem @@
      TestAspect.withLiveClock @@ TestAspect.timeout(15.minutes)
end DeployE2ESpec
