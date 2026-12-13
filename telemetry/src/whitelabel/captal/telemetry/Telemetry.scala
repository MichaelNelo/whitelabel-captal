package whitelabel.captal.telemetry

import scala.jdk.CollectionConverters.*

import io.opentelemetry.api
import io.opentelemetry.api.common.{AttributeKey, Attributes}
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties
import io.opentelemetry.sdk.resources.Resource
import zio.*

/** Tracing for a deployable, and the shorthands for the fiber's [[Tracing]]. */
object Telemetry:

  /** Tracing for `scope`, exported over OTLP to `OTEL_EXPORTER_OTLP_ENDPOINT`, with the rest of the
    * SDK's standard `OTEL_*` settings (`OTEL_SERVICE_NAME`, the sampler). Records nothing when that
    * variable is unset: a process with nowhere to send its spans keeps none. Closing the layer
    * flushes what is still buffered.
    *
    * In an ECS task (`ECS_CONTAINER_METADATA_URI_V4`), the container's CPU, memory and network go
    * with it, as metrics ([[TaskMetrics]]).
    */
  def layer(scope: String): TaskLayer[Tracing] = ZLayer.scoped:
    for
      openTelemetry <- ZIO
        .succeed(sys.env.get("OTEL_EXPORTER_OTLP_ENDPOINT").filter(_.trim.nonEmpty))
        .flatMap:
          case None =>
            ZIO.succeed(api.OpenTelemetry.noop())
          case Some(_) =>
            ZIO
              .fromAutoCloseable(
                ZIO.attempt(AutoConfiguredOpenTelemetrySdk.initialize().getOpenTelemetrySdk()))
              .tap(sdk =>
                ZIO.foreachDiscard(
                  sys.env.get("ECS_CONTAINER_METADATA_URI_V4").filter(_.trim.nonEmpty))(
                  TaskMetrics.register(sdk, _)))
      tracing <- make(openTelemetry, scope)
    yield tracing

  /** Tracing that records nothing, for tests and for wiring that needs a `Tracing` to exist. */
  val noop: ULayer[Tracing] = ZLayer.scoped(make(api.OpenTelemetry.noop(), "noop"))

  /** Tracing for `scope` over an SDK built elsewhere: a test's, exporting to memory. */
  def make(openTelemetry: api.OpenTelemetry, scope: String): URIO[Scope, Tracing] =
    for
      current <- FiberRef.make(Context.root())
      work    <- FiberRef.make(Option.empty[Tracing.Work])
    yield Tracing(
      openTelemetry.getTracer(scope),
      current,
      work,
      W3CTraceContextPropagator.getInstance())

  /** A meter whose metrics go out as `service`'s rather than this process's, until the scope
    * closes: for what a process reads of a service that sends nothing itself, so that it reads as
    * that service. An SDK of its own, metrics only, exporting as this process's does
    * (`OTEL_EXPORTER_OTLP_*`). None, warned of, when that SDK cannot be built.
    */
  def meterFor(service: String): URIO[Scope, Option[api.metrics.Meter]] = ZIO
    .fromAutoCloseable(
      ZIO.attempt(
        AutoConfiguredOpenTelemetrySdk
          .builder()
          .addPropertiesCustomizer((_: ConfigProperties) =>
            Map(
              "otel.service.name"    -> service,
              "otel.traces.exporter" -> "none",
              "otel.logs.exporter"   -> "none").asJava)
          .addResourceCustomizer((resource: Resource, _: ConfigProperties) =>
            resource.merge(Resource.create(Attributes.of(ServiceName, service))))
          .build()
          .getOpenTelemetrySdk()))
    .map(sdk => Option(sdk.getMeter("whitelabel.captal.telemetry")))
    .catchAll(error =>
      ZIO.logWarning(s"No metrics as $service: ${error.getMessage}").as(Option.empty))

  private val ServiceName = AttributeKey.stringKey("service.name")

  def span[R, E, A](
      name: String,
      kind: SpanKind = SpanKind.INTERNAL,
      attributes: Attributes = Attributes.empty())(effect: ZIO[R, E, A]): ZIO[R & Tracing, E, A] =
    ZIO.serviceWithZIO[Tracing](_.span(name, kind, attributes)(effect))

  def continuing[R, E, A](
      headers: Map[String, String],
      name: String,
      kind: SpanKind,
      attributes: Attributes = Attributes.empty())(effect: ZIO[R, E, A]): ZIO[R & Tracing, E, A] =
    ZIO.serviceWithZIO[Tracing](_.continuing(headers, name, kind, attributes)(effect))

  def context: URIO[Tracing, Map[String, String]] = ZIO.serviceWithZIO[Tracing](_.context)

  def setAttribute(name: String, value: Long): URIO[Tracing, Unit] = ZIO.serviceWithZIO[Tracing](
    _.setAttribute(name, value))
end Telemetry
