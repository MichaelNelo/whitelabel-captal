package whitelabel.captal.mcp.flows

import whitelabel.captal.core.application.commands.Handler
import whitelabel.captal.core.application.commands.management.{
  CreateLocationCommand,
  CreateLocationHandler,
  RegisterAccessPointCommand,
  RegisterAccessPointHandler,
  RemoveAccessPointCommand,
  RemoveAccessPointHandler,
  RemoveControllerCommand,
  RemoveControllerHandler,
  RequireFingerprintCommand,
  RequireFingerprintHandler,
  UpdateAccessPointCommand,
  UpdateAccessPointHandler,
  UpdateControllerCommand,
  UpdateControllerHandler
}
import whitelabel.captal.core.application.Flow
import whitelabel.captal.core.application.queries.management.DispatchQuery
import whitelabel.captal.core.device.Mac
import whitelabel.captal.core.infrastructure.{AccessPointRepository, LocationRepository}
import whitelabel.captal.core.location.{AccessPoint, Controller, Location, State}
import whitelabel.captal.mcp.aws.DispatchRules
import whitelabel.captal.platform.OperatorContext
import whitelabel.captal.platform.eventhandlers.management.LocationPersistenceHandler
import whitelabel.captal.platform.eventhandlers.{EventLogHandler, TransactionalEventHandler}
import whitelabel.captal.platform.locks.DistributedLock
import whitelabel.captal.platform.operations.AccessPointLock
import whitelabel.captal.platform.repositories.LocationRepositoryQuill
import whitelabel.captal.platform.schema.QuillSqlite
import whitelabel.captal.platform.traces.Traces
import whitelabel.captal.platform.traces.traceSchemas.given
import zio.*
import zio.interop.catz.*
import zio.schema.Schema

/** The location's commands as flows, composed once, as the API's are: each through the chain that
  * writes what it decided and logs it under the operator a call publishes ([[OperatorContext]]).
  */
