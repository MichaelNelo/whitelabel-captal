package whitelabel.captal.mcp.flows

import whitelabel.captal.core.advertiser.Advertiser
import whitelabel.captal.core.application.commands.Handler
import whitelabel.captal.core.application.commands.management.{
  AddQuestionCommand,
  AddQuestionHandler,
  AnswersKept,
  ChangeRecoveryPolicyCommand,
  ChangeRecoveryPolicyHandler,
  CreatedSurvey,
  CreateAdvertiserCommand,
  CreateAdvertiserHandler,
  CreateSurveyCommand,
  CreateSurveyHandler,
  QuestionActivity,
  QuestionPlaced,
  ReinstateQuestionCommand,
  ReinstateQuestionHandler,
  ReorderQuestionsCommand,
  ReorderQuestionsHandler,
  RetireQuestionCommand,
  RetireQuestionHandler,
  UpdateQuestionCommand,
  UpdateQuestionHandler,
  PublishTermsVersionCommand,
  PublishTermsVersionHandler,
  ReinstateAdvertiserCommand,
  ReinstateAdvertiserHandler,
  RemoveTermsTranslationCommand,
  RemoveTermsTranslationHandler,
  RemoveTranslationCommand,
  RemoveTranslationHandler,
  RetireAdvertiserCommand,
  RetireAdvertiserHandler,
  SetTermsTranslationCommand,
  SetTermsTranslationHandler,
  SetTranslationsCommand,
  SetTranslationsHandler,
  TranslationRemoval,
  UpdateAdvertiserCommand,
  UpdateAdvertiserHandler
}
import whitelabel.captal.core.application.{Event, Flow}
import whitelabel.captal.core.infrastructure.{AdvertiserRepository, SurveyAuthoringRepository}
import whitelabel.captal.core.recovery.PolicyOverrides
import whitelabel.captal.platform.OperatorContext
import whitelabel.captal.platform.eventhandlers.management.{
  AdvertiserPersistenceHandler,
  SurveyAuthoringPersistenceHandler,
  TermsPersistenceHandler,
  TranslationPersistenceHandler
}
import whitelabel.captal.platform.eventhandlers.{
  DbEventHandler,
  EventLogHandler,
  RecoveryHandler,
  TransactionalEventHandler
}
import whitelabel.captal.platform.repositories.{
  AdvertiserRepositoryQuill,
  LocationRepositoryQuill,
  RecoveryPolicyRepositoryQuill,
  SurveyAuthoringRepositoryQuill,
  TermsRepositoryQuill,
  TranslationRepositoryQuill
}
import whitelabel.captal.platform.schema.QuillSqlite
import whitelabel.captal.platform.traces.Traces
import whitelabel.captal.platform.traces.traceSchemas.given
import zio.*
import zio.interop.catz.*
import zio.schema.Schema

/** The content's commands as flows, composed once, as [[LocationFlows]] composes the location's:
  * each through the chain that writes what it decided and logs it under the operator a call
  * publishes ([[OperatorContext]]).
  */
