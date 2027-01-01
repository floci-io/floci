package io.floci.aws.services.sagemaker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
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

@ApplicationScoped
public class SageMakerEndpointManager implements ContainerTeardown, Resettable {
    private static final Logger LOG = Logger.getLogger(SageMakerEndpointManager.class);
    private static final int PORT = 8080;
    private static final int DEFAULT_FILE_MODE = 0644;
    private static final int PING_LOG_FREQUENCY = 15;
    private static final Duration PING_TIMEOUT = Duration.ofSeconds(120);

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final ContainerDetector containerDetector;
    private final S3Service s3Service;
    // Replaced by afterReset() after a state reset, whose container teardown shuts this pool down.
    private volatile ExecutorService executor = Executors.newCachedThreadPool();
    // Keyed by account, Region and name, which together identify an endpoint.
    private final ConcurrentHashMap<String, String> containers = new ConcurrentHashMap<>();
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    @Inject
    public SageMakerEndpointManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                    EmulatorConfig config, ContainerDetector containerDetector, S3Service s3Service) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
        this.containerDetector = containerDetector;
        this.s3Service = s3Service;
    }

    public void startEndpointAsync(EndpointResource endpoint, SageMakerService service) {
        startEndpointAsync(endpoint, service, RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    void startEndpointAsync(EndpointResource endpoint, SageMakerService service, long backoffMillis) {
        executor.submit(() -> startEndpoint(endpoint, service, backoffMillis));
    }

    private void startEndpoint(EndpointResource endpoint, SageMakerService service, long backoffMillis) {
        String containerId = null;
        try {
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
            String name = containerName(config, endpoint.accountId, endpoint.region, endpoint.endpointName);
            lifecycleManager.removeIfExists(name);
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
                copyModelData(containerId, modelDataUrl, backoffMillis);
            }
            ContainerInfo info = lifecycleManager.startCreated(containerId, spec);
            EndpointInfo ep = info.getEndpoint(PORT);
            endpoint.containerId = containerId;
            endpoint.invokeHost = ep.host();
            endpoint.invokePort = ep.port();
            containers.put(identity(endpoint), containerId);
            waitForPing(endpoint.invokeHost, endpoint.invokePort);
            endpoint.endpointStatus = "InService";
            endpoint.failureReason = null;
            finishStart(endpoint, service);
        } catch (Exception e) {
            LOG.warnv("SageMaker endpoint {0} failed: {1}", endpoint.endpointName, e.getMessage());
            if (containerId != null) {
                lifecycleManager.stopAndRemove(containerId, null);
            }
            endpoint.endpointStatus = "Failed";
            endpoint.failureReason = e.getMessage();
            finishStart(endpoint, service);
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
        String containerId = endpoint.containerId != null ? endpoint.containerId : containers.remove(identity(endpoint));
        if (containerId != null) {
            lifecycleManager.stopAndRemove(containerId, null);
        }
    }

    /**
     * Stops and removes the endpoint's container: the one its record names, else the one a start of this process
     * brought up, else any container of the endpoint's name, which a crash can leave behind with no record of it.
     */
    public void stopEndpoint(EndpointResource endpoint) {
        String tracked = containers.remove(identity(endpoint));
        String containerId = endpoint.containerId != null ? endpoint.containerId : tracked;
        if (containerId != null) {
            lifecycleManager.stopAndRemove(containerId, null);
        } else {
            lifecycleManager.removeIfExists(containerName(config, endpoint.accountId, endpoint.region,
                    endpoint.endpointName));
        }
    }

    /**
     * The endpoint's container name. An endpoint is identified by its account, Region and name, so endpoints of the
     * same name in two accounts or Regions get containers of their own.
     */
    static String containerName(EmulatorConfig config, String accountId, String region, String endpointName) {
        return ContainerStorageHelper.dockerName(config,
                "sagemaker-endpoint-" + accountId + "-" + region + "-" + endpointName);
    }

    private static String identity(EndpointResource endpoint) {
        return endpoint.accountId + "/" + endpoint.region + "/" + endpoint.endpointName;
    }

    @Override
    public synchronized void stopManagedContainers() {
        containers.forEach((name, id) -> lifecycleManager.stopAndRemove(id, null));
        containers.clear();
        executor.shutdownNow();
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
    public synchronized void afterReset() {
        if (executor.isShutdown()) {
            executor = Executors.newCachedThreadPool();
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

    void copyModelData(String containerId, String s3Uri, long backoffMillis) throws Exception {
        S3Uri uri = S3Uri.parse(s3Uri);
        S3Object object = s3Service.getObject(uri.bucket(), uri.key());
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
