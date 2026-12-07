package whitelabel.captal.platform.eventhandlers

import whitelabel.captal.core.application.EventHandler
import zio.*

extension [E](handler: EventHandler[Task, E])
  /** The same handler, with a failure `f` recognizes, given the events it failed on, turned into
    * another; anything else goes on as it was. Over the whole cause, defects as well as errors,
    * which `core`'s handler, generic in its effect, has no word for: a failed commit is a defect,
    * as Quill dies on it.
    */
  def adaptError(f: List[E] => PartialFunction[Throwable, Throwable]): EventHandler[Task, E] =
    new EventHandler[Task, E]:
      def handle(events: List[E]): Task[Unit] =
        val adapt = f(events)
        handler
          .handle(events)
          .catchAllCause: cause =>
            (cause.failures ++ cause.defects).collectFirst(adapt) match
              case Some(adapted) =>
                ZIO.fail(adapted)
              case None =>
                ZIO.refailCause(cause)

      override def handles(event: E): Boolean = handler.handles(event)
end extension
