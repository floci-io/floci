package io.floci.aws.services.sagemaker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Restores endpoints and finishes interrupted training, processing and transform jobs. A bean of its own rather than
 * {@link SageMakerService}, so the lifecycle reading its order does not create the service ahead of the storage load;
 * the service is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class SageMakerStartupHook implements StartupHook {

    // Logged under the lifecycle's category, where this startup restore has always logged.
    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

    private final EmulatorConfig config;
    private final SageMakerService sageMakerService;
    private final SageMakerProcessingService processingService;
    private final SageMakerTransformService transformService;

    @Inject
    public SageMakerStartupHook(EmulatorConfig config, SageMakerService sageMakerService,
                                SageMakerProcessingService processingService,
                                SageMakerTransformService transformService) {
        this.config = config;
        this.sageMakerService = sageMakerService;
        this.processingService = processingService;
        this.transformService = transformService;
    }

    @Override
    public String startupHookName() {
        return "SageMaker runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 80;
    }

    @Override
    public void onStartup() {
        if (config.services().sagemaker().enabled()) {
            try {
                processingService.finishInterruptedJobs();
            } catch (RuntimeException e) {
                LOG.error("Failed to finish interrupted SageMaker processing jobs at startup", e);
            }
            try {
                transformService.finishInterruptedJobs();
            } catch (RuntimeException e) {
                LOG.error("Failed to finish interrupted SageMaker transform jobs at startup", e);
            }
            // Restores every endpoint it can and throws the ones it could not, which must not stop Floci starting.
            try {
                sageMakerService.restorePersistedRuntime();
            } catch (RuntimeException e) {
                LOG.error("Failed to restore persisted SageMaker endpoints at startup", e);
            }
        }
    }
}
