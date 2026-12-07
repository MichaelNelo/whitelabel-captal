package whitelabel.captal.api

import java.util.UUID

import com.typesafe.config.ConfigFactory
import io.getquill.*
import whitelabel.captal.core.application.Phase
import whitelabel.captal.core.device.Mac
import whitelabel.captal.core.survey.question.TextRule
import whitelabel.captal.core.{survey, user, video}
import whitelabel.captal.platform.*
import whitelabel.captal.platform.schema.core.given
import whitelabel.captal.platform.schema.{LocationStates, Migrate, QuillSqlite}
import whitelabel.captal.platform.schema.given
import whitelabel.captal.platform.session.SessionService
import whitelabel.captal.platform.surveySchemas.given
import zio.*

object TestFixtures:
  // Deterministic timestamp matching what ZIOSpecDefault's TestClock returns by default
  // (Instant.EPOCH). Seeded rows are static, so a test needing control over time calls
  // TestClock.setTime / TestClock.adjust before invoking the fixture.
  private val FixedNow: String = java.time.Instant.EPOCH.toString

  /** A video's first file, confirmed: what an uploaded and confirmed video has. Its id is the
    * video's, as for every first file.
    */
  def confirmedFile(videoId: video.Id, url: String, durationSeconds: Int): VideoFileRow =
    VideoFileRow(
      id = videoId.asString,
      videoId = videoId,
      url = url,
      durationSeconds = Some(durationSeconds),
      createdAt = FixedNow,
      confirmedAt = Some(VideoFiles.stamp(java.time.Instant.EPOCH)),
      deletedAt = None
    )

  private val testConfig = ConfigFactory.load("test.conf")

  /** Through [[Migrate]], so the tests migrate the way the deployed images do — same config, same
    * lock, same history table.
    *
    * With the live `System`: the lock's instances are read from `REDIS_LOCK_ADDRESSES`, and
    * `ZIOSpecDefault` swaps in `TestSystem`, whose environment is empty.
    *
    * No `cleanOnValidationError`: a checksum mismatch fails the run with Flyway's own message, and
    * the fix is to remove the container deliberately.
    */
  def migrate: ZIO[Any, Throwable, Unit] =
    ZIO.withSystem(System.SystemLive):
      ZIO
        .attempt(testConfig.getString("database.jdbcUrl"))
        .flatMap(url => Migrate.migrateTo(url, "db/migration", Migrate.ApiHistoryTable))
        .unit

  // ─────────────────────────────────────────────────────────────────────────────
  // Survey Fixtures
  // ─────────────────────────────────────────────────────────────────────────────

  final case class SurveyFixture(surveyId: survey.Id, questionId: survey.question.Id)

  def seedEmailSurvey: ZIO[QuillSqlite, Throwable, SurveyFixture] =
    for
      fixture <- seedSurvey("email", "input", "What is your email?")
      _       <- addTextRule(fixture.questionId, TextRule.Email)
    yield fixture

  def seedProfilingSurvey: ZIO[QuillSqlite, Throwable, SurveyFixture] = seedSurvey(
    "profiling",
    "radio",
    "What is your age range?")

  def seedLocationSurvey: ZIO[QuillSqlite, Throwable, SurveyFixture] = seedSurvey(
    "location",
    "dropdown",
    "What is your state?",
    hierarchyLevel = Some("state"))

  def seedAllIdentificationSurveys: ZIO[QuillSqlite, Throwable, AllSurveysFixture] =
    for
      email     <- seedEmailSurvey
      profiling <- seedProfilingSurvey
      location  <- seedLocationSurvey
    yield AllSurveysFixture(email, profiling, location)

  final case class AllSurveysFixture(
      email: SurveyFixture,
      profiling: SurveyFixture,
      location: SurveyFixture)

  final case class MultiQuestionSurveyFixture(
      surveyId: survey.Id,
      questions: List[survey.question.Id])

  def seedMultiQuestionProfilingSurvey: ZIO[QuillSqlite, Throwable, MultiQuestionSurveyFixture] =
    ZIO.serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      val surveyId = survey.Id.generate
      val now = FixedNow
      val surveyRow = SurveyRow(
        id = surveyId,
        category = "profiling",
        advertiserId = None,
        videoId = None,
        locationId = None,
        isActive = 1,
        createdAt = now)
      val questionsWithText = List(
        ("What is your age range?", 1),
        ("What is your gender?", 2),
        ("What is your occupation?", 3)).map: (text, order) =>
        val questionId = survey.question.Id.generate
        val questionRow = QuestionRow(
          id = questionId,
          surveyId = surveyId,
          questionType = "radio",
          pointsAwarded = 10,
          displayOrder = order,
          hierarchyLevel = None,
          isRequired = 1,
          createdAt = now)
        val textRow = LocalizedTextRow(
          id = UUID.randomUUID.toString,
          entityId = questionId.asString,
          locale = "en",
          value = text,
          category = "backend",
          createdAt = now,
          updatedAt = now)
        (questionRow, textRow)
      for
        _ <- run(query[SurveyRow].insertValue(lift(surveyRow)))
        _ <-
          ZIO.foreach(questionsWithText): (qRow, tRow) =>
            run(query[QuestionRow].insertValue(lift(qRow))) *>
              run(query[LocalizedTextRow].insertValue(lift(tRow)))
      yield MultiQuestionSurveyFixture(surveyId, questionsWithText.map(_._1.id))

  private def seedSurvey(
      category: String,
      questionType: String,
      questionText: String,
      hierarchyLevel: Option[String] = None): ZIO[QuillSqlite, Throwable, SurveyFixture] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      val surveyId = survey.Id.generate
      val questionId = survey.question.Id.generate
      val now = FixedNow
      val surveyRow = SurveyRow(
        id = surveyId,
        category = category,
        advertiserId = None,
        videoId = None,
        locationId = None,
        isActive = 1,
        createdAt = now)
      val questionRow = QuestionRow(
        id = questionId,
        surveyId = surveyId,
        questionType = questionType,
        pointsAwarded = 10,
        displayOrder = 1,
        hierarchyLevel = hierarchyLevel,
        isRequired = 1,
        createdAt = now)
      val textRow = LocalizedTextRow(
        id = UUID.randomUUID.toString,
        entityId = questionId.asString,
        locale = "en",
        value = questionText,
        category = "backend",
        createdAt = now,
        updatedAt = now)
      for
        _ <- run(query[SurveyRow].insertValue(lift(surveyRow)))
        _ <- run(query[QuestionRow].insertValue(lift(questionRow)))
        _ <- run(query[LocalizedTextRow].insertValue(lift(textRow)))
      yield SurveyFixture(surveyId, questionId)

  def addQuestionOptions(
      questionId: survey.question.Id,
      options: List[String]): ZIO[QuillSqlite, Throwable, List[survey.question.OptionId]] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      val now = FixedNow
      val optionsWithText = options
        .zipWithIndex
        .map: (text, idx) =>
          val optionId = survey.question.OptionId.generate
          val optionRow = QuestionOptionRow(
            id = optionId,
            questionId = questionId,
            displayOrder = idx + 1,
            parentOptionId = None)
          val textRow = LocalizedTextRow(
            id = UUID.randomUUID.toString,
            entityId = optionId.asString,
            locale = "en",
            value = text,
            category = "backend",
            createdAt = now,
            updatedAt = now)
          (optionRow, textRow)
      for _ <-
          ZIO.foreach(optionsWithText): (optRow, txtRow) =>
            run(query[QuestionOptionRow].insertValue(lift(optRow))) *>
              run(query[LocalizedTextRow].insertValue(lift(txtRow)))
      yield optionsWithText.map(_._1.id)

  /** Seeds a rule as the rule: the caller passes a `TextRule` and the one encoder renders it. */
  def addTextRule(
      questionId: survey.question.Id,
      rule: TextRule): ZIO[QuillSqlite, Throwable, String] = addQuestionRule(
    questionId,
    "text",
    surveySchemas.encode(rule))

  def addQuestionRule(
      questionId: survey.question.Id,
      ruleType: String,
      ruleConfig: String): ZIO[QuillSqlite, Throwable, String] = ZIO.serviceWithZIO[QuillSqlite]:
    quill =>
      import quill.*
      val ruleRow = QuestionRuleRow(
        id = UUID.randomUUID.toString,
        questionId = questionId,
        ruleType = ruleType,
        ruleConfig = ruleConfig)
      run(query[QuestionRuleRow].insertValue(lift(ruleRow))).as(ruleRow.id)

  final case class RuledSurveyFixture(
      surveyId: survey.Id,
      questionId: survey.question.Id,
      minLengthRuleId: String,
      patternRuleId: String)

  /** A profiling survey whose single question is `input` and carries TWO text rules: with a single
    * rule a test cannot tell "the right row was filtered" apart from "every rule of the question
    * was dropped". The regex avoids backslashes so it survives embedding in JSON unescaped.
    */
  def seedProfilingInputSurveyWithRules(
      minLength: Int = 8,
      pattern: String = "^[A-Z].*"): ZIO[QuillSqlite, Throwable, RuledSurveyFixture] =
    for
      fixture     <- seedSurvey("profiling", "input", "What is your full name?")
      minRule     <- addTextRule(fixture.questionId, TextRule.MinLength(minLength))
      patternRule <- addTextRule(fixture.questionId, TextRule.Pattern(pattern))
    yield RuledSurveyFixture(fixture.surveyId, fixture.questionId, minRule, patternRule)
  // ─────────────────────────────────────────────────────────────────────────────
  // Soft-delete helpers
  //
  // These do what the backoffice will do: flip is_active, never DELETE.
  // ─────────────────────────────────────────────────────────────────────────────

  def deactivateQuestion(questionId: survey.question.Id): ZIO[QuillSqlite, Throwable, Unit] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      run(query[QuestionRow].filter(_.id == lift(questionId)).update(_.isActive -> 0)).unit

  def deactivateQuestionOption(optionId: survey.question.OptionId)
      : ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    import quill.*
    run(query[QuestionOptionRow].filter(_.id == lift(optionId)).update(_.isActive -> 0)).unit

  def deactivateQuestionRule(ruleId: String): ZIO[QuillSqlite, Throwable, Unit] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      run(query[QuestionRuleRow].filter(_.id == lift(ruleId)).update(_.isActive -> 0)).unit

  def deactivateLocalizedText(entityId: String): ZIO[QuillSqlite, Throwable, Unit] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      run(query[LocalizedTextRow].filter(_.entityId == lift(entityId)).update(_.isActive -> 0)).unit

  // ─────────────────────────────────────────────────────────────────────────────
  // User and Progress Fixtures
  // ─────────────────────────────────────────────────────────────────────────────

  final case class UserFixture(userId: user.Id, email: user.Email)

  def createUser(email: String): ZIO[QuillSqlite, Throwable, UserFixture] = ZIO.serviceWithZIO[
    QuillSqlite]: quill =>
    import quill.*
    val userId = user.Id.generate
    val userEmail = user.Email.unsafeFrom(email)
    val now = FixedNow
    val userRow = UserRow(
      id = userId,
      email = Some(userEmail),
      locale = "en",
      createdAt = now,
      updatedAt = now)
    run(query[UserRow].insertValue(lift(userRow))).as(UserFixture(userId, userEmail))

  def markSurveyCompleted(userId: user.Id, surveyId: survey.Id): ZIO[QuillSqlite, Throwable, Unit] =
    ZIO.serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      val now = FixedNow
      val progressRow = UserSurveyProgressRow(
        id = UUID.randomUUID.toString,
        userId = userId,
        surveyId = surveyId,
        currentQuestionId = None,
        completedAt = Some(now),
        createdAt = now,
        updatedAt = now)
      run(query[UserSurveyProgressRow].insertValue(lift(progressRow))).unit

  def createAnswer(
      userId: user.Id,
      sessionId: user.SessionId,
      questionId: survey.question.Id,
      answerValue: String,
      deviceId: Option[user.DeviceId] = None): ZIO[QuillSqlite, Throwable, Unit] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      val now = FixedNow
      val answerRow = AnswerRow(
        id = UUID.randomUUID.toString,
        userId = userId,
        sessionId = sessionId,
        questionId = questionId,
        answerValue = answerValue,
        answeredAt = now,
        createdAt = now,
        deviceId = deviceId
      )
      run(query[AnswerRow].insertValue(lift(answerRow))).unit

  def createVideoView(
      userId: user.Id,
      videoId: video.Id,
      deviceId: user.DeviceId): ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[QuillSqlite]:
    quill =>
      import quill.*
      val row = VideoViewRow(
        id = UUID.randomUUID.toString,
        sessionId = user.SessionId.generate,
        userId = Some(userId),
        videoId = videoId,
        durationWatchedSeconds = 15,
        completed = 1,
        viewedAt = FixedNow,
        createdAt = FixedNow,
        deviceId = Some(deviceId)
      )
      run(query[VideoViewRow].insertValue(lift(row))).unit

  /** A client error as `RecoveryHandler` records one, at `at`, taken at `redeemedAt` if given. */
  def createClientError(
      deviceId: user.DeviceId,
      fingerprint: String,
      at: java.time.Instant,
      redeemedAt: Option[java.time.Instant] = None): ZIO[QuillSqlite, Throwable, Unit] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      val row = ErrorRow(
        id = UUID.randomUUID.toString,
        sessionId = Some(user.SessionId.generate),
        deviceId = Some(deviceId),
        origin = "client",
        message = "x",
        detail = "{}",
        fingerprint = Some(fingerprint),
        verdict = Some("plausible"),
        createdAt = VideoFiles.stamp(at),
        availableAt = Some(VideoFiles.stamp(at)),
        redeemedAt = redeemedAt.map(VideoFiles.stamp)
      )
      run(query[ErrorRow].insertValue(lift(row))).unit

  def linkSessionToUser(
      sessionId: user.SessionId,
      userId: user.Id): ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[QuillSqlite]:
    quill =>
      import quill.*
      run(query[SessionRow].filter(_.id == lift(sessionId)).update(_.userId -> Some(lift(userId))))
        .unit

  def updateSessionPhase(
      sessionId: user.SessionId,
      phase: Phase): ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    import quill.*
    run(query[SessionRow].filter(_.id == lift(sessionId)).update(_.phase -> lift(phase))).unit

  /** A location row whose id, slug and name are all `locationId`, deployed unless said otherwise:
    * the portal admits guests only into a deployed location, which has to have an access point too.
    */
  def seedLocation(
      locationId: String,
      fingerprintRequired: Boolean = true,
      deployed: Boolean = true)
      : ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    import quill.*
    val location = LocationRow(
      locationId,
      locationId,
      locationId,
      1,
      FixedNow,
      FixedNow,
      fingerprintIsRequired =
        if fingerprintRequired then
          1
        else
          0
      ,
      state =
        if deployed then
          LocationStates.Deployed
        else
          LocationStates.Created
      ,
      stateRun = Option.when(deployed)("run-test")
    )
    run(query[LocationRow].insertValue(lift(location))).unit

  /** `locationId` configured with an access point and its settings: the access point, its MAC
    * stored as the backoffice stores it whatever spelling it is given in, and the controller at
    * `host` it answers to, each made when the database does not have it yet.
    */
  def seedAccessPoint(
      locationId: String,
      mac: String,
      host: String = "unifi.test",
      unifiEnabled: Boolean = true)
      : ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    import quill.*
    val stored = Mac.parse(mac).fold(mac)(_.show)
    val controller = UnifiControllerRow(
      id = s"controller-$host",
      host = host,
      port = None,
      siteId = "test-site",
      apiToken = "test-token",
      createdAt = FixedNow,
      updatedAt = FixedNow)
    val point = AccessPointRow(
      id = stored,
      mac = stored,
      controllerId = controller.id,
      createdAt = FixedNow,
      updatedAt = FixedNow)
    val configured = LocationAccessPointRow(
      locationId = locationId,
      accessPointId = point.id,
      createdAt = FixedNow,
      updatedAt = FixedNow,
      unifiIsEnabled =
        if unifiEnabled then
          1
        else
          0)
    run(query[UnifiControllerRow].insertValue(lift(controller)).onConflictIgnore) *>
      run(query[AccessPointRow].insertValue(lift(point)).onConflictIgnore) *>
      run(query[LocationAccessPointRow].insertValue(lift(configured))).unit

  /** Moves a session to a location, as if the API serving it were that location's: the tests' own
    * API serves none.
    */
  def placeSessionAt(
      sessionId: user.SessionId,
      locationId: String): ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[QuillSqlite]:
    quill =>
      import quill.*
      run(
        query[SessionRow]
          .filter(_.id == lift(sessionId))
          .update(_.locationId -> lift(Option(locationId)))).unit

  // ─────────────────────────────────────────────────────────────────────────────
  // Query Helpers
  // ─────────────────────────────────────────────────────────────────────────────

  final case class DbState(
      users: List[UserRow],
      answers: List[AnswerRow],
      sessions: List[SessionRow],
      progress: List[UserSurveyProgressRow])

  def getErrors: ZIO[QuillSqlite, Throwable, List[ErrorRow]] = ZIO.serviceWithZIO[QuillSqlite]:
    quill =>
      import quill.*
      run(query[ErrorRow])

  /** A defect the API recorded against the session, as `ApiErrors` does when it catches one. */
  def recordServerError(
      sessionId: user.SessionId): ZIO[QuillSqlite & SessionService, Throwable, String] =
    for
      quill   <- ZIO.service[QuillSqlite]
      session <- ZIO.serviceWithZIO[SessionService](_.findById(sessionId))
      id      <- Errors.recordServer(quill, session, "boom", "stack", java.time.Instant.EPOCH)
    yield id.get.asString

  def setPhase(sessionId: user.SessionId, phase: Phase): ZIO[SessionService, Throwable, Unit] = ZIO
    .serviceWithZIO[SessionService](_.setPhase(sessionId, phase))

  def getDeviceLinks
      : ZIO[QuillSqlite, Throwable, List[DeviceUserRow]] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    import quill.*
    run(query[DeviceUserRow])

  def getDevices: ZIO[QuillSqlite, Throwable, List[DeviceRow]] = ZIO.serviceWithZIO[QuillSqlite]:
    quill =>
      import quill.*
      run(query[DeviceRow])

  def queryDbState: ZIO[QuillSqlite, Throwable, DbState] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    import quill.*
    for
      users    <- run(query[UserRow])
      answers  <- run(query[AnswerRow])
      sessions <- run(query[SessionRow])
      progress <- run(query[UserSurveyProgressRow])
    yield DbState(users, answers, sessions, progress)

  def getSession(sessionId: user.SessionId): ZIO[QuillSqlite, Throwable, Option[SessionRow]] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      run(query[SessionRow].filter(_.id == lift(sessionId))).map(_.headOption)

  def countUsersByEmail(email: user.Email): ZIO[QuillSqlite, Throwable, Long] = ZIO.serviceWithZIO[
    QuillSqlite]: quill =>
    import quill.*
    run(query[UserRow].filter(_.email.contains(lift(email))).size)

  def getUserByEmail(email: user.Email): ZIO[QuillSqlite, Throwable, Option[UserRow]] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      run(query[UserRow].filter(_.email.contains(lift(email)))).map(_.headOption)

  def getPlaybacks
      : ZIO[QuillSqlite, Throwable, List[VideoPlaybackRow]] = ZIO.serviceWithZIO[QuillSqlite]:
    quill =>
      import quill.*
      run(query[VideoPlaybackRow])

  /** A newer confirmed file for the video: what `replace_video_file` and its confirmation leave. */
  def replaceFile(videoId: video.Id, url: String): ZIO[QuillSqlite, Throwable, Unit] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      val row = VideoFileRow(
        id = UUID.randomUUID.toString,
        videoId = videoId,
        url = url,
        durationSeconds = Some(20),
        createdAt = FixedNow,
        confirmedAt = Some(VideoFiles.stamp(java.time.Instant.EPOCH.plusSeconds(60))),
        deletedAt = None
      )
      run(query[VideoFileRow].insertValue(lift(row))).unit

  def clearAllData: ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    ZIO.attemptBlocking:
      val conn = quill.ds.getConnection
      try
        val stmt = conn.createStatement()
        stmt.execute("DELETE FROM event_log")
        stmt.execute("DELETE FROM errors")
        stmt.execute("DELETE FROM video_views")
        stmt.execute("DELETE FROM video_playbacks")
        stmt.execute("DELETE FROM user_survey_progress")
        stmt.execute("DELETE FROM answers")
        stmt.execute("DELETE FROM sessions")
        stmt.execute("DELETE FROM device_users")
        stmt.execute("DELETE FROM devices")
        stmt.execute("DELETE FROM terms_translations")
        stmt.execute("DELETE FROM terms")
        stmt.execute("DELETE FROM localized_texts")
        stmt.execute("DELETE FROM question_rules")
        stmt.execute("DELETE FROM question_options")
        stmt.execute("DELETE FROM questions")
        stmt.execute("DELETE FROM surveys")
        stmt.execute("DELETE FROM video_files")
        stmt.execute("DELETE FROM advertiser_videos")
        stmt.execute("DELETE FROM advertisers")
        stmt.execute("DELETE FROM users")
        stmt.execute("DELETE FROM location_recovery")
        stmt.execute("DELETE FROM active_access_points")
        stmt.execute("DELETE FROM location_access_points")
        stmt.execute("DELETE FROM access_points")
        stmt.execute("DELETE FROM unifi_controllers")
        stmt.execute("DELETE FROM locations")
        stmt.close()
      finally
        conn.close()
      end try

  // ─────────────────────────────────────────────────────────────────────────────
  // Locale Fixtures
  // ─────────────────────────────────────────────────────────────────────────────

  /** Ensures these locales exist, rather than inserting them.
    *
    * Two suites call this against the same database — `LocaleSessionSuite` and `SoftDeleteSuite` —
    * so whichever runs second offers rows that are already there and collides with the unique index
    * over `(entity_id, locale)`.
    *
    * `onConflictIgnore` and not delete-then-insert, so `SoftDeleteSuite`'s deactivation of
    * `ui.locale.pt` survives a later seed.
    */
  def seedLocales(locales: List[String]): ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[
    QuillSqlite]: quill =>
    import quill.*
    val now = FixedNow
    val rows = locales.map: locale =>
      LocalizedTextRow(
        id = UUID.randomUUID.toString,
        entityId = s"ui.locale.$locale",
        locale = locale,
        value = locale,
        category = "frontend",
        createdAt = now,
        updatedAt = now)
    ZIO
      .foreach(rows)(row => run(query[LocalizedTextRow].insertValue(lift(row)).onConflictIgnore))
      .unit

  /** A version of the terms of service, `version`, written in `locales`: what every suite starts
    * with, since no session leaves the welcome without one. Answers its id.
    */
  def seedTerms(
      version: Int = 1,
      locales: List[String] = List("es", "en", "pt")): ZIO[QuillSqlite, Throwable, String] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      val terms = TermsRow(UUID.randomUUID.toString, version, FixedNow)
      val texts = locales.map(locale =>
        TermsTranslationRow(terms.id, locale, s"Terms v$version ($locale)", FixedNow))
      run(query[TermsRow].insertValue(lift(terms))) *>
        ZIO.foreachDiscard(texts)(text =>
          run(query[TermsTranslationRow].insertValue(lift(text)))) as terms.id

  def countSessions: ZIO[QuillSqlite, Throwable, Long] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    import quill.*
    run(query[SessionRow].size)

  // ─────────────────────────────────────────────────────────────────────────────
  // Noise Data - Unrelated records to test query filtering
  // ─────────────────────────────────────────────────────────────────────────────

  def seedNoiseData: ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    import quill.*
    val now = FixedNow

    // Create multiple unrelated users
    val noiseUsers = (1 to 5).map: i =>
      UserRow(
        id = user.Id.generate,
        email = Some(user.Email.unsafeFrom(s"noise-user-$i@example.com")),
        locale = "es",
        createdAt = now,
        updatedAt = now)

    // Create inactive surveys (should be ignored by queries)
    val inactiveSurveys = List("email", "profiling", "location").map: category =>
      val surveyId = survey.Id.generate
      val questionId = survey.question.Id.generate
      val surveyRow = SurveyRow(
        id = surveyId,
        category = category,
        advertiserId = None,
        videoId = None,
        locationId = None,
        isActive = 0, // Inactive!
        createdAt = now)
      val questionRow = QuestionRow(
        id = questionId,
        surveyId = surveyId,
        questionType = "input",
        pointsAwarded = 5,
        displayOrder = 1,
        hierarchyLevel = None,
        isRequired = 1,
        createdAt = now)
      val textRow = LocalizedTextRow(
        id = UUID.randomUUID.toString,
        entityId = questionId.asString,
        locale = "en",
        value = s"Inactive $category question",
        category = "backend",
        createdAt = now,
        updatedAt = now
      )
      (surveyRow, questionRow, textRow)

    // Create extra active advertiser surveys (noise that shouldn't interfere with identification flow)
    val extraSurveys = List(
      ("advertiser", "Advertiser 1", "adv-001"),
      ("advertiser", "Advertiser 2", "adv-002"),
      ("advertiser", "Advertiser 3", "adv-003")).map: (category, text, advId) =>
      val surveyId = survey.Id.generate
      val surveyRow = SurveyRow(
        id = surveyId,
        category = category,
        advertiserId = Some(advId),
        videoId = None,
        locationId = None,
        isActive = 1,
        createdAt = now)
      val questionsWithText = (1 to 3).map: order =>
        val questionId = survey.question.Id.generate
        val questionRow = QuestionRow(
          id = questionId,
          surveyId = surveyId,
          questionType = "radio",
          pointsAwarded = 10,
          displayOrder = order,
          hierarchyLevel = None,
          isRequired = 1,
          createdAt = now)
        val textRow = LocalizedTextRow(
          id = UUID.randomUUID.toString,
          entityId = questionId.asString,
          locale = "en",
          value = s"$text Question $order",
          category = "backend",
          createdAt = now,
          updatedAt = now)
        (questionRow, textRow)
      (surveyRow, questionsWithText.toList)

    // Create completed progress for noise users on some surveys
    val noiseProgress = noiseUsers
      .take(3)
      .flatMap: noiseUser =>
        extraSurveys.map: (surveyRow, _) =>
          UserSurveyProgressRow(
            id = UUID.randomUUID.toString,
            userId = noiseUser.id,
            surveyId = surveyRow.id,
            currentQuestionId = None,
            completedAt = Some(now),
            createdAt = now,
            updatedAt = now)

    for
      // Insert noise users
      _ <- ZIO.foreach(noiseUsers)(row => run(query[UserRow].insertValue(lift(row))))
      // Insert inactive surveys with their questions and texts
      _ <-
        ZIO.foreach(inactiveSurveys): (surveyRow, questionRow, textRow) =>
          run(query[SurveyRow].insertValue(lift(surveyRow))) *>
            run(query[QuestionRow].insertValue(lift(questionRow))) *>
            run(query[LocalizedTextRow].insertValue(lift(textRow)))
      // Insert extra active surveys with multiple questions
      _ <-
        ZIO.foreach(extraSurveys): (surveyRow, questionsWithText) =>
          run(query[SurveyRow].insertValue(lift(surveyRow))) *>
            ZIO.foreach(questionsWithText): (qRow, tRow) =>
              run(query[QuestionRow].insertValue(lift(qRow))) *>
                run(query[LocalizedTextRow].insertValue(lift(tRow)))
      // Insert noise progress
      _ <-
        ZIO.foreach(noiseProgress)(row => run(query[UserSurveyProgressRow].insertValue(lift(row))))
    yield ()
    end for

  // ─────────────────────────────────────────────────────────────────────────────
  // Video Fixtures
  // ─────────────────────────────────────────────────────────────────────────────

  final case class VideoFixture(
      advertiserId: String,
      videoId: video.Id,
      videoUrl: String,
      durationSeconds: Int,
      title: Option[String] = None)

  def seedAdvertiserWithVideo(
      advertiserName: String = "Test Advertiser",
      videoUrl: String = "https://cdn.example.com/video.mp4",
      videoTitle: String = "Test Video",
      durationSeconds: Int = 15)
      : ZIO[QuillSqlite, Throwable, VideoFixture] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    import quill.*
    val now = FixedNow
    val advertiserId = UUID.randomUUID.toString
    val videoId = video.Id.generate

    val advertiserRow = AdvertiserRow(
      id = advertiserId,
      name = advertiserName,
      priority = 10,
      isActive = 1,
      createdAt = now,
      updatedAt = now)

    val videoRow = AdvertiserVideoRow(
      id = videoId,
      advertiserId = Some(advertiserId),
      videoType = video.VideoType.Ad,
      minWatchSeconds = 8,
      showCountdown = 1,
      noRepeatSeconds = None,
      locationId = None,
      status = VideoStatus.Active,
      priority = 10,
      createdAt = now,
      updatedAt = now
    )

    // Localized text for video title
    val titleRow = LocalizedTextRow(
      id = UUID.randomUUID.toString,
      entityId = videoId.asString,
      locale = "en",
      value = videoTitle,
      category = "backend",
      createdAt = now,
      updatedAt = now)

    val fileRow = confirmedFile(videoId, videoUrl, durationSeconds)

    for
      _ <- run(query[AdvertiserRow].insertValue(lift(advertiserRow)))
      _ <- run(query[AdvertiserVideoRow].insertValue(lift(videoRow)))
      _ <- run(query[VideoFileRow].insertValue(lift(fileRow)))
      _ <- run(query[LocalizedTextRow].insertValue(lift(titleRow)))
    yield VideoFixture(advertiserId, videoId, videoUrl, durationSeconds, Some(videoTitle))

  def seedPromoVideo(
      videoUrl: String = "https://cdn.example.com/promo.mp4",
      videoTitle: String = "Promo Video",
      durationSeconds: Int = 10,
      priority: Int = 1,
      locationId: Option[String] = None): ZIO[QuillSqlite, Throwable, VideoFixture] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      val now = FixedNow
      val videoId = video.Id.generate

      val videoRow = AdvertiserVideoRow(
        id = videoId,
        advertiserId = None,
        videoType = video.VideoType.Promo,
        minWatchSeconds = 5,
        showCountdown = 0,
        noRepeatSeconds = None,
        locationId = locationId,
        status = VideoStatus.Active,
        priority = priority,
        createdAt = now,
        updatedAt = now
      )

      // Localized text for video title
      val titleRow = LocalizedTextRow(
        id = UUID.randomUUID.toString,
        entityId = videoId.asString,
        locale = "en",
        value = videoTitle,
        category = "backend",
        createdAt = now,
        updatedAt = now)

      val fileRow = confirmedFile(videoId, videoUrl, durationSeconds)

      for
        _ <- run(query[AdvertiserVideoRow].insertValue(lift(videoRow)))
        _ <- run(query[VideoFileRow].insertValue(lift(fileRow)))
        _ <- run(query[LocalizedTextRow].insertValue(lift(titleRow)))
      yield VideoFixture("", videoId, videoUrl, durationSeconds, Some(videoTitle))

  def getVideoViews
      : ZIO[QuillSqlite, Throwable, List[VideoViewRow]] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    import quill.*
    run(query[VideoViewRow])

  def queryEventLog
      : ZIO[QuillSqlite, Throwable, List[EventLogRow]] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    import quill.*
    run(query[EventLogRow])

  def setSessionAuthorized(sessionId: user.SessionId, expiresAt: java.time.Instant)
      : ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    import quill.*
    val expiresAtOpt: Option[String] = Some(expiresAt.toString)
    run(
      query[SessionRow]
        .filter(_.id == lift(sessionId))
        .update(_.phase -> lift(Phase.Authorized), _.accessExpiresAt -> lift(expiresAtOpt))).unit

  def updateSessionCurrentVideo(
      sessionId: user.SessionId,
      videoId: video.Id): ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[QuillSqlite]:
    quill =>
      import quill.*
      run(
        query[SessionRow]
          .filter(_.id == lift(sessionId))
          .update(_.currentVideoId -> Some(lift(videoId)))).unit

  def clearVideoData: ZIO[QuillSqlite, Throwable, Unit] = ZIO.serviceWithZIO[QuillSqlite]: quill =>
    ZIO.attemptBlocking:
      val conn = quill.ds.getConnection
      try
        val stmt = conn.createStatement()
        stmt.execute("DELETE FROM video_views")
        stmt.execute("DELETE FROM advertiser_videos")
        stmt.execute("DELETE FROM advertisers")
        stmt.close()
      finally
        conn.close()

  // ─────────────────────────────────────────────────────────────────────────────
  // Advertiser Video + Survey Fixtures
  // ─────────────────────────────────────────────────────────────────────────────

  final case class AdvertiserVideoSurveyFixture(
      advertiserId: String,
      videoId: video.Id,
      videoUrl: String,
      durationSeconds: Int,
      surveyId: survey.Id,
      questionIds: List[survey.question.Id],
      optionIds: List[List[survey.question.OptionId]])

  /** A video with a survey after it.
    *
    * `promo = true` seeds the venue's own video instead of an advertiser's: no advertiser row, no
    * `advertiser_id` on either the video or the survey, and `video_type = 'promo'`. Everything else
    * — the survey, its questions, their options and texts — is identical.
    *
    * `advertiserId` in the returned fixture is empty for a promo, as in [[seedPromoVideo]].
    */
  def seedAdvertiserWithVideoAndSurvey(
      advertiserName: String = "Test Advertiser",
      videoUrl: String = "https://cdn.example.com/ad.mp4",
      videoTitle: String = "Test Ad",
      durationSeconds: Int = 15,
      questionCount: Int = 2,
      promo: Boolean = false): ZIO[QuillSqlite, Throwable, AdvertiserVideoSurveyFixture] = ZIO
    .serviceWithZIO[QuillSqlite]: quill =>
      import quill.*
      val now = FixedNow
      val advertiserId = UUID.randomUUID.toString
      val ownerId =
        if promo then
          None
        else
          Some(advertiserId)
      val videoId = video.Id.generate
      val surveyId = survey.Id.generate

      val advertiserRow = AdvertiserRow(
        id = advertiserId,
        name = advertiserName,
        priority = 10,
        isActive = 1,
        createdAt = now,
        updatedAt = now)

      val videoRow = AdvertiserVideoRow(
        id = videoId,
        advertiserId = ownerId,
        videoType =
          if promo then
            video.VideoType.Promo
          else
            video.VideoType.Ad
        ,
        minWatchSeconds = 8,
        showCountdown = 1,
        noRepeatSeconds = None,
        locationId = None,
        status = VideoStatus.Active,
        priority = 10,
        createdAt = now,
        updatedAt = now
      )

      val titleRow = LocalizedTextRow(
        id = UUID.randomUUID.toString,
        entityId = videoId.asString,
        locale = "en",
        value = videoTitle,
        category = "backend",
        createdAt = now,
        updatedAt = now)

      val surveyRow = SurveyRow(
        id = surveyId,
        category = SurveyCategory.Advertiser,
        advertiserId = ownerId,
        videoId = Some(videoId.asString),
        locationId = None,
        isActive = 1,
        createdAt = now)

      val questionsData = (1 to questionCount)
        .map: order =>
          val questionId = survey.question.Id.generate
          val opt1Id = survey.question.OptionId.generate
          val opt2Id = survey.question.OptionId.generate
          val questionRow = QuestionRow(
            id = questionId,
            surveyId = surveyId,
            questionType = "radio",
            pointsAwarded = 10,
            displayOrder = order,
            hierarchyLevel = None,
            isRequired = 1,
            createdAt = now)
          val textRow = LocalizedTextRow(
            id = UUID.randomUUID.toString,
            entityId = questionId.asString,
            locale = "en",
            value = s"$advertiserName Question $order",
            category = "backend",
            createdAt = now,
            updatedAt = now
          )
          val opt1Row = QuestionOptionRow(
            id = opt1Id,
            questionId = questionId,
            displayOrder = 1,
            parentOptionId = None)
          val opt1TextRow = LocalizedTextRow(
            id = UUID.randomUUID.toString,
            entityId = opt1Id.asString,
            locale = "en",
            value = s"Option A",
            category = "backend",
            createdAt = now,
            updatedAt = now)
          val opt2Row = QuestionOptionRow(
            id = opt2Id,
            questionId = questionId,
            displayOrder = 2,
            parentOptionId = None)
          val opt2TextRow = LocalizedTextRow(
            id = UUID.randomUUID.toString,
            entityId = opt2Id.asString,
            locale = "en",
            value = s"Option B",
            category = "backend",
            createdAt = now,
            updatedAt = now)
          (questionRow, textRow, opt1Row, opt1TextRow, opt2Row, opt2TextRow, List(opt1Id, opt2Id))
        .toList

      for
        // No advertiser row for a promo, so the ad selection has no candidate.
        _ <- ZIO.unless(promo)(run(query[AdvertiserRow].insertValue(lift(advertiserRow))))
        _ <- run(query[AdvertiserVideoRow].insertValue(lift(videoRow)))
        _ <- run(
          query[VideoFileRow].insertValue(lift(confirmedFile(videoId, videoUrl, durationSeconds))))
        _ <- run(query[LocalizedTextRow].insertValue(lift(titleRow)))
        _ <- run(query[SurveyRow].insertValue(lift(surveyRow)))
        _ <-
          ZIO.foreach(questionsData): (qRow, tRow, opt1Row, opt1TextRow, opt2Row, opt2TextRow, _) =>
            run(query[QuestionRow].insertValue(lift(qRow))) *>
              run(query[LocalizedTextRow].insertValue(lift(tRow))) *>
              run(query[QuestionOptionRow].insertValue(lift(opt1Row))) *>
              run(query[LocalizedTextRow].insertValue(lift(opt1TextRow))) *>
              run(query[QuestionOptionRow].insertValue(lift(opt2Row))) *>
              run(query[LocalizedTextRow].insertValue(lift(opt2TextRow)))
      yield AdvertiserVideoSurveyFixture(
        ownerId.getOrElse(""),
        videoId,
        videoUrl,
        durationSeconds,
        surveyId,
        questionsData.map(_._1.id),
        questionsData.map(_._7))
      end for
end TestFixtures
