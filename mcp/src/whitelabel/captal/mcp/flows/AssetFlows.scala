package whitelabel.captal.mcp.flows

import whitelabel.captal.core.application.Flow
import whitelabel.captal.core.application.commands.management.{
  ChangeIconCommand,
  ChangeIconHandler,
  ChangeStylesCommand,
  ChangeStylesHandler
}
import whitelabel.captal.platform.OperatorContext
import whitelabel.captal.platform.aws.AssetStore
import whitelabel.captal.platform.eventhandlers.management.AssetPublishingHandler
import whitelabel.captal.platform.eventhandlers.{EventLogHandler, TransactionalEventHandler}
import whitelabel.captal.platform.repositories.LocationRepositoryQuill
import whitelabel.captal.platform.schema.QuillSqlite
import whitelabel.captal.platform.traces.Traces
import whitelabel.captal.platform.traces.traceSchemas.given
import zio.*
import zio.interop.catz.*

/** A location's stylesheet and icon as flows, composed once: each logged under the operator a call
  * publishes, then, after the commit, published to the assets bucket and the edge invalidated.
  */
object AssetFlows:
  type ChangeStyles = Flow.Aux[Task, ChangeStylesCommand, Unit]
  type ChangeIcon = Flow.Aux[Task, ChangeIconCommand, Unit]
  type All = ChangeStyles & ChangeIcon

  private def published(
      quill: QuillSqlite,
      operators: OperatorContext,
      store: AssetStore,
      traces: Traces) = TransactionalEventHandler(
    traces.dbEvents("EventLog")(EventLogHandler.forOperator(operators)),
    quill).andThen(traces.events("AssetPublishing")(AssetPublishingHandler(store)))

  def changeStyles(
      quill: QuillSqlite,
      operators: OperatorContext,
      store: AssetStore,
      traces: Traces): ChangeStyles = traces(
    ChangeStylesHandler[Task](LocationRepositoryQuill(quill)),
    published(quill, operators, store, traces))

  def changeIcon(
      quill: QuillSqlite,
      operators: OperatorContext,
      store: AssetStore,
      traces: Traces): ChangeIcon = traces(
    ChangeIconHandler[Task](LocationRepositoryQuill(quill)),
    published(quill, operators, store, traces))

  private type Needs = QuillSqlite & OperatorContext & AssetStore & Traces

  val changeStylesLayer: ZLayer[Needs, Nothing, ChangeStyles] = ZLayer.fromFunction(changeStyles)

  val changeIconLayer: ZLayer[Needs, Nothing, ChangeIcon] = ZLayer.fromFunction(changeIcon)

  /** Both, for a caller that builds its environment by hand. */
  def environment(
      quill: QuillSqlite,
      operators: OperatorContext,
      store: AssetStore,
      traces: Traces): ZEnvironment[All] = ZEnvironment
    .empty
    .add[ChangeStyles](changeStyles(quill, operators, store, traces))
    .add[ChangeIcon](changeIcon(quill, operators, store, traces))
end AssetFlows
