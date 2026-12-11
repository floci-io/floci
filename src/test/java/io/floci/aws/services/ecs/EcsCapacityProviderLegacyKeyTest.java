package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ecs.model.CapacityProvider;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * Capacity providers stored under their bare name, and account settings stored without a region, from
 * before their keys carried the region: each stays in the region it belongs to and is re-filed on its
 * next write.
 */
class EcsCapacityProviderLegacyKeyTest {

    private static final String REGION = EcsServiceFixtures.REGION;
    private static final String OTHER = "eu-west-1";
    private static final String NAME = "legacy-cp";
    private static final String LEGACY_ARN =
            "arn:aws:ecs:" + REGION + ":000000000000:capacity-provider/" + NAME;
    private static final String ROOT = "arn:aws:iam::000000000000:root";
    private static final String SETTING = "awsvpcTrunking";

    @Test
    void aLegacyProviderStaysInItsRegionAndIsRefiledOnItsNextWrite() {
        AccountAwareStorageBackend<CapacityProvider> providers =
                AccountAwareStorageBackend.inMemory(EcsServiceFixtures.ACCOUNT);
        providers.put(NAME, legacyProvider());
        EcsService service = EcsServiceFixtures.builder()
                .storageFactory(new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT)
                        .withStore("ecs-capacity-providers.json", providers))
                .build();

        assertEquals(List.of(LEGACY_ARN), arns(service.describeCapacityProviders(List.of(NAME), REGION)));
        assertTrue(service.describeCapacityProviders(List.of(NAME), OTHER).isEmpty());
        CapacityProvider other = service.createCapacityProvider(NAME, Map.of(), Map.of(), OTHER);
        service.updateCapacityProvider(NAME, Map.of(), REGION);

