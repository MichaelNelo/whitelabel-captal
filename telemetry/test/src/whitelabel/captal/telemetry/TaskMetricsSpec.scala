package whitelabel.captal.telemetry

import java.time.Instant

import scala.jdk.CollectionConverters.*

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.data.MetricData
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader
import zio.test.*

/** The container's stats as ECS serves them, read into the metrics Container Insights kept. */
object TaskMetricsSpec extends ZIOSpecDefault:

  /** A `/stats` answer in the shape of AWS's example, cut to the fields that are read. */
  private def stats(read: String, cpuNanos: Long, memory: Long, rx: Long, tx: Long) =
    s"""{
       |  "read": "$read",
       |  "preread": "2026-12-13T05:00:00.000000000Z",
       |  "cpu_stats": {"cpu_usage": {"total_usage": $cpuNanos}, "system_cpu_usage": 9393210000000, "online_cpus": 2},
       |  "memory_stats": {"usage": $memory, "max_usage": 9216000, "limit": 9223372036854772000},
       |  "networks": {"eth1": {"rx_bytes": $rx, "rx_packets": 1, "tx_bytes": $tx, "tx_packets": 1}}
       |}""".stripMargin

  private def metric(metrics: Iterable[MetricData], name: String) = metrics.find(_.getName == name)

  def spec =
    suite("TaskMetrics")(
      test("a /stats answer reads into its CPU time, memory and each interface's bytes"):
        val sample = TaskMetrics.parseStats(
          stats("2026-12-13T05:01:00.123456789Z", 1137691504L, 6504448L, 2398415937L, 1259037719L))
        assertTrue(
          sample ==
            Right(
              TaskMetrics.Sample(
                Instant.parse("2026-12-13T05:01:00.123456789Z"),
                1137691504L,
                6504448L,
                Map("eth1" -> (2398415937L, 1259037719L)))))
      ,
      test("an answer missing what is read is refused, not read as zero"):
        assertTrue(TaskMetrics.parseStats("""{"read": "2026-12-13T05:01:00Z"}""").isLeft)
      ,
      test("every collection records the container's metrics, the CPUs in use from the second on"):
        val reader = InMemoryMetricReader.create()
        val meter = SdkMeterProvider.builder().registerMetricReader(reader).build().get("test")
        val answers = Iterator(
          stats("2026-12-13T05:01:00Z", 30_000_000_000L, 100_000_000L, 1_000L, 2_000L),
          stats("2026-12-13T05:02:00Z", 45_000_000_000L, 120_000_000L, 4_000L, 6_000L))
        val _ = TaskMetrics.observe(meter, () => TaskMetrics.parseStats(answers.next()))
        val first = reader.collectAllMetrics().asScala
        val second = reader.collectAllMetrics().asScala
        val direction = AttributeKey.stringKey("network.io.direction")
        val received = metric(second, "container.network.io")
          .toList
          .flatMap(_.getLongSumData.getPoints.asScala)
          .find(_.getAttributes.get(direction) == "receive")
          .map(_.getValue)
        assertTrue(
          metric(first, "container.cpu.usage").isEmpty,
          metric(first, "container.cpu.time").exists(
            _.getDoubleSumData.getPoints.asScala.head.getValue == 30.0),
          // 15 s of CPU over the minute between the readings: a quarter of a CPU.
          metric(second, "container.cpu.usage").exists(
            _.getDoubleGaugeData.getPoints.asScala.head.getValue == 0.25),
          metric(second, "container.memory.usage").exists(
            _.getLongSumData.getPoints.asScala.head.getValue == 120_000_000L),
          received.contains(4_000L)
        )
    )
end TaskMetricsSpec
