package io.floci.aws.services.cloudfront;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.HostConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs CloudFront Functions in a Node sidecar container: one long-lived container per Floci,
 * started on the first request a function is associated with and reused after that. Its server is
 * {@code cloudfront/cloudfront-functions-runtime.mjs} on the classpath, handed to the container
 * base64-encoded in its command, so no bind mount is needed when Floci itself runs in a container.
 * The container is disposable and the in-container VM isolates invocations, not a security boundary.
 */
@ApplicationScoped
public class CloudFrontFunctionsRuntime implements ContainerTeardown {

    private static final Logger LOG = Logger.getLogger(CloudFrontFunctionsRuntime.class);
    private static final String SERVER_RESOURCE = "cloudfront/cloudfront-functions-runtime.mjs";
    private static final int CONTAINER_INTERNAL_PORT = 4600;
    private static final String SERVER_PATH = "/tmp/floci-cloudfront-functions-runtime.mjs";
    /** How long an existing container gets to answer before it is treated as unusable. */
    private static final int ADOPT_PROBE_SECONDS = 5;
    /**
     * Label carrying a digest of the server script the container was started with. The script is
     * baked into the container's command, so a sidecar left over from an older Floci serves that
     * older script forever: a fixed shim would never reach a developer who had one running.
     * Adoption compares this and replaces the container when it differs.
     */
    private static final String SCRIPT_LABEL = "io.floci.cloudfront.functions-runtime.script";
    /** Label carrying the image the sidecar was started from, so a changed pin replaces it. */
    private static final String IMAGE_LABEL = "io.floci.cloudfront.functions-runtime.image";
    /**
     * Label marking a container started under Docker's init process. The script digest cannot tell a
     * sidecar from before the init process apart, and one adopted without it waits out the whole stop
     * timeout on every reset and shutdown, so adoption replaces a container without this label.
     */
    private static final String INIT_LABEL = "io.floci.cloudfront.functions-runtime.init";

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    private volatile boolean started;
    private volatile String containerId;
    private volatile String baseUrl;
    private volatile Closeable logStream;
    private volatile String lastError;
    /** Whether the coming teardown is the process shutdown, not a reset ({@link #beginShutdown}). */
    private final AtomicBoolean shuttingDown = new AtomicBoolean();

    @Inject
    public CloudFrontFunctionsRuntime(ContainerBuilder containerBuilder,
                                ContainerLifecycleManager lifecycleManager,
                                ContainerLogStreamer logStreamer,
                                ContainerDetector containerDetector,
                                EmulatorConfig config,
                                RegionResolver regionResolver,
                                ObjectMapper objectMapper) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.containerDetector = containerDetector;
        this.config = config;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    boolean isEnabled() {
        return runtimeConfig().enabled();
    }

    /**
     * Runs {@code code}'s {@code handler} on {@code event} and answers what it returned.
     *
     * @throws CloudFrontFunctionException when the function throws, times out or cannot be run
     */
    JsonNode run(String code, Object event) {
        ensureStarted();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("event", event);
        body.put("timeoutMs", runtimeConfig().functionTimeoutMillis());
        JsonNode response = post("/run", body);
        if (!JsonNodes.asBoolean(response.path("ok"), false)) {
            throw new CloudFrontFunctionException(JsonNodes.asText(response.path("error").path("message"), "error"));
        }
        return response.path("result");
    }

