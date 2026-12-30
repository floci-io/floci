package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.appconfig.model.AccountSettings;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeletionProtectionTest {

    private static final String ACCOUNT = "000000000000";

    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-01T00:00:00Z"));
    private final AppConfigService service = new AppConfigService(new InMemoryStorageFactory(ACCOUNT),
            new RegionResolver("us-east-1", ACCOUNT), clock);
    private final String app = service.createApplication(Map.of("Name", "orders")).getId();
    private final String environment = service.createEnvironment(app, Map.of("Name", "Beta")).getId();
    private final String profile = service.createConfigurationProfile(app,
            Map.of("Name", "settings", "LocationUri", "hosted")).getId();

    @Test
    void anAccountThatSetNothingDeletesWhatIsInUse() {
        clock.advance(Duration.ofHours(2));
        service.configurationRead(environment, profile);

        service.deleteEnvironment(app, environment, null);

        assertTrue(service.findEnvironment(environment).isEmpty());
    }

    @Test
    void aReadThatFindsNothingDeployedIsNoUse() {
        AppConfigDataService data = new AppConfigDataService(new InMemoryStorageFactory(ACCOUNT), service,
                JacksonConfig.jsonMapper(), new RegionResolver("us-east-1", ACCOUNT));
        clock.advance(Duration.ofHours(2));
        assertThrows(AwsException.class,
                () -> data.getConfiguration(app, environment, profile, "client", null, null));

        service.deleteEnvironment(app, environment, "APPLY");

        assertTrue(service.findEnvironment(environment).isEmpty());
    }

    @Test
    void theAccountSettingKeepsWhatWasReadWithinThePeriod() {
        protect(30);
        clock.advance(Duration.ofHours(2));
        service.configurationRead(environment, profile);
        clock.advance(Duration.ofMinutes(29));

        AwsException refused = assertThrows(AwsException.class,
                () -> service.deleteEnvironment(app, environment, "ACCOUNT_DEFAULT"));
        assertEquals("BadRequestException", refused.getErrorCode());
        assertEquals("Environment Beta is actively being used in your application and cannot be deleted.",
                refused.getMessage());
        assertThrows(AwsException.class, () -> service.deleteConfigurationProfile(app, profile, null));
        assertTrue(service.findEnvironment(environment).isPresent());
        assertTrue(service.findConfigurationProfile(profile).isPresent());

        clock.advance(Duration.ofMinutes(1));
        service.deleteEnvironment(app, environment, null);
        service.deleteConfigurationProfile(app, profile, null);
        assertTrue(service.findEnvironment(environment).isEmpty());
        assertTrue(service.findConfigurationProfile(profile).isEmpty());
    }

    @Test
    void theAccountSettingLeavesOutWhatWasCreatedInThePastHourAndApplyDoesNot() {
        protect(60);
        service.configurationRead(environment, profile);

        assertThrows(AwsException.class, () -> service.deleteEnvironment(app, environment, "APPLY"));
        assertDoesNotThrow(() -> service.deleteEnvironment(app, environment, null));
    }

    @Test
    void applyChecksWithTheSettingOffAndBypassNeverDoes() {
        service.configurationRead(environment, profile);

        assertThrows(AwsException.class, () -> service.deleteConfigurationProfile(app, profile, "APPLY"));
        assertDoesNotThrow(() -> service.deleteConfigurationProfile(app, profile, "BYPASS"));
    }

    @Test
    void applyDeletesWhatNothingRead() {
        assertDoesNotThrow(() -> service.deleteEnvironment(app, environment, "APPLY"));
        assertDoesNotThrow(() -> service.deleteConfigurationProfile(app, profile, "APPLY"));
    }

    @Test
    void anUpdateKeepsTheSettingsItLeavesOut() {
        protect(30);

        AccountSettings updated = service.updateAccountSettings(JacksonConfig.jsonMapper().readTree(
                "{\"DeletionProtection\":{\"Enabled\":false},\"VendedMetrics\":{\"Enabled\":true}}"));

        assertEquals(new AccountSettings(new AccountSettings.DeletionProtection(false, 30),
                new AccountSettings.VendedMetrics(true)), updated);
        assertEquals(updated, service.getAccountSettings());
    }

    private void protect(int minutes) {
        service.updateAccountSettings(JacksonConfig.jsonMapper().readTree(
                "{\"DeletionProtection\":{\"Enabled\":true,\"ProtectionPeriodInMinutes\":" + minutes + "}}"));
    }
}
