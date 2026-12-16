package whitelabel.captal.platform.traces

import cats.data.NonEmptyChain
import whitelabel.captal.core.application.Error
import whitelabel.captal.core.{advertiser, i18n, location, recovery, survey, terms, user, video}
import whitelabel.captal.platform.surveySchemas.given
import whitelabel.captal.platform.traces.traceSchemas.given
import zio.schema.{DeriveSchema, Schema}

/** The schema a trace reads a command's refusal through ([[Traces]]): `core`'s errors, each part of
  * the domain's under the case that names it. Like [[traceSchemas]], it reads a value and never
  * decodes one, and a guest's value in an error is marked
  * [[whitelabel.captal.core.annotations.sensitive]] where the error is, in `core`.
  */
object errorSchemas:
  /** A chain of errors as its first, the one the API answers with (`ApiError.fromAppErrors`), so
    * that `Video(errors)` reads as the case of its first: `Video.StaleFile`. Here alone, for the
    * errors.
    */
  private given firstOf[A](using schema: Schema[A]): Schema[NonEmptyChain[A]] = schema.transform(
    NonEmptyChain.one,
    _.head)

  // Each part of the domain's errors given its own, so that the chains above can be read: named, as
  // in `traceSchemas`, since every one of these types is an `Error`.
  private given surveyErrorSchema: Schema[survey.Error] = DeriveSchema.gen[survey.Error]
  private given userErrorSchema: Schema[user.Error] = DeriveSchema.gen[user.Error]
  private given videoErrorSchema: Schema[video.Error] = DeriveSchema.gen[video.Error]
  private given recoveryErrorSchema: Schema[recovery.Error] = DeriveSchema.gen[recovery.Error]
  private given locationErrorSchema: Schema[location.Error] = DeriveSchema.gen[location.Error]
  private given termsErrorSchema: Schema[terms.Error] = DeriveSchema.gen[terms.Error]
  private given i18nErrorSchema: Schema[i18n.Error] = DeriveSchema.gen[i18n.Error]
  private given advertiserErrorSchema: Schema[advertiser.Error] = DeriveSchema.gen[advertiser.Error]
  private given surveyAuthoringErrorSchema
      : Schema[survey.authoring.Error] = DeriveSchema.gen[survey.authoring.Error]
  private given videoAuthoringErrorSchema
      : Schema[video.authoring.Error] = DeriveSchema.gen[video.authoring.Error]

  given errorSchema: Schema[Error] = DeriveSchema.gen[Error]
end errorSchemas
