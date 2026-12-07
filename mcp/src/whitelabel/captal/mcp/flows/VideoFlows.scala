package whitelabel.captal.mcp.flows

import whitelabel.captal.core.application.commands.Handler
import whitelabel.captal.core.application.commands.portal.{
  ExpirePlaybackCommand,
  ExpirePlaybackHandler
}
import whitelabel.captal.core.application.commands.management.{
  AwaitedFile,
  CollectReplacedFilesCommand,
  CollectReplacedFilesHandler,
  ConfirmVideoFileCommand,
  ConfirmVideoFileHandler,
  FileConfirmation,
  RegisterVideoCommand,
  RegisterVideoHandler,
  RegisteredVideo,
  ReinstateVideoCommand,
  ReinstateVideoHandler,
  RetireVideoCommand,
  RetireVideoHandler,
  StartFileReplacementCommand,
  StartFileReplacementHandler,
  UpdateVideoCommand,
  UpdateVideoHandler,
  VideoCorrection,
  VideosInRotation
}
import whitelabel.captal.core.application.Flow
import whitelabel.captal.core.infrastructure.VideoAuthoringRepository
import whitelabel.captal.platform.OperatorContext
import whitelabel.captal.platform.aws.AssetStore
import whitelabel.captal.platform.eventhandlers.management.{
  PlaybackExpiryHandler,
  ReplacedFileDeletionHandler,
  SurveyAuthoringPersistenceHandler,
  VideoPersistenceHandler
}
import whitelabel.captal.platform.eventhandlers.{EventLogHandler, TransactionalEventHandler}
import whitelabel.captal.platform.repositories.{
  AdvertiserRepositoryQuill,
  LocationRepositoryQuill,
  PlaybackRepositoryQuill,
  VideoAuthoringRepositoryQuill
}
import whitelabel.captal.platform.schema.QuillSqlite
import whitelabel.captal.platform.traces.Traces
import whitelabel.captal.platform.traces.traceSchemas.given
import zio.*
import zio.interop.catz.*
import zio.schema.Schema

/** The videos' commands as flows, composed once: each through the chain that writes the videos and
  * their files — the URL a file is fetched from is the store's — then a registration's survey and
  * questions, then the log under the operator a call publishes, in one transaction.
  */
