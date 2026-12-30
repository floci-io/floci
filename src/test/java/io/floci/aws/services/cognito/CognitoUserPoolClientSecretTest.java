package io.floci.aws.services.cognito;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.model.UserPoolClientSecret;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

/** The secrets added to and deleted from an app client are stored, and an update beside the call loses neither. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoUserPoolClientSecretTest {

    private static final String SECRET = "a".repeat(24);

    private final ParkingStore<UserPoolClient> clients = new ParkingStore<>();
    private CognitoService service = service(clients);
    private String pool;
    private String client;

    @Test
    void anAddedSecretIsListedAfterARestart(@TempDir Path directory) {
        Path file = directory.resolve("cognito-clients.json");
        restart(file);
        createClient();
        String first = secrets().getFirst();

        service.addUserPoolClientSecret(client, SECRET, pool);

        restart(file);
        assertEquals(List.of(first, SECRET), secrets());
    }

    @Test
    void aDeletedSecretIsGoneAfterARestart(@TempDir Path directory) {
        Path file = directory.resolve("cognito-clients.json");
        restart(file);
        createClient();
        String first = service.listUserPoolClientSecrets(pool, client).getFirst().getClientSecretId();
        service.addUserPoolClientSecret(client, SECRET, pool);

        service.deleteUserPoolClientSecret(client, first, pool);

        restart(file);
        assertEquals(List.of(SECRET), secrets());
        assertNull(service.describeUserPoolClient(client).getClientSecret());
    }

    @Test
    void aSecretAddedWhileTheClientIsUpdatedIsKept() throws Exception {
        createClient();
        String first = secrets().getFirst();

        clients.parkNextWrite();
        assertOperationWaitsForParkedStore(clients, this::rename,
                () -> service.addUserPoolClientSecret(client, SECRET, pool));

        assertEquals("renamed", service.describeUserPoolClient(client).getClientName());
        assertEquals(List.of(first, SECRET), secrets());
    }

    @Test
    void aSecretDeletedWhileTheClientIsUpdatedStaysDeleted() throws Exception {
        createClient();
        String first = service.listUserPoolClientSecrets(pool, client).getFirst().getClientSecretId();
        service.addUserPoolClientSecret(client, SECRET, pool);

        clients.parkNextWrite();
        assertOperationWaitsForParkedStore(clients, this::rename,
                () -> service.deleteUserPoolClientSecret(client, first, pool));

        assertEquals("renamed", service.describeUserPoolClient(client).getClientName());
        assertEquals(List.of(SECRET), secrets());
    }

    private void createClient() {
        pool = service.createUserPool(Map.of("PoolName", "pool"), "us-east-1").getId();
        client = service.createUserPoolClient(pool, "client", true, false, List.of(), List.of()).getClientId();
    }

    private void rename() {
        service.updateUserPoolClient(pool, client, "renamed", null, null, null);
    }

    private List<String> secrets() {
        return service.listUserPoolClientSecrets(pool, client).stream()
                .map(UserPoolClientSecret::getClientSecretValue).toList();
    }

    /** Starts the service on the app clients the file has. */
    private void restart(Path file) {
        PersistentStorage<String, UserPoolClient> stored = new PersistentStorage<>(file, new TypeReference<>() { });
        stored.load();
        service = service(stored);
    }

    private static CognitoService service(StorageBackend<String, UserPoolClient> clients) {
        return new CognitoService(new InMemoryStorage<>(), clients, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), "http://localhost:4566", "cloudfront.net",
                new RegionResolver("us-east-1", "000000000000"), null, mock(AcmService.class));
    }
}
