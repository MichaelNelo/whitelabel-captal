package whitelabel.captal.telemetry

import java.util.concurrent.atomic.AtomicBoolean
import java.util.{Collections, WeakHashMap}

import scala.jdk.CollectionConverters.*

import io.opentelemetry.api.common.{AttributeKey, Attributes}
import io.opentelemetry.api.trace.{Span, SpanKind, StatusCode, Tracer}
import io.opentelemetry.context.Context
import io.opentelemetry.context.propagation.{TextMapGetter, TextMapPropagator, TextMapSetter}
import io.opentelemetry.sdk.trace.ReadableSpan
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
    propagator: TextMapPropagator):

  /** What each throwable a span failed with was recorded as, so that every span it goes on failing
    * records it the same way, and only the first records the exception itself. Weak: a throwable is
    * forgotten once nothing holds it.
    */
  private val failures = Collections.synchronizedMap(WeakHashMap[Throwable, Tracing.Failure]())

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

  /** The fiber's current span failed with `failure`. When `cause` is the throwable it fails with,
    * every span the throwable goes on failing records it as `failure` too, rather than as its class
    * and message, and none records it as an exception: what it means was said here.
    */
  def failed(failure: Tracing.Failure, cause: Option[Throwable] = None): UIO[Unit] = current
    .get
    .map: context =>
      cause.foreach(failures.put(_, failure))
      Tracing.record(Span.fromContext(context), failure)

  /** The fiber's current span ended refusing, an answer rather than a failure — an HTTP 4xx, say:
    * `error.type` says what it refused and `attributes` say more, and its status is left unset.
    */
  def refused(kind: String, attributes: Attributes = Attributes.empty()): UIO[Unit] =
    current
      .get
      .map(Span.fromContext(_).setAllAttributes(attributes).setAttribute(Tracing.ErrorType, kind))
      .unit

  /** The fiber's current span answered an HTTP request with `status`: the code, and, for an error
    * status no error was recorded for, the code as `error.type`. A server error fails the span; a
    * client error leaves its status unset, as OpenTelemetry's HTTP conventions have it for a server
    * span. No description: the code says it.
    */
  def answered(status: Int): UIO[Unit] =
    for
      _        <- setAttribute("http.response.status_code", status.toLong)
      recorded <- errorRecorded
      _        <-
        if recorded || status < 400 then
          ZIO.unit
        else if status >= 500 then
          failed(Tracing.Failure(status.toString, ""))
        else
          refused(status.toString)
    yield ()

  /** Whether the fiber's current span has an error recorded: none on a span that records nothing.
    */
  private def errorRecorded: UIO[Boolean] = current
    .get
    .map: context =>
      Span.fromContext(context) match
        case recording: ReadableSpan =>
          recording.getAttribute(Tracing.ErrorType) != null
        case _ =>
          false

  /** `error` on `span`: as it was recorded already, by [[failed]] or by a span it failed earlier,
    * or, the first time, as its class and message, with the exception on the span — once, where it
    * failed, rather than on every span it goes on through.
    */
  private def failedWith(span: Span, error: Throwable): Unit =
    val failure = Option(failures.get(error)).getOrElse:
      val first = Tracing.Failure.of(error)
      val _ = span.recordException(error)
      val _ = failures.put(error, first)
      first
    Tracing.record(span, failure)

  /** Ends the span with the effect, failed when it failed with a `Throwable` or died
    * ([[failedWith]]): a typed failure that is an answer — an HTTP response, say — is not the
    * span's error. One that `begins` a unit of work is the one [[naming]] names, unless it is
    * `named` already.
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
          case Exit.Failure(cause) =>
            cause
              .failureOption
              .collect { case thrown: Throwable =>
                thrown
              }
              .orElse(cause.dieOption)
              .foreach(failedWith(span, _))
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
  /** What a span records of the error it ended with, as OpenTelemetry's conventions name it:
    * `error.type`, the class of error, low in cardinality; the status's description, what went
    * wrong, which it should not repeat; and `attributes`, anything more.
    */
  final case class Failure(
      kind: String,
      description: String,
      attributes: Attributes = Attributes.empty())

  object Failure:
    /** A throwable as its canonical class name and its message. */
    def of(error: Throwable): Failure = Failure(
      Option(error.getClass.getCanonicalName).getOrElse(error.getClass.getName),
      Option(error.getMessage).getOrElse(""))

  val ErrorType: AttributeKey[String] = AttributeKey.stringKey("error.type")

  /** The most characters of a description a span shows. */
  private val MaxDescription = 500

  private def record(span: Span, failure: Failure): Unit =
    val _ = span
      .setAllAttributes(failure.attributes)
      .setAttribute(ErrorType, failure.kind)
      .setStatus(StatusCode.ERROR, failure.description.take(MaxDescription))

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
