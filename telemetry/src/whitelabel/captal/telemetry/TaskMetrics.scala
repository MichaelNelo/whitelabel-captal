package whitelabel.captal.telemetry

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.{Duration as JDuration, Instant}
import java.util.concurrent.atomic.AtomicReference

import scala.util.Try

import io.circe.parser.parse
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.{AttributeKey, Attributes}
import io.opentelemetry.api.metrics.{BatchCallback, Meter}
import zio.*

/** The container's own CPU, memory and network, as Container Insights measured them, recorded with
  * the service's other metrics and exported with them: once a minute by default
  * (`OTEL_METRIC_EXPORT_INTERVAL`), the minute Container Insights sampled at.
  *
  * Read once per export from the stats ECS serves every container on Fargate, at
  * `${ECS_CONTAINER_METADATA_URI_V4}/stats`: the container runtime's, so the whole container rather
  * than the JVM alone. Recorded under OpenTelemetry's names for container metrics:
  * `container.cpu.time`, `container.cpu.usage`, `container.memory.usage` and
  * `container.network.io`.
  */
object TaskMetrics:
  /** One reading of `/stats`: when it was taken, the CPU time used so far, the memory in use, and
    * each interface's bytes received and transmitted so far.
    */
  final case class Sample(
      read: Instant,
      cpuNanos: Long,
      memoryBytes: Long,
      networks: Map[String, (Long, Long)])

  private val Direction = AttributeKey.stringKey("network.io.direction")
  private val Interface = AttributeKey.stringKey("network.interface.name")

  /** `body`, a `/stats` answer, as a [[Sample]]. */
  def parseStats(body: String): Either[String, Sample] =
    for
      json <- parse(body).left.map(_.message)
      stats = json.hcursor
      read <- stats
        .get[String]("read")
        .left
        .map(_.message)
        .flatMap(at => Try(Instant.parse(at)).toEither.left.map(_.getMessage))
      cpu <- stats
        .downField("cpu_stats")
        .downField("cpu_usage")
        .get[Long]("total_usage")
        .left
        .map(_.message)
      memory <- stats.downField("memory_stats").get[Long]("usage").left.map(_.message)
    yield
      val networks = stats
        .downField("networks")
        .focus
        .flatMap(_.asObject)
        .toList
        .flatMap(_.toList)
        .flatMap: (name, interface) =>
          val bytes = interface.hcursor
          for
            rx <- bytes.get[Long]("rx_bytes").toOption
            tx <- bytes.get[Long]("tx_bytes").toOption
          yield name -> (rx, tx)
      Sample(read, cpu, memory, networks.toMap)

  /** The CPUs in use between two readings: the CPU time used between them over the time between
    * them. None when they are not in order.
    */
  def cpuUsage(previous: Sample, current: Sample): Option[Double] =
    val elapsed = JDuration.between(previous.read, current.read).toNanos
    Option.when(elapsed > 0 && current.cpuNanos >= previous.cpuNanos)(
      (current.cpuNanos - previous.cpuNanos).toDouble / elapsed)

  /** The four instruments on `meter`, observed together from one `read` per collection. A reading
    * that fails records nothing for that collection; `container.cpu.usage` waits for a second one.
    */
  def observe(meter: Meter, read: () => Either[String, Sample]): BatchCallback =
    val cpuTime = meter
      .counterBuilder("container.cpu.time")
      .ofDoubles()
      .setUnit("s")
      .setDescription("Total CPU time consumed.")
      .buildObserver()
    val cpuUsage = meter
      .gaugeBuilder("container.cpu.usage")
      .setUnit("{cpu}")
      .setDescription("CPUs in use since the previous reading.")
      .buildObserver()
    val memory = meter
      .upDownCounterBuilder("container.memory.usage")
      .setUnit("By")
      .setDescription("Memory usage of the container.")
      .buildObserver()
    val network = meter
      .counterBuilder("container.network.io")
      .setUnit("By")
      .setDescription("Network bytes for the container.")
      .buildObserver()
    val previous = AtomicReference(Option.empty[Sample])
    meter.batchCallback(
      () =>
        read().foreach: sample =>
          cpuTime.record(sample.cpuNanos / 1e9)
          previous
            .getAndSet(Some(sample))
            .flatMap(TaskMetrics.cpuUsage(_, sample))
            .foreach(cpuUsage.record)
          memory.record(sample.memoryBytes)
          sample
            .networks
            .foreach:
              case (name, (rx, tx)) =>
                network.record(rx, Attributes.of(Interface, name, Direction, "receive"))
                network.record(tx, Attributes.of(Interface, name, Direction, "transmit"))
      ,
      cpuTime,
      cpuUsage,
      memory,
      network
    )
  end observe

  /** The container's metrics recorded on `openTelemetry` from the endpoint at `uri`, until the
    * scope closes. Only once a first reading answers, which ECS gives a container about a second
    * after it starts: one that never does is warned of, and records none.
    */
  def register(openTelemetry: OpenTelemetry, uri: String): URIO[Scope, Unit] =
    val client = HttpClient.newBuilder().connectTimeout(JDuration.ofSeconds(2)).build()
    val request = HttpRequest
      .newBuilder(URI.create(s"$uri/stats"))
      .timeout(JDuration.ofSeconds(2))
      .GET()
      .build()
    def read(): Either[String, Sample] = Try(
      client.send(request, HttpResponse.BodyHandlers.ofString()))
      .toEither
      .left
      .map(_.toString)
      .flatMap: response =>
        if response.statusCode == 200 then
          parseStats(response.body)
        else
          Left(s"HTTP ${response.statusCode}")
    ZIO
      .blocking(ZIO.succeed(read()))
      .flatMap(answer => ZIO.fromEither(answer))
      .retry(Schedule.spaced(1.second) && Schedule.recurs(4))
      .foldZIO(
        error =>
          ZIO.logWarning(
            s"The container's stats do not answer at $uri/stats ($error): recording no container metrics"),
        _ =>
          ZIO
            .fromAutoCloseable(
              ZIO.succeed(
                observe(openTelemetry.getMeter("whitelabel.captal.telemetry"), () => read())))
            .unit
      )
  end register
end TaskMetrics
