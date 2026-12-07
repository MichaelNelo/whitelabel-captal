package whitelabel.captal.platform.eventhandlers
package portal

import io.getquill.*
import whitelabel.captal.core.application.{Event, Phase}
import whitelabel.captal.core.recovery.Event as RecoveryEvent
import whitelabel.captal.core.survey.Event as SurveyEvent
import whitelabel.captal.core.survey.question.Event as QuestionEvent
import whitelabel.captal.core.user.Event as UserEvent
import whitelabel.captal.core.video.Event as VideoEvent
import whitelabel.captal.platform.schema.QuillSqlite
import whitelabel.captal.platform.schema.core.given
import whitelabel.captal.platform.schema.given
import whitelabel.captal.platform.session.{SessionContext, SessionService}
import zio.*

// TODO: Implement mechanism to detect when user's AP session expires.
// When a user completes identification and later returns (session still valid in our DB),
// we need to know if their AP session has expired to restart the flow.
// Options to investigate:
// - RADIUS Accounting: AP sends Accounting-Stop when session ends
// - UniFi Controller API: Poll /api/s/{site}/stat/sta for active clients
// - Webhooks: Configure controller to notify on session expiration
// - CoA (Change of Authorization): RADIUS server receives disconnect messages
// See: https://ubntwiki.com/products/software/unifi-controller/api

object SessionPhaseHandler:

  /** What moves a session's phase, in the order that decides between several in one command's
    * events: the first one present is where the session goes.
    */
  private enum Move:
    /** Out of an error, to where `finish` grants access from without a user. */
    case Recovered

    /** An identification question answered or completed, or the email question met by a user it
      * recognized — who answered it before and records no new answer, but moves on all the same.
      */
    case Identified
    case VideoSurveyAssigned
    case VideoVisualized

  private val moving: PartialFunction[Event, Move] = {
    case Event.Recovery(_: RecoveryEvent.RecoveryRedeemed) =>
      Move.Recovered
    case Event.User(_: UserEvent.IdentificationCompleted | _: UserEvent.UserRecognized) =>
      Move.Identified
    case Event.Survey(
          SurveyEvent.QuestionAnswered(
            _,
            _: QuestionEvent.EmailQuestionAnswered | _: QuestionEvent.ProfilingQuestionAnswered |
            _: QuestionEvent.LocationQuestionAnswered)) =>
      Move.Identified
    case Event.User(_: UserEvent.VideoSurveyAssigned) =>
      Move.VideoSurveyAssigned
    case Event.Video(_: VideoEvent.VideoVisualized) =>
      Move.VideoVisualized
  }

  def apply(
      ctx: SessionContext,
      nextPhaseAfterIdentificationQuestion: Phase,
      nextPhaseAfterVideo: Phase = Phase.Ready): DbEventHandler[Event] =
    DbEventHandler.collecting(moving): (moves, quill) =>
      import quill.*
      val phase =
        moves.minBy(_.ordinal) match
          case Move.Recovered =>
            Phase.Recovered
          case Move.Identified =>
            nextPhaseAfterIdentificationQuestion
          case Move.VideoSurveyAssigned =>
            Phase.AdvertiserVideoSurvey
          case Move.VideoVisualized =>
            nextPhaseAfterVideo
      ctx
        .getOrFail
        .flatMap: sessionData =>
          run(SessionService.updatePhaseQuery(lift(sessionData.sessionId), lift(phase))).orDie
        .unit
end SessionPhaseHandler
