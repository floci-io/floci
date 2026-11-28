package io.floci.aws.services.eventbridge;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.eventbridge.model.Connection;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The secret a connection keeps its credentials in, which a Step Functions HTTP task's permissions ask for. A
 * connection saved before stores kept accounts apart sits under a bare key of the default account; the HTTP call
 * itself still finds it, so the permission lookup must too, without moving it.
 */
class EventBridgeConnectionSecretLookupTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String CONNECTION_ARN = "arn:aws:events:" + REGION + ":" + ACCOUNT + ":connection/saved/abc";
    private static final String SECRET_ARN = "arn:aws:secretsmanager:" + REGION + ":" + ACCOUNT
            + ":secret:events!connection/saved/abc-XyZ";

    @Test
    void aConnectionSavedUnderABareKeyStillNamesItsSecretAndStaysWhereItIs() {
        InMemoryStorage<String, Connection> raw = new InMemoryStorage<>();
        String bareKey = "connection:" + REGION + ":saved";
        raw.put(bareKey, connection());
        EventBridgeService service = service(new AccountAwareStorageBackend<>(raw, null, ACCOUNT));

        assertEquals(Optional.of(SECRET_ARN), service.recorded(CONNECTION_ARN, "SecretArn"));
        assertEquals(Set.of(bareKey), raw.keys());
    }

    @Test
    void aConnectionOfAnotherAccountUnderABareKeyNamesNoSecret() {
        InMemoryStorage<String, Connection> raw = new InMemoryStorage<>();
        raw.put("connection:" + REGION + ":saved", connection());
        EventBridgeService service = service(new AccountAwareStorageBackend<>(raw, null, ACCOUNT));

        assertEquals(Optional.empty(), service.recorded(CONNECTION_ARN.replace(ACCOUNT, "222222222222"), "SecretArn"));
    }

    private static Connection connection() {
        Connection connection = new Connection();
        connection.setName("saved");
        connection.setConnectionArn(CONNECTION_ARN);
        connection.setSecretArn(SECRET_ARN);
        return connection;
    }

    private static EventBridgeService service(AccountAwareStorageBackend<Connection> connections) {
        return new EventBridgeService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), connections,
                new InMemoryStorage<>(), new RegionResolver(REGION, ACCOUNT), new ObjectMapper(), null, null, null, null,
                null, null);
    }
}
