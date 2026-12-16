package whitelabel.captal.api.suites

import java.net.JarURLConnection
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import com.typesafe.config.ConfigFactory
import whitelabel.captal.platform.schema.Migrate
import zio.test.*
import zio.{Scope, ZIO}

/** The migrations as a native image runs them, a directory of scripts with [[Migrate.classes]], are
  * the classpath's: the same classes, and a history neither has to rewrite.
  *
  * A suite under [[whitelabel.captal.api.E2ETests]], for the reason [[MigrationLockSuite]] gives: a
  * spec class of its own would migrate in a second JVM alongside the rest, and a migrator waiting
  * for the other's lock under the test clock never wakes.
  */
object MigrationSourceSuite:
  private val Location = "db/migration"

  private val url = ConfigFactory.load("test.conf").getString("database.jdbcUrl")

  /** The names of the files under `location` on the classpath, from a directory or a jar. */
  private def namesOnClasspath(location: String): List[String] = getClass
    .getClassLoader
    .getResources(location)
    .asScala
    .toList
    .flatMap: url =>
      url.getProtocol match
        case "file" =>
          Files.list(Paths.get(url.toURI)).iterator.asScala.map(_.getFileName.toString).toList
        case "jar" =>
          url
            .openConnection
            .asInstanceOf[JarURLConnection]
            .getJarFile
            .entries
            .asScala
            .map(_.getName)
            .filter(name => name.startsWith(s"$location/") && !name.endsWith("/"))
            .map(_.stripPrefix(s"$location/"))
            .toList
        case _ =>
          Nil

  /** The classpath's scripts copied into a directory of their own, removed with the scope. */
  private val scripts: ZIO[Scope, Throwable, Path] =
    ZIO.acquireRelease(
      ZIO.attemptBlocking:
        val directory = Files.createTempDirectory("migrations")
        namesOnClasspath(Location)
          .filter(_.endsWith(".sql"))
          .foreach: name =>
            val in = getClass.getClassLoader.getResourceAsStream(s"$Location/$name")
            try Files.copy(in, directory.resolve(name))
            finally in.close()
        directory)(directory =>
      ZIO
        .attemptBlocking:
          Files.list(directory).iterator.asScala.foreach(Files.delete)
          Files.delete(directory)
        .orDie)

  val suite: Spec[Any, Throwable] =
    zio
      .test
      .suite("Migration sources")(
        test("every migration under db.migration that is a class is in Migrate.classes"):
          val found =
            namesOnClasspath(Location)
              .filter(_.matches("""V\d+__[^$]+\.class"""))
              .map(_.stripSuffix(".class"))
              .toSet
          assertTrue(found.nonEmpty, found == Migrate.classes.map(_.getClass.getSimpleName).toSet)
        ,
        // The spec's shared layer has migrated the database from the classpath: Flyway validates
        // every applied migration's checksum against the directory's before finding nothing to do.
        test("the scripts from a directory with those classes are the history the classpath wrote"):
          ZIO.scoped:
            for
              directory <- scripts
              executed  <- Migrate.migrateFrom(
                url,
                Migrate.Source.Directory(directory.toString, Migrate.classes),
                Migrate.ApiHistoryTable)
            yield assertTrue(executed == 0)
      ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.withLiveSystem
end MigrationSourceSuite
