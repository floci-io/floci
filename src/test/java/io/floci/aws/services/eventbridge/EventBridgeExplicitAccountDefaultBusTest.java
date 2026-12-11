package io.floci.aws.services.eventbridge;

import io.floci.aws.services.eventbridge.EventBridgeTargetLookupFixtures.RawStores;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A publish that names the account of the bus, as S3 does for an object another account wrote into a
 * bucket, sets up that account's default bus, and leaves the caller's account without one.
 */
class EventBridgeExplicitAccountDefaultBusTest {

    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String CALLER = "222222222222";
    private static final String BUS_OWNER = "111111111111";
    private static final String REGION = "us-east-1";

    @Test
    void publishToAnotherAccountCreatesOnlyThatAccountsDefaultBus() {
        RawStores stores = RawStores.inMemory();
        EventBridgeService service = EventBridgeTargetLookupFixtures.calledBy(CALLER, DEFAULT_ACCOUNT, REGION, stores);
        StorageBackend<String, EventBus> buses = stores.buses();

        service.putEvents(List.of(Map.of("Source", "aws.s3", "DetailType", "Object Created", "Detail", "{}")),
                REGION, BUS_OWNER);

        assertEquals(Set.of(BUS_OWNER + "/bus:" + REGION + ":default"), buses.keys());
        EventBus bus = buses.get(BUS_OWNER + "/bus:" + REGION + ":default").orElseThrow();
        assertEquals("arn:aws:events:" + REGION + ":" + BUS_OWNER + ":event-bus/default", bus.getArn());
    }
}
