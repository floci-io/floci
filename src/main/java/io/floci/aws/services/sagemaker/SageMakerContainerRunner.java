package io.floci.aws.services.sagemaker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.docker.ContainerLaunches;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerReconciler;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** Shared container-launch, teardown, reset, purge and leftover-reconciliation lifecycle for SageMaker job runners. */
abstract class SageMakerContainerRunner implements ContainerTeardown, Resettable, AccountPurgeable {

    protected final ContainerLifecycleManager lifecycleManager;
    protected final EmulatorConfig config;
    private final String runLabel;
    private final ContainerReconciler reconciler;
    private final ContainerLaunches launches = new ContainerLaunches();
    /** Renewed by a reset, so a container its teardown could not remove counts as a leftover. */
    private volatile String generation = UUID.randomUUID().toString();
    private volatile String leftoversRemovedIn;
    /** Replaced by {@link #afterReset()}, as the teardown of a reset shuts it down. */
    private volatile ExecutorService executor = Executors.newCachedThreadPool();

    /** For the client proxy CDI makes of an application-scoped subclass, which delegates every call to the bean. */
    protected SageMakerContainerRunner() {
        this(null, null, null, null);
    }

    protected SageMakerContainerRunner(ContainerLifecycleManager lifecycleManager, EmulatorConfig config,
                                       String runLabel, Logger log) {
        this.lifecycleManager = lifecycleManager;
        this.config = config;
        this.runLabel = runLabel;
        this.reconciler = new ContainerReconciler(lifecycleManager, log);
    }

    protected final String generation() {
        return generation;
    }

    protected final void submitRun(String launchId, Consumer<ContainerLaunches.Launch> work) {
        ContainerLaunches.Launch launch = launches.begin(launchId);
        try {
            executor.execute(() -> work.accept(launch));
        } catch (RejectedExecutionException e) {
            launches.end(launchId, launch);
            throw e;
        }
    }

    protected final void stopLaunch(String launchId) {
        ContainerLaunches.Launch launch = launches.get(launchId);
        if (launch != null) {
            launch.requestStop();
        }
    }

    protected final void finishLaunch(String launchId, ContainerLaunches.Launch launch, Closeable logs) {
        String unclaimed = launches.end(launchId, launch);
        if (unclaimed != null) {
            lifecycleManager.stopAndRemove(unclaimed, logs, SageMakerJobSupport.STOP_TIMEOUT_SECONDS);
        } else if (logs != null) {
            lifecycleManager.closeLogStreamAfterContainerStop(logs);
        }
    }

    void removeLeftoversAsync() {
        executor.execute(this::removeLeftovers);
    }

    /** Removes the containers that an earlier generation left, until a pass removes them all. */
    protected final void removeLeftovers() {
        String current = generation;
        if (!current.equals(leftoversRemovedIn) && reconciler.reconcile(
                Map.of(ContainerStorageHelper.SERVICE_LABEL, SageMakerJobSupport.SERVICE,
                        ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)),
                container -> {
                    String run = ContainerStorageHelper.labelValue(container.getLabels(), runLabel);
                    return run != null && !run.equals(current);
                })) {
            leftoversRemovedIn = current;
        }
    }

    @Override
    public synchronized void stopManagedContainers() {
        launches.stopAll(lifecycleManager, SageMakerJobSupport.STOP_TIMEOUT_SECONDS);
        executor.shutdownNow();
    }

    /** Nothing to do: the teardown stopped every run, and a run ends its own launch. */
    @Override
    public void clear() {
    }

    @Override
    public synchronized void afterReset() {
        if (executor.isShutdown()) {
            generation = UUID.randomUUID().toString();
            executor = Executors.newCachedThreadPool();
        }
    }

    @Override
    public void purgeAccount(String accountId) {
        launches.stopEach(id -> id.startsWith(accountId + "/"),
                lifecycleManager, SageMakerJobSupport.STOP_TIMEOUT_SECONDS);
    }
}
