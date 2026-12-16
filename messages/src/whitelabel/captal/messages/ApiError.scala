package whitelabel.captal.messages

import cats.data.NonEmptyChain
import io.circe.{Decoder, Encoder}
import whitelabel.captal.core.annotations.{Sensitivity, sensitive}
import whitelabel.captal.core.application.{Error as AppError, RedirectField}
import whitelabel.captal.core.{recovery, survey, user, video}

enum ApiError:
  // Session errors
  case SessionMissing
  case SessionInvalid(reason: String)
  case SessionExpired

  // Phase errors
  case WrongPhase(current: String, expected: List[String])

  // Application errors
  case NoSurveyAssigned
  case UserNotIdentified
  case InvalidEmailFormat(
      @sensitive(Sensitivity.Email)
      value: String)

  /** The device has not accepted the terms of service in force. */
  case TermsNotAccepted

  /** No version of the terms of service exists to accept. */
  case NoTermsOfService

  // Survey validation errors
  case RequiredAnswerMissing(questionId: String)
  case InvalidOptionSelected(questionId: String, optionId: String)
  case InvalidOptionsSelected(questionId: String, optionIds: List[String])
  case TooFewSelections(questionId: String, min: Int, actual: Int)
  case TooManySelections(questionId: String, max: Int, actual: Int)
  case TextTooShort(questionId: String, minLength: Int, actual: Int)
  case TextTooLong(questionId: String, maxLength: Int, actual: Int)
  case InvalidPattern(questionId: String, pattern: String)
  case InvalidEmail(questionId: String)
  case InvalidUrl(questionId: String)
  case RatingOutOfRange(questionId: String, min: Float, max: Float, actual: Float)
  case NumericOutOfRange(questionId: String, min: String, max: String, actual: String)
  case DateOutOfRange(questionId: String, min: String, max: String, actual: String)
  case IncompatibleAnswerType(questionId: String, expectedType: String)
  case QuestionAlreadyAnswered(questionId: String)
  case QuestionNotFound(questionId: String)
  case HierarchyViolation(questionId: String, expectedLevel: String)

  // User errors
  case EmailAlreadyRegistered(userId: String)
  case UserSessionExpired(
      @sensitive(Sensitivity.Session)
      sessionId: String)
  case NoPendingQuestions(userId: String)
  case QuestionNotPending(userId: String, questionId: String)

  // Video errors
  case VideoNotFound(videoId: String)
  case NoVideoAvailable
  case StaleVideoFile(videoId: String, videoUrl: String)
  case InvalidPlaybackId(value: String)

  // Location errors
  case LocationNotFound(slug: String)

  /** The redirect named an access point that is not one of the location's, so no UniFi controller
    * could grant the guest access. Expected: shown as an error, with no way out offered.
    */
  case UnknownAccessPoint(apMac: String)

  /** The page was not reached through the network's redirect: what UniFi always sends — the
    * device's MAC, the access point's — is `missing`, so there is no device to grant access to.
    * Expected: shown as an error, with no way out offered.
    */
  case InvalidClient(missing: List[String])

  /** The location the portal serves is not deployed: still being stood up, or an operation on it
    * did not finish. Expected: shown as an error, with a retry, which is what helps while it is
    * being stood up.
    */
  case LocationNotDeployed(location: String)

  // Recovery errors
  case UnknownError(errorId: String)
  case RecoveryAlreadyUsed(errorId: String)
  case RecoveryNotYet(availableAt: String)
  case InvalidRecoveryRequest(reason: String)

  /** Failed in granting access itself, where nothing on the guest's side can help. `errorId` is the
    * code staff can look it up by.
    */
  case Unrecoverable(errorId: String)

  // Internal

  /** @param errorId
    *   the id the server recorded it under, when it had a session to record it against: what the
    *   page asks for a way out with.
    */
  case InternalError(message: String, errorId: Option[String] = None)
end ApiError

