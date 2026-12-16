package whitelabel.captal.platform.schema

import javax.sql.DataSource

import com.typesafe.config.ConfigFactory
import zio.*

/** The DataSource everything here goes through. Connections are plain: the driver honours
  * `setAutoCommit(false)`, so `quill.transaction` and a migration really are atomic. Flyway's own
  * lock is still unavailable ("SQLite does not support locking, no concurrent migration supported")
  * — [[Migrate.migrateTo]]'s lock, in Redis, is what serialises migrators.
  */
object RqliteDataSource:

  /** The driver, built here rather than found through `java.sql.DriverManager`, whose lookup (a
    * `ServiceLoader` scan and a registry) is what a native image cannot follow. `L4Driver` still
    * registers itself with the manager when its class loads, which nothing reads. The driver keeps
    * its own cache of HTTP clients, keyed by target, so one instance serves every connection.
    */
  private val driver = new io.rqlite.jdbc.L4Driver()

  def create(url: String): DataSource =
    new DataSource:
      // The URL, query parameters included (`?timeout=…`), is the driver's to parse.
      def getConnection(): java.sql.Connection = driver.connect(url, new java.util.Properties())
      def getConnection(u: String, p: String): java.sql.Connection = getConnection()
      def getLogWriter(): java.io.PrintWriter = null
      def setLogWriter(out: java.io.PrintWriter): Unit = ()
      def setLoginTimeout(seconds: Int): Unit = ()
      def getLoginTimeout(): Int = 0
      def getParentLogger(): java.util.logging.Logger = java.util.logging.Logger.getGlobal()
      def unwrap[T](iface: Class[T]): T = throw new java.sql.SQLException("Not a wrapper")
      def isWrapperFor(iface: Class[?]): Boolean = false

  val layer: ZLayer[Any, Throwable, DataSource] = ZLayer.fromZIO:
    ZIO.attempt:
      val url = ConfigFactory.load().getString("database.jdbcUrl")
      create(url)
end RqliteDataSource
