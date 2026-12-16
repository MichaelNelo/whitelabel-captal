package whitelabel.captal.platform.schema

import com.typesafe.config.ConfigFactory
import db.migration.V20261207055706__add_playbacks_current_file_check
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.migration.JavaMigration
import whitelabel.captal.platform.locks.{Acquired, DistributedLock, Redlock}
import zio.*

object Migrate extends ZIOAppDefault:

  /** The API's own history table, and Flyway's default. */
  val ApiHistoryTable: String = "flyway_schema_history"

  /** Where a set of migrations comes from. */
  enum Source:
    /** A classpath location, whose scripts and classes Flyway finds by listing it, as on a JVM. */
    case Classpath(location: String)

    /** A directory of scripts, with the migrations that are classes given by instance: a native
      * image has no classpath to list, and a directory holds no class.
      */
    case Directory(path: String, classes: List[JavaMigration])

  /** The migrations under `db.migration` that are classes, which a [[Source.Directory]] is given.
    * Flyway does not notice one missing here when it is the newest: an applied migration newer than
    * every local one reads as from the future, which it ignores, and one not applied yet is never
    * run. `MigrationSourceSuite` compares this with the classes there instead, so that one added
    * there and not here fails a test.
    */
  def classes: List[JavaMigration] = List(V20261207055706__add_playbacks_current_file_check())

  /** [[migrateFrom]] a classpath location. */
  def migrateTo(url: String, location: String, historyTable: String): Task[Int] = migrateFrom(
    url,
    Source.Classpath(location),
    historyTable)

  /** Runs one set of migrations against one history table. Takes [[Lock]] itself, so callers must
    * not. The API's history is first brought to the dated versions ([[MigrationHistory]]), under
    * the lock, so that no migrator reads it before it is.
    */
  def migrateFrom(url: String, source: Source, historyTable: String): Task[Int] = ZIO.scoped:
    for
      locks     <- Redlock.layer.build.map(_.get)
      _         <- Lock.hold(locks)
      converted <-
        if historyTable == ApiHistoryTable then
          MigrationHistory.convert(url, historyTable)
        else
          ZIO.succeed(0)
      _ <-
        ZIO.when(converted > 0)(
          ZIO.logInfo(s"Migrations' history brought to the dated versions: $converted rows"))
      executed <- ZIO.attemptBlocking(
        flyway(url, source, historyTable).migrate().migrationsExecuted)
    yield executed

  /** Flyway over `url` with `source`'s migrations, on its defaults but for these four, which every
    * history here was written with.
    */
  private def flyway(url: String, source: Source, historyTable: String): Flyway =
    val configuration = Flyway
      .configure()
      .dataSource(RqliteDataSource.create(url))
      .table(historyTable)
      .group(false)
      .mixed(true)
      .baselineOnMigrate(true)
      .baselineVersion("0")
    source match
      case Source.Classpath(location) =>
        configuration.locations(location).load()
      case Source.Directory(path, classes) =>
        configuration.locations(s"filesystem:$path").javaMigrations(classes*).load()

  /** The API's migrations: from the classpath, or from the directory `MIGRATIONS_DIR` names, where
    * a native image's container copies its scripts, with [[classes]].
    */
  private val apiSource: UIO[Source] = System
    .env("MIGRATIONS_DIR")
    .orDie
    .map(
      _.map(_.trim)
        .filter(_.nonEmpty)
        .fold(Source.Classpath("db/migration"))(Source.Directory(_, classes)))

  /** A mutex across every process that might migrate at the same time — the backoffice and every
    * location's API — in Redis, at `REDIS_LOCK_ADDRESSES`. Must stay reachable only through
    * [[migrateTo]]: holding it around anything but a migration blocks migrations.
    *
    * It lasts as long as its holder keeps extending it, so a migrator that dies frees it within
    * [[Ttl]]. One that died mid-migration leaves its schema half applied, which Flyway refuses to
    * migrate past until it is repaired: the next migrator fails on that, rather than on a lock
    * nobody would ever let go.
    */
  private object Lock:

    private val Resource = "captal:migrations"

    private val Ttl = 30.seconds

    private val PollInterval = 2.seconds

    private val Timeout = 10.minutes

    /** Takes the lock for this process, waiting while another migrator holds it, and keeps it for
      * as long as the scope is open. A lock that cannot be extended part way through is logged and
      * the migration goes on: Flyway is not stopped part way.
      */
    def hold(locks: DistributedLock): ZIO[Scope, Throwable, Unit] =
      val holder = holderId()

      def attempt: Task[Unit] = locks
        .acquire(Resource, holder, Ttl)
        .flatMap:
          case Acquired.Held(_) =>
            ZIO.logInfo(s"Migration lock taken by $holder")
          case Acquired.HeldBy(other) =>
            ZIO.logInfo(s"Waiting for the migration lock, held by $other") *>
              attempt.delay(PollInterval)
          case Acquired.Unanswered =>
            ZIO.logWarning("The migration lock's Redis instances did not answer; trying again") *>
              attempt.delay(PollInterval)

      for
        _ <-
          attempt.timeoutFail(
            new IllegalStateException(
              s"Could not take the migration lock within ${Timeout
                  .toMinutes} minutes: another migrator held it, or its Redis instances did not answer. Nothing has been changed here."))(
            Timeout)
        lease <- locks.keep(Resource, holder, Ttl)
        _     <- (
          lease.lost *>
            ZIO.logWarning(
              "The migration lock could not be extended while migrating: another migrator may start alongside this one")
        ).forkScoped
      yield ()
      end for
    end hold

    /** Lock holder id: hostname plus a random UUID, which the waiting migrators log. */
    private def holderId(): String =
      val host =
        try
          java.net.InetAddress.getLocalHost.getHostName
        catch
          case _: Throwable =>
            "unknown"
      val safe = host.filter(c => c.isLetterOrDigit || c == '-' || c == '.')
      s"${
          if safe.isEmpty then
            "unknown"
          else
            safe
        }-${java.util.UUID.randomUUID()}"
  end Lock

  override val run: ZIO[Any, Throwable, Unit] = ZIO
    .attempt:
      val config = ConfigFactory.load()
      config.getString("database.jdbcUrl")
    .flatMap: url =>
      for
        _        <- ZIO.logInfo("Running database migrations...")
        source   <- apiSource
        executed <- migrateFrom(url, source, ApiHistoryTable)
        _        <- ZIO.logInfo(s"Migrations complete: $executed executed")
      yield ()
end Migrate
