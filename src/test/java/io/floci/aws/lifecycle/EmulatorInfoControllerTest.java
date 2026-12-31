package io.floci.aws.lifecycle;

import io.floci.aws.config.AwsResetPreservedPaths;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.config.FlociVersion;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.dynamodb.backend.DynamoDbBackendSelector;
import io.floci.aws.services.dynamodb.backend.DynamoDbInfoContributor;
import io.floci.aws.services.floci.ui.UiInfoContributor;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.InitLifecycleState;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageException;
import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StorageSettings;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockMakers;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EmulatorInfoControllerTest {

    @Mock private ServiceRegistry serviceRegistry;
    @Mock private InitLifecycleState initLifecycleState;
    @Mock private StorageFactory storageFactory;
    @Mock private Instance<Resettable> resettables;
    @Mock private Instance<ContainerTeardown> containerTeardowns;
    @Mock(mockMaker = MockMakers.INLINE) private FlociCertificateAuthority certificateAuthority;
    @Mock private EmulatorConfig config;
    @Mock private Instance<InfoContributor> infoContributors;
    @Mock private DynamoDbBackendSelector dynamoDbBackendSelector;
    @Mock private ContainerTeardown sageMakerTeardown;
    @Mock private ContainerTeardown batchTeardown;
    @Mock private Resettable resettable;

    private EmulatorInfoController controller;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        controller = new EmulatorInfoController(serviceRegistry, initLifecycleState, storageFactory,
                resettables, containerTeardowns, certificateAuthority, config, infoContributors, Set::of);
    }

    @Test
    @DisplayName("Should report the selected DynamoDB backend in info")
    void info_reportsTheSelectedDynamoDbBackend() {
        when(dynamoDbBackendSelector.selected()).thenReturn("local");

        Map<?, ?> info = (Map<?, ?>) manifestController().info().getEntity();

        assertEquals("local", info.get("dynamodb_backend"));
    }

    @Test
    void info_isTheConsoleContractManifest() {
        EmulatorConfig manifestConfig = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(manifestConfig.effectiveBaseUrl()).thenReturn("http://floci:4566");
        when(manifestConfig.defaultRegion()).thenReturn("us-east-1");
        when(manifestConfig.defaultAccountId()).thenReturn("000000000000");
        when(manifestConfig.tls().enabled()).thenReturn(true);
        when(manifestConfig.services().ui().enabled()).thenReturn(true);
        when(manifestConfig.services().ui().port()).thenReturn(4500);
        when(serviceRegistry.getServices()).thenReturn(Map.of("s3", "running", "ec2", "available"));

        Map<?, ?> info = (Map<?, ?>) new EmulatorInfoController(serviceRegistry, initLifecycleState, storageFactory,
                resettables, containerTeardowns, certificateAuthority, manifestConfig,
                contributors(new UiInfoContributor(manifestConfig), new DynamoDbInfoContributor(dynamoDbBackendSelector)),
                Set::of)
                .info().getEntity();

        assertEquals(1, info.get("manifest_version"));
        assertEquals(2, info.get("console_contract"));
        assertEquals("aws", info.get("cloud"));
        assertEquals("floci", info.get("emulator"));
        assertEquals("http://floci:4566", info.get("endpoint"));
        assertEquals("/_floci/health", info.get("health_url"));
        assertEquals(Map.of("enabled", true), info.get("tls"));
        assertEquals(Map.of("ec2", "disabled", "s3", "enabled"), info.get("services"));
        assertEquals(Map.of("region", "us-east-1", "account_id", "000000000000"), info.get("defaults"));
        assertEquals(Map.of("enabled", true, "port", 4500), info.get("ui"));
        assertEquals("community", info.get("edition"), "the original keys stay");
    }

    // Catches: a contributor's fields moving within the manifest, or CDI's unordered bean iteration reordering
    // them from one start to the next. The contributors are handed over in reverse on purpose.
    @Test
    void info_serializesItsFieldsInTheirFixedOrder() throws Exception {
        EmulatorConfig manifestConfig = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(manifestConfig.effectiveBaseUrl()).thenReturn("http://floci.example.test");
        when(manifestConfig.defaultRegion()).thenReturn("us-east-1");
        when(manifestConfig.defaultAccountId()).thenReturn("000000000000");
        when(manifestConfig.services().ui().enabled()).thenReturn(false);
        when(manifestConfig.services().ui().port()).thenReturn(4500);
        when(dynamoDbBackendSelector.selected()).thenReturn("native");
        when(serviceRegistry.getServices()).thenReturn(Map.of("sqs", "running", "s3", "running"));

        Object info = new EmulatorInfoController(serviceRegistry, initLifecycleState, storageFactory,
                resettables, containerTeardowns, certificateAuthority, manifestConfig,
                contributors(new UiInfoContributor(manifestConfig), new DynamoDbInfoContributor(dynamoDbBackendSelector)),
                Set::of)
                .info().getEntity();

        assertEquals("{\"manifest_version\":1,\"console_contract\":2,\"cloud\":\"aws\",\"emulator\":\"floci\","
                        + "\"version\":\"" + FlociVersion.current() + "\",\"edition\":\"community\","
                        + "\"original_edition\":\"floci-always-free\",\"dynamodb_backend\":\"native\","
                        + "\"endpoint\":\"http://floci.example.test\",\"health_url\":\"/_floci/health\","
                        + "\"tls\":{\"enabled\":false},\"services\":{\"s3\":\"enabled\",\"sqs\":\"enabled\"},"
                        + "\"defaults\":{\"region\":\"us-east-1\",\"account_id\":\"000000000000\"},"
                        + "\"ui\":{\"enabled\":false,\"port\":4500}}",
                JacksonConfig.jsonMapper().writeValueAsString(info));
    }

    // Catches: contributors of one section running in CDI's iteration order instead of by class name.
    // Both contributors share a section and are handed over in reverse on purpose.
    @Test
    void info_runsTheContributorsOfOneSectionInClassNameOrder() {
        EmulatorConfig manifestConfig = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);

        Map<?, ?> info = (Map<?, ?>) new EmulatorInfoController(serviceRegistry, initLifecycleState, storageFactory,
                resettables, containerTeardowns, certificateAuthority, manifestConfig,
                contributors(new BetaTrailingContributor(), new AlphaTrailingContributor()), Set::of)
                .info().getEntity();

        List<?> keys = new ArrayList<>(info.keySet());
        assertEquals(List.of("alpha", "beta"), keys.subList(keys.size() - 2, keys.size()));
    }

    static final class AlphaTrailingContributor implements InfoContributor {
        @Override
        public Section section() {
            return Section.TRAILING;
        }

        @Override
        public void contribute(Map<String, Object> body) {
            body.put("alpha", 1);
        }
    }

    static final class BetaTrailingContributor implements InfoContributor {
        @Override
        public Section section() {
            return Section.TRAILING;
        }

        @Override
        public void contribute(Map<String, Object> body) {
            body.put("beta", 2);
        }
    }

    private EmulatorInfoController manifestController() {
        EmulatorConfig manifestConfig = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        return new EmulatorInfoController(serviceRegistry, initLifecycleState, storageFactory,
                resettables, containerTeardowns, certificateAuthority, manifestConfig,
                contributors(new DynamoDbInfoContributor(dynamoDbBackendSelector), new UiInfoContributor(manifestConfig)),
                Set::of);
    }

    @SuppressWarnings("unchecked")
    private static Instance<InfoContributor> contributors(InfoContributor... contributors) {
        Instance<InfoContributor> instance = mock(Instance.class);
        when(instance.iterator()).thenAnswer(invocation -> new ArrayList<>(List.of(contributors)).iterator());
        return instance;
    }

    @Test
    @DisplayName("Should stop every managed container before wiping storage on reset")
    void reset_stopsManagedContainersBeforeClearingStorage() {
        when(containerTeardowns.iterator()).thenReturn(List.of(sageMakerTeardown, batchTeardown).iterator());
        when(resettables.iterator()).thenReturn(List.of(resettable).iterator());

        controller.reset();

        InOrder order = inOrder(sageMakerTeardown, batchTeardown, storageFactory, resettable);
        order.verify(sageMakerTeardown).stopManagedContainers();
        order.verify(batchTeardown).stopManagedContainers();
        order.verify(storageFactory).clearAll(anySet());
        order.verify(resettable).clear();
    }

    @Test
    @DisplayName("Should continue tearing down other containers and still wipe storage when one teardown fails")
    void reset_continuesAfterATeardownFailure() {
        doThrow(new IllegalStateException("docker daemon unreachable"))
                .when(sageMakerTeardown).stopManagedContainers();
        when(containerTeardowns.iterator()).thenReturn(List.of(sageMakerTeardown, batchTeardown).iterator());
        when(resettables.iterator()).thenReturn(List.<Resettable>of().iterator());

        controller.reset();

        verify(batchTeardown).stopManagedContainers();
        verify(storageFactory).clearAll(anySet());
    }

    @Test
    @DisplayName("Should call beforeReset on every service before the wipe and afterReset after every clear")
    void reset_bracketsTheWipeWithBeforeAndAfterHooks() {
        Resettable second = mock(Resettable.class);
        when(containerTeardowns.iterator()).thenReturn(List.<ContainerTeardown>of().iterator());
        when(resettables.iterator()).thenReturn(List.of(resettable, second).iterator());

        controller.reset();

        InOrder order = inOrder(storageFactory, resettable, second);
        order.verify(resettable).beforeReset();
        order.verify(second).beforeReset();
        order.verify(storageFactory).clearAll(anySet());
        order.verify(resettable).clear();
        order.verify(second).clear();
        order.verify(second).afterReset();
        order.verify(resettable).afterReset();
    }

    @Test
    @DisplayName("Should still call afterReset when the storage wipe fails, then rethrow")
    void reset_runsAfterResetWhenTheWipeFails() {
        doThrow(new IllegalStateException("wipe failed")).when(storageFactory).clearAll(anySet());
        when(containerTeardowns.iterator()).thenReturn(List.<ContainerTeardown>of().iterator());
        when(resettables.iterator()).thenReturn(List.of(resettable).iterator());

        assertThrows(IllegalStateException.class, controller::reset);

        verify(resettable).beforeReset();
        verify(resettable).afterReset();
        verify(resettable, never()).clear();
    }

    @Test
    @DisplayName("Should call afterReset on every service, even those after a beforeReset that failed, then rethrow")
    void reset_runsAfterResetOnEveryServiceWhenABeforeResetFails() {
        Resettable failing = mock(Resettable.class);
        Resettable later = mock(Resettable.class);
        doThrow(new IllegalStateException("drain timed out")).when(failing).beforeReset();
        when(containerTeardowns.iterator()).thenReturn(List.of(sageMakerTeardown).iterator());
        when(resettables.iterator()).thenReturn(List.of(resettable, failing, later).iterator());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, controller::reset);

        assertEquals("drain timed out", thrown.getMessage());
        // The teardown already shut down the pools that afterReset() restores, so the service
        // whose beforeReset() never ran needs afterReset() just as much as the ones that ran.
        InOrder order = inOrder(sageMakerTeardown, resettable, failing, later);
        order.verify(sageMakerTeardown).stopManagedContainers();
        order.verify(resettable).beforeReset();
        order.verify(failing).beforeReset();
        order.verify(later).afterReset();
        order.verify(failing).afterReset();
        order.verify(resettable).afterReset();
        verify(later, never()).beforeReset();
        verify(storageFactory, never()).clearAll(anySet());
        verify(resettable, never()).clear();
        verify(later, never()).clear();
    }

    @Test
    void resetBeforeFirstServiceUseClearsPersistedStoresAndPreservesTls() throws IOException {
        StorageSettings settings = persistentSettings();
        TypeReference<Map<String, String>> type = new TypeReference<>() {};
        StorageFactory first = new StorageFactory(settings);
        try {
            first.create("ssm", "ssm-parameters.json", type).put("parameter", "value");
        } finally {
            first.shutdownAll();
        }
        Path tls = Files.createDirectories(tempDir.resolve("tls"));
        Files.writeString(tls.resolve("floci-root-ca.key"), "keep-key");
        Files.writeString(tls.resolve("floci-server.metadata.json"), "keep-metadata");
        when(resettables.iterator()).thenReturn(List.<Resettable>of().iterator());
        when(containerTeardowns.iterator()).thenReturn(List.<ContainerTeardown>of().iterator());

        StorageFactory second = new StorageFactory(settings);
        try {
            EmulatorInfoController restarted = new EmulatorInfoController(serviceRegistry, initLifecycleState, second,
                    resettables, containerTeardowns, certificateAuthority, config, infoContributors, Set::of);
            assertEquals(Map.of("status", "OK"), restarted.reset().getEntity());
            assertEquals(Optional.empty(), second.create("ssm", "ssm-parameters.json", type).get("parameter"));
            assertEquals("keep-key", Files.readString(tls.resolve("floci-root-ca.key")));
            assertEquals("keep-metadata", Files.readString(tls.resolve("floci-server.metadata.json")));
        } finally {
            second.shutdownAll();
        }
    }

    @Test
    void resetKeepsCachedPriceListsAndConfiguredFixtures() throws IOException {
        Path unopenedStore = Files.writeString(Files.createDirectories(tempDir.resolve("ssm"))
                .resolve("ssm-parameters.json"), "{}");
        Path priceList = Files.writeString(Files.createDirectories(tempDir.resolve("pricing/AmazonEC2"))
                .resolve("us-east-1.json"), "{}");
        Path aiFixture = Files.writeString(tempDir.resolve("ai-mock-config.json"), "{}");
        Path sfnFixture = Files.writeString(tempDir.resolve("sfn-mock-config.json"), "{}");
        Path pricingSnapshot = Files.writeString(tempDir.resolve("pricing-snapshot.json"), "{}");
        Path partnerBoundaries = Files.writeString(tempDir.resolve("partner-boundaries.json"), "{}");
        Path prefixLists = Files.writeString(tempDir.resolve("managed-prefix-lists.json"), "{}");
        Path cognitoPools = Files.writeString(tempDir.resolve("trusted-cognito-pools.json"), "{}");
        Path regionMigration = Files.writeString(tempDir.resolve("region-migration.json"), "{}");
        Path dockerConfigDir = Files.createDirectories(tempDir.resolve("docker"));
        Path dockerLogins = Files.writeString(dockerConfigDir.resolve("config.json"), "{}");
        EmulatorConfig resetConfig = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(resetConfig.storage().persistentPath()).thenReturn(tempDir.toString());
        when(resetConfig.aiMockConfigFile()).thenReturn(Optional.of(aiFixture.toString()));
        when(resetConfig.services().stepfunctions().mockConfigFile()).thenReturn(Optional.of(sfnFixture.toString()));
        when(resetConfig.services().pricing().snapshotPath()).thenReturn(Optional.of(pricingSnapshot.toString()));
        when(resetConfig.services().iam().partnerPermissionBoundariesPath())
                .thenReturn(Optional.of(partnerBoundaries.toString()));
        when(resetConfig.services().ec2().managedPrefixListCatalogPath())
                .thenReturn(Optional.of(prefixLists.toString()));
        when(resetConfig.services().appsync().trustedCognitoPoolsFile())
                .thenReturn(Optional.of(cognitoPools.toString()));
        when(resetConfig.storage().regionMigrationFile()).thenReturn(Optional.of(regionMigration.toString()));
        when(resetConfig.docker().dockerConfigPath()).thenReturn(Optional.of(dockerConfigDir.toString()));
        when(resettables.iterator()).thenReturn(List.<Resettable>of().iterator());
        when(containerTeardowns.iterator()).thenReturn(List.<ContainerTeardown>of().iterator());

        StorageFactory factory = new StorageFactory(persistentSettings());
        try {
            new EmulatorInfoController(serviceRegistry, initLifecycleState, factory,
                    resettables, containerTeardowns, certificateAuthority, config, infoContributors,
                    new AwsResetPreservedPaths(resetConfig, mock(ServiceConfigAccess.class))).reset();
        } finally {
            factory.shutdownAll();
        }

        assertFalse(Files.exists(unopenedStore));
        assertTrue(Files.exists(priceList));
        assertTrue(Files.exists(aiFixture));
        assertTrue(Files.exists(sfnFixture));
        assertTrue(Files.exists(pricingSnapshot));
        assertTrue(Files.exists(partnerBoundaries));
        assertTrue(Files.exists(prefixLists));
        assertTrue(Files.exists(cognitoPools));
        assertTrue(Files.exists(regionMigration));
        assertTrue(Files.exists(dockerLogins));
    }

    /** A run in memory writes no file, so what lies in its data directory is an earlier run's, or a seed. */
    @Test
    void resetInMemoryKeepsTheStoresOfAnEarlierRun() throws IOException {
        TypeReference<Map<String, String>> type = new TypeReference<>() {};
        StorageFactory earlier = new StorageFactory(settings("persistent"));
        try {
            earlier.create("ssm", "ssm-parameters.json", type).put("parameter", "value");
            earlier.create("sqs", "sqs-queues.json", type).put("queue", "value");
        } finally {
            earlier.shutdownAll();
        }
        Path journal = Files.writeString(tempDir.resolve("s3-objects.wal"), "journal");
        EmulatorConfig resetConfig = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(resetConfig.storage().persistentPath()).thenReturn(tempDir.toString());
        when(resetConfig.storage().mode()).thenReturn("memory");
        when(resettables.iterator()).thenReturn(List.<Resettable>of().iterator());
        when(containerTeardowns.iterator()).thenReturn(List.<ContainerTeardown>of().iterator());

        StorageFactory inMemory = new StorageFactory(settings("memory"));
        try {
            StorageBackend<String, String> used = inMemory.create("ssm", "ssm-parameters.json", type);
            used.put("parameter", "of this run");
            new EmulatorInfoController(serviceRegistry, initLifecycleState, inMemory,
                    resettables, containerTeardowns, certificateAuthority, config, infoContributors,
                    new AwsResetPreservedPaths(resetConfig, mock(ServiceConfigAccess.class))).reset();
            assertEquals(Optional.empty(), used.get("parameter"));
        } finally {
            inMemory.shutdownAll();
        }

        StorageFactory again = new StorageFactory(settings("persistent"));
        try {
            assertEquals(Optional.of("value"), again.create("ssm", "ssm-parameters.json", type).get("parameter"));
            assertEquals(Optional.of("value"), again.create("sqs", "sqs-queues.json", type).get("queue"));
            assertTrue(Files.exists(journal));
        } finally {
            again.shutdownAll();
        }
    }

    private StorageSettings persistentSettings() {
        return settings("persistent");
    }

    private StorageSettings settings(String mode) {
        StorageSettings settings = mock(StorageSettings.class);
        when(settings.persistentPath()).thenReturn(tempDir.toString());
        when(settings.configPrefix()).thenReturn("floci");
        lenient().when(settings.mode()).thenReturn(mode);
        return settings;
    }

    @Test
    void aResetThatCannotTellWhatToKeepChangesNothing() {
        StorageException failure = new StorageException("cannot list the data directory", new IOException());
        lenient().when(containerTeardowns.iterator()).thenReturn(List.of(sageMakerTeardown).iterator());
        when(resettables.iterator()).thenReturn(List.of(resettable).iterator());

        assertSame(failure, assertThrows(StorageException.class, resetThatCannotTellWhatToKeep(failure)::reset));

        InOrder rollback = inOrder(resettable);
        rollback.verify(resettable).checkReset();
        rollback.verify(resettable).cancelResetCheck();
        verifyNoMoreInteractions(resettable);
        verifyNoInteractions(sageMakerTeardown, storageFactory);
    }

    @Test
    void aServicesRefusalComesBeforeAResetThatCannotTellWhatToKeep() {
        IllegalStateException refusal = new IllegalStateException("backend refuses reset");
        doThrow(refusal).when(resettable).checkReset();
        when(resettables.iterator()).thenReturn(List.of(resettable).iterator());

        assertSame(refusal, assertThrows(IllegalStateException.class,
                resetThatCannotTellWhatToKeep(new StorageException("cannot list", new IOException()))::reset));
    }

    private EmulatorInfoController resetThatCannotTellWhatToKeep(StorageException failure) {
        return new EmulatorInfoController(serviceRegistry, initLifecycleState, storageFactory, resettables,
                containerTeardowns, certificateAuthority, config, infoContributors, () -> {
                    throw failure;
                });
    }

    @Test
    void resetRefusedByPreflightChangesNothing() {
        Resettable refusing = mock(Resettable.class);
        IllegalStateException refusal = new IllegalStateException("backend refuses reset");
        doThrow(refusal).when(refusing).checkReset();
        lenient().when(containerTeardowns.iterator()).thenReturn(List.of(sageMakerTeardown).iterator());
        when(resettables.iterator()).thenReturn(List.of(resettable, refusing).iterator());

        assertSame(refusal, assertThrows(IllegalStateException.class, controller::reset));

        verify(resettable).checkReset();
        verify(refusing).checkReset();
        InOrder rollback = inOrder(refusing, resettable);
        rollback.verify(refusing).cancelResetCheck();
        rollback.verify(resettable).cancelResetCheck();
        verifyNoMoreInteractions(resettable, refusing);
        verify(sageMakerTeardown, never()).stopManagedContainers();
        verifyNoInteractions(storageFactory);
    }
}