object ApiError:
  def fromAppErrors(errors: NonEmptyChain[AppError]): ApiError = fromAppError(errors.head)

  def fromAppError(err: AppError): ApiError =
    err match
      case AppError.NoSurveyAssigned =>
        ApiError.NoSurveyAssigned
      case AppError.UserNotIdentified =>
        ApiError.UserNotIdentified
      case AppError.TermsNotAccepted =>
        ApiError.TermsNotAccepted
      case AppError.NoTermsOfService =>
        ApiError.NoTermsOfService
      case AppError.InvalidEmailFormat(value) =>
        ApiError.InvalidEmailFormat(value)
      case AppError.Survey(errors) =>
        fromSurveyError(errors.head)
      case AppError.User(errors) =>
        fromUserError(errors.head)
      case AppError.Video(errors) =>
        fromVideoError(errors.head)
      case AppError.Recovery(errors) =>
        fromRecoveryError(errors.head)
      case AppError.InvalidClient(missing) =>
        ApiError.InvalidClient(missing.map(headerOf))
      case AppError.UnknownAccessPoint(apMac) =>
        ApiError.UnknownAccessPoint(apMac.show)
      case AppError.LocationNotDeployed(location) =>
        ApiError.LocationNotDeployed(location.asString)
      // The backoffice's: no guest-facing route runs a location, terms, translations, advertiser,
      // survey or video authoring command.
      case AppError.Location(errors) =>
        ApiError.InternalError(errors.head.toString)
      case AppError.Terms(errors) =>
        ApiError.InternalError(errors.head.toString)
      case AppError.I18n(errors) =>
        ApiError.InternalError(errors.head.toString)
      case AppError.Advertiser(errors) =>
        ApiError.InternalError(errors.head.toString)
      case AppError.SurveyAuthoring(errors) =>
        ApiError.InternalError(errors.head.toString)
      case AppError.VideoAuthoring(errors) =>
        ApiError.InternalError(errors.head.toString)

  /** The header each field of UniFi's redirect reaches the API as. */
  private def headerOf(field: RedirectField): String =
    field match
      case RedirectField.ClientMac =>
        "X-Client-Mac"
      case RedirectField.AccessPoint =>
        "X-Ap-Mac"

  private def fromRecoveryError(err: recovery.Error): ApiError =
    err match
      case recovery.Error.UnknownError(errorId) =>
        ApiError.UnknownError(errorId.asString)
      case recovery.Error.AlreadyRedeemed(errorId) =>
        ApiError.RecoveryAlreadyUsed(errorId.asString)
      case recovery.Error.NotYet(availableAt) =>
        ApiError.RecoveryNotYet(availableAt.toString)
      // The backoffice's: no guest-facing route changes a location's recovery settings.
      case other @ (
            recovery.Error.NothingToChange | _: recovery.Error.SetAndReset |
            _: recovery.Error.Negative | _: recovery.Error.CeilingBelowMaximum
          ) =>
        ApiError.InternalError(other.toString)

  private def fromSurveyError(err: survey.Error): ApiError =
    err match
      case survey.Error.RequiredAnswerMissing(qId) =>
        ApiError.RequiredAnswerMissing(qId.asString)
      case survey.Error.InvalidOptionSelected(qId, optId) =>
        ApiError.InvalidOptionSelected(qId.asString, optId.asString)
      case survey.Error.InvalidOptionsSelected(qId, optIds) =>
        ApiError.InvalidOptionsSelected(qId.asString, optIds.map(_.asString).toList)
      case survey.Error.TooFewSelections(qId, min, actual) =>
        ApiError.TooFewSelections(qId.asString, min, actual)
      case survey.Error.TooManySelections(qId, max, actual) =>
        ApiError.TooManySelections(qId.asString, max, actual)
      case survey.Error.TextTooShort(qId, minLen, actual) =>
        ApiError.TextTooShort(qId.asString, minLen, actual)
      case survey.Error.TextTooLong(qId, maxLen, actual) =>
        ApiError.TextTooLong(qId.asString, maxLen, actual)
      case survey.Error.InvalidPattern(qId, pattern) =>
        ApiError.InvalidPattern(qId.asString, pattern)
      case survey.Error.InvalidEmail(qId) =>
        ApiError.InvalidEmail(qId.asString)
      case survey.Error.InvalidUrl(qId) =>
        ApiError.InvalidUrl(qId.asString)
      case survey.Error.RatingOutOfRange(qId, min, max, actual) =>
        ApiError.RatingOutOfRange(qId.asString, min, max, actual)
      case survey.Error.NumericOutOfRange(qId, min, max, actual) =>
        ApiError.NumericOutOfRange(qId.asString, min.toString, max.toString, actual.toString)
      case survey.Error.DateOutOfRange(qId, min, max, actual) =>
        ApiError.DateOutOfRange(qId.asString, min.toString, max.toString, actual.toString)
      case survey.Error.IncompatibleAnswerType(qId, expected) =>
        ApiError.IncompatibleAnswerType(qId.asString, expected.toString)
      case survey.Error.QuestionAlreadyAnswered(qId) =>
        ApiError.QuestionAlreadyAnswered(qId.asString)
      case survey.Error.QuestionNotFound(qId) =>
        ApiError.QuestionNotFound(qId.asString)
      case survey.Error.HierarchyViolation(qId, level) =>
        ApiError.HierarchyViolation(qId.asString, level.toString)

  private def fromUserError(err: user.Error): ApiError =
    err match
      case user.Error.EmailAlreadyRegistered(userId) =>
        ApiError.EmailAlreadyRegistered(userId.asString)
      case user.Error.InvalidEmailFormat(email) =>
        ApiError.InvalidEmailFormat(email)
      case user.Error.SessionExpired(sessionId) =>
        ApiError.UserSessionExpired(sessionId.asString)
      case user.Error.NoPendingQuestions(userId) =>
        ApiError.NoPendingQuestions(userId.asString)
      case user.Error.QuestionNotPending(userId, questionId) =>
        ApiError.QuestionNotPending(userId.asString, questionId)

  private def fromVideoError(err: video.Error): ApiError =
    err match
      case video.Error.VideoNotFound(videoId) =>
        ApiError.VideoNotFound(videoId.asString)
      case video.Error.NoVideoAvailable =>
        ApiError.NoVideoAvailable
      case video.Error.StaleFile(videoId, fileUrl) =>
        ApiError.StaleVideoFile(videoId.asString, fileUrl)

  def fromThrowable(cause: Throwable): ApiError = ApiError.InternalError(
    Option(cause.getMessage).getOrElse("Unknown error"))

  /** Derived both directions, so neither can drift from the enum. The wire format is circe's
    * derived shape, which `WireContractSuite` pins against the zio-schema side.
    */
  given Encoder[ApiError] = Encoder.AsObject.derived
  given Decoder[ApiError] = Decoder.derived
end ApiError
