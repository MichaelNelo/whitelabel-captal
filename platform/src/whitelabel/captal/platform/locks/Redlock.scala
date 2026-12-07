package whitelabel.captal.platform.locks

import zio.*
import zio.redis.{CodecSupplier, Input, Output, Redis, RedisConfig, Update}

/** A lock on a resource for a while: held by whoever took it with their `token` until they release
  * it, or until its time runs out if they stop extending it. The time is what frees a holder that
  * died; it is also what a holder that froze longer than it loses.
  */
trait DistributedLock:
  /** Takes `resource` for `token` for `ttl`. */
  def acquire(resource: String, token: String, ttl: Duration): UIO[Acquired]

  /** Holds `resource` for `ttl` more, if `token` still held it: for how long it is sure to be held
    * from the moment this answered, or none once it is lost.
    */
  def extend(resource: String, token: String, ttl: Duration): UIO[Option[Duration]]

  /** Lets `resource` go, if `token` holds it: a lock someone else took since is left alone. */
  def release(resource: String, token: String): UIO[Unit]

  /** The token `resource` is held under, if it is held; fails when too few instances answered to
    * tell.
    */
  def holder(resource: String): IO[LockUnavailable, Option[String]]

  /** Keeps `resource`, already taken under `token`, for as long as the scope is open: extended
    * every third of `ttl`, and let go when the scope closes. Fails when it is not `token`'s any
    * more; once an extension fails, the lease's `lost` completes.
    */
  final def keep(resource: String, token: String, ttl: Duration): ZIO[Scope, LockLost, Lease] =
    for
      _ <-
        ZIO.acquireRelease(extend(resource, token, ttl).someOrFail(LockLost(resource, token)))(_ =>
          release(resource, token))
      lost <- Promise.make[Nothing, Unit]
      _    <- (
        extend(resource, token, ttl).delay(ttl.dividedBy(3)).repeatWhile(_.isDefined) *>
          lost.succeed(())
      ).forkScoped
    yield Lease(lost.await)
end DistributedLock

/** A lock kept by [[DistributedLock.keep]]: `lost` completes once it could not be extended, and
  * another may hold it from then on.
  */
final case class Lease(lost: UIO[Unit])

/** `token` does not hold `resource`: it expired, or was never taken. */
final case class LockLost(resource: String, token: String)
    extends Exception(s"The lock on $resource is not $token's: it expired, or was never taken")

/** Too few of the lock's instances answered in time to take it or to tell who holds it. */
final case class LockUnavailable(resource: String)
    extends Exception(
      s"Not enough of the lock's Redis instances answered in time for $resource. Nothing was changed; try again in a moment.")

/** What taking a lock came to. */
enum Acquired:
  /** Taken, sure to be held for `validity` from the moment it answered. */
  case Held(validity: Duration)

  /** Held by whoever took it under `token`, which the instances answered as they refused it. */
  case HeldBy(token: String)

  /** Neither: too few instances answered in time to tell, or taking it took longer than it lasts.
    */
  case Unanswered

/** The lock as Redis describes Redlock, on independent Redis instances (`nodes`):
  *
  *   - taken with `SET resource token NX PX ttl GET` on every instance at once, each asked for a
  *     short time; held when a majority took it and some time is left of `ttl`, less what taking it
  *     took and a margin for the clocks' drift — and, when not, let go on all of them. With `GET`,
  *     an instance that refuses answers in the same command who holds it, so the holder cannot have
  *     let it go between the refusal and the question;
  *   - extended and released by scripts that act only while the instance holds this token, so a
  *     lock that expired and was taken by another is never extended or deleted by its old holder.
  *
  * With one instance, it is Redis's lock on a single instance. An instance that cannot be reached
  * is a vote not given: the lock can still be held through the others.
  */
