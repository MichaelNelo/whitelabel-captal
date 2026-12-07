package whitelabel.captal.platform

import io.getquill.*
import io.getquill.jdbczio.Quill

package object schema:
  type QuillSqlite = Quill.Sqlite[SnakeCase]

  // ─────────────────────────────────────────────────────────────────────────────
  // SQLite Infix Functions for Quill DSL
  // ─────────────────────────────────────────────────────────────────────────────

  inline def sqliteRandom: Quoted[Double] = sql"RANDOM()".as[Double]

  inline def sqliteAbs(inline x: Double): Quoted[Double] = sql"ABS($x)".as[Double]

  inline def sqliteLog(inline x: Double): Quoted[Double] = sql"LOG($x)".as[Double]

  inline def nullif(inline x: Double, inline y: Double): Quoted[Double] = sql"NULLIF($x, $y)".as[
    Double]

  inline def castAsReal(inline x: Int): Quoted[Double] = sql"CAST(($x) AS REAL)".as[Double]

  inline def castAsRealOpt(inline x: Option[Int]): Quoted[Double] = sql"CAST(($x) AS REAL)".as[
    Double]

  /** `a > b` between two stamps stored as text (`VideoFiles.stamp`), which a quotation cannot say:
    * Scala has no ordering of `Option[String]` for Quill to translate.
    */
  inline def laterThan(inline a: Option[String], inline b: Option[String]): Quoted[Boolean] =
    sql"$a > $b".as[Boolean]

  inline def datetimeMinusSeconds(inline seconds: Int): Quoted[String] =
    sql"datetime('now', '-' || $seconds || ' seconds')".as[String]

  // ─────────────────────────────────────────────────────────────────────────────
  // Schema Meta - Row types
  // ─────────────────────────────────────────────────────────────────────────────

  inline given SchemaMeta[UserRow] = schemaMeta[UserRow]("users")
  inline given SchemaMeta[SessionRow] = schemaMeta[SessionRow]("sessions")

  /** Every row type reaching a `query[...]` needs a mapping here, or Quill asks for the class name
    * in snake case. `NextIdentificationSurveyRow` has none on purpose: it is a projection rather
    * than a table.
    */
  inline given SchemaMeta[DeviceRow] = schemaMeta[DeviceRow]("devices")
  inline given SchemaMeta[DeviceUserRow] = schemaMeta[DeviceUserRow]("device_users")
  inline given SchemaMeta[TermsRow] = schemaMeta[TermsRow]("terms")
  inline given SchemaMeta[TermsTranslationRow] = schemaMeta[TermsTranslationRow](
    "terms_translations")
  inline given SchemaMeta[SurveyRow] = schemaMeta[SurveyRow]("surveys")
  inline given SchemaMeta[QuestionRow] = schemaMeta[QuestionRow]("questions")
  inline given SchemaMeta[QuestionOptionRow] = schemaMeta[QuestionOptionRow]("question_options")
  inline given SchemaMeta[QuestionRuleRow] = schemaMeta[QuestionRuleRow]("question_rules")
  inline given SchemaMeta[AnswerRow] = schemaMeta[AnswerRow]("answers")
  inline given SchemaMeta[UserSurveyProgressRow] = schemaMeta[UserSurveyProgressRow](
    "user_survey_progress")
  inline given SchemaMeta[LocalizedTextRow] = schemaMeta[LocalizedTextRow]("localized_texts")
  inline given SchemaMeta[AdvertiserRow] = schemaMeta[AdvertiserRow]("advertisers")
  inline given SchemaMeta[AdvertiserVideoRow] = schemaMeta[AdvertiserVideoRow]("advertiser_videos")
  inline given SchemaMeta[ErrorRow] = schemaMeta[ErrorRow]("errors")
  inline given SchemaMeta[VideoFileRow] = schemaMeta[VideoFileRow]("video_files")
  inline given SchemaMeta[VideoPlaybackRow] = schemaMeta[VideoPlaybackRow]("video_playbacks")
  inline given SchemaMeta[VideoViewRow] = schemaMeta[VideoViewRow]("video_views")
  inline given SchemaMeta[LocationRow] = schemaMeta[LocationRow]("locations")
  inline given SchemaMeta[AccessPointRow] = schemaMeta[AccessPointRow]("access_points")
  inline given SchemaMeta[UnifiControllerRow] = schemaMeta[UnifiControllerRow]("unifi_controllers")
  inline given SchemaMeta[LocationAccessPointRow] = schemaMeta[LocationAccessPointRow](
    "location_access_points")
  inline given SchemaMeta[ActiveAccessPointRow] = schemaMeta[ActiveAccessPointRow](
    "active_access_points")
  inline given SchemaMeta[LocationRecoveryRow] = schemaMeta[LocationRecoveryRow](
    "location_recovery")
  inline given SchemaMeta[EventLogRow] = schemaMeta[EventLogRow]("event_log")
  // The backoffice's own table, which its operations write through `platform`.
  inline given SchemaMeta[RunRow] = schemaMeta[RunRow]("mcp_deploy_runs")
end schema
