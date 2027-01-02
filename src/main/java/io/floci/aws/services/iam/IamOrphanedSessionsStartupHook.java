package io.floci.aws.services.iam;

import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Removes the sessions loaded from disk whose Lambda execution environment, EC2 instance or ECS task did not survive
 * the restart. A bean of its own rather than {@link IamService}, so the lifecycle reading its order touches nothing
 * of IAM before the storage load.
 */
@ApplicationScoped
public class IamOrphanedSessionsStartupHook implements StartupHook {

    // Logged under the lifecycle's category, where this startup sweep has always logged.
    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

    private final IamService iamService;

    @Inject
    public IamOrphanedSessionsStartupHook(IamService iamService) {
        this.iamService = iamService;
    }

    @Override
    public String startupHookName() {
        return "IAM orphaned sessions";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STATE_RECOVERY + 20;
    }

    @Override
    public void onStartup() {
        int sweptSessions = iamService.sweepOrphanedLambdaExecutionRoleSessions();
        if (sweptSessions > 0) {
            LOG.infov("Removed {0} orphaned Lambda execution-role session(s)", sweptSessions);
        }
        int sweptEc2Sessions = iamService.sweepOrphanedEc2InstanceSessions();
        if (sweptEc2Sessions > 0) {
            LOG.infov("Removed {0} orphaned EC2 instance session(s)", sweptEc2Sessions);
        }
        int sweptEcsTaskRoleSessions = iamService.sweepOrphanedEcsTaskRoleSessions();
        if (sweptEcsTaskRoleSessions > 0) {
            LOG.infov("Removed {0} orphaned ECS task-role session(s)", sweptEcsTaskRoleSessions);
        }
    }
}
