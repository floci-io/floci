package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.eventbridge.model.ApiDestination;
import io.floci.aws.services.eventbridge.model.Connection;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * A connection or API destination saved before stores kept accounts apart sits under a bare key of the default
 * account. A call of another account naming it reads its own account's namespace: it finds nothing and leaves the
 * default account's entry where it is, while the default account still reads it and takes it into its own partition.
 */
class EventBridgeLegacyByNameOwnerTest {
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String CONNECTION_KEY = "connection:" + REGION + ":saved";
    private static final String CONNECTION_ARN = "arn:aws:events:" + REGION + ":" + ACCOUNT + ":connection/saved/abc";
    private static final String DESTINATION_KEY = "api-destination:" + REGION + ":hook";
    private static final String DESTINATION_ARN = "arn:aws:events:" + REGION + ":" + ACCOUNT
            + ":api-destination/hook/def";

    /** Raw keys whose next read finds nothing, as if another request deleted the entry after a scan listed it. */
    private final Set<String> deletedOnRead = new HashSet<>();
    private final InMemoryStorage<String, Connection> connections = new DeletingOnRead<>(deletedOnRead);
    private final InMemoryStorage<String, ApiDestination> destinations = new DeletingOnRead<>(deletedOnRead);

    @Test
    void anotherAccountFindsNoLegacyConnectionByNameAndLeavesItInPlace() {
        connections.put(CONNECTION_KEY, connection());
        EventBridgeService other = service(OTHER);

        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> other.describeConnection("saved", REGION)).getErrorCode());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, () -> other.updateConnection(
                "saved", "changed", null, null, null, null, REGION)).getErrorCode());
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> other.deleteConnection("saved", REGION)).getErrorCode());
        assertEquals(Set.of(CONNECTION_KEY), connections.keys());

        Connection own = service(ACCOUNT).describeConnection("saved", REGION);
        assertEquals(CONNECTION_ARN, own.getConnectionArn());
        assertNull(own.getDescription());
        assertEquals(Set.of(ACCOUNT + "/" + CONNECTION_KEY), connections.keys());
    }

    @Test
    void anotherAccountCreatesItsOwnConnectionUnderTheNameOfALegacyOne() {
        connections.put(CONNECTION_KEY, connection());

        Connection created = service(OTHER).createConnection("saved", null, "API_KEY",
                "{\"ApiKeyAuthParameters\":{\"ApiKeyName\":\"k\",\"ApiKeyValue\":\"v\"}}", null, null, REGION);

        assertEquals(OTHER, created.getConnectionArn().split(":")[4]);
        assertEquals(Set.of(CONNECTION_KEY, OTHER + "/" + CONNECTION_KEY), connections.keys());
    }

    @Test
    void anotherAccountFindsNoLegacyApiDestinationByNameOrArnAndLeavesItInPlace() {
        destinations.put(DESTINATION_KEY, destination());
        EventBridgeService other = service(OTHER);

        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> other.describeApiDestination("hook", REGION)).getErrorCode());
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> other.deleteApiDestination("hook", REGION)).getErrorCode());
        assertNull(other.findApiDestinationByArn(DESTINATION_ARN, REGION));
        assertEquals(Set.of(DESTINATION_KEY), destinations.keys());

        assertEquals(DESTINATION_ARN, service(ACCOUNT).describeApiDestination("hook", REGION).getArn());
        assertEquals(Set.of(ACCOUNT + "/" + DESTINATION_KEY), destinations.keys());
    }

    /**
     * A list scans the caller's own keys and reads each one back. When the caller's entry is deleted in between, the
     * read back must not fall through to the bare key and take the default account's legacy entry instead.
     */
    @Test
    void aListWhoseOwnEntryIsDeletedMeanwhileDoesNotTakeTheLegacyOne() {
        connections.put(CONNECTION_KEY, connection());
        destinations.put(DESTINATION_KEY, destination());
        connections.put(OTHER + "/" + CONNECTION_KEY, connection());
        destinations.put(OTHER + "/" + DESTINATION_KEY, destination());
        deletedOnRead.add(OTHER + "/" + CONNECTION_KEY);
        deletedOnRead.add(OTHER + "/" + DESTINATION_KEY);
        EventBridgeService other = service(OTHER);

        assertEquals(List.of(), other.listConnections(null, null, REGION));
        assertEquals(List.of(), other.listApiDestinations(null, null, REGION));
        assertTrue(connections.keys().contains(CONNECTION_KEY));
        assertTrue(destinations.keys().contains(DESTINATION_KEY));
    }

    /** A service whose stores and resolver read {@code account} from the request, as they do in a running Floci. */
    private EventBridgeService service(String account) {
        RequestContext request = new RequestContext();
        request.setAccountId(account);
        @SuppressWarnings("unchecked")
        Instance<RequestContext> context = mock(Instance.class);
        when(context.get()).thenReturn(request);
        RegionResolver regions = spy(new RegionResolver(REGION, ACCOUNT));
        when(regions.getAccountId()).thenReturn(account);
        return new EventBridgeService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new AccountAwareStorageBackend<>(connections, context, ACCOUNT),
                new AccountAwareStorageBackend<>(destinations, context, ACCOUNT),
                regions, JacksonConfig.jsonMapper(), null, null, null, null, null, null);
    }

    private static Connection connection() {
        Connection connection = new Connection();
        connection.setName("saved");
        connection.setConnectionArn(CONNECTION_ARN);
        connection.setAuthorizationType("API_KEY");
        return connection;
    }

    private static ApiDestination destination() {
        ApiDestination destination = new ApiDestination();
        destination.setName("hook");
        destination.setArn(DESTINATION_ARN);
        destination.setConnectionArn(CONNECTION_ARN);
        return destination;
    }

    private static final class DeletingOnRead<V> extends InMemoryStorage<String, V> {
        private final Set<String> deletedOnRead;

        DeletingOnRead(Set<String> deletedOnRead) {
            this.deletedOnRead = deletedOnRead;
        }

        @Override
        public Optional<V> get(String key) {
            if (deletedOnRead.remove(key)) {
                delete(key);
                return Optional.empty();
            }
            return super.get(key);
        }
    }
}
