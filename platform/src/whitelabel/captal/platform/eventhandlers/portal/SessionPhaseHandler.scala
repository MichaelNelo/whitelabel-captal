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
  def apply(
      ctx: SessionContext,
      nextPhaseAfterIdentificationQuestion: Phase,
      nextPhaseAfterVideo: Phase = Phase.Ready): DbEventHandler[Event] =
    new DbEventHandler[Event]:
      def handle(events: List[Event], quill: QuillSqlite): Task[Unit] =
        import quill.*
        val hasIdentificationAnswer = events.exists(isIdentificationAnswer)
        val hasIdentificationCompleted = events.exists(isIdentificationCompleted)
        val hasVideoVisualized = events.exists(isVideoVisualized)
        val hasVideoSurveyAssigned = events.exists(isVideoSurveyAssigned)
        val hasRecoveryRedeemed = events.exists(isRecoveryRedeemed)

        for
          sessionData <- ctx.getOrFail
          _           <-
            // Out of an error, to where `finish` grants access from without a user.
            if hasRecoveryRedeemed then
              run(
                SessionService.updatePhaseQuery(lift(sessionData.sessionId), lift(Phase.Recovered)))
                .orDie
            else if hasIdentificationCompleted then
              run(
                SessionService.updatePhaseQuery(
                  lift(sessionData.sessionId),
                  lift(nextPhaseAfterIdentificationQuestion))).orDie
            else if hasIdentificationAnswer then
              run(
                SessionService.updatePhaseQuery(
                  lift(sessionData.sessionId),
                  lift(nextPhaseAfterIdentificationQuestion))).orDie
            else if hasVideoSurveyAssigned then
              run(
                SessionService.updatePhaseQuery(
                  lift(sessionData.sessionId),
                  lift(Phase.AdvertiserVideoSurvey))).orDie
            else if hasVideoVisualized then
              run(
                SessionService.updatePhaseQuery(
                  lift(sessionData.sessionId),
                  lift(nextPhaseAfterVideo))).orDie
            else
              ZIO.unit
        yield ()
        end for
      end handle

  /** An identification question answered, or the email question met by a user it recognized — who
    * answered it before and records no new answer, but moves on all the same.
    */
  private def isIdentificationAnswer(event: Event): Boolean =
    event match
      case Event.Survey(SurveyEvent.QuestionAnswered(_, questionEvent)) =>
        questionEvent match
          case _: QuestionEvent.EmailQuestionAnswered =>
            true
          case _: QuestionEvent.ProfilingQuestionAnswered =>
            true
          case _: QuestionEvent.LocationQuestionAnswered =>
            true
          case _ =>
            false
      case Event.User(_: UserEvent.UserRecognized) =>
        true
      case _ =>
        false

  private def isRecoveryRedeemed(event: Event): Boolean =
    event match
      case Event.Recovery(_: RecoveryEvent.RecoveryRedeemed) =>
        true
      case _ =>
        false

  private def isIdentificationCompleted(event: Event): Boolean =
    event match
      case Event.User(_: UserEvent.IdentificationCompleted) =>
        true
      case _ =>
        false

  private def isVideoVisualized(event: Event): Boolean =
    event match
      case Event.Video(_: VideoEvent.VideoVisualized) =>
        true
      case _ =>
        false

  private def isVideoSurveyAssigned(event: Event): Boolean =
    event match
      case Event.User(_: UserEvent.VideoSurveyAssigned) =>
        true
      case _ =>
        false
end SessionPhaseHandler
