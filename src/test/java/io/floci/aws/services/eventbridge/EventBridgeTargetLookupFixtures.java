package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridge.model.ApiDestination;
import io.floci.aws.services.eventbridge.model.Archive;
import io.floci.aws.services.eventbridge.model.ArchivedEvent;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.eventbridge.model.Replay;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.inject.Instance;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

final class EventBridgeTargetLookupFixtures {
    private EventBridgeTargetLookupFixtures() {}

    static EventBridgeService service(StorageBackend<String, EventBus> buses, StorageBackend<String, Rule> rules,
                                      StorageBackend<String, List<Target>> targets, RegionResolver resolver) {
        return new EventBridgeService(buses, rules, targets, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), resolver,
                JacksonConfig.jsonMapper(), null, null, null, null, null, null);
    }

    /** The eight stores of an EventBridge service as the backend holds them, keys and all, before account scoping. */
    record RawStores(StorageBackend<String, EventBus> buses, StorageBackend<String, Rule> rules,
                     StorageBackend<String, List<Target>> targets, StorageBackend<String, Archive> archives,
                     StorageBackend<String, List<ArchivedEvent>> archivedEvents,
                     StorageBackend<String, Replay> replays, StorageBackend<String, Connection> connections,
                     StorageBackend<String, ApiDestination> destinations) {

        static RawStores inMemory() {
            return new RawStores(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                    new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                    new InMemoryStorage<>(), new InMemoryStorage<>());
        }
    }

    /**
     * A service whose stores and resolver read {@code account} from the request, as they do in a running Floci, over
     * {@code stores}, where a key with no account prefix is {@code defaultAccount}'s.
     */
    static EventBridgeService calledBy(String account, String defaultAccount, String region, RawStores stores) {
        RequestContext request = new RequestContext();
        request.setAccountId(account);
        @SuppressWarnings("unchecked")
        Instance<RequestContext> context = mock(Instance.class);
        when(context.get()).thenReturn(request);
        RegionResolver regions = spy(new RegionResolver(region, defaultAccount));
        when(regions.getAccountId()).thenReturn(account);
        return new EventBridgeService(new AccountAwareStorageBackend<>(stores.buses(), context, defaultAccount),
                new AccountAwareStorageBackend<>(stores.rules(), context, defaultAccount),
                new AccountAwareStorageBackend<>(stores.targets(), context, defaultAccount),
                new AccountAwareStorageBackend<>(stores.archives(), context, defaultAccount),
                new AccountAwareStorageBackend<>(stores.archivedEvents(), context, defaultAccount),
                new AccountAwareStorageBackend<>(stores.replays(), context, defaultAccount),
                new AccountAwareStorageBackend<>(stores.connections(), context, defaultAccount),
                new AccountAwareStorageBackend<>(stores.destinations(), context, defaultAccount),
                regions, JacksonConfig.jsonMapper(), null, null, null, null, null, null);
    }
}
