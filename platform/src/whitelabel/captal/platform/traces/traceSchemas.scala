package whitelabel.captal.platform.traces

import whitelabel.captal.core.annotations.{Sensitivity, sensitive}
import whitelabel.captal.core.application.Event
import whitelabel.captal.core.application.commands.management
import whitelabel.captal.core.application.commands.portal.*
import whitelabel.captal.core.device.Mac
import whitelabel.captal.core.location.{ControllerId, LocationId, Secret, Slug}
import whitelabel.captal.core.operation.RunId
import whitelabel.captal.core.recovery.{ErrorFingerprint, ErrorId}
import whitelabel.captal.core.video.PlaybackId
import whitelabel.captal.core.video.authoring.FileId
import whitelabel.captal.core.{user, video}
import whitelabel.captal.platform.surveySchemas.given
import zio.schema.{DeriveSchema, Schema}

/** The schemas a trace reads commands and events through ([[SpanPayload]]). They read a value and
  * never decode one: none of them is a wire format, so a type gets the text a trace shows of it,
  * and a type whose every value is a guest's or a credential is marked [[sensitive]] here, once.
  * Where only some of a type's values are — a `Mac`, an access point's as well as a device's — the
  * field is marked in `core` instead.
  */
object traceSchemas:

  private def shownAs[A](text: A => String): Schema[A] = Schema[String].transformOrFail(
    _ => Left("A trace's schema reads values, it never decodes them"),
    value => Right(text(value)))

  // ─── Opaque types ─────────────────────────────────────────────────────────

  // Named, as in `surveySchemas`: opaque types erase, so anonymous `given`s would collide.
  given userIdSchema: Schema[user.Id] = shownAs(_.asString)
  given deviceIdSchema: Schema[user.DeviceId] = shownAs(_.asString)
  given sessionIdSchema: Schema[user.SessionId] = shownAs[user.SessionId](_.asString).annotate(
    sensitive(Sensitivity.Session))
  given emailSchema: Schema[user.Email] = shownAs[user.Email](_.value).annotate(
    sensitive(Sensitivity.Email))
  given macSchema: Schema[Mac] = shownAs(_.show)
  given secretSchema: Schema[Secret] = shownAs[Secret](_.reveal).annotate(
    sensitive(Sensitivity.Secret))
  given errorIdSchema: Schema[ErrorId] = shownAs(_.asString)
  given errorFingerprintSchema: Schema[ErrorFingerprint] = shownAs(_.value)
  given slugSchema: Schema[Slug] = shownAs(_.asString)
  given controllerIdSchema: Schema[ControllerId] = shownAs(_.asString)
  given locationIdSchema: Schema[LocationId] = shownAs(_.asString)
  given runIdSchema: Schema[RunId] = shownAs(_.asString)
  given videoIdSchema: Schema[video.Id] = shownAs(_.asString)
  given playbackIdSchema: Schema[PlaybackId] = shownAs(_.asString)
  given fileIdSchema: Schema[FileId] = shownAs(_.asString)

  // ─── Events ───────────────────────────────────────────────────────────────

  given eventSchema: Schema[Event] = DeriveSchema.gen[Event]

  // ─── The portal's commands, and the upkeep's on its playbacks ─────────────

  given Schema[EnterPortalCommand] = DeriveSchema.gen[EnterPortalCommand]
  given Schema[StartCommand] = DeriveSchema.gen[StartCommand]
  given Schema[AcceptTermsCommand] = DeriveSchema.gen[AcceptTermsCommand]
  given Schema[FinishCommand] = DeriveSchema.gen[FinishCommand]
  given Schema[ExpireAccessCommand] = DeriveSchema.gen[ExpireAccessCommand]
  given Schema[AnswerEmailCommand] = DeriveSchema.gen[AnswerEmailCommand]
  given Schema[AnswerProfilingCommand] = DeriveSchema.gen[AnswerProfilingCommand]
  given Schema[AnswerLocationCommand] = DeriveSchema.gen[AnswerLocationCommand]
  given Schema[AnswerAdvertiserCommand] = DeriveSchema.gen[AnswerAdvertiserCommand]
  given Schema[ProvideNextIdentificationSurveyCommand] = DeriveSchema.gen[
    ProvideNextIdentificationSurveyCommand]
  given Schema[ProvideNextVideoCommand] = DeriveSchema.gen[ProvideNextVideoCommand]
  given Schema[ProvideNextAdvertiserSurveyCommand] = DeriveSchema.gen[
    ProvideNextAdvertiserSurveyCommand]
  given Schema[MarkVideoWatchedCommand] = DeriveSchema.gen[MarkVideoWatchedCommand]
  given Schema[StartPlaybackCommand] = DeriveSchema.gen[StartPlaybackCommand]
  given Schema[EndPlaybackCommand] = DeriveSchema.gen[EndPlaybackCommand]
  given Schema[RequestRecoveryCommand] = DeriveSchema.gen[RequestRecoveryCommand]
  given Schema[RedeemRecoveryCommand] = DeriveSchema.gen[RedeemRecoveryCommand]
  given Schema[CheckRecoveryCommand] = DeriveSchema.gen[CheckRecoveryCommand]
  given Schema[ExpirePlaybackCommand] = DeriveSchema.gen[ExpirePlaybackCommand]

  // ─── The backoffice's commands ────────────────────────────────────────────

  given Schema[management.CreateLocationCommand] = DeriveSchema.gen[
    management.CreateLocationCommand]
  given Schema[management.RequireFingerprintCommand] = DeriveSchema.gen[
    management.RequireFingerprintCommand]
  given Schema[management.RegisterAccessPointCommand] = DeriveSchema.gen[
    management.RegisterAccessPointCommand]
  given Schema[management.UpdateAccessPointCommand] = DeriveSchema.gen[
    management.UpdateAccessPointCommand]
  given Schema[management.RemoveAccessPointCommand] = DeriveSchema.gen[
    management.RemoveAccessPointCommand]
  given Schema[management.UpdateControllerCommand] = DeriveSchema.gen[
    management.UpdateControllerCommand]
  given Schema[management.RemoveControllerCommand] = DeriveSchema.gen[
    management.RemoveControllerCommand]
  given Schema[management.StartOperationCommand] = DeriveSchema.gen[
    management.StartOperationCommand]
  given Schema[management.CompleteOperationCommand] = DeriveSchema.gen[
    management.CompleteOperationCommand]
  given Schema[management.ChangeStylesCommand] = DeriveSchema.gen[management.ChangeStylesCommand]
  given Schema[management.ChangeIconCommand] = DeriveSchema.gen[management.ChangeIconCommand]
  given Schema[management.ChangeRecoveryPolicyCommand] = DeriveSchema.gen[
    management.ChangeRecoveryPolicyCommand]
  given Schema[management.PublishTermsVersionCommand] = DeriveSchema.gen[
    management.PublishTermsVersionCommand]
  given Schema[management.SetTermsTranslationCommand] = DeriveSchema.gen[
    management.SetTermsTranslationCommand]
  given Schema[management.RemoveTermsTranslationCommand] = DeriveSchema.gen[
    management.RemoveTermsTranslationCommand]
  given Schema[management.SetTranslationsCommand] = DeriveSchema.gen[
    management.SetTranslationsCommand]
  given Schema[management.RemoveTranslationCommand] = DeriveSchema.gen[
    management.RemoveTranslationCommand]
  given Schema[management.CreateAdvertiserCommand] = DeriveSchema.gen[
    management.CreateAdvertiserCommand]
  given Schema[management.UpdateAdvertiserCommand] = DeriveSchema.gen[
    management.UpdateAdvertiserCommand]
  given Schema[management.RetireAdvertiserCommand] = DeriveSchema.gen[
    management.RetireAdvertiserCommand]
  given Schema[management.ReinstateAdvertiserCommand] = DeriveSchema.gen[
    management.ReinstateAdvertiserCommand]
  given Schema[management.CreateSurveyCommand] = DeriveSchema.gen[management.CreateSurveyCommand]
  given Schema[management.AddQuestionCommand] = DeriveSchema.gen[management.AddQuestionCommand]
  given Schema[management.UpdateQuestionCommand] = DeriveSchema.gen[
    management.UpdateQuestionCommand]
  given Schema[management.RetireQuestionCommand] = DeriveSchema.gen[
    management.RetireQuestionCommand]
  given Schema[management.ReinstateQuestionCommand] = DeriveSchema.gen[
    management.ReinstateQuestionCommand]
  given Schema[management.ReorderQuestionsCommand] = DeriveSchema.gen[
    management.ReorderQuestionsCommand]
  given Schema[management.RegisterVideoCommand] = DeriveSchema.gen[management.RegisterVideoCommand]
  given Schema[management.ConfirmVideoFileCommand] = DeriveSchema.gen[
    management.ConfirmVideoFileCommand]
  given Schema[management.StartFileReplacementCommand] = DeriveSchema.gen[
    management.StartFileReplacementCommand]
  given Schema[management.UpdateVideoCommand] = DeriveSchema.gen[management.UpdateVideoCommand]
  given Schema[management.RetireVideoCommand] = DeriveSchema.gen[management.RetireVideoCommand]
  given Schema[management.ReinstateVideoCommand] = DeriveSchema.gen[
    management.ReinstateVideoCommand]
  given Schema[management.CollectReplacedFilesCommand] = DeriveSchema.gen[
    management.CollectReplacedFilesCommand]
end traceSchemas
