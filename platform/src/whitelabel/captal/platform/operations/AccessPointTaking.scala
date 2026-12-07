package whitelabel.captal.platform.operations

import io.getquill.*
import whitelabel.captal.core.application.Event
import whitelabel.captal.core.location.LocationId
import whitelabel.captal.core.operation.{Event as OperationEvent, RunId}
import whitelabel.captal.platform.eventhandlers.DbEventHandler
import whitelabel.captal.platform.{ActiveAccessPointRow, LocationAccessPointRow}
import whitelabel.captal.platform.schema.given
import whitelabel.captal.platform.schema.{ActiveAccessPoints, QuillSqlite}
import zio.*

/** The access points a deploy or a resume takes as it starts, in `active_access_points`: every one
  * its location is configured with, `deploying`, written in the transaction that writes the run.
  * That nobody else has taken them is the start command's to read, under [[AccessPointLock]], which
  * keeps every other change that takes access points out until this one has committed.
  *
  * The run ends them: failed, its `deploying` rows are deleted here; succeeded, the location's
  * transition holds them
  * ([[whitelabel.captal.platform.eventhandlers.management.LocationPersistenceHandler]]). A run that
  * stops part way keeps them until it is finished, or the location destroyed.
  */
object AccessPointTaking:
  def handler(): DbEventHandler[Event] = DbEventHandler.cases[Event]:
    case Event.Operation(started: OperationEvent.OperationStarted)
        if AccessPointLock.takes(started.operation) =>
      take(_, started.location, started.run, started.occurredAt.toString)
    case Event.Operation(OperationEvent.OperationFailed(failed, _, _, _, _)) =>
      (quill: QuillSqlite) =>
        import quill.*
        run(
          query[ActiveAccessPointRow]
            .filter(row =>
              row.runId == lift(failed.asString) && row.state == lift(ActiveAccessPoints.Deploying))
            .delete).unit

  /** The location's own rows go first: a run left unfinished had written them. */
  private def take(quill: QuillSqlite, location: LocationId, by: RunId, at: String): Task[Unit] =
    import quill.*
    val id = location.asString
    for
      _          <- run(query[ActiveAccessPointRow].filter(_.locationId == lift(id)).delete)
      configured <- run(
        query[LocationAccessPointRow].filter(_.locationId == lift(id)).map(_.accessPointId))
      taken = configured.map(point =>
        ActiveAccessPointRow(point, id, ActiveAccessPoints.Deploying, by.asString, at))
      _ <-
        ZIO.unless(taken.isEmpty)(
          run(liftQuery(taken).foreach(row => query[ActiveAccessPointRow].insertValue(row))))
    yield ()
end AccessPointTaking