object ContentFlows:
  type ChangeRecoveryPolicy = Flow.Aux[Task, ChangeRecoveryPolicyCommand, PolicyOverrides]
  type PublishTermsVersion = Flow.Aux[Task, PublishTermsVersionCommand, Int]
  type SetTermsTranslation = Flow.Aux[Task, SetTermsTranslationCommand, Unit]
  type RemoveTermsTranslation = Flow.Aux[Task, RemoveTermsTranslationCommand, Unit]
  type SetTranslations = Flow.Aux[Task, SetTranslationsCommand, List[String]]
  type RemoveTranslation = Flow.Aux[Task, RemoveTranslationCommand, TranslationRemoval]
  type CreateAdvertiser = Flow.Aux[Task, CreateAdvertiserCommand, Advertiser]
  type UpdateAdvertiser = Flow.Aux[Task, UpdateAdvertiserCommand, Advertiser]
  type RetireAdvertiser = Flow.Aux[Task, RetireAdvertiserCommand, Unit]
  type ReinstateAdvertiser = Flow.Aux[Task, ReinstateAdvertiserCommand, Unit]
  type CreateSurvey = Flow.Aux[Task, CreateSurveyCommand, CreatedSurvey]
  type AddQuestion = Flow.Aux[Task, AddQuestionCommand, QuestionPlaced]
  type UpdateQuestion = Flow.Aux[Task, UpdateQuestionCommand, AnswersKept]
  type RetireQuestion = Flow.Aux[Task, RetireQuestionCommand, QuestionActivity]
  type ReinstateQuestion = Flow.Aux[Task, ReinstateQuestionCommand, QuestionActivity]
  type ReorderQuestions = Flow.Aux[Task, ReorderQuestionsCommand, Unit]
  type Surveys =
    CreateSurvey & AddQuestion & UpdateQuestion & RetireQuestion & ReinstateQuestion &
      ReorderQuestions
  type All =
    ChangeRecoveryPolicy & PublishTermsVersion & SetTermsTranslation & RemoveTermsTranslation &
      SetTranslations & RemoveTranslation & CreateAdvertiser & UpdateAdvertiser & RetireAdvertiser &
      ReinstateAdvertiser & Surveys

  /** What `writes` persists, in a span named `name`, then the event log, in one transaction. */
  private def logged(quill: QuillSqlite, operators: OperatorContext, traces: Traces)(
      name: String,
      writes: DbEventHandler[Event]) = TransactionalEventHandler(
    traces
      .dbEvents(name)(writes)
      .andThen(traces.dbEvents("EventLog")(EventLogHandler.forOperator(operators))),
    quill)

  def changeRecoveryPolicy(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): ChangeRecoveryPolicy = traces(
    ChangeRecoveryPolicyHandler[Task](
      LocationRepositoryQuill(quill),
      RecoveryPolicyRepositoryQuill(quill)),
    logged(quill, operators, traces)("Recovery", RecoveryHandler())
  )

  def publishTermsVersion(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): PublishTermsVersion = traces(
    PublishTermsVersionHandler[Task](
      TermsRepositoryQuill(quill),
      TermsRepositoryQuill.texts(quill)),
    logged(quill, operators, traces)("TermsPersistence", TermsPersistenceHandler())
  )

  def setTermsTranslation(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): SetTermsTranslation = traces(
    SetTermsTranslationHandler[Task](TermsRepositoryQuill(quill)),
    logged(quill, operators, traces)("TermsPersistence", TermsPersistenceHandler()))

  def removeTermsTranslation(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): RemoveTermsTranslation = traces(
    RemoveTermsTranslationHandler[Task](
      TermsRepositoryQuill(quill),
      TermsRepositoryQuill.texts(quill)),
    logged(quill, operators, traces)("TermsPersistence", TermsPersistenceHandler())
  )

  def setTranslations(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): SetTranslations = traces(
    SetTranslationsHandler[Task](LocationRepositoryQuill(quill), TranslationRepositoryQuill(quill)),
    logged(quill, operators, traces)("TranslationPersistence", TranslationPersistenceHandler())
  )

  def removeTranslation(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): RemoveTranslation = traces(
    RemoveTranslationHandler[Task](
      LocationRepositoryQuill(quill),
      TranslationRepositoryQuill(quill)),
    logged(quill, operators, traces)("TranslationPersistence", TranslationPersistenceHandler())
  )

  /** An advertiser's command, through the chain that writes advertisers. */
  private def advertiserFlow[C: Schema, R](
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces)(
      handler: AdvertiserRepository[Task] => Handler.Aux[Task, C, R]): Flow.Aux[Task, C, R] =
    traces(
      handler(AdvertiserRepositoryQuill(quill)),
      logged(quill, operators, traces)("AdvertiserPersistence", AdvertiserPersistenceHandler()))

  def createAdvertiser(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): CreateAdvertiser =
    advertiserFlow(quill, operators, traces)(CreateAdvertiserHandler[Task](_))

  def updateAdvertiser(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): UpdateAdvertiser =
    advertiserFlow(quill, operators, traces)(UpdateAdvertiserHandler[Task](_))

  def retireAdvertiser(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): RetireAdvertiser =
    advertiserFlow(quill, operators, traces)(RetireAdvertiserHandler[Task](_))

  def reinstateAdvertiser(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): ReinstateAdvertiser =
    advertiserFlow(quill, operators, traces)(ReinstateAdvertiserHandler[Task](_))

  /** A survey authoring command, through the chain that writes surveys and their questions. */
  private def surveyFlow[C: Schema, R](
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces)(
      handler: SurveyAuthoringRepository[Task] => Handler.Aux[Task, C, R]): Flow.Aux[Task, C, R] =
    traces(
      handler(SurveyAuthoringRepositoryQuill(quill)),
      logged(quill, operators, traces)(
        "SurveyAuthoringPersistence",
        SurveyAuthoringPersistenceHandler()))

  def createSurvey(quill: QuillSqlite, operators: OperatorContext, traces: Traces): CreateSurvey =
    surveyFlow(quill, operators, traces)(CreateSurveyHandler[Task](_))

  def addQuestion(quill: QuillSqlite, operators: OperatorContext, traces: Traces): AddQuestion =
    surveyFlow(quill, operators, traces)(AddQuestionHandler[Task](_))

  def updateQuestion(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): UpdateQuestion =
    surveyFlow(quill, operators, traces)(UpdateQuestionHandler[Task](_))

  def retireQuestion(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): RetireQuestion =
    surveyFlow(quill, operators, traces)(RetireQuestionHandler[Task](_))

  def reinstateQuestion(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): ReinstateQuestion =
    surveyFlow(quill, operators, traces)(ReinstateQuestionHandler[Task](_))

  def reorderQuestions(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): ReorderQuestions =
    surveyFlow(quill, operators, traces)(ReorderQuestionsHandler[Task](_))

  private type Needs = QuillSqlite & OperatorContext & Traces

  val createSurveyLayer: ZLayer[Needs, Nothing, CreateSurvey] = ZLayer.fromFunction(createSurvey)

  val addQuestionLayer: ZLayer[Needs, Nothing, AddQuestion] = ZLayer.fromFunction(addQuestion)

  val updateQuestionLayer: ZLayer[Needs, Nothing, UpdateQuestion] = ZLayer.fromFunction(
    updateQuestion)

  val retireQuestionLayer: ZLayer[Needs, Nothing, RetireQuestion] = ZLayer.fromFunction(
    retireQuestion)

  val reinstateQuestionLayer: ZLayer[Needs, Nothing, ReinstateQuestion] = ZLayer.fromFunction(
    reinstateQuestion)

  val reorderQuestionsLayer: ZLayer[Needs, Nothing, ReorderQuestions] = ZLayer.fromFunction(
    reorderQuestions)

  val createAdvertiserLayer: ZLayer[Needs, Nothing, CreateAdvertiser] = ZLayer.fromFunction(
    createAdvertiser)

  val updateAdvertiserLayer: ZLayer[Needs, Nothing, UpdateAdvertiser] = ZLayer.fromFunction(
    updateAdvertiser)

  val retireAdvertiserLayer: ZLayer[Needs, Nothing, RetireAdvertiser] = ZLayer.fromFunction(
    retireAdvertiser)

  val reinstateAdvertiserLayer: ZLayer[Needs, Nothing, ReinstateAdvertiser] = ZLayer.fromFunction(
    reinstateAdvertiser)

  val setTranslationsLayer: ZLayer[Needs, Nothing, SetTranslations] = ZLayer.fromFunction(
    setTranslations)

  val removeTranslationLayer: ZLayer[Needs, Nothing, RemoveTranslation] = ZLayer.fromFunction(
    removeTranslation)

  val changeRecoveryPolicyLayer: ZLayer[Needs, Nothing, ChangeRecoveryPolicy] = ZLayer.fromFunction(
    changeRecoveryPolicy)

  val publishTermsVersionLayer: ZLayer[Needs, Nothing, PublishTermsVersion] = ZLayer.fromFunction(
    publishTermsVersion)

  val setTermsTranslationLayer: ZLayer[Needs, Nothing, SetTermsTranslation] = ZLayer.fromFunction(
    setTermsTranslation)

  val removeTermsTranslationLayer: ZLayer[Needs, Nothing, RemoveTermsTranslation] = ZLayer
    .fromFunction(removeTermsTranslation)

  /** Every one, for a caller that builds its environment by hand — a test that runs the tools
    * without `Main`'s layers. Added one by one, so each is found by its own type.
    */
  def environment(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): ZEnvironment[All] = ZEnvironment
    .empty
    .add[ChangeRecoveryPolicy](changeRecoveryPolicy(quill, operators, traces))
    .add[PublishTermsVersion](publishTermsVersion(quill, operators, traces))
    .add[SetTermsTranslation](setTermsTranslation(quill, operators, traces))
    .add[RemoveTermsTranslation](removeTermsTranslation(quill, operators, traces))
    .add[SetTranslations](setTranslations(quill, operators, traces))
    .add[RemoveTranslation](removeTranslation(quill, operators, traces))
    .add[CreateAdvertiser](createAdvertiser(quill, operators, traces))
    .add[UpdateAdvertiser](updateAdvertiser(quill, operators, traces))
    .add[RetireAdvertiser](retireAdvertiser(quill, operators, traces))
    .add[ReinstateAdvertiser](reinstateAdvertiser(quill, operators, traces))
    .add[CreateSurvey](createSurvey(quill, operators, traces))
    .add[AddQuestion](addQuestion(quill, operators, traces))
    .add[UpdateQuestion](updateQuestion(quill, operators, traces))
    .add[RetireQuestion](retireQuestion(quill, operators, traces))
    .add[ReinstateQuestion](reinstateQuestion(quill, operators, traces))
    .add[ReorderQuestions](reorderQuestions(quill, operators, traces))
end ContentFlows