        assertEquals(Set.of(REGION + "::" + NAME, OTHER + "::" + NAME), Set.copyOf(providers.keys()));
        assertEquals(List.of(LEGACY_ARN), arns(service.describeCapacityProviders(List.of(NAME), REGION)));
        assertEquals(List.of(other.getCapacityProviderArn()),
                arns(service.describeCapacityProviders(List.of(NAME), OTHER)));
    }

    @Test
    void deletingALegacyProviderRetainsItsStateAcrossReloadUntilItsNameIsReused() {
        AccountAwareStorageBackend<CapacityProvider> providers =
                AccountAwareStorageBackend.inMemory(EcsServiceFixtures.ACCOUNT);
        providers.put(NAME, legacyProvider());
        InMemoryStorageFactory storage = new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT)
                .withStore("ecs-capacity-providers.json", providers);
        EcsService service = EcsServiceFixtures.builder().storageFactory(storage).build();
        assertTrue(arns(service.describeCapacityProviders(List.of(), REGION)).contains(LEGACY_ARN));
        CapacityProvider response = service.deleteCapacityProvider(LEGACY_ARN, REGION);
        assertTrue(service.describeCapacityProviders(List.of(), REGION).stream()
                .noneMatch(provider -> NAME.equals(provider.getName())));
        assertEquals("DEPROVISIONING", response.getStatus());
        assertEquals("DELETE_IN_PROGRESS", response.getUpdateStatus());
        assertEquals(Set.of(REGION + "::" + NAME), Set.copyOf(providers.keys()));

        EcsService restored = EcsServiceFixtures.builder().storageFactory(storage).build();
        CapacityProvider deleted = restored.describeCapacityProviders(List.of(NAME), REGION).getFirst();
        assertEquals(LEGACY_ARN, deleted.getCapacityProviderArn());
        assertEquals("INACTIVE", deleted.getStatus());
        assertEquals("DELETE_COMPLETE", deleted.getUpdateStatus());
        assertNull(restored.findActiveCapacityProvider(LEGACY_ARN, REGION));
        assertEquals(Map.of("team", "batch"), restored.storedTags(LEGACY_ARN));
        AwsException tagFailure = assertThrows(AwsException.class,
                () -> restored.tagResource(LEGACY_ARN, Map.of("team", "other")));
        assertEquals("InvalidParameterException", tagFailure.getErrorCode());
        assertTrue(restored.describeCapacityProviders(List.of(), REGION).stream()
                .noneMatch(provider -> NAME.equals(provider.getName())));
        AwsException update = assertThrows(AwsException.class,
                () -> restored.updateCapacityProvider(NAME, Map.of(), REGION));
        assertEquals("InvalidParameterException", update.getErrorCode());

        restored.createCapacityProvider(NAME, Map.of(), Map.of(), REGION);
        List<CapacityProvider> replacements = restored.describeCapacityProviders(List.of(LEGACY_ARN), REGION);
        assertEquals(1, replacements.size());
        assertTrue(arns(restored.describeCapacityProviders(List.of(), REGION)).contains(LEGACY_ARN));
        assertEquals(Map.of(), restored.storedTags(LEGACY_ARN));
        assertEquals("ACTIVE", replacements.getFirst().getStatus());
        assertEquals("CREATE_COMPLETE", replacements.getFirst().getUpdateStatus());
    }

    @Test
    void namedLookupsAndWarmListingsDoNotScanDeletionHistory() {
        AccountAwareStorageBackend<CapacityProvider> providers =
                spy(AccountAwareStorageBackend.<CapacityProvider>inMemory(EcsServiceFixtures.ACCOUNT));
        providers.put(NAME, legacyProvider());
        EcsService service = EcsServiceFixtures.builder()
                .storageFactory(new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT)
                        .withStore("ecs-capacity-providers.json", providers))
                .build();
        assertTrue(arns(service.describeCapacityProviders(List.of(), REGION)).contains(LEGACY_ARN));
        verify(providers).keysIncludingLegacyForAccount(eq(EcsServiceFixtures.ACCOUNT), any());
        clearInvocations(providers);

        service.deleteCapacityProvider(NAME, REGION);
        assertTrue(service.describeCapacityProviders(List.of("unknown"), REGION).isEmpty());
        assertTrue(service.describeCapacityProviders(List.of(LEGACY_ARN), OTHER).isEmpty());
        assertTrue(service.describeCapacityProviders(List.of(LEGACY_ARN.replace(":ecs:", ":s3:")), REGION).isEmpty());
        String clusterArn = LEGACY_ARN.replace(":capacity-provider/", ":cluster/");
        assertTrue(service.describeCapacityProviders(List.of(clusterArn), REGION).isEmpty());
        assertEquals(List.of(LEGACY_ARN), arns(service.describeCapacityProviders(List.of(LEGACY_ARN), REGION)));
        assertTrue(service.describeCapacityProviders(List.of(), REGION).stream().noneMatch(CapacityProvider::deleted));
        verify(providers, never()).keysIncludingLegacyForAccount(eq(EcsServiceFixtures.ACCOUNT), any());
    }

    @Test
    void aPreAccountProviderIsListedAndMigratedOnlyWhenWritten() {
        InMemoryStorage<String, CapacityProvider> raw = new InMemoryStorage<>();
        raw.put(NAME, legacyProvider());
        EcsService service = EcsServiceFixtures.builder()
                .storageFactory(new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT)
                        .withStore("ecs-capacity-providers.json", raw))
                .build();

        assertTrue(arns(service.describeCapacityProviders(List.of(), REGION)).contains(LEGACY_ARN));
        assertEquals(Map.of("team", "batch"), service.storedTags(LEGACY_ARN));
        assertEquals(Set.of(NAME), raw.keys());
        service.deleteCapacityProvider(NAME, REGION);
        assertEquals(Set.of(EcsServiceFixtures.ACCOUNT + "/" + REGION + "::" + NAME), raw.keys());
        assertEquals("INACTIVE", service.describeCapacityProviders(List.of(NAME), REGION).getFirst().getStatus());
    }

    @Test
    void aFailedMigrationLeavesTheLegacyProviderAvailableForRetry() {
        AccountAwareStorageBackend<CapacityProvider> providers =
                spy(AccountAwareStorageBackend.<CapacityProvider>inMemory(EcsServiceFixtures.ACCOUNT));
        providers.put(NAME, legacyProvider());
        EcsService service = EcsServiceFixtures.builder()
                .storageFactory(new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT)
                        .withStore("ecs-capacity-providers.json", providers))
                .build();
        doThrow(new IllegalStateException("batch refused")).doCallRealMethod()
                .when(providers).applyRemovingLegacy(eq(EcsServiceFixtures.ACCOUNT), any(), any());

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> service.deleteCapacityProvider(NAME, REGION));
        assertEquals("batch refused", failure.getMessage());
        assertEquals(Set.of(NAME), Set.copyOf(providers.keys()));
        assertEquals("ACTIVE", service.findActiveCapacityProvider(LEGACY_ARN, REGION).getStatus());

        service.deleteCapacityProvider(NAME, REGION);
        assertEquals("INACTIVE", service.describeCapacityProviders(List.of(LEGACY_ARN), REGION).getFirst().getStatus());
    }

    @Test
    void aLegacyAccountSettingIsTheDefaultRegionsAndIsRefiledOnItsNextWrite() {
        AccountAwareStorageBackend<String> settings = AccountAwareStorageBackend.inMemory(EcsServiceFixtures.ACCOUNT);
        settings.put(ROOT + "::" + SETTING, "enabled");
        EcsService service = EcsServiceFixtures.builder()
                .storageFactory(new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT)
                        .withStore("ecs-account-settings.json", settings))
                .build();

        assertEquals(List.of("enabled"), values(service, REGION));
        assertTrue(values(service, OTHER).isEmpty());

        service.putAccountSetting(SETTING, "disabled", null, REGION);

        assertEquals(List.of(REGION + "::" + ROOT + "::" + SETTING), List.copyOf(settings.keys()));
        assertEquals(List.of("disabled"), values(service, REGION));
    }

    private static CapacityProvider legacyProvider() {
        CapacityProvider cp = new CapacityProvider();
        cp.setName(NAME);
        cp.setCapacityProviderArn(LEGACY_ARN);
        cp.setStatus("ACTIVE");
        cp.setType("EC2_AUTOSCALING");
        cp.setTags(Map.of("team", "batch"));
        return cp;
    }

    private static List<String> arns(List<CapacityProvider> providers) {
        return providers.stream().map(CapacityProvider::getCapacityProviderArn).toList();
    }

    private static List<String> values(EcsService service, String region) {
        return service.listAccountSettings(SETTING, null, null, false, null, null, region).settings().stream()
                .map(EcsService.AccountSetting::value)
                .toList();
    }
}
