package whitelabel.captal.core.application

import cats.syntax.apply.*
import cats.syntax.foldable.*
import cats.{Applicative, Monad}

trait EventHandler[F[_], -E]:
  def handle(events: List[E]): F[Unit]

  /** Whether it acts on `event`. Unknown, so true, for a handler not made of
    * [[EventHandler.cases]]: whatever reads it, a trace say, has to assume it does.
    */
  def handles(event: E): Boolean = true

object EventHandler:
  /** A handler made of the cases it acts on: each event one of them matches is handed to it in
    * turn, and [[EventHandler.handles]] says which those are without running anything.
    */
  def cases[F[_]: Applicative, E](pf: PartialFunction[E, F[Unit]]): EventHandler[F, E] =
    new EventHandler[F, E]:
      def handle(events: List[E]): F[Unit] = events.filter(pf.isDefinedAt).traverse_(pf)

      override def handles(event: E): Boolean = pf.isDefinedAt(event)

  /** A handler that acts on the events `pf` selects all at once, as what `pf` reads of each. `act`
    * is not run when there are none, and [[EventHandler.handles]] says which those are.
    */
  def collecting[F[_]: Applicative, E, A](pf: PartialFunction[E, A])(
      act: List[A] => F[Unit]): EventHandler[F, E] =
    new EventHandler[F, E]:
      def handle(events: List[E]): F[Unit] =
        events.collect(pf) match
          case Nil =>
            Applicative[F].unit
          case selected =>
            act(selected)

      override def handles(event: E): Boolean = pf.isDefinedAt(event)

  extension [F[_]: Monad, E](self: EventHandler[F, E])
    def andThen(other: EventHandler[F, E]): EventHandler[F, E] =
      new EventHandler[F, E]:
        def handle(events: List[E]): F[Unit] = self.handle(events) *> other.handle(events)

        override def handles(event: E): Boolean = self.handles(event) || other.handles(event)
end EventHandler
