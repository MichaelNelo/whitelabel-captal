package whitelabel.captal.api.routes

import whitelabel.captal.api.session.SessionCookieConfig
import whitelabel.captal.api.wire.given
import whitelabel.captal.api.WireCheck.implementReadable
import whitelabel.captal.api.{ApiBase, ApiErrors, SessionEndpoint}
import whitelabel.captal.core.application.commands.portal.*
import whitelabel.captal.core.application.{Flow, NextStep, Phase}
import whitelabel.captal.messages.{AdvertiserSurveyResponse, AnswerRequest, ApiError}
import whitelabel.captal.platform.schema.QuillSqlite
import whitelabel.captal.platform.session.{SessionContext, SessionService}
import whitelabel.captal.platform.traces.Traces
import zio.*
import zio.http.codec.HeaderCodec
import zio.http.endpoint.Endpoint
import zio.http.{Header, Method, Routes, Status}

object AdvertiserSurveyRoutes:

  type NextAdvertiserSurveyFlowType = Flow.Aux[
    Task,
    ProvideNextAdvertiserSurveyCommand,
    NextAdvertiserSurvey | NextStep]
  type AnswerAdvertiserFlowType = Flow.Aux[Task, AnswerAdvertiserCommand, NextStep]

  type FullEnv =
    SessionContext & SessionService & QuillSqlite & Traces & NextAdvertiserSurveyFlowType &
      AnswerAdvertiserFlowType

  val layer: ZLayer[SessionCookieConfig & ApiBase, Nothing, AdvertiserSurveyRoutes] = ZLayer
    .fromFunction(AdvertiserSurveyRoutes(_, _))

end AdvertiserSurveyRoutes

/** The one question asked about the advertiser's video, and the answer to it. Both routes read
  * `currentVideoId` off the session, never from the request: the question belongs to the video this
  * session was shown.
  */
final class AdvertiserSurveyRoutes(cookieConfig: SessionCookieConfig, base: ApiBase):
  import AdvertiserSurveyRoutes.*

  private def watching(cookie: Option[Header.Cookie]) = SessionEndpoint.authorise(
    cookieConfig.valueFrom(cookie),
    SessionEndpoint.OnMissing.Fail,
    Seq(Phase.AdvertiserVideoSurvey))

  /** Whatever a flow failed with, as the `ApiError` the route answers. See `VideoRoutes`. */
  private def asApiError[A](result: Task[A]): ZIO[QuillSqlite & SessionContext, ApiError, A] =
    result.catchAllCause: cause =>
      ApiErrors.failWith(
        cause.failureOrCause match
          case Left(error) =>
            error
          case Right(defect) =>
            new Exception(s"Defect: ${defect.prettyPrint}"))

  private val nextAdvertiserSurvey = Endpoint(
    base(Method.GET / "api" / "survey" / "advertiser" / "next"))
    .header(HeaderCodec.cookie.optional)
    .out[AdvertiserSurveyResponse]
    .outError[ApiError](Status.BadRequest)

  private val answerAdvertiser = Endpoint(base(Method.POST / "api" / "survey" / "advertiser"))
    .header(HeaderCodec.cookie.optional)
    .in[AnswerRequest]
    .out[AdvertiserSurveyResponse]
    .outError[ApiError](Status.BadRequest)

  val routes: Routes[FullEnv, Nothing] = Routes(
    nextAdvertiserSurvey.implementReadable: cookie =>
      for
        session <- watching(cookie)
        videoId <- ZIO
          .fromOption(session.currentVideoId)
          .orElseFail(ApiError.InternalError("No video ID in session"))
        flow     <- ZIO.service[NextAdvertiserSurveyFlowType]
        now      <- Clock.instant
        response <- asApiError(
          flow
            .execute(ProvideNextAdvertiserSurveyCommand(videoId, now))
            .map(AdvertiserSurveyResponse.from))
        // Update phase when transitioning away from AdvertiserVideoSurvey
        _ <-
          response match
            case AdvertiserSurveyResponse.Step(step) =>
              ZIO
                .serviceWithZIO[SessionService](_.setPhase(session.sessionId, step.phase))
                .mapError(ApiError.fromThrowable)
            case _ =>
              ZIO.unit
      yield response,
    answerAdvertiser.implementReadable: (cookie, request) =>
      for
        session <- watching(cookie)
        _       <- ZIO
          .fromOption(session.currentVideoId)
          .orElseFail(ApiError.InternalError("No video ID in session"))
        answerFlow <- ZIO.service[AnswerAdvertiserFlowType]
        now        <- Clock.instant
        _          <- asApiError(
          answerFlow.execute(AnswerAdvertiserCommand(answer = request.answer, occurredAt = now)))
        // One question per video — go to Ready after answering
        _ <- ZIO
          .serviceWithZIO[SessionService](_.setPhase(session.sessionId, Phase.Ready))
          .mapError(ApiError.fromThrowable)
      yield AdvertiserSurveyResponse.Step(NextStep(Phase.Ready))
  )

end AdvertiserSurveyRoutes
