package io.floci.aws.services.msk;

import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Takes up the broker relays an earlier Floci left ({@link MskBrokerAddresses#recoverRelays}). A disabled MSK
 * takes up only those written down, which would otherwise hold their addresses until a later start. A bean of its own,
 * so the lifecycle reading its order does not create the relays' owner ahead of the storage load its placements come
 * from.
 */
@ApplicationScoped
public class MskStartupHook implements StartupHook {

    private final MskBrokerAddresses brokerAddresses;

    @Inject
    public MskStartupHook(MskBrokerAddresses brokerAddresses) {
        this.brokerAddresses = brokerAddresses;
    }

    @Override
    public String startupHookName() {
        return "MSK broker relays";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 200;
    }

    @Override
    public void onStartup() {
        brokerAddresses.recoverRelays();
    }
}
