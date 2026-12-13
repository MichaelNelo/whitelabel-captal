package whitelabel.captal.telemetry

import java.util.concurrent.atomic.AtomicReference

import scala.collection.concurrent.TrieMap

import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.metrics.Meter
import zio.*

/** The metrics of a service that sends none, read by a daemon every `period` and recorded on a
  * meter for the SDK to export with the rest. Each instrument is made the first time a reading
  * names it, and observes its value in the latest reading: a name a reading no longer has records
  * nothing, and a reading that fails leaves the last one standing until the next.
  */
object Polled:
  enum Kind:
    /** A value as it stands. */
    case Gauge

    /** A total that only grows: one of the service's own counters, since it started. */
    case Counter

    /** A total that goes up and down: connected clients. */
    case UpDown

  final case class Point(
      name: String,
      kind: Kind,
      unit: String,
      value: Double,
      attributes: Attributes)

  /** What one round of reading came to: the points, and what could not be read. */
  final case class Reading(points: List[Point], problems: List[String])

  /** `read` every `period`, recorded on `meter`, until the scope closes. A problem is logged when
    * it first appears and when it goes, rather than every round, under `label`.
    */
  def every(meter: Meter, period: Duration, label: String)(read: Task[Reading]): URIO[Scope, Unit] =
    val latest = AtomicReference(Map.empty[String, List[Point]])
    val instruments = TrieMap.empty[String, AutoCloseable]
    def observed(name: String)(record: (Double, Attributes) => Unit): Unit = latest
      .get
      .getOrElse(name, Nil)
      .foreach(point => record(point.value, point.attributes))
    def instrument(point: Point): AutoCloseable =
      point.kind match
        case Kind.Gauge =>
          meter
            .gaugeBuilder(point.name)
            .setUnit(point.unit)
            .buildWithCallback(measurement => observed(point.name)(measurement.record))
        case Kind.Counter =>
          meter
            .counterBuilder(point.name)
            .ofDoubles()
            .setUnit(point.unit)
            .buildWithCallback(measurement => observed(point.name)(measurement.record))
        case Kind.UpDown =>
          meter
            .upDownCounterBuilder(point.name)
            .ofDoubles()
            .setUnit(point.unit)
            .buildWithCallback(measurement => observed(point.name)(measurement.record))
    def round(seen: Ref[Set[String]]): UIO[Unit] = read
      .catchAll(error => ZIO.succeed(Reading(Nil, List(s"could not be read: ${error.getMessage}"))))
      .flatMap: reading =>
        ZIO.succeed:
          if reading.points.nonEmpty then
            latest.set(reading.points.groupBy(_.name))
            reading
              .points
              .foreach(point => instruments.getOrElseUpdate(point.name, instrument(point)))
        *>
          seen
            .getAndSet(reading.problems.toSet)
            .flatMap: before =>
              val now = reading.problems.toSet
              ZIO.foreachDiscard((now -- before).toList.sorted)(problem =>
                ZIO.logWarning(s"$label: $problem")) *>
                ZIO.foreachDiscard((before -- now).toList.sorted)(problem =>
                  ZIO.logInfo(s"$label: read again, after: $problem"))
    for
      seen <- Ref.make(Set.empty[String])
      _    <- ZIO.addFinalizer(ZIO.succeed(instruments.values.foreach(_.close())))
      _    <- round(seen).repeat(Schedule.spaced(period)).forkScoped
    yield ()
  end every
end Polled
