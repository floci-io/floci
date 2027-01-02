package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.ShutdownOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Stops the OpenSearch domains' SigV4 fronts and containers while the emulator's storage still takes writes.
 *
 * <p>The step sits in the sidecar phase, ahead of {@link ShutdownOrder#CONTAINER_TEARDOWN} and of
 * {@link ShutdownOrder#STORAGE_SHUTDOWN}, because a shutdown that interrupts a domain start leaves that create to clear
 * its record: behind the storage shutdown the write is refused and the name the caller was refused comes back as a
 * domain at the next start. The records it changes are written after {@link ShutdownOrder#STORAGE_FLUSH}, which the
 * final storage shutdown captures, as it does every step before it.
 *
 * <p>The hook is a bean of its own, as {@link OpenSearchStartupHook} is, so the lifecycle reading its order creates no
 * service, and a disabled OpenSearch, which started no container to stop, is left alone.
 */
@ApplicationScoped
public class OpenSearchShutdownHook implements ShutdownHook {

    private final EmulatorConfig config;
    private final OpenSearchService openSearchService;

    @Inject
    public OpenSearchShutdownHook(EmulatorConfig config, OpenSearchService openSearchService) {
        this.config = config;
        this.openSearchService = openSearchService;
    }

    @Override
    public String shutdownHookName() {
        return "OpenSearch runtime";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SIDECAR_CONTAINERS + 90;
    }

    @Override
    public void onShutdown() {
        if (config.services().opensearch().enabled()) {
            openSearchService.shutdown();
        }
    }
}
