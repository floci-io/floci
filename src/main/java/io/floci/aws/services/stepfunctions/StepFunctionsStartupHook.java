package io.floci.aws.services.stepfunctions;

import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Aborts the executions loaded from disk that a restart left running with nothing driving them. A bean of its own
 * rather than {@link StepFunctionsService}, so the lifecycle reading its order does not create the service ahead of
 * the storage load; the service is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class StepFunctionsStartupHook implements StartupHook {

    private final StepFunctionsService stepFunctionsService;

    @Inject
    public StepFunctionsStartupHook(StepFunctionsService stepFunctionsService) {
        this.stepFunctionsService = stepFunctionsService;
    }

    @Override
    public String startupHookName() {
        return "Step Functions abandoned executions";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STATE_RECOVERY + 40;
    }

    @Override
    public void onStartup() {
        stepFunctionsService.abortAbandonedExecutions();
    }
}
