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
import whitelabel.captal.platform.services.SurveyService
import zio.*

object SurveyProgressHandler:
  final private case class ProgressUpdate(userId: user.Id, surveyId: survey.Id)

  private val progressing: PartialFunction[Event, ProgressUpdate] = {
    case Event.Survey(SurveyEvent.QuestionAnswered(surveyId, questionEvent)) =>
      ProgressUpdate(answeredBy(questionEvent), surveyId)
  }

  def apply(): DbEventHandler[Event] =
    DbEventHandler.collecting(progressing): (updates, quill) =>
      import quill.*
      ZIO.foreachDiscard(updates): update =>
        for
          now         <- Clock.instant.map(_.toString)
          existingOpt <-
            run(SurveyService.findByUserAndSurveyQuery(lift(update.userId), lift(update.surveyId)))
              .map(_.headOption)
              .orDie
          progressId <-
            existingOpt match
              case Some(existing) =>
                run(SurveyService.updateTimestampQuery(lift(existing.id), lift(now)))
                  .orDie
                  .as(existing.id)
              case None =>
                val newId = UUID.randomUUID.toString
                val emptyQuestionId: Option[survey.question.Id] = None
                val emptyCompletedAt: Option[String] = None
                run(
                  SurveyService.insertProgressQuery(
                    lift(newId),
                    lift(update.userId),
                    lift(update.surveyId),
                    lift(emptyQuestionId),
                    lift(emptyCompletedAt),
                    lift(now),
                    lift(now))).orDie.as(newId)
          isComplete <-
            run(SurveyService.isSurveyCompleteQuery(lift(update.userId), lift(update.surveyId)))
              .orDie
          _ <-
            ZIO.when(isComplete)(
              run(SurveyService.markCompleteQuery(lift(progressId), lift(now), lift(now))).orDie)
        yield ()

  private def answeredBy(event: QuestionEvent): user.Id =
    event match
      case evt: QuestionEvent.EmailQuestionAnswered =>
        evt.userId
      case evt: QuestionEvent.ProfilingQuestionAnswered =>
        evt.userId
      case evt: QuestionEvent.LocationQuestionAnswered =>
        evt.userId
      case evt: QuestionEvent.AdvertiserQuestionAnswered =>
        evt.userId
end SurveyProgressHandler
