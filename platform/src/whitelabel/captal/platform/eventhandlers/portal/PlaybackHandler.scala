package whitelabel.captal.platform.eventhandlers
package portal

import cats.data.NonEmptyChain
import whitelabel.captal.core.application.{Error as AppError, Event, Flow}
import whitelabel.captal.core.video.{Error as VideoError, Event as VideoEvent}
import whitelabel.captal.platform.VideoFiles
import whitelabel.captal.platform.schema.QuillSqlite
import zio.*

/** Records playbacks starting and ending. Not in the event log — `video_playbacks` is the record,
  * and a start refused here would otherwise be logged as having happened.
  */
object PlaybackHandler:

  def apply(): DbEventHandler[Event] = DbEventHandler.cases[Event]:
    case Event.Video(
          VideoEvent.PlaybackStarted(playbackId, sessionId, videoId, fileUrl, occurredAt)) =>
      (quill: QuillSqlite) =>
        VideoFiles.start(quill, playbackId.asString, sessionId, videoId, fileUrl, occurredAt).unit
    case Event.Video(VideoEvent.PlaybackEnded(playbackId, sessionId, occurredAt)) =>
      (quill: QuillSqlite) => VideoFiles.end(quill, playbackId.asString, sessionId, occurredAt).unit

  /** A start of `events` whose file was replaced between the command reading it and the commit, as
    * `StaleFile`, for [[adaptError]] around the transaction: its failure says
    * [[VideoFiles.NotCurrent]], the trigger's own text, which is the one thing the driver passes
    * through of a failed commit, and the event names the rest.
    */
  def stale(events: List[Event]): PartialFunction[Throwable, Throwable] =
    events.collectFirst { case Event.Video(started: VideoEvent.PlaybackStarted) =>
      started
    } match
      case Some(started) => {
        case thrown if says(thrown, VideoFiles.NotCurrent) =>
          Flow.HandlerError(
            NonEmptyChain.one(
              AppError.Video(
                NonEmptyChain.one(VideoError.StaleFile(started.videoId, started.fileUrl)))))
      }
      case None =>
        PartialFunction.empty

  /** Whether `thrown`, or what it was caused by, says `text`. */
  private def says(thrown: Throwable, text: String): Boolean = Iterator
    .iterate(thrown)(_.getCause)
    .takeWhile(_ != null)
    .exists(t => Option(t.getMessage).exists(_.contains(text)))
end PlaybackHandler
