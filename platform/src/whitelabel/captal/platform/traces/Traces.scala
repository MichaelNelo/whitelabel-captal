package whitelabel.captal.platform.traces

import io.opentelemetry.api.common.Attributes
import whitelabel.captal.core.application.commands.{Handler, Op}
import whitelabel.captal.core.application.{Event, EventHandler, Flow}
import whitelabel.captal.platform.eventhandlers.DbEventHandler
import whitelabel.captal.platform.schema.QuillSqlite
import whitelabel.captal.telemetry.{Telemetry, Tracing}
import zio.*
import zio.interop.catz.*
import zio.schema.Schema

/** A command's execution as a trace shows it:
  *
  *   - `flow <Command>` around all of it;
  *   - inside, `command <Command>` around what decided it — the handler and the reads it made —
  *     with the command as its attributes, `command.type` and `command.payload.*`;
  *   - then, for each event handler that acts on one of the events decided, `events <Handler>`,
  *     with each of those events on it as a span event, its fields as `event.payload.*`. A handler
  *     none of them concerns has no span.
  *
  * What the trace shows of a value comes from its schema ([[traceSchemas]], [[SpanPayload]]), a
  * sensitive one as a pseudonym ([[Pseudonyms]]).
  */
final class Traces(tracing: Tracing, pseudonyms: Pseudonyms):

  /** `Flow(handler, eventHandler)`, traced: the flow in its span, the handler in its own. */
  def apply[C: Schema, R](
      handler: Handler.Aux[Task, C, R],
      eventHandler: EventHandler[Task, Event]): Flow.Aux[Task, C, R] = flow(
    Flow(command(handler), eventHandler))

  /** Every execution of `flow` in a span `flow <Command>`. */
  def flow[C, R](flow: Flow.Aux[Task, C, R])(using schema: Schema[C]): Flow.Aux[Task, C, R] =
    val name = Traces.commandName(schema)
    new Flow[Task, C]:
      type Result = R
      def execute(command: C): Task[R] = tracing.span(s"flow $name")(flow.execute(command))

  /** Every command `handler` decides in a span `command <Command>`, with the command's fields. */
  def command[C, R](handler: Handler.Aux[Task, C, R])(using
      schema: Schema[C]): Handler.Aux[Task, C, R] =
    val typeName = SpanPayload.typeName(schema)
    val name = Traces.commandName(schema)
    new Handler[Task, C]:
      type Result = R
      def handle(command: C): Task[Op[R]] =
        val attributes = Attributes
          .builder()
          .put("command.type", typeName)
          .putAll(SpanPayload.attributes("command.payload", schema, command, pseudonyms))
          .build()
        tracing.span(s"command $name", attributes = attributes)(handler.handle(command))

  /** `handler` in a span `events <name>` when it acts on one of the events, each of those on it. */
  def events[E: Schema](name: String)(handler: EventHandler[Task, E]): EventHandler[Task, E] =
    new EventHandler[Task, E]:
      def handle(events: List[E]): Task[Unit] =
        handled(name, events, handler.handles)(handler.handle(events))

      override def handles(event: E): Boolean = handler.handles(event)

  /** The same, for a handler that writes inside the chain's transaction. */
  def dbEvents[E: Schema](name: String)(handler: DbEventHandler[E]): DbEventHandler[E] =
    new DbEventHandler[E]:
      def handle(events: List[E], quill: QuillSqlite): Task[Unit] =
        handled(name, events, handler.handles)(handler.handle(events, quill))

      override def handles(event: E): Boolean = handler.handles(event)

  private def handled[E](name: String, events: List[E], handles: E => Boolean)(
      handling: Task[Unit])(using schema: Schema[E]): Task[Unit] =
    events.filter(handles) match
      case Nil =>
        handling
      case concerned =>
        tracing.span(s"events $name"):
          ZIO.foreachDiscard(concerned): event =>
            val (eventName, payload) = SpanPayload.event("event.payload", schema, event, pseudonyms)
            tracing.addEvent(
              eventName,
              Attributes.builder().put("event.type", eventName).putAll(payload).build())
          *> handling
end Traces

object Traces:
  /** Under the pseudonym key of the environment ([[Pseudonyms.fromEnvironment]]). */
  val layer: URLayer[Tracing, Traces] = ZLayer.fromFunction((tracing: Tracing) =>
    Traces(tracing, Pseudonyms.fromEnvironment))

  /** Traces that record nothing, for tests and for wiring that needs one to exist. */
  val noop: ULayer[Traces] =
    Telemetry.noop >>>
      ZLayer.fromFunction((tracing: Tracing) => Traces(tracing, Pseudonyms.withoutKey))

  /** `EnterPortalCommand` as `EnterPortal`: the span's verb already says it is a command. */
  private def commandName(schema: Schema[?]): String = SpanPayload
    .typeName(schema)
    .stripSuffix("Command")
