package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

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
        InMemoryStorage<String, EventBus> buses = new InMemoryStorage<>();
        EventBridgeService service = serviceCalledBy(CALLER, buses);

        service.putEvents(List.of(Map.of("Source", "aws.s3", "DetailType", "Object Created", "Detail", "{}")),
                REGION, BUS_OWNER);

        assertEquals(Set.of(BUS_OWNER + "/bus:" + REGION + ":default"), buses.keys());
        EventBus bus = buses.get(BUS_OWNER + "/bus:" + REGION + ":default").orElseThrow();
        assertEquals("arn:aws:events:" + REGION + ":" + BUS_OWNER + ":event-bus/default", bus.getArn());
    }

    private static EventBridgeService serviceCalledBy(String account, InMemoryStorage<String, EventBus> buses) {
        RequestContext request = new RequestContext();
        request.setAccountId(account);
        @SuppressWarnings("unchecked")
        Instance<RequestContext> context = mock(Instance.class);
        when(context.get()).thenReturn(request);
        RegionResolver regions = spy(new RegionResolver(REGION, DEFAULT_ACCOUNT));
        when(regions.getAccountId()).thenReturn(account);
        return new EventBridgeService(new AccountAwareStorageBackend<>(buses, context, DEFAULT_ACCOUNT),
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, DEFAULT_ACCOUNT),
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, DEFAULT_ACCOUNT),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                regions, JacksonConfig.jsonMapper(), null, null, null, null, null, null);
    }
}
