package whitelabel.captal.telemetry

import java.util.concurrent.atomic.AtomicBoolean

import scala.jdk.CollectionConverters.*

import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.metrics.{Meter, MeterProvider}
import io.opentelemetry.api.trace.{Span, SpanKind, StatusCode, Tracer}
import io.opentelemetry.context.Context
import io.opentelemetry.context.propagation.{TextMapGetter, TextMapPropagator, TextMapSetter}
import zio.*

/** Spans over OpenTelemetry's Java API, with the current one kept in the fiber.
  *
  * Not zio-opentelemetry: the backoffice's MCP library pins its 4.0 release candidate, which has no
  * public way to continue a trace another process started, and one version is all a process can
  * load. The model is the same — every span opened explicitly in ZIO, its context in a `FiberRef`
  * rather than a thread-local, since a fiber moves between threads and a forked one inherits it.
  */
final class Tracing private[telemetry] (
    tracer: Tracer,
    current: FiberRef[Context],
    work: FiberRef[Option[Tracing.Work]],
    propagator: TextMapPropagator,
    meters: MeterProvider):

  /** A meter named `name` on the same SDK, exported with the spans: what a process records its
    * metrics on.
    */
  def meter(name: String): Meter = meters.get(name)

  /** `effect` in a span named `name`, the child of the fiber's current one. */
  def span[R, E, A](
      name: String,
      kind: SpanKind = SpanKind.INTERNAL,
      attributes: Attributes = Attributes.empty())(effect: ZIO[R, E, A]): ZIO[R, E, A] = current
    .get
    .flatMap(within(_, name, kind, attributes, begins = false)(effect))

  /** `effect` in a span continuing the trace `headers` carry as W3C trace context, or starting one
    * when they carry none: the span a unit of work — a request, a message — begins with, which
    * [[naming]] can name after what it turns out to be.
    */
  def continuing[R, E, A](
      headers: Map[String, String],
      name: String,
      kind: SpanKind,
      attributes: Attributes = Attributes.empty())(effect: ZIO[R, E, A]): ZIO[R, E, A] =
    within(
      propagator.extract(Context.root(), headers, Tracing.Getter),
      name,
      kind,
      attributes,
      begins = true)(effect)

  /** Names the span the fiber's unit of work began with `name`, what it is about, in place of where
    * it came in: the first to name it does, and the rest leave it. Work no such span began — a job
    * of the process's own — begins here, in a span so named.
    */
  def naming[R, E, A](name: String)(effect: ZIO[R, E, A]): ZIO[R, E, A] = work
    .get
    .flatMap:
      case Some(began) =>
        ZIO.succeed(began.name(name)) *> effect
      case None =>
        current
          .get
          .flatMap(
            within(_, name, SpanKind.INTERNAL, Attributes.empty(), begins = true, named = true)(
              effect))

  /** The fiber's current span as W3C trace context headers (`traceparent`, `tracestate`): what a
    * message carries so that whoever handles it continues this trace.
    */
  def context: UIO[Map[String, String]] = current
    .get
    .map: context =>
      val headers = scala.collection.mutable.Map.empty[String, String]
      propagator.inject(context, headers, Tracing.Setter)
      headers.toMap

  def setAttribute(name: String, value: Long): UIO[Unit] =
    current.get.map(Span.fromContext(_).setAttribute(name, value)).unit

  def setAttributes(attributes: Attributes): UIO[Unit] =
    current.get.map(Span.fromContext(_).setAllAttributes(attributes)).unit

  /** An event on the fiber's current span: something that happened at a point in it, `attributes`
    * saying what.
    */
  def addEvent(name: String, attributes: Attributes): UIO[Unit] =
    current.get.map(Span.fromContext(_).addEvent(name, attributes)).unit

  /** Ends the span with the effect, an error when it failed with a `Throwable` or died: a typed
    * failure that is an answer — an HTTP response, say — is not the span's error. One that `begins`
    * a unit of work is the one [[naming]] names, unless it is `named` already.
    */
  private def within[R, E, A](
      parent: Context,
      name: String,
      kind: SpanKind,
      attributes: Attributes,
      begins: Boolean,
      named: Boolean = false)(effect: ZIO[R, E, A]): ZIO[R, E, A] =
    ZIO.acquireReleaseExitWith(
      ZIO.succeed(
        tracer
          .spanBuilder(name)
          .setParent(parent)
          .setSpanKind(kind)
          .setAllAttributes(attributes)
          .startSpan()))((span, exit: Exit[E, A]) =>
      ZIO.succeed:
        exit match
          case Exit.Failure(cause)
              if cause.isDie || cause.failureOption.exists(_.isInstanceOf[Throwable]) =>
            span.setStatus(StatusCode.ERROR, cause.prettyPrint.take(500))
          case _ =>
            ()
        span.end())(span =>
      current.locally(parent.`with`(span)):
        if begins then
          work.locally(Some(Tracing.Work(span, AtomicBoolean(named))))(effect)
        else
          effect)
end Tracing

object Tracing:
  /** The span a unit of work began with, and whether something has named it yet. */
  final private[telemetry] class Work(span: Span, named: AtomicBoolean):
    def name(name: String): Unit =
      if named.compareAndSet(false, true) then
        val _ = span.updateName(name)

  private val Getter: TextMapGetter[Map[String, String]] =
    new TextMapGetter[Map[String, String]]:
      def keys(carrier: Map[String, String]): java.lang.Iterable[String] = carrier.keys.asJava
      def get(carrier: Map[String, String], key: String): String =
        carrier.get(key).orElse(carrier.get(key.toLowerCase)).orNull

  private val Setter: TextMapSetter[scala.collection.mutable.Map[String, String]] =
    (carrier, key, value) =>
      if carrier != null then
        carrier.update(key, value)
end Tracing