    /** Starts, or adopts, the sidecar. Idempotent; a failed start is retried by the next call. */
    synchronized void ensureStarted() {
        if (started && baseUrl != null) {
            return;
        }
        Optional<String> configured = runtimeConfig().url();
        if (configured.isPresent() && !configured.get().isBlank()) {
            // A server someone else is running: no container to create, adopt or stop. Probed with
            // the short timeout, since a URL that is wrong should say so rather than hold the first
            // request for the full start budget.
            this.baseUrl = configured.get();
            awaitHealthy(ADOPT_PROBE_SECONDS);
            this.started = true;
            this.lastError = null;
            LOG.infov("Using the pre-configured CloudFront Functions runtime at {0}", baseUrl);
            return;
        }
        String image = runtimeConfig().image();
        String name = ContainerStorageHelper.dockerName(config, runtimeConfig().containerName());
        try {
            Optional<Container> existing = lifecycleManager.findByName(name);
            if (existing.isPresent()) {
                // A sidecar left over from a previous run (keep-running-on-shutdown, or a crash)
                // serves the same server script, so adopting it skips the Node boot entirely.
                if (tryAdopt(existing.get())) {
                    return;
                }
                // findByName also answers with stopped and exited containers, so a dead leftover
                // must be cleared rather than adopted again on every call, and its name freed
                // before the create below asks for it.
                LOG.infov("Replacing unusable CloudFront Functions runtime sidecar {0}", name);
                lifecycleManager.stopAndRemove(existing.get().getId(), null);
            }

            Optional<String> resolvedNetwork = containerBuilder.resolveDockerNetwork(
                    runtimeConfig().dockerNetwork());
            if (resolvedNetwork.isPresent() && isUnsupportedNetworkMode(resolvedNetwork.get())) {
                throw new AwsException("InternalFailureException",
                        "The CloudFront Functions runtime sidecar cannot run with Docker network mode '"
                                + resolvedNetwork.get()
                                + "': it needs its own network namespace. Set "
                                + "floci.services.cloudfront.functions-runtime.docker-network or "
                                + "floci.services.docker.network to a user-defined network, or leave it unset.", 500);
            }

            ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                    .withName(name)
                    .withEnv(List.of("FLOCI_CLOUDFRONT_FUNCTIONS_PORT=" + CONTAINER_INTERNAL_PORT))
                    // sh -c so the encoded server can be decoded and run in one command. busybox
                    // in the alpine image supplies both sh and base64.
                    .withEntrypoint(List.of("sh", "-c"))
                    .withCmd(List.of(startCommand()))
                    .withLabel(SCRIPT_LABEL, scriptDigest())
                    .withLabel(IMAGE_LABEL, image)
                    .withLabel(INIT_LABEL, "true")
                    .withDockerNetwork(runtimeConfig().dockerNetwork())
                    .withLogRotation()
                    // The server script installs no SIGTERM handler, and node exec'd as PID 1
                    // ignores the stop request, so every reset and shutdown would wait out the
                    // whole stop timeout before Docker sends SIGKILL.
                    .withInit();
            int configuredPort = runtimeConfig().port();
            if (configuredPort > 0) {
                specBuilder.withPortBinding(CONTAINER_INTERNAL_PORT, configuredPort);
            } else {
                specBuilder.withDynamicPort(CONTAINER_INTERNAL_PORT);
            }
            if (!containerDetector.isRunningInContainer()) {
                specBuilder.withHostDockerInternalOnLinux();
            }

            ContainerSpec spec = specBuilder.build();
            ContainerInfo info = lifecycleManager.createAndStart(spec);
            this.containerId = info.containerId();
            this.baseUrl = endpointUrl(info.getEndpoint(CONTAINER_INTERNAL_PORT));
            attachLogStream();
            awaitHealthy();
            this.started = true;
            this.lastError = null;
            LOG.infov("CloudFront Functions runtime sidecar {0} ready at {1}", name, baseUrl);
        } catch (AwsException e) {
            discardSidecar();
            throw e;
        } catch (Exception e) {
            discardSidecar();
            this.lastError = e.getMessage();
            throw new AwsException("InternalFailureException",
                    "Could not start the CloudFront Functions runtime sidecar from image " + image + ": "
                            + e.getMessage() + ". CloudFront Functions need Docker; set "
                            + "floci.services.cloudfront.functions-runtime.enabled=false to disable them.", 500);
        }
    }

