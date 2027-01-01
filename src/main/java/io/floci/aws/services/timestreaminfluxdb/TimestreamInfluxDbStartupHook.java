package io.floci.aws.services.timestreaminfluxdb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Restarts the containers of the Timestream for InfluxDB instances restored from disk. A bean of its own rather than
 * {@link TimestreamInfluxDbService}, so the lifecycle reading its order does not create the service ahead of the
 * storage load; the service is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class TimestreamInfluxDbStartupHook implements StartupHook {

    private final EmulatorConfig config;
    private final TimestreamInfluxDbService timestreamInfluxDbService;

    @Inject
    public TimestreamInfluxDbStartupHook(EmulatorConfig config, TimestreamInfluxDbService timestreamInfluxDbService) {
        this.config = config;
        this.timestreamInfluxDbService = timestreamInfluxDbService;
    }

    @Override
    public String startupHookName() {
        return "Timestream InfluxDB runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 50;
    }

    @Override
    public void onStartup() {
        if (config.services().timestreamInfluxdb().enabled()) {
            timestreamInfluxDbService.restorePersistedRuntime();
        }
    }
}
