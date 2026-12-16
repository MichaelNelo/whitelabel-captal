package whitelabel.captal.api

import whitelabel.captal.api.suites.*
import zio.*
import zio.test.*

object E2ETests extends ZIOSpecDefault:
  private val clearAndSeedNoise =
    TestFixtures.clearAllData *> TestFixtures.seedNoiseData *> TestFixtures.seedTerms() *>
      TestUnifiClient.disable *> TestUnifiClient.reset *> TestUnifiSwitch.set(true)

  def spec: Spec[Any, Throwable] = (
    suite("E2E")(
      suite("Identification Survey Flow")(
        LocaleSessionSuite.suite,
        SessionManagementSuite.suite,
        EmailSurveySuite.suite,
        SurveyProgressionSuite.suite,
        MultiQuestionSurveySuite.suite,
        ValidationSuite.suite,
        PhaseValidationSuite.suite,
        ProtocolRejectionSuite.suite,
        ClientDecodeSuite.suite,
        SessionIsolationSuite.suite,
        VideoSuite.suite,
        AdvertiserVideoSurveySuite.suite,
        FinishSuite.suite,
        AuthorizedSuite.suite,
        SoftDeleteSuite.suite,
        UnreadableRuleSuite.suite,
        DeviceSuite.suite,
        RecoverySuite.suite,
        TermsSuite.suite,
        LocationSuite.suite
      ) @@ TestAspect.before(clearAndSeedNoise.orDie),
      // Outside the block above: it migrates, so clearing the application data around it would
      // prove nothing. It must stay in this spec rather than its own `ZIOSpecDefault` — see the
      // note on the suite.
      MigrationLockSuite.suite,
      // Outside the block too: it migrates, from a directory of the scripts.
      MigrationSourceSuite.suite,
      // Pure serialisation on both sides; needs none of the layers above.
      WireContractSuite.suite
    ) @@ TestAspect.sequential
  ).provideShared(TestLayers.testEnv, ZLayer.fromZIO(TestFixtures.migrate.unit))
end E2ETests
