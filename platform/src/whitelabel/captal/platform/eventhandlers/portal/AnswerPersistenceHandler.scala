package whitelabel.captal.platform.eventhandlers
package portal

import java.util.UUID

import io.getquill.*
import whitelabel.captal.core.application.Event
import whitelabel.captal.core.survey.Event as SurveyEvent
import whitelabel.captal.core.survey.question.Event as QuestionEvent
import whitelabel.captal.core.{survey, user}
import whitelabel.captal.platform.schema.QuillSqlite
import whitelabel.captal.platform.schema.core.given
import whitelabel.captal.platform.schema.given
import whitelabel.captal.platform.session.SessionContext
import whitelabel.captal.platform.surveySchemas.given
import whitelabel.captal.platform.{AnswerRow, surveySchemas}
import zio.*

object AnswerPersistenceHandler:
  inline def insertAnswersQuery = quote: (answers: Query[AnswerRow]) =>
    answers.foreach(a =>
      query[AnswerRow].insert(
        _.id          -> a.id,
        _.userId      -> a.userId,
        _.sessionId   -> a.sessionId,
        _.questionId  -> a.questionId,
        _.answerValue -> a.answerValue,
        _.answeredAt  -> a.answeredAt,
        _.createdAt   -> a.createdAt,
        _.deviceId    -> a.deviceId
      ))

  def apply(ctx: SessionContext): DbEventHandler[Event] =
    DbEventHandler.collecting(answers): (answered, quill) =>
      import quill.*
      for
        sessionData <- ctx.getOrFail
        instant     <- Clock.instant
        answers = answered
          .map(questionEventToRow(_, sessionData.sessionId, instant.toString))
          .map(_.copy(deviceId = Some(sessionData.deviceId)))
        _ <- run(insertAnswersQuery(liftQuery(answers))).unit.orDie
      yield ()

  /** The answers among a command's events. */
  private val answers: PartialFunction[Event, QuestionEvent] = {
    case Event.Survey(SurveyEvent.QuestionAnswered(_, questionEvent)) =>
      questionEvent
  }

  private def questionEventToRow(
      event: QuestionEvent,
      sessionId: user.SessionId,
      now: String): AnswerRow =
    event match
      case QuestionEvent.EmailQuestionAnswered(userId, _, questionId, answer, occurredAt) =>
        AnswerRow(
          id = UUID.randomUUID.toString,
          userId = userId,
          sessionId = sessionId,
          questionId = questionId,
          answerValue = surveySchemas.encode(answer.value),
          answeredAt = occurredAt.toString,
          createdAt = now
        )
      case QuestionEvent.ProfilingQuestionAnswered(userId, _, questionId, answer, occurredAt) =>
        AnswerRow(
          id = UUID.randomUUID.toString,
          userId = userId,
          sessionId = sessionId,
          questionId = questionId,
          answerValue = surveySchemas.encode(answer.value),
          answeredAt = occurredAt.toString,
          createdAt = now
        )
      case QuestionEvent.LocationQuestionAnswered(userId, _, questionId, _, answer, occurredAt) =>
        AnswerRow(
          id = UUID.randomUUID.toString,
          userId = userId,
          sessionId = sessionId,
          questionId = questionId,
          answerValue = surveySchemas.encode(answer.value),
          answeredAt = occurredAt.toString,
          createdAt = now
        )
      case QuestionEvent.AdvertiserQuestionAnswered(userId, _, _, questionId, answer, occurredAt) =>
        AnswerRow(
          id = UUID.randomUUID.toString,
          userId = userId,
          sessionId = sessionId,
          questionId = questionId,
          answerValue = surveySchemas.encode(answer.value),
          answeredAt = occurredAt.toString,
          createdAt = now
        )
    end match
  end questionEventToRow
end AnswerPersistenceHandler
