package io.floci.aws.services.sagemaker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.common.concurrent.KeyedWriteLocks;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.ModelResource;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.RetryingTarCopier;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantReadWriteLock;

@ApplicationScoped
public class SageMakerEndpointManager implements ContainerTeardown, Resettable {
    private static final Logger LOG = Logger.getLogger(SageMakerEndpointManager.class);
    private static final int PORT = 8080;
    private static final int DEFAULT_FILE_MODE = 0644;
    private static final int DEFAULT_DIRECTORY_MODE = 0755;
    private static final int PING_LOG_FREQUENCY = 15;
    private static final Duration PING_TIMEOUT = Duration.ofSeconds(120);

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
            if (model.containers != null && model.containers.size() > 1) {
                throw new IllegalArgumentException("Multi-container SageMaker endpoints are not supported");
            }
            endpoint.hostedVariant = service.firstVariant(endpoint).orElse(null);
            Map<String, Object> c = model.primaryContainer;
            String image = string(c.get("Image"));
            if (image == null) {
                throw new IllegalArgumentException("PrimaryContainer.Image is required");
            }
            ContainerBuilder.Builder builder = containerBuilder.newContainer(image)
                    .withName(name)
                    .withEnv(environment(endpoint.region, map(c.get("Environment"))))
                    .withDockerNetwork(config.services().sagemaker().dockerNetwork())
                    .withHostDockerInternalOnLinux()
                    .withEmbeddedDns()
                    .withPortBinding(PORT, 0)
                    .withLogRotation()
                    .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                            "sagemaker", endpoint.endpointName, endpoint.accountId, endpoint.region));
            applyEntrypoint(builder, c, "serve");
            ContainerSpec spec = builder.build();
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

    private List<String> environment(String region, Map<String, String> modelEnv) {
        List<String> env = new ArrayList<>();
        env.add("SAGEMAKER_BIND_TO_PORT=8080");
        env.add("SAGEMAKER_REGION=" + region);
        env.add("AWS_REGION=" + region);
        env.add("AWS_DEFAULT_REGION=" + region);
        env.add("AWS_ACCESS_KEY_ID=test");
        env.add("AWS_SECRET_ACCESS_KEY=test");
        env.add("AWS_SESSION_TOKEN=test");
        String endpoint = "http://" + resolveEndpointHostname() + ":" + config.port();
        env.add("AWS_ENDPOINT_URL=" + endpoint);
        env.add("FLOCI_ENDPOINT=" + endpoint);
        modelEnv.forEach((k, v) -> env.add(k + "=" + (v == null ? "" : v)));
        return env;
    }

    private String resolveEndpointHostname() {
        return containerDetector.isRunningInContainer() ? config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX) : "host.docker.internal";
    }

    static void applyEntrypoint(ContainerBuilder.Builder builder, Map<String, Object> container, String defaultCommand) {
        Object entrypoint = container.get("ContainerEntrypoint");
        Object arguments = container.get("ContainerArguments");
        if (entrypoint instanceof List<?> list && !list.isEmpty()) {
            builder.withEntrypoint(list.stream().map(String::valueOf).toList());
            if (arguments instanceof List<?> args) {
                builder.withCmd(args.stream().map(String::valueOf).toList());
            }
        } else if (arguments instanceof List<?> args && !args.isEmpty()) {
            builder.withCmd(args.stream().map(String::valueOf).toList());
        } else {
            builder.withCmd(List.of(defaultCommand));
        }
    }

    void copyModelData(EndpointResource endpoint, String containerId, String s3Uri,
                       long backoffMillis) throws Exception {
        S3Uri uri = S3Uri.parse(s3Uri);
        S3Object object = RequestScopes.callAsService(endpoint.accountId, endpoint.region,
                () -> s3Service.getObject(uri.bucket(), uri.key()));
        byte[] tarData = tarModelData(object.getData(), uri.key());
        RetryingTarCopier.copyStreamed(lifecycleManager.getDockerClient(), containerId, "/",
                "sagemaker-model-data", out -> out.write(tarData),
                RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, backoffMillis);
    }

    private byte[] tarModelData(byte[] data, String key) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(out)) {
            if (key.endsWith(".tar.gz") || key.endsWith(".tgz")) {
                try (TarArchiveInputStream in = new TarArchiveInputStream(new GzipCompressorInputStream(new ByteArrayInputStream(data)))) {
                    TarArchiveEntry e;
                    while ((e = in.getNextEntry()) != null) {
                        if (!in.canReadEntryData(e) || e.isDirectory()) continue;
                        String entryName = e.getName();
                        Path normalized = Path.of(entryName).normalize();
                        if (normalized.isAbsolute() || normalized.startsWith("..")) continue;
                        addFile(tar, "opt/ml/model/" + normalized.toString(), in.readAllBytes());
                    }
                }
            } else {
                addFile(tar, "opt/ml/model/" + key.substring(key.lastIndexOf('/') + 1), data);
            }
        }
        return out.toByteArray();
    }

    static void addFile(TarArchiveOutputStream tar, String path, byte[] data) throws Exception {
        TarArchiveEntry entry = new TarArchiveEntry(path);
        entry.setSize(data.length);
        entry.setMode(DEFAULT_FILE_MODE);
        tar.putArchiveEntry(entry);
        tar.write(data);
        tar.closeArchiveEntry();
    }

    static void addDirectory(TarArchiveOutputStream tar, String path) throws Exception {
        TarArchiveEntry entry = new TarArchiveEntry(path + "/");
        entry.setMode(DEFAULT_DIRECTORY_MODE);
        tar.putArchiveEntry(entry);
        tar.closeArchiveEntry();
    }

    private void waitForPing(String host, int port) throws Exception {
        long deadline = System.currentTimeMillis() + PING_TIMEOUT.toMillis();
        URI uri = URI.create("http://" + host + ":" + port + "/ping");
        int failures = 0;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).GET().build();
                if (httpClient.send(req, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return;
                }
                failures++;
            } catch (ConnectException | HttpTimeoutException e) {
                failures++;
                if (failures % PING_LOG_FREQUENCY == 0) {
                    LOG.warnv("Still waiting for SageMaker endpoint ping after {0} failures: {1}", failures, e.getMessage());
                } else {
                    LOG.debugv("Waiting for SageMaker endpoint ping: {0}", e.getMessage());
                }
            } catch (Exception e) {
                failures++;
                LOG.warnv("Waiting for SageMaker endpoint ping failed: {0}", e.getMessage());
            }
            Thread.sleep(1000);
        }
        throw new IllegalStateException("Container did not pass /ping health check");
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
