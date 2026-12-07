package whitelabel.captal.mcp.flows

import whitelabel.captal.core.application.Flow
import whitelabel.captal.core.application.commands.management.{
  CompleteOperationCommand,
  CompleteOperationHandler,
  StartOperationCommand,
  StartOperationHandler
}
import whitelabel.captal.platform.OperatorContext
import whitelabel.captal.platform.eventhandlers.management.{
  LocationPersistenceHandler,
  RunPersistenceHandler
}
import whitelabel.captal.platform.eventhandlers.{EventLogHandler, TransactionalEventHandler}
import whitelabel.captal.platform.locks.DistributedLock
import whitelabel.captal.platform.operations.{
  AccessPointLock,
  AccessPointTaking,
  OperationLock,
  OperationQueue,
  OperationQueueHandler
}
import whitelabel.captal.platform.repositories.{
  LocationRepositoryQuill,
  RunRepositoryQuill,
  TermsRepositoryQuill
}
import whitelabel.captal.platform.schema.QuillSqlite
import whitelabel.captal.platform.traces.Traces
import whitelabel.captal.platform.traces.traceSchemas.given
import zio.*
import zio.interop.catz.*

/** A location's operations as flows, composed once: one starts a run, the other ends it.
  *
  * A deploy's or a resume's start runs under [[AccessPointLock]], from the command reading its
  * access points free to the commit. Starting takes the location's lock in Redis for the run, then
  * writes the run — and, for a deploy or a resume, the access points it takes
  * ([[AccessPointTaking]]) — in one transaction and queues it for [[OperationRunner]] — data only,
  * so no handler here runs a flow — keeping the lock for the runner; a start that fails lets it go.
  * Ending writes the location's new state and closes the run in one transaction; the runner lets
  * the lock go after it.
  */
object OperationFlows:
  type Start = Flow.Aux[Task, StartOperationCommand, Unit]
  type Complete = Flow.Aux[Task, CompleteOperationCommand, Unit]

  def start(
      quill: QuillSqlite,
      operators: OperatorContext,
      queue: OperationQueue,
      locks: DistributedLock,
      traces: Traces): Start =
    val locations = LocationRepositoryQuill(quill)
    AccessPointLock.holding(
      locks,
      (command: StartOperationCommand) => AccessPointLock.takes(command.operation))(
      traces(
        StartOperationHandler[Task](
          locations,
          locations,
          RunRepositoryQuill(quill, locks),
          TermsRepositoryQuill(quill)),
        OperationLock.taking(locks)(
          TransactionalEventHandler(
            traces
              .dbEvents("RunPersistence")(RunPersistenceHandler())
              .andThen(traces.dbEvents("AccessPointTaking")(AccessPointTaking.handler()))
              .andThen(traces.dbEvents("EventLog")(EventLogHandler.forOperator(operators))),
            quill
          ).andThen(traces.events("OperationQueue")(OperationQueueHandler(queue))))
      ))
  end start

  def complete(
      quill: QuillSqlite,
      operators: OperatorContext,
      locks: DistributedLock,
      traces: Traces): Complete = traces(
    CompleteOperationHandler[Task](RunRepositoryQuill(quill, locks)),
    TransactionalEventHandler(
      traces
        .dbEvents("LocationPersistence")(LocationPersistenceHandler())
        .andThen(traces.dbEvents("RunPersistence")(RunPersistenceHandler()))
        .andThen(traces.dbEvents("AccessPointTaking")(AccessPointTaking.handler()))
        .andThen(traces.dbEvents("EventLog")(EventLogHandler.forOperator(operators))),
      quill
    )
  )

  val startLayer: ZLayer[
    QuillSqlite & OperatorContext & OperationQueue & DistributedLock & Traces,
    Nothing,
    Start] = ZLayer.fromFunction(start)

  val completeLayer
      : ZLayer[QuillSqlite & OperatorContext & DistributedLock & Traces, Nothing, Complete] = ZLayer
    .fromFunction(complete)
end OperationFlows
