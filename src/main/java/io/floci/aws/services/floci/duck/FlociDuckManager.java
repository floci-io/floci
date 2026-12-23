package io.floci.aws.services.floci.duck;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.SidecarHealthHelper;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Lazily starts and manages the floci-duck sidecar container.
 *
 * On the first call to {@link #ensureReady()}, Floci pulls the image and starts
 * a named container "floci-duck". Subsequent calls return the cached URL immediately.
 *
 * If {@code floci.services.duck.url} is configured, container management is
 * skipped entirely and that URL is used as-is — useful in Docker Compose setups where
 * the user runs floci-duck as a separate service.
 */
@ApplicationScoped
public class FlociDuckManager implements ContainerTeardown {

    /** A token an {@code Authorization} header can carry: visible ASCII, at least one character. */
    private static final Pattern BEARER_TOKEN = Pattern.compile("[\\x21-\\x7E]+");

    private static final Logger LOG = Logger.getLogger(FlociDuckManager.class);
    private static final String CONTAINER_NAME = "duck";
    private static final int DUCK_PORT = 3000;
    private static final String HEALTH_PATH = "/health";

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;

    private volatile String resolvedUrl;
    private volatile String containerId;

    @Inject
    public FlociDuckManager(ContainerBuilder containerBuilder,
                            ContainerLifecycleManager lifecycleManager,
                            ContainerDetector containerDetector,
                            EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.config = config;
    }

    /**
     * Returns true if floci-duck is reachable without starting anything.
     * If a URL is pre-configured and healthy, that URL is cached for future ensureReady() calls.
     */
    public synchronized boolean isAvailable() {
        if (resolvedUrl != null) {
            return true;
        }
        Optional<String> configured = config.services().duck().url();
        if (configured.isPresent() && !configured.get().isBlank()) {
            String url = configured.get();
            if (SidecarHealthHelper.probeHealth(url, HEALTH_PATH)) {
                resolvedUrl = url;
                LOG.infov("floci-duck is available at pre-configured URL: {0}", url);
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the floci-duck base URL, starting the container on first call if needed.
     * Thread-safe — concurrent callers wait while the first thread does the pull+start.
     */
    public synchronized String ensureReady() {
        if (resolvedUrl != null) {
            return resolvedUrl;
        }

        Optional<String> configured = config.services().duck().url();
        if (configured.isPresent() && !configured.get().isBlank()) {
            resolvedUrl = configured.get();
            LOG.infov("Using pre-configured floci-duck URL: {0}", resolvedUrl);
            return resolvedUrl;
        }

        startContainer();
        return resolvedUrl;
    }

    /**
     * The bearer token floci-duck requires on {@code /query} and {@code /execute}, when
     * {@code floci.services.duck.token} sets one: the managed container gets it as {@code FLOCI_DUCK_TOKEN}, and a
     * pre-configured floci-duck has to be started with the same value. Empty when unset, which keeps the sidecar's API
     * open, as before; an empty value counts as unset, since the configuration reads it as absent.
     *
     * <p>A value that is blank or holds a character an HTTP header cannot carry (whitespace, a control or a non-ASCII
     * character) is refused rather than dropped, which would leave the API open, and rather than sent, which would
     * fail in the HTTP client with an error that quotes it. The refusal names the setting, never the value.
     */
    public Optional<String> token() {
        Optional<String> token = config.services().duck().token();
        if (token.isPresent() && !BEARER_TOKEN.matcher(token.get()).matches()) {
            throw new IllegalStateException("floci.services.duck.token must be printable ASCII with no whitespace;"
                    + " the configured value is not, so floci-duck is not used");
        }
        return token;
    }

    private void startContainer() {
        // Refused before anything is touched, so a bad token leaves no container half started.
        Optional<String> token = token();
        String image = config.services().duck().defaultImage();
        LOG.infov("Starting floci-duck container using image {0}", image);

        String containerName = ContainerStorageHelper.dockerName(config, CONTAINER_NAME);
        ContainerStorageHelper.removeStaleContainer(config, lifecycleManager, containerName);

        ContainerBuilder.Builder builder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("duck", CONTAINER_NAME, null, null))
                .withInit()
                .withEnv("FLOCI_DUCK_S3_ACCESS_KEY", "test")
                .withEnv("FLOCI_DUCK_S3_SECRET_KEY", "test")
                .withEnv("FLOCI_DUCK_S3_REGION", config.defaultRegion());
        token.ifPresent(value -> builder.withEnv("FLOCI_DUCK_TOKEN", value));
        ContainerSpec spec = builder
                .withDynamicPort(DUCK_PORT)
                .withDockerNetwork(config.docker().network())
                .withEmbeddedDns()
                .withHostDockerInternalOnLinux()
                .withLogRotation()
                .build();

        ContainerInfo info = lifecycleManager.createAndStart(spec);
        EndpointInfo endpoint = info.getEndpoint(DUCK_PORT);
        containerId = info.containerId();

        String url = "http://" + endpoint;
        LOG.infov("floci-duck container started, waiting for health check at {0}", url);
        SidecarHealthHelper.waitForHealth(url, HEALTH_PATH);

        resolvedUrl = url;
        LOG.infov("floci-duck is ready at {0}", resolvedUrl);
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
        LOG.info("Stopping floci-duck container");
        resolvedUrl = null;
        lifecycleManager.stopAndRemoveStrict(containerId, null);
        containerId = null;
    }
}
