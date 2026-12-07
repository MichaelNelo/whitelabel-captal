package whitelabel.captal.platform.eventhandlers

import cats.kernel.Monoid
import whitelabel.captal.platform.schema.QuillSqlite
import zio.*

trait DbEventHandler[-E]:
  def handle(events: List[E], quill: QuillSqlite): Task[Unit]

  /** Whether it acts on `event`. Unknown, so true, for a handler not made of
    * [[DbEventHandler.cases]]: whatever reads it, a trace say, has to assume it does.
    */
  def handles(event: E): Boolean = true

object DbEventHandler:
  /** A handler made of the cases it acts on: each event one of them matches is handed to it in
    * turn, with the chain's `quill`, and [[DbEventHandler.handles]] says which those are without
    * running anything — so the case answers what to do given `quill`, rather than taking it first.
    */
  def cases[E](pf: PartialFunction[E, QuillSqlite => Task[Unit]]): DbEventHandler[E] =
    new DbEventHandler[E]:
      def handle(events: List[E], quill: QuillSqlite): Task[Unit] =
        ZIO.foreachDiscard(events.filter(pf.isDefinedAt))(event => pf(event)(quill))

      override def handles(event: E): Boolean = pf.isDefinedAt(event)

  /** A handler that acts on the events `pf` selects all at once, as what `pf` reads of each: a
    * write that takes them in one statement, or that decides from all of them together. `write` is
    * not run when there are none, and [[DbEventHandler.handles]] says which those are.
    */
  def collecting[E, A](pf: PartialFunction[E, A])(
      write: (List[A], QuillSqlite) => Task[Unit]): DbEventHandler[E] =
    new DbEventHandler[E]:
      def handle(events: List[E], quill: QuillSqlite): Task[Unit] =
        events.collect(pf) match
          case Nil =>
            ZIO.unit
          case selected =>
            write(selected, quill)

      override def handles(event: E): Boolean = pf.isDefinedAt(event)

  given [E]: Monoid[DbEventHandler[E]] with
    def empty: DbEventHandler[E] =
      new DbEventHandler[E]:
        def handle(events: List[E], quill: QuillSqlite): Task[Unit] = ZIO.unit

        override def handles(event: E): Boolean = false

    def combine(a: DbEventHandler[E], b: DbEventHandler[E]): DbEventHandler[E] =
      new DbEventHandler[E]:
        def handle(events: List[E], quill: QuillSqlite): Task[Unit] =
          a.handle(events, quill) *> b.handle(events, quill)

        override def handles(event: E): Boolean = a.handles(event) || b.handles(event)

  extension [E](self: DbEventHandler[E])
    def andThen(other: DbEventHandler[E]): DbEventHandler[E] = Monoid[DbEventHandler[E]].combine(
      self,
      other)
end DbEventHandler
