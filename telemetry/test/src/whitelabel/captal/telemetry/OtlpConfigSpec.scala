package whitelabel.captal.telemetry

import java.time.Duration

import io.opentelemetry.api.common.AttributeKey
import zio.test.*

/** What the services' environment says, read into the SDK's settings. */
object OtlpConfigSpec extends ZIOSpecDefault:

  private val Service = AttributeKey.stringKey("service.name")
  private val Location = AttributeKey.stringKey("captal.location")

  private val Env = Map(
    "OTEL_EXPORTER_OTLP_ENDPOINT" -> "http://openobserve.captal.local:5081",
    "OTEL_EXPORTER_OTLP_HEADERS"  -> "Authorization=Basic%20YWRtaW46cGFzcz0=,organization=default",
    "OTEL_SERVICE_NAME"           -> "captal-api",
    "OTEL_RESOURCE_ATTRIBUTES"    -> "captal.location=cafe%20centro,service.name=ignored"
  )

  def spec =
    suite("OtlpConfig")(
      test("the headers are split at the commas and URL-decoded, a value's `=` kept"):
        val settings = OtlpConfig.settings(Env)
        assertTrue(
          settings.headers ==
            List("Authorization" -> "Basic YWRtaW46cGFzcz0=", "organization" -> "default"))
      ,
      test("the resource carries the attributes, and the service name beats the attribute's"):
        val resource = OtlpConfig.settings(Env).resource
        assertTrue(resource.get(Service) == "captal-api", resource.get(Location) == "cafe centro")
      ,
      test("a service named by the caller beats the environment's"):
        assertTrue(
          OtlpConfig.settings(Env, Some("captal-rqlite")).resource.get(Service) == "captal-rqlite")
      ,
      test("what is unset is the SDK's default: a minute, parent-based always-on"):
        val settings = OtlpConfig.settings(Map("OTEL_EXPORTER_OTLP_ENDPOINT" -> "http://x:5081"))
        assertTrue(
          settings.metricInterval == Duration.ofMinutes(1),
          settings.sampler.getDescription.startsWith("ParentBased{root:AlwaysOnSampler"))
      ,
      test("an interval reads as milliseconds, or with its unit"):
        def interval(raw: String) =
          OtlpConfig.settings(Map("OTEL_METRIC_EXPORT_INTERVAL" -> raw)).metricInterval
        assertTrue(
          interval("5000") == Duration.ofSeconds(5),
          interval("30s") == Duration.ofSeconds(30))
      ,
      test("the SDK builds, and closing it succeeds with nothing to flush"):
        val sdk = OtlpConfig.sdk(OtlpConfig.settings(Env), traces = true)
        // No span is recorded: a flush would try the endpoint, which names no host here.
        sdk.close()
        assertCompletes
    )
end OtlpConfigSpec
