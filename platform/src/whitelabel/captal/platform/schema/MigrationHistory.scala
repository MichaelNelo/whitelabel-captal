package whitelabel.captal.platform.schema

import java.sql.Connection

import zio.*

/** The migrations' history as it stood while there were two: the API's, in `flyway_schema_history`
  * under versions `1` … `40`, and the backoffice's, in `flyway_schema_history_mcp` under `1` … `3`.
  * Every migration now lives in `db/migration` under the date and time it was written, so that a
  * fresh database applies both sets in the order they were written in — the backoffice's `3` reads
  * a table the API's `40` changes.
  *
  * [[convert]] rewrites a database's history to the dated versions once, before Flyway reads it:
  * the API's rows renamed in place, the backoffice's copied into the API's history after them and
  * their table dropped. A script's contents did not change with its name, so each row keeps its
  * checksum, description and when it was applied, and Flyway finds every migration applied.
  */
object MigrationHistory:

  private val BackofficeTable = "flyway_schema_history_mcp"

  /** Each of the API's old versions, and the script it was renamed to. */
  private val Api: List[(String, String)] = List(
    "1"  -> "V20260223050009__initial_schema.sql",
    "2"  -> "V20260301214119__add_category_to_localized_texts.sql",
    "3"  -> "V20260301214120__add_welcome_phase.sql",
    "4"  -> "V20260308081201__add_advertiser_videos.sql",
    "5"  -> "V20260308081202__rename_propaganda_to_promo.sql",
    "6"  -> "V20260308081203__add_devices_table.sql",
    "7"  -> "V20260317135620__add_advertiser_video_surveys.sql",
    "8"  -> "V20260317135621__add_event_log.sql",
    "9"  -> "V20260330220146__add_locations.sql",
    "10" -> "V20260330223224__add_provision_manifest.sql",
    "11" -> "V20260402005559__add_captive_portal_fields.sql",
    "12" -> "V20260402005600__add_location_id_to_localized_texts.sql",
    "13" -> "V20260402005601__add_name_to_surveys.sql",
    "14" -> "V20260515205735__add_click_id_to_sessions.sql",
    "15" -> "V20260515225546__add_product_campaign_id_to_videos.sql",
    "16" -> "V20260523074802__add_unifi_fields_to_locations.sql",
    "17" -> "V20260523151409__add_access_expires_at.sql",
    "18" -> "V20260530072129__unifi_v1_api.sql",
    "19" -> "V20260530081327__ap_mac_into_unifi_block.sql",
    "20" -> "V20260916124711__add_is_active_granularity.sql",
    "21" -> "V20260918053727__video_status.sql",
    "22" -> "V20261005153839__english_video_types.sql",
    "23" -> "V20261006112115__drop_provision_manifest.sql",
    "24" -> "V20261029082052__unifi_is_enabled.sql",
    "25" -> "V20261030080230__video_files_and_playbacks.sql",
    "26" -> "V20261030102052__expired_playbacks.sql",
    "27" -> "V20261030171230__device_fingerprints.sql",
    "28" -> "V20261030235941__errors.sql",
    "29" -> "V20261102112732__location_recovery.sql",
    "30" -> "V20261104102301__fingerprint.sql",
    "31" -> "V20261104114327__mac_as_integer.sql",
    "32" -> "V20261104125153__terms_of_service.sql",
    "33" -> "V20261111175814__fingerprint_is_required.sql",
    "34" -> "V20261113101158__access_points.sql",
    "35" -> "V20261115012850__location_state.sql",
    "36" -> "V20261115024728__access_point_settings.sql",
    "37" -> "V20261115025122__event_log_actor.sql",
    "38" -> "V20261115174446__location_current_run.sql",
    "39" -> "V20261116101907__drop_lock_leftovers.sql",
    "40" -> "V20261124220608__access_points_and_controllers.sql"
  )

  /** Each of the backoffice's old versions, and the script it was renamed to. */
  private val Backoffice: List[(String, String)] = List(
    "1" -> "V20261005153646__mcp_tokens.sql",
    "2" -> "V20261028012347__mcp_deploy_runs.sql",
    "3" -> "V20261115012851__location_state_from_runs.sql")

  /** `V20261124220608__x.sql`'s version, `20261124220608`. */
  private def versionOf(script: String): String = script.drop(1).takeWhile(_ != '_')

  /** Rewrites the history in `historyTable` to the dated versions, and folds the backoffice's into
    * it: in one transaction, or not at all. Answers how many rows it rewrote; none when the history
    * is dated already, or there is none yet. Fails without writing on a history it does not know —
    * a version neither old nor dated — rather than guess where that migration goes, and on the
    * API's old history with no backoffice history beside it, which no order of migrations can
    * complete.
    */
  def convert(url: String, historyTable: String): Task[Int] = ZIO.attemptBlocking:
    val connection = RqliteDataSource.create(url).getConnection()
    try convertWith(connection, historyTable)
    finally connection.close()

  private def convertWith(connection: Connection, historyTable: String): Int =
    def exists(table: String): Boolean =
      val statement = connection.prepareStatement(
        "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?")
      statement.setString(1, table)
      val result = statement.executeQuery()
      result.next() && result.getInt(1) > 0

    /** The versions of the migrations a history recorded, past its baseline. */
    def versions(table: String): List[String] =
      val result = connection
        .createStatement()
        .executeQuery(
          s"SELECT version FROM $table WHERE type <> 'BASELINE' AND version IS NOT NULL")
      Iterator.continually(result).takeWhile(_.next()).map(_.getString(1)).toList

    /** Written as the date and time its migration was, `YYYYMMDDHHMMSS`: every renamed one, and
      * every one written since, which no list here could name in advance.
      */
    def dated(version: String): Boolean = version.length == 14 && version.forall(_.isDigit)

    val backoffice = exists(BackofficeTable)
    if !exists(historyTable) then
      if backoffice then
        throw IllegalStateException(
          s"$BackofficeTable exists without $historyTable: a history this cannot place")
      0
    else
      val apiOld = versions(historyTable).filterNot(dated)
      val backofficeOld =
        if backoffice then
          versions(BackofficeTable)
        else
          Nil
      val unknown =
        apiOld.filterNot(Api.toMap.contains) ++ backofficeOld.filterNot(Backoffice.toMap.contains)
      if unknown.nonEmpty then
        throw IllegalStateException(
          s"The migrations' history has versions that are neither the old ones nor dated: ${unknown
              .mkString(", ")}. Nothing was converted.")
      // Only the API's set ever ran here: the backoffice's would be pending under versions older
      // than the API's last, and its third cannot run after the API's 40 at all.
      if apiOld.nonEmpty && !backoffice then
        throw IllegalStateException(
          s"$historyTable has the API's history from before dated versions and there is no $BackofficeTable: the backoffice's migrations never ran on this database, and they cannot run after the API's. Lay it down again from empty. Nothing was converted.")
      if apiOld.isEmpty && !backoffice then
        0
      else
        val ranks = connection
          .createStatement()
          .executeQuery(s"SELECT COALESCE(MAX(installed_rank), 0) FROM $historyTable")
        val lastRank =
          if ranks.next() then
            ranks.getInt(1)
          else
            0
        connection.setAutoCommit(false)
        try
          Api
            .filter((old, _) => apiOld.contains(old))
            .foreach: (old, script) =>
              val update = connection.prepareStatement(
                s"UPDATE $historyTable SET version = ?, script = ? WHERE version = ? AND type <> 'BASELINE'")
              update.setString(1, versionOf(script))
              update.setString(2, script)
              update.setString(3, old)
              update.executeUpdate()
          // After the API's rows, in the order they were applied in.
          Backoffice
            .filter((old, _) => backofficeOld.contains(old))
            .foreach: (old, script) =>
              val copy = connection.prepareStatement(
                s"""INSERT INTO $historyTable (installed_rank, version, description, type, script,
                   |  checksum, installed_by, installed_on, execution_time, success)
                   |SELECT ? + installed_rank, ?, description, type, ?, checksum, installed_by,
                   |  installed_on, execution_time, success
                   |FROM $BackofficeTable WHERE version = ? AND type <> 'BASELINE'""".stripMargin)
              copy.setInt(1, lastRank)
              copy.setString(2, versionOf(script))
              copy.setString(3, script)
              copy.setString(4, old)
              copy.executeUpdate()
          if backoffice then
            connection.createStatement().execute(s"DROP TABLE $BackofficeTable")
          connection.commit()
        catch
          case failure: Throwable =>
            connection.rollback()
            throw failure
        end try
        apiOld.size + backofficeOld.size
      end if
    end if
  end convertWith
end MigrationHistory
