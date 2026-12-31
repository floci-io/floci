package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.core.docker.ContainerTeardown;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lazily starts and manages one floci-io/floci-sidecars image, {@code floci/floci-sidecar-<name>}, for the service
 * that consumes it, or uses a sidecar already running at the service's configured URL instead.
 *
 * <p>The sidecar's {@code GET /health} answers the sidecar contract: {@code {"status","name","version","contract"}}.
 * A sidecar speaking a different contract major fails fast with a message naming the fix, rather than surfacing later
 * as an unexplained request error. A sidecar whose health body is not JSON predates the contract and is accepted with a
 * warning.
 *
 * <p>A consuming service subclasses this with its two settings, the image ({@code <name>-image}, an exact version)
 * and the URL ({@code <name>-url}); its client calls the sidecar through {@link #post}.
 */
public abstract class FlociSidecarManager implements ContainerTeardown {
    /** The sidecar contract major this manager speaks; see docs/contract.md in floci-io/floci-sidecars. */
    public static final String REQUIRED_CONTRACT = "1";

    private static final Logger LOG = Logger.getLogger(FlociSidecarManager.class);
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(30);

    private final Sidecar sidecar;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final ObjectMapper objectMapper;
    private final AtomicBoolean contractReported = new AtomicBoolean();

    private volatile String resolvedUrl;
    private volatile String containerId;

    /**
     * What tells one sidecar from another.
     *
     * @param name        the sidecar's name in floci-io/floci-sidecars, as in {@code floci/floci-sidecar-<name>}
     * @param displayName how log lines and errors name it
     * @param port        the port its image listens on
     * @param imageEnv    the environment variable that sets the image
     * @param urlEnv      the environment variable that points Floci at a running sidecar
     */
    public record Sidecar(String name, String displayName, int port, String imageEnv, String urlEnv) {
    }

    /** What the sidecar answered a call with: its HTTP status and its JSON body, an empty object for none. */
    public record Response(int status, JsonNode body) {
    }

    protected FlociSidecarManager(Sidecar sidecar, ContainerBuilder containerBuilder,
                                  ContainerLifecycleManager lifecycleManager, EmulatorConfig config,
                                  ObjectMapper objectMapper) {
        this.sidecar = sidecar;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
        this.objectMapper = objectMapper;
    }

    // Quarkus builds the client proxy of an @ApplicationScoped subclass through this; the proxy never uses it.
    protected FlociSidecarManager() {
        this(null, null, null, null, null);
    }

    /** The image to start: the service's {@code <name>-image} setting. */
    protected abstract String image();

    /** The URL of a sidecar already running: the service's {@code <name>-url} setting. */
    protected abstract Optional<String> configuredUrl();

    /** Adds what this sidecar's container needs beyond the common settings; nothing by default. */
    protected ContainerBuilder.Builder customize(ContainerBuilder.Builder container) {
        return container;
    }

    public synchronized boolean isAvailable() {
        if (resolvedUrl != null) {
            if (containerId == null || probeHealth(resolvedUrl)) {
                return true;
            }
            discardStaleManagedEndpoint();
            return false;
        }
        Optional<String> configured = configuredUrl();
        if (configured.isPresent() && !configured.get().isBlank()) {
            String url = trimTrailingSlash(configured.get());
            if (probeHealth(url)) {
                resolvedUrl = url;
                LOG.infov("{0} sidecar is available at pre-configured URL: {1}", sidecar.displayName(), url);
                return true;
            }
        }
        return false;
    }

    public synchronized String ensureReady() {
        if (resolvedUrl != null) {
            if (containerId == null || probeHealth(resolvedUrl)) {
                return resolvedUrl;
            }
            discardStaleManagedEndpoint();
        }
        Optional<String> configured = configuredUrl();
        if (configured.isPresent() && !configured.get().isBlank()) {
            String url = trimTrailingSlash(configured.get());
            // Best effort: a sidecar that is not up yet is reported by the first real call,
            // but a sidecar speaking the wrong contract is refused here, once, with the fix.
            probeHealth(url);
            resolvedUrl = url;
            LOG.infov("Using pre-configured {0} sidecar URL: {1}", sidecar.displayName(), resolvedUrl);
            return resolvedUrl;
        }
        startContainer();
        return resolvedUrl;
    }

    /**
     * Posts {@code body} as JSON to {@code path} on the sidecar at {@code baseUrl} ({@link #ensureReady}) and gives
     * back what it answered. Deciding which statuses are errors, and how the service reports them, is the caller's.
     */
    public static Response post(HttpClient httpClient, ObjectMapper mapper, String baseUrl, String path,
                                JsonNode body) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(CALL_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        JsonNode responseBody = response.body() == null || response.body().isBlank()
                ? mapper.createObjectNode() : mapper.readTree(response.body());
        return new Response(response.statusCode(), responseBody);
    }

    /** An exception's message for an error a caller reports, or its type when it has none. */
    public static String describe(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    /**
     * Drops the URL of a managed container that stopped answering, and removes the container. When Docker cannot
     * confirm the removal, the id is kept, as {@link #stopManagedContainers} keeps it, so the next teardown retries; the
     * next start replaces the container by its name either way.
     */
    private void discardStaleManagedEndpoint() {
        String staleUrl = resolvedUrl;
        resolvedUrl = null;
        LOG.warnv("{0} sidecar at {1} is no longer healthy; restarting the managed container",
                sidecar.displayName(), staleUrl);
        try {
            lifecycleManager.stopAndRemoveStrict(containerId, null);
            containerId = null;
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove the stale {0} sidecar container {1}, kept for the next teardown: {2}",
                    sidecar.displayName(), containerId, describe(e));
        }
    }

    private void startContainer() {
        String image = image();
        LOG.infov("Starting {0} sidecar container using image {1}", sidecar.displayName(), image);
        String containerName = ContainerStorageHelper.dockerName(config, "floci-" + sidecar.name());
        lifecycleManager.removeIfExists(containerName);

        ContainerSpec spec = customize(containerBuilder.newContainer(image)
                .withName(containerName)
                .withDynamicPort(sidecar.port())
                .withDockerNetwork(config.docker().network())
                .withEmbeddedDns()
                .withLogRotation())
                .build();
        ContainerInfo info = lifecycleManager.createAndStart(spec);
        EndpointInfo endpoint = info.getEndpoint(sidecar.port());
        containerId = info.containerId();
        String url = "http://" + endpoint;
        SidecarHealthHelper.waitForHealth(url, () -> probeHealth(url));
        resolvedUrl = url;
        LOG.infov("{0} sidecar is ready at {1}", sidecar.displayName(), resolvedUrl);
    }

    /**
     * {@code false} means not ready yet (connection refused, non-200, timeout). A sidecar that
     * answers but speaks another contract major throws instead, so callers never retry it.
     */
    private boolean probeHealth(String baseUrl) {
        try {
            HttpURLConnection connection = (HttpURLConnection) URI.create(baseUrl + "/health").toURL().openConnection();
            connection.setConnectTimeout(500);
            connection.setReadTimeout(500);
            if (connection.getResponseCode() != 200) {
                return false;
            }
            String body;
            try (InputStream in = connection.getInputStream()) {
                body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            checkContract(baseUrl, body);
            return true;
        } catch (IOException e) {
            LOG.debugv(e, "{0} sidecar health probe failed for {1}", sidecar.displayName(), baseUrl);
            return false;
        }
    }

    private void checkContract(String baseUrl, String body) {
        JsonNode health = parseHealth(body);
        if (health == null || !health.hasNonNull("contract")) {
            if (contractReported.compareAndSet(false, true)) {
                LOG.warnv("{0} sidecar at {1} predates the sidecar contract (health body is not contract JSON); "
                        + "it still works, but move to floci/floci-sidecar-{2} to get version checks",
                        sidecar.displayName(), baseUrl, sidecar.name());
            }
            return;
        }
        String contract = JsonNodes.asText(health.path("contract"));
        String name = JsonNodes.asText(health.path("name"), "unknown");
        String version = JsonNodes.asText(health.path("version"), "unknown");
        if (!REQUIRED_CONTRACT.equals(contract)) {
            throw new IllegalStateException(sidecar.displayName() + " sidecar at " + baseUrl + " (" + name + " "
                    + version + ") speaks sidecar contract " + contract + " but this Floci requires contract "
                    + REQUIRED_CONTRACT + ". Set " + sidecar.imageEnv() + " (currently " + image() + ") or "
                    + sidecar.urlEnv() + " to a compatible sidecar.");
        }
        if (contractReported.compareAndSet(false, true)) {
            LOG.infov("{0} sidecar {1} {2} (contract {3}) at {4}", sidecar.displayName(), name, version, contract,
                    baseUrl);
        }
    }

    private JsonNode parseHealth(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (JacksonException e) {
            LOG.debugv(e, "{0} sidecar health body is not JSON: {1}", sidecar.displayName(), body);
            return null;
        }
    }

    /**
     * Stops the managed container at process shutdown and on {@code /state/reset}, and forgets it, so the next use
     * starts a fresh one. Its URL is dropped even when Docker could not confirm the removal, so no caller is sent
     * to a container that may be stopped; the id is kept for the next teardown to retry. A pre-configured URL is
     * not this process's to stop and is kept.
     */
    @Override
    public synchronized void stopManagedContainers() {
        if (containerId == null) {
            return;
        }
        LOG.infov("Stopping {0} sidecar container", sidecar.displayName());
        resolvedUrl = null;
        lifecycleManager.stopAndRemoveStrict(containerId, null);
        containerId = null;
    }

    private static String trimTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
