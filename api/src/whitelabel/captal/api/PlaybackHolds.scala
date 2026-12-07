package whitelabel.captal.api

import whitelabel.captal.core.application.{Event, EventHandler}
import whitelabel.captal.core.user
import whitelabel.captal.core.video.Event as VideoEvent
import zio.*

/** Playback starts held between the command, which read their file current, and the transaction
  * that records them: the window an end-to-end feature replaces a file in to see the trigger refuse
  * the start and `adaptError(PlaybackHandler.stale)` answer it as `StaleFile`, which no page can
  * reach by timing. Only the dev endpoints hold one (`RecoveryRoutes`), so wherever they are not
  * mounted nothing ever waits here.
  */
final class PlaybackHolds private (held: Ref[Map[user.SessionId, Promise[Nothing, Unit]]]):
  /** Holds the next start of `session`'s playback until [[release]]. */
  def hold(session: user.SessionId): UIO[Unit] = Promise
    .make[Nothing, Unit]
    .flatMap(gate => held.update(_.updated(session, gate)))

  /** Lets go the start of `session`'s playback that is held, and any it held for later. */
  def release(session: user.SessionId): UIO[Unit] = held
    .modify(holds => (holds.get(session), holds - session))
    .flatMap(ZIO.foreachDiscard(_)(_.succeed(())))

  /** Ahead of the transaction: a start of a held session's playback waits here until it is let go;
    * every other goes straight on.
    */
  val handler: EventHandler[Task, Event] =
    new EventHandler[Task, Event]:
      def handle(events: List[Event]): Task[Unit] =
        ZIO.foreachDiscard(
          events.collect { case Event.Video(started: VideoEvent.PlaybackStarted) =>
            started.sessionId
          })(session => held.get.flatMap(_.get(session).fold(ZIO.unit)(_.await)))

      override def handles(event: Event): Boolean =
        event match
          case Event.Video(_: VideoEvent.PlaybackStarted) =>
            true
          case _ =>
            false
end PlaybackHolds

object PlaybackHolds:
  val layer: ULayer[PlaybackHolds] = ZLayer(
    Ref.make(Map.empty[user.SessionId, Promise[Nothing, Unit]]).map(PlaybackHolds(_)))
