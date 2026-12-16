package whitelabel.captal.api

import java.time.Instant

import scala.jdk.CollectionConverters.*

import cats.data.NonEmptyChain
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.{SpanKind, StatusCode}
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.`export`.SimpleSpanProcessor
import whitelabel.captal.api.wire.given zio.schema.Schema[whitelabel.captal.messages.ApiError]
import whitelabel.captal.core.Op as CoreOp
import whitelabel.captal.core.annotations.Sensitivity
import whitelabel.captal.core.application.commands.portal.*
import whitelabel.captal.core.application.commands.{Handler, Op, management}
import whitelabel.captal.core.application.{Error, Event, EventHandler, Phase}
import whitelabel.captal.core.device.Mac
import whitelabel.captal.core.location.{ControllerId, Secret, Slug}
import whitelabel.captal.core.recovery.ErrorId
import whitelabel.captal.core.session.Event as SessionEvent
import whitelabel.captal.core.survey.question.AnswerValue
import whitelabel.captal.core.user
import whitelabel.captal.core.user.Event as UserEvent
import whitelabel.captal.messages.ApiError
import whitelabel.captal.platform.traces.traceSchemas.given
import whitelabel.captal.platform.traces.{Pseudonyms, SpanPayload, Traces}
import whitelabel.captal.telemetry.{Telemetry, Tracing}
import zio.*
import zio.interop.catz.*
import zio.schema.Schema
import zio.test.*

/** What a trace shows of a command or an event: its fields, a guest's personal data as pseudonyms,
  * and only the event handlers the events concern.
  */
