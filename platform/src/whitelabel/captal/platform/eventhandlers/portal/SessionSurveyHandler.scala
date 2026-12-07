package whitelabel.captal.platform.eventhandlers
package portal

import io.getquill.*
import whitelabel.captal.core.application.Event
import whitelabel.captal.core.survey.question.FullyQualifiedQuestionId
import whitelabel.captal.core.user.Event as UserEvent
import whitelabel.captal.platform.schema.QuillSqlite
import whitelabel.captal.platform.schema.core.given
import whitelabel.captal.platform.schema.given
import whitelabel.captal.platform.session.{SessionContext, SessionService}
import zio.*

object SessionSurveyHandler:
  /** The question each assignment among a command's events puts next. */
  private val assigned: PartialFunction[Event, FullyQualifiedQuestionId] = {
    case Event.User(UserEvent.SurveyAssigned(_, nextQuestion, _)) =>
      nextQuestion
    case Event.User(UserEvent.NewUserArrived(_, Some(nextQuestion), _)) =>
      nextQuestion
    case Event.User(UserEvent.VideoSurveyAssigned(_, _, nextQuestion, _)) =>
      nextQuestion
  }

  def apply(ctx: SessionContext): DbEventHandler[Event] =
    DbEventHandler.collecting(assigned): (assignments, quill) =>
      import quill.*
      for
        sessionData <- ctx.getOrFail
        _           <-
          ZIO.foreachDiscard(assignments): question =>
            run(
              SessionService.updateCurrentSurveyQuery(
                lift(sessionData.sessionId),
                lift(question.surveyId),
                lift(question.questionId))).orDie
      yield ()
end SessionSurveyHandler
