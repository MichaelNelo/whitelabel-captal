package whitelabel.captal.platform.operations

import java.util.UUID

import whitelabel.captal.core.application.Flow
import whitelabel.captal.core.operation.Operation
import whitelabel.captal.platform.locks.{Acquired, DistributedLock, LockUnavailable}
import zio.*
import zio.interop.catz.*

/** The lock that keeps the access points to one change at a time: held around every flow whose
  * command may take one — a deploy's or a resume's start, an access point registered or moved —
  * from the command reading that nobody has taken it to the commit writing that its location has.
  * Without it two locations configured with one access point could both read it free.
  *
  * One for every access point: the changes that take them are an operator's, few and short, and one
  * lock needs no order to be taken in. Taken or refused at once, never waited for:
  * [[AccessPointsBusy]] while another change holds it.
  */
object AccessPointLock:
  val Resource = "captal:access-points"

  /** Long enough for a command's reads and its commit through a slow moment, short enough that a
    * backoffice that died with it frees the access points soon after.
    */
  val Ttl: Duration = 30.seconds

  /** `flow`, held by the lock whenever `takes` says its command may take an access point. */
  def holding[C, R](locks: DistributedLock, takes: C => Boolean)(
      flow: Flow.Aux[Task, C, R]): Flow.Aux[Task, C, R] = flow.holding(
    command => ZIO.when(takes(command))(acquire(locks)),
    token => ZIO.foreachDiscard(token)(locks.release(Resource, _)))

  /** Whether a start of `operation` takes its location's access points. */
  def takes(operation: Operation): Boolean =
    operation match
      case Operation.Deploy | Operation.Resume =>
        true
      case Operation.Pause | Operation.Destroy(_) =>
        false

  /** Takes the lock under a token of its own, which is what lets it go. */
  private def acquire(locks: DistributedLock): Task[String] = ZIO
    .succeed(UUID.randomUUID.toString)
    .flatMap: token =>
      locks
        .acquire(Resource, token, Ttl)
        .flatMap:
          case Acquired.Held(_) =>
            ZIO.succeed(token)
          case Acquired.HeldBy(_) =>
            ZIO.fail(AccessPointsBusy())
          case Acquired.Unanswered =>
            ZIO.fail(LockUnavailable(Resource))
end AccessPointLock

/** Another change was taking access points when this one would have: nothing was read or written.
  */
final case class AccessPointsBusy()
    extends Exception("Another change is taking access points: try again once it is done")