object TracesSpec extends ZIOSpecDefault:
  private val pseudonyms = Pseudonyms.withKey("test-key")
  private val now = Instant.parse("2026-12-06T10:00:00Z")
  private val session = user.SessionId.generate

  private def asMap(attributes: Attributes): Map[String, String] =
    attributes.asMap.asScala.map((key, value) => key.getKey -> String.valueOf(value)).toMap

  private def payload[A](value: A)(using schema: Schema[A]): Map[String, String] = asMap(
    SpanPayload.attributes("p", schema, value, pseudonyms))

  private def event(value: Event): (String, Map[String, String]) =
    val (name, attributes) = SpanPayload.event("e", summon[Schema[Event]], value, pseudonyms)
    (name, asMap(attributes))

  private def entering(clientMac: String, fingerprint: String) = EnterPortalCommand(
    location = None,
    redirect = Redirect(
      clientMac = Some(clientMac),
      apMac = Some("11:22:33:44:55:66"),
      redirectUrl = "http://example.com/next",
      ssid = "guests",
      fingerprint = Some(fingerprint)),
    sessionId = Some(session),
    userId = None,
    anonymous = false,
    userAgent = "Mozilla/5.0",
    locale = "es",
    newSession = user.SessionId.generate,
    newDevice = user.DeviceId.generate,
    newError = ErrorId.generate,
    occurredAt = now
  )

  /** Spans of `effect`, run with `Traces` over an SDK that exports to memory, at `location`. */
  private def traced(effect: Traces => Task[Unit], location: Option[String] = None) = tracedWith(
    (_, traces) => effect(traces),
    location)

  /** The same, with the `Tracing` the traces write through. */
  private def tracedWith(effect: (Tracing, Traces) => Task[Unit], location: Option[String] = None) =
    ZIO.scoped:
      val exporter = InMemorySpanExporter.create()
      val sdk = OpenTelemetrySdk
        .builder()
        .setTracerProvider(
          SdkTracerProvider
            .builder()
            .addSpanProcessor(SimpleSpanProcessor.create(exporter))
            .build())
        .build()
      for
        tracing <- Telemetry.make(sdk, "test")
        _       <- effect(tracing, Traces(tracing, pseudonyms, location))
      yield exporter.getFinishedSpanItems.asScala.toList

  def spec =
    suite("Traces")(
      test("a device's MAC and fingerprint show as pseudonyms, an access point's MAC as it is"):
        val shown = payload(entering("AA:BB:CC:DD:EE:FF", "fp-1"))
        assertTrue(
          shown("p.redirect.clientMac") ==
            pseudonyms.of(Sensitivity.DeviceMac, "aa:bb:cc:dd:ee:ff"),
          shown("p.redirect.clientMac").startsWith("mac#"),
          shown("p.redirect.fingerprint") == pseudonyms.of(Sensitivity.Fingerprint, "fp-1"),
          shown("p.redirect.apMac") == "11:22:33:44:55:66",
          shown("p.redirect.redirectUrl") == "http://example.com/next",
          shown("p.userAgent") == "Mozilla/5.0",
          shown("p.sessionId").startsWith("session#"),
          shown("p.newSession").startsWith("session#"),
          !shown
            .values
            .exists(value =>
              value.toLowerCase.contains("aa:bb") || value.contains("fp-1") ||
                value.contains(session.asString))
        )
      ,
      test("one device shows as one pseudonym, however its MAC was written"):
        val fromCommand = payload(entering("AA-BB-CC-DD-EE-FF", "fp-1"))
        val (name, fromEvent) = event(
          Event.Session(
            SessionEvent.SessionStarted(
              sessionId = session,
              deviceId = user.DeviceId.generate,
              userId = None,
              locationId = None,
              locale = "es",
              phase = Phase.Welcome,
              clientMac = Mac.parse("aa:bb:cc:dd:ee:ff").get,
              apMac = Mac.parse("11:22:33:44:55:66"),
              redirectUrl = "http://example.com/next",
              ssid = "guests",
              fingerprint = "fp-1",
              occurredAt = now
            )))
        assertTrue(
          name == "Session.SessionStarted",
          fromEvent("e.clientMac") == fromCommand("p.redirect.clientMac"),
          fromEvent("e.fingerprint") == fromCommand("p.redirect.fingerprint"),
          fromEvent("e.sessionId") == fromCommand("p.sessionId"),
          fromEvent("e.apMac") == "11:22:33:44:55:66",
          fromEvent("e.phase") == "Welcome"
        )
      ,
      test("an email shows as one pseudonym, as a field of its own or inside an answer"):
        val answered = payload(
          AnswerEmailCommand(AnswerValue.Text("Guest@Example.com"), user.DeviceId.generate, now))
        val (name, created) = event(
          Event.User(
            UserEvent.UserCreated(
              user.Id.generate,
              user.Email.unsafeFrom("guest@example.com"),
              now)))
        assertTrue(
          name == "User.UserCreated",
          answered.get("p.answer.type").contains("Text"),
          answered.get("p.answer.value").contains(created("e.email")),
          created("e.email").startsWith("email#"),
          answered("p.occurredAt") == now.toString
        )
      ,
      test("a controller's token shows hidden in the backoffice's command that changes it"):
        val shown = payload(
          management.UpdateControllerCommand(
            ControllerId("controller-1"),
            host = Some("unifi.example.com"),
            port = None,
            siteId = None,
            token = Secret.parse("token-1"),
            occurredAt = now))
        assertTrue(
          shown("p.token") == Pseudonyms.Hidden,
          shown("p.id") == "controller-1",
          shown("p.host") == "unifi.example.com",
          !shown.values.exists(_.contains("token-1")))
      ,
      test("a long value shows cut short, with its length"):
        val css = "a" * 1500
        val shown = payload(management.ChangeStylesCommand(Slug.unsafe("plaza"), css, now))
        assertTrue(
          shown("p.css").startsWith("a" * 1000),
          shown("p.css").endsWith("(1500 characters)"))
      ,
      test("a credential shows hidden whatever the key, and without a key so does everything"):
        assertTrue(
          pseudonyms.of(Sensitivity.Secret, "token") == Pseudonyms.Hidden,
          Pseudonyms.withoutKey.of(Sensitivity.Email, "guest@example.com") == Pseudonyms.Hidden,
          Pseudonyms.withKey("another").of(Sensitivity.Session, session.asString) !=
            pseudonyms.of(Sensitivity.Session, session.asString)
        )
      ,
      test("only the handlers an event concerns have a span, with the events they act on"):
        val welcome: Traces => EventHandler[Task, Event] =
          _.events[Event]("Welcome")(
            EventHandler.cases[Task, Event] { case Event.Session(_: SessionEvent.WelcomeResolved) =>
              ZIO.unit
            })
        val users: Traces => EventHandler[Task, Event] =
          _.events[Event]("Users")(
            EventHandler.cases[Task, Event] { case Event.User(_) =>
              ZIO.unit
            })
        val resolved = Event.Session(SessionEvent.WelcomeResolved(session, Phase.Welcome, now))
        traced(traces => welcome(traces).andThen(users(traces)).handle(List(resolved))).map:
          spans =>
            val events = spans.flatMap(_.getEvents.asScala)
            val attributes = asMap(events.head.getAttributes)
            assertTrue(
              spans.map(_.getName) == List("events Welcome"),
              events.map(_.getName) == List("Session.WelcomeResolved"),
              attributes("event.type") == "Session.WelcomeResolved",
              attributes("event.payload.sessionId").startsWith("session#"),
              attributes("event.payload.phase") == "Welcome"
            )
      ,
      test("a flow's span holds its command's, which carries the command"):
        val finish: Handler.Aux[Task, FinishCommand, Unit] =
          new Handler[Task, FinishCommand]:
            type Result = Unit
            def handle(command: FinishCommand): Task[Op[Unit]] = ZIO.succeed(CoreOp.pure(()))
        val nothing = EventHandler.cases[Task, Event](PartialFunction.empty)
        traced(traces => traces(finish, nothing).execute(FinishCommand(now))).map: spans =>
          val byName = spans.map(span => span.getName -> span).toMap
          val command = asMap(byName("command Finish").getAttributes)
          assertTrue(
            // Begun by nothing else, it begins its own work, named after it.
            byName.keySet == Set("Finish", "flow Finish", "command Finish"),
            byName("flow Finish").getParentSpanId == byName("Finish").getSpanId,
            byName("command Finish").getParentSpanId == byName("flow Finish").getSpanId,
            command("command.type") == "FinishCommand",
            command("command.payload.occurredAt") == now.toString
          )
      ,
      test("the request a flow runs in is named after its use case and location, not its endpoint"):
        val finish: Handler.Aux[Task, FinishCommand, Unit] =
          new Handler[Task, FinishCommand]:
            type Result = Unit
            def handle(command: FinishCommand): Task[Op[Unit]] = ZIO.succeed(CoreOp.pure(()))
        val nothing = EventHandler.cases[Task, Event](PartialFunction.empty)
        tracedWith(
          (tracing, traces) =>
            tracing.continuing(Map.empty, "POST /plaza/api/finish", SpanKind.SERVER)(
              traces(finish, nothing).execute(FinishCommand(now)) *>
                // A second flow in the same request leaves the name the first gave it.
                traces(finish, nothing).execute(FinishCommand(now))),
          location = Some("plaza")
        ).map: spans =>
          val roots = spans.filter(span => !span.getParentSpanContext.isValid)
          assertTrue(
            roots.map(_.getName) == List("Finish @ plaza"),
            spans.count(_.getName == "flow Finish") == 2,
            spans
              .filter(_.getName == "flow Finish")
              .forall(_.getParentSpanId == roots.head.getSpanId)
          )
      ,
      test("a backoffice command is named after the location its slug names"):
        val slug = Slug.unsafe("plaza")
        val require: Handler.Aux[Task, management.RequireFingerprintCommand, Unit] =
          new Handler[Task, management.RequireFingerprintCommand]:
            type Result = Unit
            def handle(command: management.RequireFingerprintCommand): Task[Op[Unit]] = ZIO.succeed(
              CoreOp.pure(()))
        val nothing = EventHandler.cases[Task, Event](PartialFunction.empty)
        traced(traces =>
          traces(require, nothing).execute(management.RequireFingerprintCommand(slug, true, now)))
          .map: spans =>
            assertTrue(spans.exists(_.getName == "RequireFingerprint @ plaza"))
      ,
      test(
        "a refused command fails its span and every one the refusal goes through, a guest's email in it as a pseudonym"):
        val email = "Guest@Example.com"
        val refuse: Handler.Aux[Task, FinishCommand, Unit] =
          new Handler[Task, FinishCommand]:
            type Result = Unit
            def handle(command: FinishCommand): Task[Op[Unit]] = ZIO.succeed(
              CoreOp.fail[Event, Error, Unit](
                Error.User(NonEmptyChain.one(user.Error.InvalidEmailFormat(email)))))
        val nothing = EventHandler.cases[Task, Event](PartialFunction.empty)
        traced(traces => traces(refuse, nothing).execute(FinishCommand(now)).ignore).map: spans =>
          val shown = pseudonyms.of(Sensitivity.Email, email)
          assertTrue(
            spans.map(_.getName).toSet == Set("Finish", "flow Finish", "command Finish"),
            spans.forall(_.getStatus.getStatusCode == StatusCode.ERROR),
            spans.forall(_.getStatus.getDescription == s"email=$shown"),
            spans.forall(span =>
              asMap(span.getAttributes).get("error.type").contains("User.InvalidEmailFormat")),
            spans.forall(span =>
              asMap(span.getAttributes).get("error.payload.email").contains(shown)),
            // A refusal is not an exception: none of them records one.
            spans.forall(_.getEvents.isEmpty)
          )
      ,
      test(
        "the error a route answers is on the request's span: a refusal leaves it unset, a defect fails it"):
        val email = "Guest@Example.com"
        tracedWith((tracing, traces) =>
          tracing.continuing(Map.empty, "POST /plaza/api/survey/email", SpanKind.SERVER)(
            traces.refused(ApiError.InvalidEmailFormat(email)) *> tracing.answered(400)) *>
            tracing.continuing(Map.empty, "POST /plaza/api/finish", SpanKind.SERVER)(
              traces.failed(ApiError.InternalError("boom", Some("e1")), Some("boom")) *>
                tracing.answered(400))).map: spans =>
          val byName = spans.map(span => span.getName -> span).toMap
          val refused = byName("POST /plaza/api/survey/email")
          val failed = byName("POST /plaza/api/finish")
          assertTrue(
            refused.getStatus.getStatusCode == StatusCode.UNSET,
            asMap(refused.getAttributes)("error.type") == "InvalidEmailFormat",
            asMap(refused.getAttributes)("error.payload.value") ==
              pseudonyms.of(Sensitivity.Email, email),
            failed.getStatus.getStatusCode == StatusCode.ERROR,
            failed.getStatus.getDescription == "boom",
            asMap(failed.getAttributes)("error.type") == "InternalError",
            asMap(failed.getAttributes)("error.payload.errorId") == "e1"
          )
    )
end TracesSpec