    /**
     * Takes over an existing sidecar, or answers false when it cannot serve: stopped, exited, or
     * failing its health check. Bounded by a short probe rather than the full start timeout: a dead
     * container should be replaced promptly, not waited on.
     */
    private boolean tryAdopt(Container existing) {
        Map<String, String> labels = existing.getLabels();
        String ranWith = labels == null ? null : labels.get(SCRIPT_LABEL);
        if (!scriptDigest().equals(ranWith)) {
            LOG.infov("Existing CloudFront Functions runtime sidecar was started from a different server "
                    + "script ({0}); replacing it", ranWith == null ? "unlabelled" : ranWith);
            return false;
        }
        String ranFrom = labels == null ? null : labels.get(IMAGE_LABEL);
        if (!runtimeConfig().image().equals(ranFrom)) {
            LOG.infov("Existing CloudFront Functions runtime sidecar was started from a different image "
                    + "({0}); replacing it", ranFrom == null ? "unlabelled" : ranFrom);
            return false;
        }
        if (!"true".equals(labels.get(INIT_LABEL))) {
            LOG.info("Existing CloudFront Functions runtime sidecar was started without an init process; replacing it");
            return false;
        }
        String networkMode;
        try {
            InspectContainerResponse inspect = lifecycleManager.getDockerClient()
                    .inspectContainerCmd(existing.getId()).exec();
            HostConfig hostConfig = inspect.getHostConfig();
            networkMode = hostConfig == null ? null : hostConfig.getNetworkMode();
        } catch (RuntimeException e) {
            LOG.debugv("Could not read the Docker network mode of the existing CloudFront Functions runtime "
                    + "sidecar: {0}", e.getMessage());
            return false;
        }
        if (isUnsupportedNetworkMode(networkMode)) {
            LOG.infov("Existing CloudFront Functions runtime sidecar uses Docker network mode {0}; replacing it",
                    networkMode);
            return false;
        }
        try {
            this.containerId = existing.getId();
            ContainerInfo info = lifecycleManager.adopt(containerId, List.of(CONTAINER_INTERNAL_PORT),
                    containerBuilder.resolveDockerNetwork(runtimeConfig().dockerNetwork()));
            this.baseUrl = endpointUrl(info.getEndpoint(CONTAINER_INTERNAL_PORT));
            awaitHealthy(ADOPT_PROBE_SECONDS);
            this.started = true;
            this.lastError = null;
            LOG.infov("Adopted CloudFront Functions runtime sidecar {0} at {1}", containerId, baseUrl);
            return true;
        } catch (RuntimeException e) {
            LOG.debugv("Could not adopt the existing CloudFront Functions runtime sidecar: {0}", e.getMessage());
            // Left running on purpose: ensureStarted removes it by name straight after, since an
            // adopted container that cannot serve is not ours to have started.
            reset();
            return false;
        }
    }

    /**
     * The command that materialises the server inside the container. The script is base64-encoded
     * rather than quoted into the shell, whose quotes and newlines would not survive interpolation.
     */
    String startCommand() {
        String encoded = Base64.getEncoder().encodeToString(serverScript().getBytes(StandardCharsets.UTF_8));
        return "echo " + encoded + " | base64 -d > " + SERVER_PATH + " && exec node " + SERVER_PATH;
    }

    /** Digest of the server script this build would start the sidecar with. */
    private String scriptDigest() {
        return Digests.sha256Hex(serverScript()).substring(0, 16);
    }