object LocationFlows:
  type Create = Flow.Aux[Task, CreateLocationCommand, Location[State.Created.type]]
  type RequireFingerprint = Flow.Aux[Task, RequireFingerprintCommand, Unit]
  type RegisterAccessPoint = Flow.Aux[Task, RegisterAccessPointCommand, AccessPoint]
  type UpdateAccessPoint = Flow.Aux[Task, UpdateAccessPointCommand, AccessPoint]
  type RemoveAccessPoint = Flow.Aux[Task, RemoveAccessPointCommand, Unit]
  type UpdateController = Flow.Aux[Task, UpdateControllerCommand, Controller]
  type RemoveController = Flow.Aux[Task, RemoveControllerCommand, Unit]
  type All =
    Create & RequireFingerprint & RegisterAccessPoint & UpdateAccessPoint & RemoveAccessPoint &
      UpdateController & RemoveController

  type Repositories = LocationRepository[Task] & AccessPointRepository[Task]

  /** The command through the location's chain, its handler in the command's span. */
  private def chained[C: Schema, R](quill: QuillSqlite, operators: OperatorContext, traces: Traces)(
      handler: Repositories => Handler.Aux[Task, C, R]): Flow.Aux[Task, C, R] = Flow(
    traces.command(handler(LocationRepositoryQuill(quill))),
    TransactionalEventHandler(
      traces
        .dbEvents("LocationPersistence")(LocationPersistenceHandler())
        .andThen(traces.dbEvents("EventLog")(EventLogHandler.forOperator(operators))),
      quill
    )
  )

  /** [[chained]], in the flow's span. */
  private def flow[C: Schema, R](quill: QuillSqlite, operators: OperatorContext, traces: Traces)(
      handler: Repositories => Handler.Aux[Task, C, R]): Flow.Aux[Task, C, R] = traces.flow(
    chained(quill, operators, traces)(handler))

  private def creating(quill: QuillSqlite, operators: OperatorContext, traces: Traces) =
    flow(quill, operators, traces)(CreateLocationHandler[Task](_))

  private def requiring(quill: QuillSqlite, operators: OperatorContext, traces: Traces) =
    flow(quill, operators, traces)(RequireFingerprintHandler[Task](_))

  val create: ZLayer[QuillSqlite & OperatorContext & Traces, Nothing, Create] = ZLayer.fromFunction(
    creating)

  val requireFingerprint
      : ZLayer[QuillSqlite & OperatorContext & Traces, Nothing, RequireFingerprint] = ZLayer
    .fromFunction(requiring)

  /** `flow`, and once it committed, the dispatch rules of the MACs the command touched written
    * again — inside the flow's span: where a MAC's guests go depends on the access points its
    * locations have.
    */
  private def dispatching[C: Schema, R](dispatch: DispatchRules, traces: Traces)(
      macs: C => Set[Mac])(flow: Flow.Aux[Task, C, R]): Flow.Aux[Task, C, R] = traces.flow(
    new Flow[Task, C]:
      type Result = R
      def execute(command: C): Task[R] = flow
        .execute(command)
        .tap(_ => dispatch.write(DispatchQuery.Of(macs(command)))))

  /** Under [[AccessPointLock]]: a deployed location takes an access point registered or moved to it
    * at once.
    */
  private def register(
      quill: QuillSqlite,
      operators: OperatorContext,
      dispatch: DispatchRules,
      locks: DistributedLock,
      traces: Traces) =
    dispatching(dispatch, traces)((c: RegisterAccessPointCommand) => Set(c.mac))(
      AccessPointLock.holding(locks, (_: RegisterAccessPointCommand) => true)(
        chained(quill, operators, traces)(repositories =>
          RegisterAccessPointHandler[Task](
            repositories,
            repositories,
            LocationRepositoryQuill.controllers(quill)))))

  private def update(
      quill: QuillSqlite,
      operators: OperatorContext,
      dispatch: DispatchRules,
      locks: DistributedLock,
      traces: Traces) =
    dispatching(dispatch, traces)((c: UpdateAccessPointCommand) => Set(c.mac) ++ c.newMac)(
      AccessPointLock.holding(locks, (_: UpdateAccessPointCommand) => true)(
        chained(quill, operators, traces)(repositories =>
          UpdateAccessPointHandler[Task](
            repositories,
            repositories,
            LocationRepositoryQuill.controllers(quill)))))

  /** Where a controller is, or its token, decides no access point's dispatch: no rule is written.
    */
  private def changeController(quill: QuillSqlite, operators: OperatorContext, traces: Traces) =
    flow(quill, operators, traces)(_ =>
      UpdateControllerHandler[Task](LocationRepositoryQuill.controllers(quill)))

  private def retireController(quill: QuillSqlite, operators: OperatorContext, traces: Traces) =
    flow(quill, operators, traces)(_ =>
      RemoveControllerHandler[Task](LocationRepositoryQuill.controllers(quill)))

  private def remove(
      quill: QuillSqlite,
      operators: OperatorContext,
      dispatch: DispatchRules,
      traces: Traces) =
    dispatching(dispatch, traces)((c: RemoveAccessPointCommand) => Set(c.mac))(
      chained(quill, operators, traces)(repositories =>
        RemoveAccessPointHandler[Task](repositories, repositories)))

  val registerAccessPoint: ZLayer[
    QuillSqlite & OperatorContext & DispatchRules & DistributedLock & Traces,
    Nothing,
    RegisterAccessPoint] = ZLayer.fromFunction(register)

  val updateAccessPoint: ZLayer[
    QuillSqlite & OperatorContext & DispatchRules & DistributedLock & Traces,
    Nothing,
    UpdateAccessPoint] = ZLayer.fromFunction(update)

  val removeAccessPoint
      : ZLayer[QuillSqlite & OperatorContext & DispatchRules & Traces, Nothing, RemoveAccessPoint] =
    ZLayer.fromFunction(remove)

  val updateController: ZLayer[QuillSqlite & OperatorContext & Traces, Nothing, UpdateController] =
    ZLayer.fromFunction(changeController)

  val removeController: ZLayer[QuillSqlite & OperatorContext & Traces, Nothing, RemoveController] =
    ZLayer.fromFunction(retireController)

  /** Every one, for a caller that builds its environment by hand — a test that runs the tools
    * without `Main`'s layers — writing the dispatch rules through `dispatch`, none by default.
    * Added one by one, so each is found by its own type.
    */
  def environment(
      quill: QuillSqlite,
      operators: OperatorContext,
      locks: DistributedLock,
      traces: Traces,
      dispatch: DispatchRules = DispatchRules.off): ZEnvironment[All] = ZEnvironment
    .empty
    .add[Create](creating(quill, operators, traces))
    .add[RequireFingerprint](requiring(quill, operators, traces))
    .add[RegisterAccessPoint](register(quill, operators, dispatch, locks, traces))
    .add[UpdateAccessPoint](update(quill, operators, dispatch, locks, traces))
    .add[RemoveAccessPoint](remove(quill, operators, dispatch, traces))
    .add[UpdateController](changeController(quill, operators, traces))
    .add[RemoveController](retireController(quill, operators, traces))
end LocationFlows
