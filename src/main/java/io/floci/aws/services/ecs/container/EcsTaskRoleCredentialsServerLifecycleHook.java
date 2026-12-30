package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.ShutdownOrder;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Starts the ECS task-role credentials server with the other side servers while ECS task-role credentials are on,
 * and stops it once no new containers start, whoever started it. A bean of its own rather than {@link
 * EcsTaskRoleCredentialsServer}, so the lifecycle reading its orders does not create the server early.
 */
@ApplicationScoped
public class EcsTaskRoleCredentialsServerLifecycleHook implements StartupHook, ShutdownHook {

    // Logged under the lifecycle's category, where this startup step has always logged.
    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

    private final EmulatorConfig config;
    private final EcsTaskRoleCredentialsServer ecsTaskRoleCredentialsServer;

    @Inject
    public EcsTaskRoleCredentialsServerLifecycleHook(EmulatorConfig config,
                                                     EcsTaskRoleCredentialsServer ecsTaskRoleCredentialsServer) {
        this.config = config;
        this.ecsTaskRoleCredentialsServer = ecsTaskRoleCredentialsServer;
    }

    @Override
    public String startupHookName() {
        return "ECS task-role credentials server";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.SERVERS + 20;
    }

    @Override
    public void onStartup() {
        if (config.services().ecs().taskRoleCredentials().enabled()) {
            ecsTaskRoleCredentialsServer.start().exceptionally(ex -> {
                LOG.warnv("ECS task-role credentials server failed to start: {0}", ex.getMessage());
                return null;
            });
        }
    }

    @Override
    public String shutdownHookName() {
        return "ECS task-role credentials server";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SERVERS + 30;
    }

    @Override
    public void onShutdown() {
        // A CodeBuild build starts it on its need whether or not ECS's setting is on.
        if (config.services().ecs().taskRoleCredentials().enabled() || ecsTaskRoleCredentialsServer.isRunning()) {
            ecsTaskRoleCredentialsServer.stop();
        }
    }
}
