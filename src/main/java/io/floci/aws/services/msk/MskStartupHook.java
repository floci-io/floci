package io.floci.aws.services.msk;

import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Takes up the broker relays an earlier Floci left ({@link MskBrokerAddresses#recoverRelays}), whether or not MSK is
 * enabled now: one left by a Floci that served brokers would otherwise hold its address until a later start. A bean of
 * its own, so the lifecycle reading its order does not create the relays' owner ahead of the storage load its
 * placements come from.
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
