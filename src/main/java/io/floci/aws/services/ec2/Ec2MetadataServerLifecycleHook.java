package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.ShutdownOrder;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.concurrent.CompletableFuture;

/**
 * Starts the EC2 metadata server when a service that serves containers through it is on, right before the EC2 hook
 * starts instances again, whose metadata relays probe the server, and stops it once no new containers start. A bean of its own rather than {@link Ec2MetadataServer}, so the
 * lifecycle reading its orders does not create the server early.
 *
 * <p>It keeps the start's outcome as {@link #started()}, which the EKS restore waits on before recreating clusters
 * whose relays probe the server.
 */
@ApplicationScoped
public class Ec2MetadataServerLifecycleHook implements StartupHook, ShutdownHook {

    // Logged under the lifecycle's category, where this startup step has always logged.
    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

    private final EmulatorConfig config;
    private final Ec2MetadataServer ec2MetadataServer;
    // Set on the boot thread, read by the async HttpServerStart observer.
    private volatile CompletableFuture<Void> started = CompletableFuture.completedFuture(null);

    @Inject
    public Ec2MetadataServerLifecycleHook(EmulatorConfig config, Ec2MetadataServer ec2MetadataServer) {
        this.config = config;
        this.ec2MetadataServer = ec2MetadataServer;
    }

    @Override
    public String startupHookName() {
        return "EC2 metadata server";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 143;
    }

    @Override
    public void onStartup() {
        if (isMetadataServerNeeded()) {
            started = ec2MetadataServer.start().exceptionally(ex -> {
                LOG.warnv("EC2 IMDS server failed to start: {0}", ex.getMessage());
                return null;
            });
        }
    }

    @Override
    public String shutdownHookName() {
        return "EC2 metadata server";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SERVERS + 20;
    }

    @Override
    public void onShutdown() {
        if (isMetadataServerNeeded()) {
            ec2MetadataServer.stop();
        }
    }

    /**
     * Completes once the server the startup started listens, or once that start failed and was logged; already
     * complete when the startup did not start it. It never completes exceptionally.
     */
    public CompletableFuture<Void> started() {
        return started;
    }

    /** Whether a service that is on serves containers through the metadata server, so the startup starts it. */
    public boolean isMetadataServerNeeded() {
        if (config == null || config.services() == null) {
            return false;
        }
        EmulatorConfig.Ec2ServiceConfig ec2 = config.services().ec2();
        if (ec2 != null && ec2.enabled() && !ec2.mock()) {
            return true;
        }
        EmulatorConfig.EksServiceConfig eks = config.services().eks();
        if (eks != null && eks.enabled() && !eks.mock() && eks.imds()) {
            return true;
        }
        // An EMR cluster's containers in the docker runner mode read their nodes' metadata through it.
        EmulatorConfig.EmrServiceConfig emr = config.services().emr();
        return emr != null && emr.enabled() && "docker".equalsIgnoreCase(emr.runnerMode());
    }
}