    private String serverScript() {
        try (InputStream in = Thread.currentThread().getContextClassLoader()
                .getResourceAsStream(SERVER_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException(SERVER_RESOURCE + " is missing from the classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read " + SERVER_RESOURCE, e);
        }
    }

    private void awaitHealthy() {
        awaitHealthy(runtimeConfig().startTimeoutSeconds());
    }

    private void awaitHealthy(int timeoutSeconds) {
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
        Exception last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpResponse<String> response = httpClient.send(
                        HttpRequest.newBuilder(URI.create(baseUrl + "/health"))
                                .timeout(Duration.ofSeconds(2)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AwsException("InternalFailureException",
                        "Interrupted while waiting for the CloudFront Functions runtime sidecar", 500);
            } catch (Exception e) {
                last = e;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AwsException("InternalFailureException",
                        "Interrupted while waiting for the CloudFront Functions runtime sidecar", 500);
            }
        }
        throw new AwsException("InternalFailureException",
                "The CloudFront Functions runtime sidecar did not become healthy within "
                        + timeoutSeconds + "s"
                        + (last == null ? "" : ": " + last.getMessage()), 500);
    }

    private JsonNode post(String path, Map<String, Object> body) {
        try {
            byte[] payload = objectMapper.writeValueAsBytes(body);
            HttpResponse<String> response = httpClient.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + path))
                            .timeout(Duration.ofMillis(runtimeConfig().functionTimeoutMillis() + 5000L))
                            .header("content-type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new AwsException("InternalFailureException",
                        "The CloudFront Functions runtime sidecar answered " + response.statusCode(), 500);
            }
            return objectMapper.readTree(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AwsException("InternalFailureException",
                    "Interrupted while running a CloudFront function", 500);
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            // The sidecar stopped answering, so the next call starts a fresh one.
            discardSidecar();
            throw new AwsException("InternalFailureException",
                    "Could not reach the CloudFront Functions runtime sidecar: " + e.getMessage(), 500);
        }
    }

    private String endpointUrl(EndpointInfo endpoint) {
        return "http://" + endpoint.host() + ":" + endpoint.port();
    }

    /**
     * Follows the sidecar's stdout into CloudWatch Logs, as the other sidecars do: a function
     * that fails to compile says so on Node's stderr and nowhere else.
     */
    private void attachLogStream() {
        try {
            String shortId = containerId.length() >= 8 ? containerId.substring(0, 8) : containerId;
            this.logStream = logStreamer.attachPolled(containerId, "/floci/cloudfront-functions",
                    logStreamer.generateLogStreamName(shortId),
                    regionResolver.getDefaultRegion(), "cloudfront:functions");
        } catch (RuntimeException e) {
            LOG.debugv("Could not attach to CloudFront Functions runtime logs: {0}", e.getMessage());
        }
    }

    /**
     * Drops every handle to the sidecar this instance was using. The container id and the log
     * follower go too: keeping them meant a later shutdown could stop and remove a container this
     * runtime no longer considered its own, and the follower was never closed on the failure path.
     *
     * <p>Synchronized on the same monitor as {@link #ensureStarted()} and
     * {@link #stopManagedContainers()}, all four fields being shared between them. Without it a
     * failed evaluation could clear the fields in the window after a container has been created and
     * its id recorded but before {@code started} is set, which drops the only handle to a live
     * container: teardown then sees a null id, treats the sidecar as never started, and the
     * container is leaked rather than stopped. Reentrant, so the callers that already hold the
     * monitor are unaffected.
     */
    private synchronized void reset() {
        this.started = false;
        this.baseUrl = null;
        this.containerId = null;
        Closeable stream = this.logStream;
        this.logStream = null;
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException e) {
                LOG.debugv("Could not close the CloudFront Functions runtime log stream: {0}", e.getMessage());
            }
        }
    }

    /**
     * Gives up on a sidecar that stopped answering, stopping it rather than merely forgetting it.
     *
     * <p>Forgetting is what leaks: nothing else holds the id, so the container would run until the
     * next start happened to find it by name, and teardown could not reach it at all. Synchronized
     * for the same reason {@link #reset()} is, and a no-op when the runtime is pointed at a URL
     * someone else is running, which owns no container.
     */
    private synchronized void discardSidecar() {
        String id = this.containerId;
        Closeable stream = this.logStream;
        this.containerId = null;
        this.logStream = null;
        reset();
        if (id == null) {
            return;
        }
        try {
            lifecycleManager.stopAndRemove(id, stream);
        } catch (RuntimeException e) {
            LOG.debugv("Could not remove the unreachable CloudFront Functions runtime sidecar {0}: {1}",
                    id, e.getMessage());
        }
    }

    private EmulatorConfig.CloudFrontFunctionsRuntimeConfig runtimeConfig() {
        return config.services().cloudfront().functionsRuntime();
    }

    private static boolean isUnsupportedNetworkMode(String networkMode) {
        if (networkMode == null) {
            return false;
        }
        String mode = networkMode.trim();
        return "host".equals(mode) || mode.startsWith("container:");
    }

    /** For diagnostics: the sidecar's last start failure, or null. */
    public String lastError() {
        return lastError;
    }

    /** Marks the coming teardown as the process shutdown, not a state reset ({@link #stopManagedContainers}). */
    @Override
    public void beginShutdown() {
        shuttingDown.set(true);
    }

    /**
     * Stops the sidecar, so {@code /state/reset} and the shutdown phase reach it like every other
     * managed container. Idempotent, and a no-op when the runtime is pointed at a URL someone else
     * is running: that server is not ours to stop. A state reset always stops it; only the process
     * shutdown leaves it running for {@code keep-running-on-shutdown}.
     */
    @Override
    public synchronized void stopManagedContainers() {
        if (containerId == null) {
            reset();
            return;
        }
        if (shuttingDown.get() && runtimeConfig().keepRunningOnShutdown()) {
            LOG.infov("Leaving CloudFront Functions runtime sidecar {0} running for next start-up", containerId);
            return;
        }
        lifecycleManager.stopAndRemove(containerId, logStream);
        reset();
    }

    @PreDestroy
    void shutdown() {
        beginShutdown();
        stopManagedContainers();
    }
}
