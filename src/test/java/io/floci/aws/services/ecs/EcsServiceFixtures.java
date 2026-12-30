package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.exec.EcsExecSessionRegistry;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.testing.InMemoryStorageFactory;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.ExecutorService;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An {@link EcsService} over in-memory storage for account 000000000000 in us-east-1, for unit tests
 * that drive the service directly. It is in mock mode, and its containers and load balancer
 * registration are mocks, unless a test changes them through {@link #builder()}. Storage is a fresh
 * {@link InMemoryStorageFactory} unless the test passes its own, and is initialised; the reconciler
 * is not scheduled, so tests call {@code reconcileServices()} themselves.
 */
final class EcsServiceFixtures {

    static final String ACCOUNT = "000000000000";
    static final String REGION = "us-east-1";

    private EcsServiceFixtures() {
    }

    static EcsService mockModeService() {
        return builder().build();
    }

    /** The tasks of that desired status in every cluster of the Region, as the clusters' own listings name them. */
    static List<EcsTask> tasksOfEveryCluster(EcsService service, String desiredStatus, String region) {
        return service.listClusters(region).stream()
                .flatMap(cluster -> service.describeTasks(cluster,
                        service.listTasks(cluster, null, desiredStatus, null, region), region).stream())
                .toList();
    }

    /** Runs the emulator's state reset sequence against a service and its test storage. */
    static void reset(EcsService service, StorageFactory storage) {
        service.stopManagedContainers();
        storage.clearAll();
        service.clear();
        service.afterReset();
    }

    static Builder builder() {
        return new Builder();
    }

    static final class Builder {

        private EcsContainerManager containerManager = mock(EcsContainerManager.class);
        private EcsLoadBalancerRegistrar loadBalancerRegistrar = mock(EcsLoadBalancerRegistrar.class);
        private EcsEventPublisher eventPublisher;
        private StorageFactory storageFactory;
        private CloudWatchMetricsService cloudWatchMetricsService;
        private EcsServiceDiscoveryRegistrar discoveryRegistrar;
        private Clock clock = Clock.systemUTC();
        private boolean dockerMode;
        private ExecutorService taskLauncher;
        private ExecutorService taskStopper;
        private RegionResolver resolver;

        private Builder() {
        }

        Builder containerManager(EcsContainerManager containerManager) {
            this.containerManager = containerManager;
            return this;
        }

        Builder loadBalancerRegistrar(EcsLoadBalancerRegistrar loadBalancerRegistrar) {
            this.loadBalancerRegistrar = loadBalancerRegistrar;
            return this;
        }

        Builder eventPublisher(EcsEventPublisher eventPublisher) {
            this.eventPublisher = eventPublisher;
            return this;
        }

        /** Storage to build on; a second service over the same storage is a restart. */
        Builder storageFactory(StorageFactory storageFactory) {
            this.storageFactory = storageFactory;
            return this;
        }

        Builder cloudWatchMetricsService(CloudWatchMetricsService cloudWatchMetricsService) {
            this.cloudWatchMetricsService = cloudWatchMetricsService;
            return this;
        }

        /** The Cloud Map side; none unless the test gives one. */
        Builder discoveryRegistrar(EcsServiceDiscoveryRegistrar discoveryRegistrar) {
            this.discoveryRegistrar = discoveryRegistrar;
            return this;
        }

        Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /** Docker mode, for a test whose container manager stands in for Docker. */
        Builder dockerMode() {
            this.dockerMode = true;
            return this;
        }

        /** What runs task launches and background stops, in place of the service's own threads. */
        Builder taskExecutors(ExecutorService taskLauncher, ExecutorService taskStopper) {
            this.taskLauncher = taskLauncher;
            this.taskStopper = taskStopper;
            return this;
        }

        /** The account and Region of the request, in place of the fixture's own. */
        Builder regionResolver(RegionResolver resolver) {
            this.resolver = resolver;
            return this;
        }

        EcsService build() {
            EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
            when(config.services().ecs().mock()).thenReturn(!dockerMode);
            when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
            RegionResolver regionResolver = resolver != null ? resolver : new RegionResolver(REGION, ACCOUNT);
            StorageFactory storage = storageFactory != null ? storageFactory : new InMemoryStorageFactory(ACCOUNT);
            EcsExecSessionRegistry execSessions = new EcsExecSessionRegistry();
            EcsService service = taskLauncher == null
                    ? new EcsService(regionResolver, containerManager, config, loadBalancerRegistrar, storage,
                            eventPublisher, execSessions, discoveryRegistrar, cloudWatchMetricsService, clock)
                    : new EcsService(regionResolver, containerManager, config, loadBalancerRegistrar, storage,
                            eventPublisher, execSessions, discoveryRegistrar, cloudWatchMetricsService, clock,
                            taskLauncher, taskStopper);
            service.initializeStorage();
            return service;
        }
    }
}