object Redlock:
  /** How long one instance is given to answer: short against the locks' times, so that one that is
    * down costs little of a lock's validity.
    */
  private val NodeTimeout = 500.millis

  /** How long connecting to an instance may take, apart from its answer: a first connection is a
    * name to resolve and a socket to open, which can take longer than an answer. Only an instance
    * not yet connected costs it, on each call until it connects.
    */
  private val ConnectTimeout = 2.seconds

  /** Redis's margin for the clocks' drift: a hundredth of the time, and two milliseconds. */
  private def drift(ttl: Duration): Duration = Duration.fromMillis(ttl.toMillis / 100 + 2)

  private val ReleaseScript =
    """if redis.call("get", KEYS[1]) == ARGV[1] then return redis.call("del", KEYS[1]) else return 0 end"""

  private val ExtendScript =
    """if redis.call("get", KEYS[1]) == ARGV[1] then return redis.call("pexpire", KEYS[1], ARGV[2]) else return 0 end"""

  private given Input[String] = Input.StringInput
  private given Output[Long] = Output.LongOutput

  /** One Redis instance, connected the first time it is asked rather than at startup: one that is
    * down then is a vote not given, not a backoffice that does not start.
    */
  final class Node private[Redlock] (
      config: RedisConfig,
      connected: Ref.Synchronized[Option[Redis]],
      scope: Scope):
    /** Each attempt in a scope of its own, closed when it fails, so attempts at an instance that is
      * down leave nothing open behind them.
      *
      * Built interruptible, whoever asks: the connection's own fibers take the region they are
      * forked in, and the first ask can come from a lock's acquiring, which is uninterruptible — a
      * bracket's. Fibers forked there could never be interrupted, and the scope that closes them
      * would wait on them for good.
      */
    def client: Task[Redis] = connected.modifyZIO:
      case Some(redis) =>
        ZIO.succeed(redis -> Some(redis))
      case None =>
        for
          attempt <- scope.fork
          redis   <- ZIO
            .interruptible(
              (ZLayer.succeed(CodecSupplier.utf8) ++ ZLayer.succeed(config) >>> Redis.singleNode)
                .build
                .provideEnvironment(ZEnvironment(attempt)))
            .map(_.get[Redis])
            .timeoutFail(
              new java.util.concurrent.TimeoutException(s"no connection within $ConnectTimeout"))(
              ConnectTimeout)
            .onExit(exit => ZIO.when(exit.isFailure)(attempt.close(exit)))
        yield redis -> Some(redis)

    /** `ask` of this instance, within [[NodeTimeout]] once connected; none when it did not answer
      * in time.
      */
    def within[A](ask: Redis => Task[A]): UIO[Option[A]] = client
      .flatMap(ask(_).timeout(NodeTimeout))
      .catchAll(error =>
        ZIO
          .logWarning(s"Lock instance ${config.host}:${config.port}: ${error.getMessage}")
          .as(None))
  end Node

  def apply(nodes: List[Node]): DistributedLock =
    val quorum = nodes.size / 2 + 1
    new DistributedLock:
      def acquire(resource: String, token: String, ttl: Duration): UIO[Acquired] =
        for
          started <- Clock.nanoTime
          // Each instance's answer: none when it set the key, which is a vote; otherwise the token
          // it holds the key under.
          answered <- ZIO
            .foreachPar(nodes)(_.within(_.setGet(resource, token, Some(ttl), Some(Update.SetNew))))
            .map(_.flatten)
          left     <- validity(started, ttl)
          acquired <-
            if answered.count(_.isEmpty) >= quorum && left.isPositive then
              ZIO.succeed(Acquired.Held(left))
            else
              release(resource, token).as(
                answered.flatten.groupBy(identity).maxByOption(_._2.size) match
                  case Some((holder, _)) if answered.size >= quorum =>
                    Acquired.HeldBy(holder)
                  case _ =>
                    Acquired.Unanswered)
        yield acquired

      def extend(resource: String, token: String, ttl: Duration): UIO[Option[Duration]] =
        for
          started  <- Clock.nanoTime
          extended <-
            ZIO.foreachPar(nodes)(
              _.within(
                _.eval(ExtendScript, Chunk(resource), Chunk(token, ttl.toMillis.toString))
                  .returning[Long]))
          left <- validity(started, ttl)
        yield Option.when(extended.count(_.contains(1L)) >= quorum && left.isPositive)(left)

      def release(resource: String, token: String): UIO[Unit] =
        ZIO.foreachParDiscard(nodes)(
          _.within(_.eval(ReleaseScript, Chunk(resource), Chunk(token)).returning[Long]))

      /** The token a majority of the instances hold `resource` under: one only some of them hold,
        * left by a take that did not get a majority, holds nothing.
        */
      def holder(resource: String): IO[LockUnavailable, Option[String]] = ZIO
        .foreachPar(nodes)(_.within(_.get(resource).returning[String]))
        .map(_.flatten)
        .flatMap: answered =>
          if answered.size < quorum then
            ZIO.fail(LockUnavailable(resource))
          else
            ZIO.succeed(
              answered
                .flatten
                .groupBy(identity)
                .collectFirst:
                  case (token, held) if held.size >= quorum =>
                    token)

      /** What is left of `ttl` asked at `started`, less the time since and the clocks' drift. */
      private def validity(started: Long, ttl: Duration): UIO[Duration] = Clock
        .nanoTime
        .map(ended => ttl.minus(Duration.fromNanos(ended - started)).minus(drift(ttl)))
    end new
  end apply

  /** The instances at `REDIS_LOCK_ADDRESSES`, `host:port` separated by commas. Required: the
    * migrations take their lock here, and so does every operation on a location, so a process with
    * none configured does not start rather than run unguarded.
    */
  val layer: ZLayer[Any, IllegalStateException, DistributedLock] = ZLayer.scoped:
    for
      addresses <- System
        .env("REDIS_LOCK_ADDRESSES")
        .orDie
        .map(_.toList.flatMap(_.split(',').toList).map(_.trim).filter(_.nonEmpty))
      _ <-
        ZIO.when(addresses.isEmpty)(
          ZIO.fail(
            new IllegalStateException(
              "REDIS_LOCK_ADDRESSES is unset: the migrations and every operation on a location take their lock in Redis, at these `host:port` addresses, comma separated")))
      scope <- ZIO.scope
      nodes <-
        ZIO.foreach(addresses): address =>
          val (host, port) =
            address.split(':') match
              case Array(host, port) =>
                (host, port.toInt)
              case _ =>
                (address, 6379)
          Ref.Synchronized.make(Option.empty[Redis]).map(Node(RedisConfig(host, port), _, scope))
    yield apply(nodes)
end Redlock
