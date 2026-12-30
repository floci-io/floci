package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.aws.services.ec2.Ec2MetadataServerLifecycleHook;
import io.floci.core.lifecycle.HttpStartedHook;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Restarts the persisted EKS clusters once Floci is up. Creating EksService restarts them; without this hook that
 * waited for the first EKS request.
 *
 * <p>It runs once Floci's HTTP port and IMDS server listen, because a recreated cluster's Pod Identity and IMDS
 * relays probe them before they route pod traffic there, and after the start and ready hooks, which it could
 * otherwise hold up for as long as the clusters take to start. A bean of its own rather than {@link EksService}, so
 * the lifecycle reading its order does not create the service.
 */
@ApplicationScoped
public class EksRestoreHook implements HttpStartedHook {

    // Logged under the lifecycle's category, where this restore has always logged.
    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

    private final EmulatorConfig config;
    private final EksService eksService;
    private final Ec2MetadataServerLifecycleHook metadataServer;

    @Inject
    public EksRestoreHook(EmulatorConfig config, EksService eksService, Ec2MetadataServerLifecycleHook metadataServer) {
        this.config = config;
        this.eksService = eksService;
        this.metadataServer = metadataServer;
    }

    @Override
    public String httpStartedHookName() {
        return "EKS clusters";
    }

    @Override
    public int httpStartedOrder() {
        return 10;
    }

    @Override
    public void onHttpStarted() {
        if (!config.services().eks().enabled() || config.services().eks().mock()) {
            return;
        }
        try {
            metadataServer.started().join();
            eksService.restorePersistedRuntime();
        } catch (RuntimeException e) {
            // EKS requests retry the bean's creation, as before; the rest of the emulator still starts.
            LOG.error("Failed to restore persisted EKS clusters at startup", e);
        }
    }
}
