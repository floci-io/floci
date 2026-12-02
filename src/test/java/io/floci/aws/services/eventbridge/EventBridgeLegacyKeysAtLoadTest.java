package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.eventbridge.model.ApiDestination;
import io.floci.aws.services.eventbridge.model.Archive;
import io.floci.aws.services.eventbridge.model.ArchivedEvent;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.eventbridge.model.Replay;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.Target;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Resources saved before stores kept accounts apart sit under bare keys, and they are the default account's. At load
 * they move into the default account, so a call of another account naming one finds nothing and cannot take it.
 */
class EventBridgeLegacyKeysAtLoadTest {
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String BUS_KEY = "bus:" + REGION + ":orders";
    private static final String RULE_KEY = "rule:" + REGION + ":default/nightly";
    private static final String ARCHIVE_KEY = "archive:" + REGION + ":billing";
    private static final String REPLAY_KEY = "replay:" + REGION + ":rerun";
    private static final String CONNECTION_KEY = "connection:" + REGION + ":saved";
    private static final String TARGET_KEY = "target:" + REGION + ":default/nightly";
    private static final String ARCHIVED_EVENTS_KEY = "archived:" + REGION + ":billing";
    private static final String DESTINATION_KEY = "api-destination:" + REGION + ":hook";

    private final InMemoryStorage<String, EventBus> buses = new InMemoryStorage<>();
    private final InMemoryStorage<String, Rule> rules = new InMemoryStorage<>();
    private final InMemoryStorage<String, Archive> archives = new InMemoryStorage<>();
    private final InMemoryStorage<String, Replay> replays = new InMemoryStorage<>();
    private final InMemoryStorage<String, Connection> connections = new InMemoryStorage<>();
    private final InMemoryStorage<String, List<Target>> targets = new InMemoryStorage<>();
    private final InMemoryStorage<String, List<ArchivedEvent>> archivedEvents = new InMemoryStorage<>();
    private final InMemoryStorage<String, ApiDestination> destinations = new InMemoryStorage<>();

    /** The move runs from the service's start-up hook, over every one of its eight stores. */
    @Test
    void legacyResourcesMoveIntoTheDefaultAccountAtLoad() {
        saveLegacyResources();
        EventBus othersBus = new EventBus("orders",
                "arn:aws:events:" + REGION + ":" + OTHER + ":event-bus/orders", null, Instant.now());
        buses.put(OTHER + "/" + BUS_KEY, othersBus);

        service(ACCOUNT).init();

        assertEquals(Set.of(ACCOUNT + "/" + BUS_KEY, OTHER + "/" + BUS_KEY), buses.keys());
        assertEquals(Set.of(ACCOUNT + "/" + RULE_KEY), rules.keys());
        assertEquals(Set.of(ACCOUNT + "/" + ARCHIVE_KEY), archives.keys());
        assertEquals(Set.of(ACCOUNT + "/" + REPLAY_KEY), replays.keys());
        assertEquals(Set.of(ACCOUNT + "/" + CONNECTION_KEY), connections.keys());
        assertEquals(Set.of(ACCOUNT + "/" + TARGET_KEY), targets.keys());
        assertEquals(Set.of(ACCOUNT + "/" + ARCHIVED_EVENTS_KEY), archivedEvents.keys());
        assertEquals(Set.of(ACCOUNT + "/" + DESTINATION_KEY), destinations.keys());
    }

    @Test
    void anotherAccountFindsNoLegacyResourceByNameOnceLoaded() {
        saveLegacyResources();
        service(ACCOUNT).init();
        EventBridgeService other = service(OTHER);

        assertNotFound(() -> other.describeArchive("billing", REGION));
        assertNotFound(() -> other.describeReplay("rerun", REGION));
        assertNotFound(() -> other.describeRule("nightly", null, REGION));
        assertNotFound(() -> other.describeEventBus("orders", REGION));

        EventBridgeService own = service(ACCOUNT);
        assertEquals("billing", own.describeArchive("billing", REGION).getArchiveName());
        assertEquals("rerun", own.describeReplay("rerun", REGION).getReplayName());
        assertEquals("nightly", own.describeRule("nightly", null, REGION).getName());
        assertEquals("orders", own.describeEventBus("orders", REGION).getName());
    }

    private void saveLegacyResources() {
        buses.put(BUS_KEY, new EventBus("orders",
                "arn:aws:events:" + REGION + ":" + ACCOUNT + ":event-bus/orders", null, Instant.now()));
        Rule rule = new Rule();
        rule.setName("nightly");
        rule.setEventBusName("default");
        rule.setArn("arn:aws:events:" + REGION + ":" + ACCOUNT + ":rule/nightly");
        rules.put(RULE_KEY, rule);
        Archive archive = new Archive();
        archive.setArchiveName("billing");
        archives.put(ARCHIVE_KEY, archive);
        Replay replay = new Replay();
        replay.setReplayName("rerun");
        replays.put(REPLAY_KEY, replay);
        Connection connection = new Connection();
        connection.setName("saved");
        connection.setConnectionArn("arn:aws:events:" + REGION + ":" + ACCOUNT + ":connection/saved/abc");
        connections.put(CONNECTION_KEY, connection);
        targets.put(TARGET_KEY,
                List.of(new Target("t1", "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":queue", null, null)));
        archivedEvents.put(ARCHIVED_EVENTS_KEY, List.of(new ArchivedEvent()));
        ApiDestination destination = new ApiDestination();
        destination.setName("hook");
        destination.setArn("arn:aws:events:" + REGION + ":" + ACCOUNT + ":api-destination/hook/def");
        destinations.put(DESTINATION_KEY, destination);
    }

    private static void assertNotFound(Runnable call) {
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, call::run).getErrorCode());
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
        return new EventBridgeService(new AccountAwareStorageBackend<>(buses, context, ACCOUNT),
                new AccountAwareStorageBackend<>(rules, context, ACCOUNT),
                new AccountAwareStorageBackend<>(targets, context, ACCOUNT),
                new AccountAwareStorageBackend<>(archives, context, ACCOUNT),
                new AccountAwareStorageBackend<>(archivedEvents, context, ACCOUNT),
                new AccountAwareStorageBackend<>(replays, context, ACCOUNT),
                new AccountAwareStorageBackend<>(connections, context, ACCOUNT),
                new AccountAwareStorageBackend<>(destinations, context, ACCOUNT),
                regions, JacksonConfig.jsonMapper(), null, null, null, null, null, null);
    }
}
