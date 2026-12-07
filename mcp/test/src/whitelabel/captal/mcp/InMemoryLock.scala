package whitelabel.captal.mcp

import whitelabel.captal.platform.locks.{Acquired, DistributedLock, LockUnavailable}
import zio.*

/** A lock in memory, for the specs that run the tools without a Redis of their own: each resource
  * held by one token at a time until it lets it go. Its time-to-live is not counted, since no spec
  * here waits for one to run out, and a Redis client would bring its own clock into specs that run
  * on ZIO Test's.
  */
final class InMemoryLock private (held: Ref[Map[String, String]]) extends DistributedLock:
  def acquire(resource: String, token: String, ttl: Duration): UIO[Acquired] = held.modify: taken =>
    taken.get(resource) match
      case Some(holder) if holder != token =>
        (Acquired.HeldBy(holder), taken)
      case _ =>
        (Acquired.Held(ttl), taken.updated(resource, token))

  def extend(resource: String, token: String, ttl: Duration): UIO[Option[Duration]] = held
    .get
    .map(_.get(resource).filter(_ == token).map(_ => ttl))

  def release(resource: String, token: String): UIO[Unit] = held.update: taken =>
    if taken.get(resource).contains(token) then
      taken - resource
    else
      taken

  def holder(resource: String): IO[LockUnavailable, Option[String]] = held.get.map(_.get(resource))
end InMemoryLock

object InMemoryLock:
  val make: UIO[DistributedLock] = Ref.make(Map.empty[String, String]).map(InMemoryLock(_))
