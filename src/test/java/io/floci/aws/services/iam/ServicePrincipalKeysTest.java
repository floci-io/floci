package io.floci.aws.services.iam;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServicePrincipalKeysTest {

    private static final String WORKSPACE = "arn:aws:aps:us-east-1:111111111111:workspace/ws-1";
    private static final String OTHER_WORKSPACE = "arn:aws:aps:us-east-1:111111111111:workspace/ws-2";

    private final AccountAwareStorageBackend<ServicePrincipalKeys.Key> store =
            AccountAwareStorageBackend.inMemory("000000000000");
    private final ServicePrincipalKeys keys = new ServicePrincipalKeys(store);

    @Test
    void aKeyIsALongTermKeyStandingForTheServiceActingForItsSource() {
        ServicePrincipalKeys.Key key = keys.issue("aps", WORKSPACE, "111111111111");

        assertTrue(key.accessKeyId().matches("AKIA[A-Z0-9]{16}"), key.accessKeyId());
        assertFalse(IamService.isTemporaryAccessKey(key.accessKeyId()));
        assertEquals(40, key.secretAccessKey().length());
        assertEquals("aps", key.service());
        assertEquals(WORKSPACE, key.sourceArn());
        assertEquals("111111111111", key.sourceAccount());
        assertEquals(Optional.of(key), keys.find(key.accessKeyId()));
        assertFalse(key.toString().contains(key.secretAccessKey()), key::toString);
    }

    @Test
    void theSameSourceIsHandedTheSameKeyAndAnotherSourceAnother() {
        ServicePrincipalKeys.Key key = keys.issue("aps", WORKSPACE, "111111111111");

        assertEquals(key, keys.issue("aps", WORKSPACE, "111111111111"));
        assertNotEquals(key.accessKeyId(), keys.issue("aps", OTHER_WORKSPACE, "111111111111").accessKeyId());
        assertNotEquals(key.accessKeyId(), keys.issue("ses", WORKSPACE, "111111111111").accessKeyId());
    }

    @Test
    void aKeyIsStoredInItsSourcesAccountAndFoundFromAnyOther() {
        ServicePrincipalKeys.Key key = keys.issue("aps", WORKSPACE, "111111111111");

        assertEquals(Optional.of(key), store.getForAccount("111111111111", key.accessKeyId()));
        assertTrue(store.getForAccount("000000000000", key.accessKeyId()).isEmpty());
        assertEquals(Optional.of(key), keys.find(key.accessKeyId()));
    }

    @Test
    void aKeyOutlivesARestartOfFloci(@TempDir Path dir) {
        Path file = dir.resolve("iam-service-principal-keys.json");
        ServicePrincipalKeys.Key key = new ServicePrincipalKeys(stored(file)).issue("aps", WORKSPACE, "111111111111");

        ServicePrincipalKeys restarted = new ServicePrincipalKeys(stored(file));

        assertEquals(Optional.of(key), restarted.find(key.accessKeyId()));
        assertEquals(key, restarted.issue("aps", WORKSPACE, "111111111111"));
    }

    private static AccountAwareStorageBackend<ServicePrincipalKeys.Key> stored(Path file) {
        PersistentStorage<String, ServicePrincipalKeys.Key> persistent =
                new PersistentStorage<>(file, new TypeReference<>() {});
        persistent.load();
        return new AccountAwareStorageBackend<>(persistent, null, "000000000000");
    }

    @Test
    void revokingASourceStopsEveryServicesKeyForItAndNoOther() {
        ServicePrincipalKeys.Key aps = keys.issue("aps", WORKSPACE, "111111111111");
        ServicePrincipalKeys.Key ses = keys.issue("ses", WORKSPACE, "111111111111");
        ServicePrincipalKeys.Key other = keys.issue("aps", OTHER_WORKSPACE, "111111111111");

        keys.revoke(WORKSPACE, "111111111111");

        assertTrue(keys.find(aps.accessKeyId()).isEmpty());
        assertTrue(keys.find(ses.accessKeyId()).isEmpty());
        assertEquals(Optional.of(other), keys.find(other.accessKeyId()));
        assertNotEquals(aps.accessKeyId(), keys.issue("aps", WORKSPACE, "111111111111").accessKeyId());
    }

    @Test
    void aResetRevokesEveryKeyWithTheStoreItWipes() {
        ServicePrincipalKeys.Key aps = keys.issue("aps", WORKSPACE, "111111111111");
        ServicePrincipalKeys.Key other = keys.issue("aps", OTHER_WORKSPACE, "111111111111");

        store.clear();

        assertTrue(keys.find(aps.accessKeyId()).isEmpty());
        assertTrue(keys.find(other.accessKeyId()).isEmpty());
        assertNotEquals(aps.accessKeyId(), keys.issue("aps", WORKSPACE, "111111111111").accessKeyId());
    }

    @Test
    void aKeyNeverIssuedIsNotFound() {
        assertTrue(keys.find("AKIAIOSFODNN7EXAMPLE").isEmpty());
        assertTrue(keys.find("ASIAIOSFODNN7EXAMPLE").isEmpty());
        assertTrue(keys.find(null).isEmpty());
    }
}