object VideoFlows:
  type RegisterVideo = Flow.Aux[Task, RegisterVideoCommand, RegisteredVideo]
  type ConfirmVideoFile = Flow.Aux[Task, ConfirmVideoFileCommand, FileConfirmation]
  type StartFileReplacement = Flow.Aux[Task, StartFileReplacementCommand, AwaitedFile]
  type UpdateVideo = Flow.Aux[Task, UpdateVideoCommand, VideoCorrection]
  type RetireVideo = Flow.Aux[Task, RetireVideoCommand, VideosInRotation]
  type ReinstateVideo = Flow.Aux[Task, ReinstateVideoCommand, VideosInRotation]
  type CollectReplacedFiles = Flow.Aux[Task, CollectReplacedFilesCommand, Int]
  type ExpirePlayback = Flow.Aux[Task, ExpirePlaybackCommand, Boolean]

  /** The background jobs': the files nobody plays any more, and the playbacks their pages never
    * ended.
    */
  type Upkeep = CollectReplacedFiles & ExpirePlayback
  type All =
    RegisterVideo & ConfirmVideoFile & StartFileReplacement & UpdateVideo & RetireVideo &
      ReinstateVideo & Upkeep

  private def written(
      quill: QuillSqlite,
      operators: OperatorContext,
      store: AssetStore,
      traces: Traces) = TransactionalEventHandler(
    traces
      .dbEvents("VideoPersistence")(VideoPersistenceHandler(store))
      .andThen(traces.dbEvents("SurveyAuthoringPersistence")(SurveyAuthoringPersistenceHandler()))
      .andThen(traces.dbEvents("EventLog")(EventLogHandler.forOperator(operators))),
    quill
  )

  def registerVideo(
      quill: QuillSqlite,
      operators: OperatorContext,
      store: AssetStore,
      traces: Traces): RegisterVideo = traces(
    RegisterVideoHandler[Task](LocationRepositoryQuill(quill), AdvertiserRepositoryQuill(quill)),
    written(quill, operators, store, traces))

  /** A command on an existing video, through the same chain. */
  private def videoFlow[C: Schema, R](
      quill: QuillSqlite,
      operators: OperatorContext,
      store: AssetStore,
      traces: Traces)(
      handler: VideoAuthoringRepository[Task] => Handler.Aux[Task, C, R]): Flow.Aux[Task, C, R] =
    traces(
      handler(VideoAuthoringRepositoryQuill(quill, store)),
      written(quill, operators, store, traces))

  def confirmVideoFile(
      quill: QuillSqlite,
      operators: OperatorContext,
      store: AssetStore,
      traces: Traces): ConfirmVideoFile =
    videoFlow(quill, operators, store, traces)(ConfirmVideoFileHandler[Task](_))

  def startFileReplacement(
      quill: QuillSqlite,
      operators: OperatorContext,
      store: AssetStore,
      traces: Traces): StartFileReplacement =
    videoFlow(quill, operators, store, traces)(StartFileReplacementHandler[Task](_))

  def updateVideo(
      quill: QuillSqlite,
      operators: OperatorContext,
      store: AssetStore,
      traces: Traces): UpdateVideo =
    videoFlow(quill, operators, store, traces)(UpdateVideoHandler[Task](_))

  def retireVideo(
      quill: QuillSqlite,
      operators: OperatorContext,
      store: AssetStore,
      traces: Traces): RetireVideo =
    videoFlow(quill, operators, store, traces)(RetireVideoHandler[Task](_))

  def reinstateVideo(
      quill: QuillSqlite,
      operators: OperatorContext,
      store: AssetStore,
      traces: Traces): ReinstateVideo =
    videoFlow(quill, operators, store, traces)(ReinstateVideoHandler[Task](_))

  /** A pass deleting the files nobody plays: marked deleted in the transaction, their objects gone
    * after the commit.
    */
  def collectReplacedFiles(
      quill: QuillSqlite,
      operators: OperatorContext,
      store: AssetStore,
      traces: Traces): CollectReplacedFiles = traces(
    CollectReplacedFilesHandler[Task](VideoAuthoringRepositoryQuill(quill, store)),
    TransactionalEventHandler(
      traces
        .dbEvents("VideoPersistence")(VideoPersistenceHandler(store))
        .andThen(traces.dbEvents("EventLog")(EventLogHandler.forOperator(operators))),
      quill
    ).andThen(traces.events("ReplacedFileDeletion")(ReplacedFileDeletionHandler(quill, store)))
  )

  def expirePlayback(
      quill: QuillSqlite,
      operators: OperatorContext,
      traces: Traces): ExpirePlayback = traces(
    ExpirePlaybackHandler[Task](PlaybackRepositoryQuill(quill)),
    TransactionalEventHandler(
      traces
        .dbEvents("PlaybackExpiry")(PlaybackExpiryHandler())
        .andThen(traces.dbEvents("EventLog")(EventLogHandler.forOperator(operators))),
      quill)
  )

  private type Needs = QuillSqlite & OperatorContext & AssetStore & Traces

  val registerVideoLayer: ZLayer[Needs, Nothing, RegisterVideo] = ZLayer.fromFunction(registerVideo)

  val confirmVideoFileLayer: ZLayer[Needs, Nothing, ConfirmVideoFile] = ZLayer.fromFunction(
    confirmVideoFile)

  val startFileReplacementLayer: ZLayer[Needs, Nothing, StartFileReplacement] = ZLayer.fromFunction(
    startFileReplacement)

  val updateVideoLayer: ZLayer[Needs, Nothing, UpdateVideo] = ZLayer.fromFunction(updateVideo)

  val retireVideoLayer: ZLayer[Needs, Nothing, RetireVideo] = ZLayer.fromFunction(retireVideo)

  val reinstateVideoLayer: ZLayer[Needs, Nothing, ReinstateVideo] = ZLayer.fromFunction(
    reinstateVideo)

  val collectReplacedFilesLayer: ZLayer[Needs, Nothing, CollectReplacedFiles] = ZLayer.fromFunction(
    collectReplacedFiles)

  val expirePlaybackLayer: ZLayer[QuillSqlite & OperatorContext & Traces, Nothing, ExpirePlayback] =
    ZLayer.fromFunction(expirePlayback)

  /** Every one, for a caller that builds its environment by hand. */
  def environment(
      quill: QuillSqlite,
      operators: OperatorContext,
      store: AssetStore,
      traces: Traces): ZEnvironment[All] = ZEnvironment
    .empty
    .add[RegisterVideo](registerVideo(quill, operators, store, traces))
    .add[ConfirmVideoFile](confirmVideoFile(quill, operators, store, traces))
    .add[StartFileReplacement](startFileReplacement(quill, operators, store, traces))
    .add[UpdateVideo](updateVideo(quill, operators, store, traces))
    .add[RetireVideo](retireVideo(quill, operators, store, traces))
    .add[ReinstateVideo](reinstateVideo(quill, operators, store, traces))
    .add[CollectReplacedFiles](collectReplacedFiles(quill, operators, store, traces))
    .add[ExpirePlayback](expirePlayback(quill, operators, traces))
end VideoFlows
