package io.floci.aws.services.appconfig;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.RegionScopedStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.appconfig.model.Deployment;
import io.floci.aws.services.appconfig.model.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AppConfigDeploymentLifecycleTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    private final List<StorageFactory> openFactories = new ArrayList<>();

    @AfterEach
    void closeRemainingFactories() {
        List<Executable> cleanup = openFactories.reversed().stream()
                .<Executable>map(factory -> factory::shutdownAll).toList();
        openFactories.clear();
        assertAll(cleanup);
    }

    @TempDir
    Path directory;

    @Test
    void bakingDeadlineAndRollbackSurviveRestart() {
        StorageFactory first = factory();
        AppConfigService service = service(first, START);
        Scope scope = scope(service);
        deploy(service, scope, "1", scope.fast());
        Deployment baking = deploy(service, scope, "2", scope.bake());
        assertEquals("BAKING", baking.getState());
        assertEquals(100.0f, baking.getPercentageComplete());
        close(first);

        StorageFactory second = factory();
        service = service(second, START.plusSeconds(30));
        assertEquals("BAKING", service.getDeployment(scope.app(), scope.env(), baking.getDeploymentNumber()).getState());
        assertEquals("2", service.getActiveVersion(scope.env(), scope.profile()));
        Deployment stopped = service.stopDeployment(scope.app(), scope.env(), baking.getDeploymentNumber(), true);
        assertEquals("ROLLED_BACK", stopped.getState());
        assertNull(stopped.getCompletedAt());
        assertEquals("1", service.getActiveVersion(scope.env(), scope.profile()));
        close(second);

        StorageFactory third = factory();
        service = service(third, START.plusSeconds(120));
        assertEquals("ROLLED_BACK", service.getDeployment(scope.app(), scope.env(), baking.getDeploymentNumber()).getState());
        assertEquals("1", service.getActiveVersion(scope.env(), scope.profile()));
        close(third);
    }

    @Test
    void environmentStateFollowsItsLatestDeployment() {
        StorageFactory first = factory();
        AppConfigService service = service(first, START);
        Scope scope = scope(service);
        String other = service.createEnvironment(scope.app(), Map.of("Name", "other")).getId();
        assertEquals("ReadyForDeployment", environmentState(service, scope));

        Deployment baking = deploy(service, scope, "1", scope.bake());
        assertEquals("Deploying", environmentState(service, scope));
        assertEquals(Map.of(scope.env(), "Deploying", other, "ReadyForDeployment"), listedStates(service, scope),
                "each listed environment follows its own deployments");
        assertEquals("Deploying", service.updateEnvironment(scope.app(), scope.env(), "renamed", null, null).getState(),
                "an update answers the environment as GetEnvironment does");
        assertEquals("Deploying", environmentState(service, scope));
        service.stopDeployment(scope.app(), scope.env(), baking.getDeploymentNumber(), true);
        assertEquals("RolledBack", environmentState(service, scope));

        Deployment completed = deploy(service, scope, "2", scope.fast());
        assertEquals("ReadyForDeployment", environmentState(service, scope));
        assertEquals(Map.of(scope.env(), "ReadyForDeployment", other, "ReadyForDeployment"), listedStates(service, scope));
        service.stopDeployment(scope.app(), scope.env(), completed.getDeploymentNumber(), true);
        assertEquals("Reverted", environmentState(service, scope));

        deploy(service, scope, "1", scope.bake());
        assertEquals("Deploying", environmentState(service, scope));
        deploy(service, scope, "2", scope.fast());
        assertEquals("Deploying", environmentState(service, scope), "the earlier deployment is still baking");
        close(first);

        StorageFactory second = factory();
        service = service(second, START.plusSeconds(120));
        assertEquals("ReadyForDeployment", environmentState(service, scope), "the bake time has passed");
        close(second);
    }

    @Test
    void revertingAfterTheBakeDeadlineKeepsTheCompletionTime() {
        StorageFactory first = factory();
        AppConfigService service = service(first, START);
        Scope scope = scope(service);
        Deployment baking = deploy(service, scope, "1", scope.bake());
        close(first);

        AppConfigService restarted = service(factory(), START.plusSeconds(90));
        Deployment reverted = restarted.stopDeployment(scope.app(), scope.env(), baking.getDeploymentNumber(), true);

        assertEquals("REVERTED", reverted.getState());
        assertEquals(START.plusSeconds(60).toString(), reverted.getCompletedAt());
    }

    @Test
    void completionUsesTheDeadlineAndExpiredRevertDoesNotChangeConfiguration() {
        StorageFactory first = factory();
        AppConfigService service = service(first, START);
        Scope scope = scope(service);
        Deployment baking = deploy(service, scope, "1", scope.bake());
        close(first);

        StorageFactory second = factory();
        AppConfigService afterDeadline = service(second, START.plus(Duration.ofHours(74)));
        Deployment completed = afterDeadline.getDeployment(scope.app(), scope.env(), baking.getDeploymentNumber());
        assertEquals("COMPLETE", completed.getState());
        assertEquals(START.plusSeconds(60).toString(), completed.getCompletedAt());
        assertEquals("COMPLETE", afterDeadline.listDeployments(
                scope.app(), scope.env(), 50, null).items().getFirst().getState());
        AwsException failure = assertThrows(AwsException.class, () -> afterDeadline.stopDeployment(
                scope.app(), scope.env(), baking.getDeploymentNumber(), true));
        assertEquals("BadRequestException", failure.getErrorCode());
        assertEquals("1", afterDeadline.getActiveVersion(scope.env(), scope.profile()));
        close(second);
    }

    @Test
    void newerDeploymentProtectsItsConfigurationFromAnOlderRevert() {
        StorageFactory storage = factory();
        AppConfigService service = service(storage, START);
        Scope scope = scope(service);
        Deployment first = deploy(service, scope, "1", scope.fast());
        Deployment second = deploy(service, scope, "2", scope.fast());
        assertThrows(AwsException.class, () -> service.stopDeployment(
                scope.app(), scope.env(), first.getDeploymentNumber(), true));
        assertEquals("2", service.getActiveVersion(scope.env(), scope.profile()));
        assertThrows(AwsException.class, () -> service.stopDeployment(
                scope.app(), scope.env(), second.getDeploymentNumber(), false));
        assertEquals("REVERTED", service.stopDeployment(
                scope.app(), scope.env(), second.getDeploymentNumber(), true).getState());
        assertEquals("1", service.getActiveVersion(scope.env(), scope.profile()));
        close(storage);
    }

    @Test
    void deletedPreviousContentRejectsRevertWithoutChangingEitherStore() {
        StorageFactory storage = factory();
        AppConfigService service = service(storage, START);
        Scope scope = scope(service);
        deploy(service, scope, "1", scope.fast());
        Deployment current = deploy(service, scope, "2", scope.fast());
        service.deleteHostedConfigurationVersion(scope.app(), scope.profile(), 1);

        AwsException failure = assertThrows(AwsException.class, () -> service.stopDeployment(
                scope.app(), scope.env(), current.getDeploymentNumber(), true));
        assertEquals("BadRequestException", failure.getErrorCode());
        assertEquals("2", service.getActiveVersion(scope.env(), scope.profile()));
        assertEquals("COMPLETE", service.getDeployment(scope.app(), scope.env(),
                current.getDeploymentNumber()).getState());
        assertEquals(START.toString(), current.getCompletedAt());
        close(storage);

        StorageFactory restarted = factory();
        AppConfigService restored = service(restarted, START);
        assertEquals("2", restored.getActiveVersion(scope.env(), scope.profile()));
        assertEquals("COMPLETE", restored.getDeployment(scope.app(), scope.env(),
                current.getDeploymentNumber()).getState());
    }

    @Test
    void rollbackDoesNotMutateAnEarlierDeploymentResponse() {
        StorageFactory storage = factory();
        AppConfigService service = service(storage, START);
        Scope scope = scope(service);
        deploy(service, scope, "1", scope.fast());
        Deployment baking = deploy(service, scope, "2", scope.bake());
        Deployment response = service.getDeployment(scope.app(), scope.env(), baking.getDeploymentNumber());
        Deployment stopped = service.stopDeployment(scope.app(), scope.env(), baking.getDeploymentNumber(), true);
        assertNotSame(response, stopped);
        assertEquals("BAKING", response.getState());
        assertEquals(100.0f, response.getPercentageComplete());
        assertNull(response.getCompletedAt());
        assertEquals("ROLLED_BACK", stopped.getState());
        assertEquals("1", service.getActiveVersion(scope.env(), scope.profile()));
    }

    @Test
    void completionDoesNotMutateAnEarlierResponseAndListUsesTheNewSnapshot() {
        StorageFactory storage = factory();
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(START);
        AppConfigService service = new AppConfigService(
                storage, new RegionResolver("us-east-1", "000000000000"), clock);
        Scope scope = scope(service);
        Deployment baking = deploy(service, scope, "1", scope.bake());
        Deployment response = service.getDeployment(scope.app(), scope.env(), baking.getDeploymentNumber());
        when(clock.instant()).thenReturn(START.plusSeconds(60));

        assertEquals("COMPLETE", service.listDeployments(scope.app(), scope.env(), 50, null)
                .items().getFirst().getState());
        Deployment completed = service.getDeployment(scope.app(), scope.env(), baking.getDeploymentNumber());
        assertNotSame(response, completed);
        assertEquals("BAKING", response.getState());
        assertNull(response.getCompletedAt());
        assertEquals("COMPLETE", completed.getState());
        assertEquals(START.plusSeconds(60).toString(), completed.getCompletedAt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"01", "0001", "+1"})
    void numericPreviousVersionUsesTheHostedStoreIdentity(String previousVersion) {
        StorageFactory storage = factory();
        AppConfigService service = service(storage, START);
        Scope scope = scope(service);
        storeLegacyDeployment(storage, service, scope, previousVersion);
        Deployment current = deploy(service, scope, "2", scope.fast());

        Deployment reverted = service.stopDeployment(scope.app(), scope.env(), current.getDeploymentNumber(), true);
        assertEquals("REVERTED", reverted.getState());
        assertEquals(previousVersion, service.getActiveVersion(scope.env(), scope.profile()));
        assertEquals("COMPLETE", current.getState());
        close(storage);

        StorageFactory restarted = factory();
        AppConfigService restored = service(restarted, START);
        assertEquals(previousVersion, restored.getActiveVersion(scope.env(), scope.profile()));
        assertEquals("REVERTED", restored.getDeployment(scope.app(), scope.env(),
                current.getDeploymentNumber()).getState());
    }

    @Test
    void upgradingWithoutAnAllocationCounterReservesADeletedDeployedNumber() {
        StorageFactory first = factory();
        AppConfigService service = service(first, START);
        Scope scope = scope(service);
        deploy(service, scope, "2", scope.fast());
        service.deleteHostedConfigurationVersion(scope.app(), scope.profile(), 2);
        RegionScopedStorage<Integer> counters = new RegionScopedStorage<>(first,
                new RegionResolver("us-east-1", "000000000000"), "appconfig", "appconfig-last-version-numbers.json",
                new TypeReference<>() {});
        counters.clear();
        close(first);

        AppConfigService restored = service(factory(), START);
        int replacement = restored.createHostedConfigurationVersion(scope.app(), scope.profile(), new byte[]{3},
                "text/plain", null, 1, "replacement").getVersionNumber();
        assertEquals(3, replacement);
        assertEquals("2", restored.getActiveVersion(scope.env(), scope.profile()));
    }

    @Test
    void aReusedLabelCannotIdentifyTheOriginalTargetOfALegacyRollback() {
        StorageFactory storage = factory();
        AppConfigService service = service(storage, START);
        Scope scope = scope(service);
        int original = service.createHostedConfigurationVersion(scope.app(), scope.profile(),
                new byte[]{3}, "text/plain", null, null, "stable").getVersionNumber();
        storeLegacyDeployment(storage, service, scope, "stable");
        Deployment current = deploy(service, scope, "2", scope.fast());
        service.deleteHostedConfigurationVersion(scope.app(), scope.profile(), original);
        service.createHostedConfigurationVersion(scope.app(), scope.profile(), new byte[]{4}, "text/plain", null, null, "stable");

        AwsException failure = assertThrows(AwsException.class, () -> service.stopDeployment(
                scope.app(), scope.env(), current.getDeploymentNumber(), true));
        assertEquals("BadRequestException", failure.getErrorCode());
        assertEquals("2", service.getActiveVersion(scope.env(), scope.profile()));
        assertEquals("COMPLETE", service.getDeployment(scope.app(), scope.env(), current.getDeploymentNumber()).getState());
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid", "2147483648", "", "0003"})
    void unavailablePreviousVersionRejectsRevertWithoutChangingActiveState(String previousVersion) {
        StorageFactory storage = factory();
        AppConfigService service = service(storage, START);
        Scope scope = scope(service);
        storeLegacyDeployment(storage, service, scope, previousVersion);
        Deployment current = deploy(service, scope, "2", scope.fast());

        AwsException failure = assertThrows(AwsException.class, () -> service.stopDeployment(
                scope.app(), scope.env(), current.getDeploymentNumber(), true));
        assertEquals("BadRequestException", failure.getErrorCode());
        assertEquals("2", service.getActiveVersion(scope.env(), scope.profile()));
        assertEquals("COMPLETE", service.getDeployment(scope.app(), scope.env(),
                current.getDeploymentNumber()).getState());
        assertEquals("COMPLETE", current.getState());
    }

    private void storeLegacyDeployment(StorageFactory storage, AppConfigService service, Scope scope, String selector) {
        // Older builds recorded the submitted selector without resolving it at admission.
        Deployment previous = deploy(service, scope, "1", scope.fast());
        previous.setConfigurationVersion(selector);
        RegionScopedStorage<Deployment> deployments = new RegionScopedStorage<>(storage,
                new RegionResolver("us-east-1", "000000000000"), "appconfig", "appconfig-deployments.json",
                new TypeReference<>() {});
        deployments.put(scope.app() + "::" + scope.env() + "::" + previous.getDeploymentNumber(), previous);
    }

    private Scope scope(AppConfigService service) {
        String app = service.createApplication(Map.of("Name", "deployment-lifecycle")).getId();
        String env = service.createEnvironment(app, Map.of("Name", "environment")).getId();
        String profile = service.createConfigurationProfile(app, Map.of("Name", "profile", "LocationUri", "hosted")).getId();
        service.createHostedConfigurationVersion(app, profile, "one".getBytes(StandardCharsets.UTF_8),
                "text/plain", "first");
        service.createHostedConfigurationVersion(app, profile, "two".getBytes(StandardCharsets.UTF_8),
                "text/plain", "second");
        String fast = service.createDeploymentStrategy(Map.of("Name", "fast", "FinalBakeTimeInMinutes", 0)).getId();
        String bake = service.createDeploymentStrategy(Map.of("Name", "bake", "FinalBakeTimeInMinutes", 1)).getId();
        return new Scope(app, env, profile, fast, bake);
    }

    private static String environmentState(AppConfigService service, Scope scope) {
        return service.getEnvironment(scope.app(), scope.env()).getState();
    }

    private static Map<String, String> listedStates(AppConfigService service, Scope scope) {
        return service.listEnvironmentsPage(scope.app(), null, null).items().stream()
                .collect(Collectors.toMap(Environment::getId, Environment::getState));
    }

    private Deployment deploy(AppConfigService service, Scope scope, String version, String strategy) {
        return service.startDeployment(scope.app(), scope.env(), Map.of(
                "ConfigurationProfileId", scope.profile(), "ConfigurationVersion", version,
                "DeploymentStrategyId", strategy));
    }

    private AppConfigService service(StorageFactory storage, Instant time) {
        return new AppConfigService(storage, new RegionResolver("us-east-1", "000000000000"),
                Clock.fixed(time, ZoneOffset.UTC));
    }

    private StorageFactory factory() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn("persistent");
        StorageFactory storage = new StorageFactory(config, access);
        openFactories.add(storage);
        return storage;
    }

    private void close(StorageFactory storage) {
        try {
            storage.shutdownAll();
        } finally {
            openFactories.remove(storage);
        }
    }

    private record Scope(String app, String env, String profile, String fast, String bake) {}
}
