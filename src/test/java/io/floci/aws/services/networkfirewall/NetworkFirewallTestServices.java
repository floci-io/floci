package io.floci.aws.services.networkfirewall;

import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.function.Supplier;

/** Builds the service over stores of the test's choosing. */
final class NetworkFirewallTestServices {

    private NetworkFirewallTestServices() {
    }

    static NetworkFirewallService over(ObjectMapper mapper, Supplier<StorageBackend<String, ObjectNode>> stores) {
        return over(mapper, stores.get(), stores);
    }

    static NetworkFirewallService over(ObjectMapper mapper, StorageBackend<String, ObjectNode> firewalls,
                                       Supplier<StorageBackend<String, ObjectNode>> stores) {
        return new NetworkFirewallService(mapper, stores.get(), stores.get(), firewalls, stores.get(),
                new NetworkFirewallResourcePolicies(new InMemoryStorage<>(), mapper), Clock.systemUTC());
    }
}
