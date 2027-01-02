package io.floci.aws.services.sagemaker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.concurrent.KeyedWriteLocks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.ModelResource;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.RetryingTarCopier;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantReadWriteLock;

@ApplicationScoped
public class SageMakerEndpointManager implements ContainerTeardown, Resettable {
    private static final Logger LOG = Logger.getLogger(SageMakerEndpointManager.class);
    private static final int PORT = SageMakerModelContainers.PORT;
    private static final Duration PING_POLL_INTERVAL = Duration.ofSeconds(1);

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final EmulatorConfig config;
    private final ContainerDetector containerDetector;
    private final S3Service s3Service;
    // Replaced by afterReset() after a state reset, whose container teardown shuts this pool down.
    private volatile ExecutorService executor = Executors.newCachedThreadPool();
    // Reset is exclusive; unrelated endpoint operations take the shared side of this gate.
    private final ReentrantReadWriteLock resetLock = new ReentrantReadWriteLock(true);
    private final KeyedWriteLocks<String> endpointLocks = new KeyedWriteLocks<>();

    // Keyed by account, Region and name, which together identify an endpoint.
    private final ConcurrentHashMap<String, String> containers = new ConcurrentHashMap<>();
    // Container IDs, not endpoint names: a superseded start must not close a newer start's logs.
    private final ConcurrentHashMap<String, Closeable> logs = new ConcurrentHashMap<>();
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    @Inject
    public SageMakerEndpointManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                    ContainerLogStreamer logStreamer, EmulatorConfig config,
                                    ContainerDetector containerDetector, S3Service s3Service) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.config = config;
        this.containerDetector = containerDetector;
        this.s3Service = s3Service;
    }

    public void startEndpointAsync(EndpointResource endpoint, SageMakerService service) {
        startEndpointAsync(endpoint, service, RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    void startEndpointAsync(EndpointResource endpoint, SageMakerService service, long backoffMillis) {
        ExecutorService generation = executor;
        generation.submit(() -> startEndpoint(endpoint, service, backoffMillis, generation));
    }

    private void startEndpoint(EndpointResource endpoint, SageMakerService service, long backoffMillis,
                               ExecutorService generation) {
        String containerId = null;
        try {
            // Updates no longer synchronously remove the existing container in the API thread.
            // Replace it even if model/config lookup for the new attempt fails.
            String name = containerName(config, endpoint.accountId, endpoint.region, endpoint.endpointName);
            prepareStart(endpoint, name, generation);
            ModelResource model = service.modelForEndpoint(endpoint);
            if (SageMakerModelContainers.isMultiContainer(model)) {
                throw new IllegalArgumentException("Multi-container SageMaker endpoints are not supported");
            }
            endpoint.hostedVariant = service.firstVariant(endpoint).orElse(null);
            Map<String, Object> c = model.primaryContainer;
            String image = string(c.get("Image"));
            if (image == null) {
                throw new IllegalArgumentException("PrimaryContainer.Image is required");
            }
            ContainerSpec spec = SageMakerModelContainers.servingContainer(
                    containerBuilder, config, image, name,
                    SageMakerModelContainers.servingEnvironment(
                            config, containerDetector, endpoint.region, map(c.get("Environment")), Map.of()),
                    c,
                    ContainerStorageHelper.resourceIdentityLabels(
                            "sagemaker", endpoint.endpointName, endpoint.accountId, endpoint.region))
                    .build();
            containerId = lifecycleManager.create(spec);
            String modelDataUrl = string(c.get("ModelDataUrl"));
            if (modelDataUrl != null && !modelDataUrl.isBlank()) {
                copyModelData(endpoint, containerId, modelDataUrl, backoffMillis);
            }
            // Attach while the container still exists but before startup can fail resolving its endpoints.
            registerLogs(endpoint, containerId, generation);
            ContainerInfo info = lifecycleManager.startCreated(containerId, spec);
            EndpointInfo ep = info.getEndpoint(PORT);
            endpoint.containerId = containerId;
            endpoint.invokeHost = ep.host();
            endpoint.invokePort = ep.port();
            waitForPing(endpoint.invokeHost, endpoint.invokePort);
            endpoint.endpointStatus = "InService";
            endpoint.failureReason = null;
            finishStart(endpoint, service);
        } catch (Exception e) {
            LOG.warnv("SageMaker endpoint {0} failed: {1}", endpoint.endpointName, e.getMessage());
            try {
                if (containerId != null) {
                    discardContainer(endpoint, containerId);
                }
                endpoint.endpointStatus = "Failed";
                endpoint.failureReason = e instanceof InterruptedException ? "Endpoint start interrupted" : e.getMessage();
                finishStart(endpoint, service);
            } finally {
                // A reset can interrupt a start while it waits to register its new container.
                // Cleanup must finish before restoring that interrupt on the worker.
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /**
     * Publishes a start attempt's outcome unless a delete or a newer update has superseded it
     * while Docker was still working: {@link SageMakerService#finalizeEndpointStart} refuses the
     * write in that case, and the container this attempt just brought up (if any) is torn down
     * instead of being left running as an orphan nothing points to any more.
     */
    private void finishStart(EndpointResource endpoint, SageMakerService service) {
        if (service.finalizeEndpointStart(endpoint)) {
            return;
        }
        LOG.infov("SageMaker endpoint {0} start superseded by a delete or newer update; discarding result",
                endpoint.endpointName);
        String containerId = endpoint.containerId;
        if (containerId != null) {
            discardContainer(endpoint, containerId);
        }
    }

    // Lock order is reset gate, then endpoint; no service calls are made while holding either.
    private void withEndpointLock(EndpointResource endpoint, Runnable action) throws InterruptedException {
        String key = identity(endpoint);
        resetLock.readLock().lock();
        try {
            endpointLocks.acquire(key);
            try {
                action.run();
            } finally {
                endpointLocks.release(key);
            }
        } finally {
            resetLock.readLock().unlock();
        }
    }

    // Teardown owns a concrete container ID (or a reserved delete record), so abandoning it on
    // interruption would leave an orphan. Retry the acquisition, then restore the caller's status.
    private void withEndpointLockForCleanup(EndpointResource endpoint, Runnable action) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    withEndpointLock(endpoint, action);
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void prepareStart(EndpointResource endpoint, String name, ExecutorService generation)
            throws InterruptedException {
        withEndpointLock(endpoint, () -> {
            requireCurrentGeneration(generation);
            String previous = containers.remove(identity(endpoint));
            if (previous != null) {
                stopContainer(previous);
            }
            lifecycleManager.removeIfExists(name);
        });
    }

    private void requireCurrentGeneration(ExecutorService generation) {
        if (!isCurrentGeneration(generation)) {
            throw new IllegalStateException("Endpoint start superseded by reset");
        }
    }

    // A service deletion can be waiting on the endpoint lock across a reset; do not let it stop
    // the new runtime's container by name. The executor is the same generation token used by starts.
    Object resetGeneration() {
        return executor;
    }

    private boolean isCurrentGeneration(Object generation) {
        return generation == executor && !executor.isShutdown();
    }

    // The shared reset gate fences stream creation against teardown without serializing unrelated endpoints.
    private void registerLogs(EndpointResource endpoint, String containerId, ExecutorService generation)
            throws InterruptedException {
        withEndpointLock(endpoint, () -> {
            requireCurrentGeneration(generation);
            containers.put(identity(endpoint), containerId);
            String variant = endpoint.hostedVariant == null ? "AllTraffic" : endpoint.hostedVariant;
            try {
                Closeable handle = logStreamer.attachPolledForAccount(endpoint.accountId, containerId,
                        "/aws/sagemaker/Endpoints/" + endpoint.endpointName, variant + "/" + containerId,
                        endpoint.region, "sagemaker:" + endpoint.endpointName);
                if (handle != null) {
                    logs.put(containerId, handle);
                }
            } catch (RuntimeException e) {
                LOG.warnv("Could not attach logs for SageMaker endpoint {0}: {1}", endpoint.endpointName, e.getMessage());
            }
        });
    }

    private void discardContainer(EndpointResource endpoint, String containerId) {
        withEndpointLockForCleanup(endpoint, () -> {
            containers.remove(identity(endpoint), containerId);
            stopContainer(containerId);
        });
    }

    // Caller holds the endpoint write lock or the exclusive reset gate.
    private void stopContainer(String containerId) {
        Closeable handle = logs.remove(containerId);
        try {
            lifecycleManager.stopAndRemove(containerId, handle);
        } finally {
            // Best-effort removal leaves the handle open if Docker could not stop or remove it.
            // Once the endpoint is discarded, its manager must cancel polling regardless.
            if (handle != null) {
                try {
                    handle.close();
                } catch (Exception e) {
                    LOG.debugv("Could not close SageMaker container log {0}: {1}", containerId, e.getMessage());
                }
            }
        }
    }

    /**
     * Stops and removes the endpoint's container: the one its record names, else the one a start of this process
     * brought up, else any container of the endpoint's name, which a crash can leave behind with no record of it.
     */
    public void stopEndpoint(EndpointResource endpoint) {
        stopEndpoint(endpoint, resetGeneration());
    }

    void stopEndpoint(EndpointResource endpoint, Object generation) {
        withEndpointLockForCleanup(endpoint, () -> {
            if (!isCurrentGeneration(generation)) {
                return;
            }
            String tracked = containers.remove(identity(endpoint));
            String containerId = endpoint.containerId != null ? endpoint.containerId : tracked;
            if (containerId != null) {
                stopContainer(containerId);
            } else {
                lifecycleManager.removeIfExists(containerName(config, endpoint.accountId, endpoint.region,
                        endpoint.endpointName));
            }
        });
    }

    /**
     * The endpoint's container name. An endpoint is identified by its account, Region and name, so endpoints of the
     * same name in two accounts or Regions get containers of their own.
     */
    static String containerName(EmulatorConfig config, String accountId, String region, String endpointName) {
        return ContainerStorageHelper.resourceName(config, "sagemaker-endpoint", null, endpointName, accountId, region);
    }

    private static String identity(EndpointResource endpoint) {
        return endpoint.accountId + "/" + endpoint.region + "/" + endpoint.endpointName;
    }

    @Override
    public void stopManagedContainers() {
        resetLock.writeLock().lock();
        try {
            executor.shutdownNow();
            containers.forEach((name, id) -> stopContainer(id));
            containers.clear();
            logs.keySet().forEach(this::stopContainer);
        } finally {
            resetLock.writeLock().unlock();
        }
    }

    @Override
    public void clear() {
        // Nothing to wipe: the store holds the endpoints and afterReset() restores the pool.
    }

    /**
     * Runs at the end of every state reset, never on shutdown. The teardown shut the worker
     * pool down, so without a new one every later CreateEndpoint and UpdateEndpoint would be
     * rejected until the emulator restarted. This hook rather than {@code clear()} because the
     * controller runs it even when the storage wipe or another service's {@code clear()} threw,
     * and a failed reset must not leave the pool terminated for good.
     */
    @Override
    public void afterReset() {
        resetLock.writeLock().lock();
        try {
            if (executor.isShutdown()) {
                executor = Executors.newCachedThreadPool();
            }
        } finally {
            resetLock.writeLock().unlock();
        }
    }

    boolean acceptsWork() {
        return !executor.isShutdown();
    }

    void copyModelData(EndpointResource endpoint, String containerId, String s3Uri,
                       long backoffMillis) throws Exception {
        SageMakerModelContainers.copyModelData(s3Service, lifecycleManager, endpoint.accountId, endpoint.region,
                containerId, s3Uri, backoffMillis);
    }

    private void waitForPing(String host, int port) throws InterruptedException {
        SageMakerModelContainers.waitForPing(httpClient, host, port, SageMakerModelContainers.PING_TIMEOUT,
                PING_POLL_INTERVAL, new CompletableFuture<>(), LOG, "endpoint");
    }

    @SuppressWarnings("unchecked")
    static Map<String, String> map(Object value) {
        if (value instanceof Map<?, ?> in) {
            LinkedHashMap<String, String> out = new LinkedHashMap<>();
            in.forEach((k, v) -> out.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
            return out;
        }
        return Map.of();
    }

    static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
