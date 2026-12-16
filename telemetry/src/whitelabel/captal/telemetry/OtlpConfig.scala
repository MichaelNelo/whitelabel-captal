package whitelabel.captal.telemetry

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Duration

import scala.util.Try

import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator
import io.opentelemetry.api.common.{AttributeKey, Attributes}
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.propagation.{ContextPropagators, TextMapPropagator}
import io.opentelemetry.exporter.otlp.metrics.OtlpGrpcMetricExporter
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.`export`.PeriodicMetricReader
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.`export`.BatchSpanProcessor
import io.opentelemetry.sdk.trace.samplers.Sampler

/** The OpenTelemetry SDK, built from the environment the services get: what
  * `AutoConfiguredOpenTelemetrySdk` read of it, without its `ServiceLoader` and reflection, which a
  * native image cannot follow. Every setting the SDK would have defaulted is left to its builder,
  * which holds the same defaults (OTLP over gRPC, a 10 s export timeout, a batch span processor of
  * 5 s, 512 spans and a queue of 2048, a metric export every 60 s, cumulative temporality).
  *
  * Read from `env`: `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_EXPORTER_OTLP_HEADERS` (comma-separated
  * `key=value`, values URL-encoded), `OTEL_SERVICE_NAME`, `OTEL_RESOURCE_ATTRIBUTES` (the same,
  * percent-encoded), `OTEL_TRACES_SAMPLER` and `OTEL_TRACES_SAMPLER_ARG`, and
  * `OTEL_METRIC_EXPORT_INTERVAL`. Nothing else is: not the protocol (always gRPC, as OpenObserve's
  * OTLP port takes it), not the log exporter (nothing here emits OpenTelemetry logs).
  */
object OtlpConfig:

  private val DefaultEndpoint = "http://localhost:4317"
  private val ServiceName = AttributeKey.stringKey("service.name")

  /** What `env` configures, parsed. */
  final case class Settings(
      endpoint: String,
      headers: List[(String, String)],
      resource: Attributes,
      sampler: Sampler,
      metricInterval: Duration)

  /** `env` as [[Settings]]. `service`, when given, is the `service.name` whatever `env` says. */
  def settings(env: Map[String, String], service: Option[String] = None): Settings =
    def value(name: String) = env.get(name).map(_.trim).filter(_.nonEmpty)
    val attributes = Attributes.builder()
    entries(value("OTEL_RESOURCE_ATTRIBUTES")).foreach: (key, raw) =>
      attributes.put(key, percentDecoded(raw))
    // The service's own name wins over the resource's, as `OTEL_SERVICE_NAME` does.
    service.orElse(value("OTEL_SERVICE_NAME")).foreach(attributes.put(ServiceName, _))
    Settings(
      endpoint = value("OTEL_EXPORTER_OTLP_ENDPOINT").getOrElse(DefaultEndpoint),
      headers = entries(value("OTEL_EXPORTER_OTLP_HEADERS")).map: (key, raw) =>
        key -> URLDecoder.decode(raw, StandardCharsets.UTF_8),
      resource = attributes.build(),
      sampler = sampler(value("OTEL_TRACES_SAMPLER"), value("OTEL_TRACES_SAMPLER_ARG")),
      metricInterval = value("OTEL_METRIC_EXPORT_INTERVAL")
        .flatMap(duration)
        .getOrElse(Duration.ofMinutes(1))
    )

  /** An SDK exporting to `settings.endpoint`: traces and metrics, or metrics alone. */
  def sdk(settings: Settings, traces: Boolean): OpenTelemetrySdk =
    val resource = Resource.getDefault().merge(Resource.create(settings.resource))
    val metricExporter = settings
      .headers
      .foldLeft(OtlpGrpcMetricExporter.builder().setEndpoint(settings.endpoint)):
        case (builder, (key, value)) =>
          builder.addHeader(key, value)
      .build()
    val meters = SdkMeterProvider
      .builder()
      .setResource(resource)
      .registerMetricReader(
        PeriodicMetricReader.builder(metricExporter).setInterval(settings.metricInterval).build())
      .build()
    val builder = OpenTelemetrySdk
      .builder()
      .setMeterProvider(meters)
      .setPropagators(
        ContextPropagators.create(
          TextMapPropagator.composite(
            W3CTraceContextPropagator.getInstance(),
            W3CBaggagePropagator.getInstance())))
    if traces then
      val spanExporter = settings
        .headers
        .foldLeft(OtlpGrpcSpanExporter.builder().setEndpoint(settings.endpoint)):
          case (builder, (key, value)) =>
            builder.addHeader(key, value)
        .build()
      builder.setTracerProvider(
        SdkTracerProvider
          .builder()
          .setResource(resource)
          .setSampler(settings.sampler)
          .addSpanProcessor(BatchSpanProcessor.builder(spanExporter).build())
          .build())
    builder.build()
  end sdk

  /** `a=b,c=d` as pairs, as the SDK's `getMap` reads it: trimmed, an entry without a key or a `=`
    * dropped, the value everything after the first `=`.
    */
  private def entries(raw: Option[String]): List[(String, String)] = raw
    .toList
    .flatMap(_.split(',').toList)
    .flatMap: entry =>
      entry.split("=", 2) match
        case Array(key, value) if key.trim.nonEmpty =>
          Some(key.trim -> value.trim)
        case _ =>
          None

  /** W3C baggage's percent-encoding, which keeps `+` a plus where a URL's makes it a space. */
  private def percentDecoded(value: String): String = Try(
    URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8)).getOrElse(value)

  /** The sampler `OTEL_TRACES_SAMPLER` names, `parentbased_always_on` when unset. */
  private def sampler(name: Option[String], arg: Option[String]): Sampler =
    lazy val ratio = arg.flatMap(_.toDoubleOption).getOrElse(1.0)
    name.getOrElse("parentbased_always_on") match
      case "always_on" =>
        Sampler.alwaysOn()
      case "always_off" =>
        Sampler.alwaysOff()
      case "traceidratio" =>
        Sampler.traceIdRatioBased(ratio)
      case "parentbased_always_off" =>
        Sampler.parentBased(Sampler.alwaysOff())
      case "parentbased_traceidratio" =>
        Sampler.parentBased(Sampler.traceIdRatioBased(ratio))
      case "parentbased_always_on" =>
        Sampler.parentBased(Sampler.alwaysOn())
      case other =>
        throw new IllegalArgumentException(s"Unrecognized OTEL_TRACES_SAMPLER: $other")

  /** `OTEL_METRIC_EXPORT_INTERVAL`: milliseconds, or a number with `ms`, `s`, `m`, `h` or `d`. */
  private def duration(raw: String): Option[Duration] =
    val Parsed = """(\d+)\s*(ms|s|m|h|d)?""".r
    raw.trim match
      case Parsed(number, unit) =>
        val n = number.toLong
        Option(unit).getOrElse("ms") match
          case "ms" =>
            Some(Duration.ofMillis(n))
          case "s" =>
            Some(Duration.ofSeconds(n))
          case "m" =>
            Some(Duration.ofMinutes(n))
          case "h" =>
            Some(Duration.ofHours(n))
          case _ =>
            Some(Duration.ofDays(n))
      case _ =>
        None
end OtlpConfig
