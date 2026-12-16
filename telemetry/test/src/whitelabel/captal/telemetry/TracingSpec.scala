package whitelabel.captal.telemetry

import scala.jdk.CollectionConverters.*

import io.opentelemetry.api.common.{AttributeKey, Attributes}
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.api.trace.{SpanKind, StatusCode}
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.`export`.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.data.SpanData
import zio.*
import zio.test.*

/** Spans nest by the fiber, cross a fork, and continue in another process from the headers. */
object TracingSpec extends ZIOSpecDefault:

  /** A tracer whose spans land in `exporter` as each one ends. */
  private def tracing(exporter: InMemorySpanExporter) =
    for
      current <- FiberRef.make(Context.root())
      work    <- FiberRef.make(Option.empty[Tracing.Work])
    yield
      val provider = SdkTracerProvider
        .builder()
        .addSpanProcessor(SimpleSpanProcessor.create(exporter))
        .build()
      Tracing(provider.get("test"), current, work, W3CTraceContextPropagator.getInstance())

  private def finished(exporter: InMemorySpanExporter): Map[String, SpanData] =
    exporter.getFinishedSpanItems.asScala.map(span => span.getName -> span).toMap

  def spec =
    suite("Tracing")(
      test("a span opened inside another is its child, in the same trace"):
        ZIO.scoped:
          val exporter = InMemorySpanExporter.create()
          for
            tracing <- tracing(exporter)
            _       <- tracing.span("outer")(tracing.span("inner")(ZIO.unit))
            spans = finished(exporter)
          yield assertTrue(
            spans("inner").getParentSpanId == spans("outer").getSpanId,
            spans("inner").getTraceId == spans("outer").getTraceId)
      ,
      test("a forked fiber's span is the child of the span it was forked in"):
        ZIO.scoped:
          val exporter = InMemorySpanExporter.create()
          for
            tracing <- tracing(exporter)
            _       <- tracing.span("parent")(tracing.span("forked")(ZIO.unit).fork.flatMap(_.join))
            spans = finished(exporter)
          yield assertTrue(spans("forked").getParentSpanId == spans("parent").getSpanId)
      ,
      test("the context a span hands on is continued as the same trace, under that span"):
        ZIO.scoped:
          val exporter = InMemorySpanExporter.create()
          for
            tracing <- tracing(exporter)
            headers <- tracing.span("sender")(tracing.context)
            _       <- tracing.continuing(headers, "receiver", SpanKind.CONSUMER)(ZIO.unit)
            spans = finished(exporter)
          yield assertTrue(
            headers.contains("traceparent"),
            spans("receiver").getParentSpanId == spans("sender").getSpanId,
            spans("receiver").getTraceId == spans("sender").getTraceId,
            spans("receiver").getKind == SpanKind.CONSUMER
          )
      ,
      test("headers that carry no trace start a new one"):
        ZIO.scoped:
          val exporter = InMemorySpanExporter.create()
          for
            tracing <- tracing(exporter)
            _       <- tracing.continuing(Map.empty, "alone", SpanKind.SERVER)(ZIO.unit)
            spans = finished(exporter)
          yield assertTrue(!spans("alone").getParentSpanContext.isValid)
      ,
      test("a span that fails with a Throwable is an error; one that answers a typed value is not"):
        ZIO.scoped:
          val exporter = InMemorySpanExporter.create()
          for
            tracing <- tracing(exporter)
            _       <- tracing.span("broken")(ZIO.fail(new RuntimeException("boom"))).ignore
            _       <- tracing.span("answered")(ZIO.fail("404")).ignore
            spans = finished(exporter)
          yield assertTrue(
            spans("broken").getStatus.getStatusCode == StatusCode.ERROR,
            spans("answered").getStatus.getStatusCode == StatusCode.UNSET)
      ,
      test(
        "a throwable fails every span it goes through, as its class and message, and is an exception once, where it failed"):
        ZIO.scoped:
          val exporter = InMemorySpanExporter.create()
          for
            tracing <- tracing(exporter)
            _       <-
              tracing
                .span("outer")(tracing.span("inner")(ZIO.fail(new IllegalStateException("boom"))))
                .ignore
            spans = finished(exporter)
          yield assertTrue(
            List("inner", "outer").forall: name =>
              spans(name).getStatus.getStatusCode == StatusCode.ERROR &&
                spans(name).getStatus.getDescription == "boom" &&
                spans(name).getAttributes.get(Tracing.ErrorType) ==
                "java.lang.IllegalStateException",
            spans("inner").getEvents.asScala.map(_.getName).toList == List("exception"),
            spans("outer").getEvents.isEmpty
          )
      ,
      test(
        "a throwable said to be a failure is that failure on every span it fails, and no exception"):
        ZIO.scoped:
          val exporter = InMemorySpanExporter.create()
          val refused = new RuntimeException("refused")
          val videoId = AttributeKey.stringKey("error.payload.videoId")
          val failure = Tracing.Failure(
            "Video.StaleFile",
            "videoId=v1",
            Attributes.of(videoId, "v1"))
          for
            tracing <- tracing(exporter)
            _       <-
              tracing
                .span("outer")(
                  tracing.span("inner")(
                    tracing.failed(failure, Some(refused)) *> ZIO.fail(refused)))
                .ignore
            spans = finished(exporter)
          yield assertTrue(
            List("inner", "outer").forall: name =>
              spans(name).getStatus.getStatusCode == StatusCode.ERROR &&
                spans(name).getStatus.getDescription == "videoId=v1" &&
                spans(name).getAttributes.get(Tracing.ErrorType) == "Video.StaleFile" &&
                spans(name).getAttributes.get(videoId) == "v1",
            spans.values.forall(_.getEvents.isEmpty)
          )
      ,
      test(
        "an error status a request is answered with is its error, unless one was recorded; only a server error fails it"):
        ZIO.scoped:
          val exporter = InMemorySpanExporter.create()
          def answering(path: String)(answer: Tracing => UIO[Unit]) =
            (tracing: Tracing) =>
              tracing.continuing(Map.empty, path, SpanKind.SERVER)(answer(tracing))
          for
            tracing <- tracing(exporter)
            _       <- answering("GET /missing")(_.answered(404))(tracing)
            _       <- answering("GET /broken")(_.answered(503))(tracing)
            _       <-
              answering("GET /refused")(t => t.refused("SessionMissing") *> t.answered(400))(
                tracing)
            _ <- answering("GET /fine")(_.answered(200))(tracing)
            spans  = finished(exporter)
            error  = (name: String) => spans(name).getAttributes.get(Tracing.ErrorType)
            status = (name: String) => spans(name).getStatus.getStatusCode
          yield assertTrue(
            error("GET /missing") == "404",
            status("GET /missing") == StatusCode.UNSET,
            error("GET /broken") == "503",
            status("GET /broken") == StatusCode.ERROR,
            error("GET /refused") == "SessionMissing",
            status("GET /refused") == StatusCode.UNSET,
            error("GET /fine") == null,
            status("GET /fine") == StatusCode.UNSET,
            spans("GET /fine")
              .getAttributes
              .get(AttributeKey.longKey("http.response.status_code")) == 200L
          )
          end for
    )
end TracingSpec
