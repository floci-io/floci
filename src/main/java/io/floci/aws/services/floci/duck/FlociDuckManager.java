package io.floci.aws.services.floci.duck;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ContainerTeardown;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.HttpURLConnection;
import java.net.URI;
import java.util.Optional;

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

    private static final Logger LOG = Logger.getLogger(FlociDuckManager.class);
    private static final String CONTAINER_NAME = "duck";
    private static final int DUCK_PORT = 3000;
    private static final int HEALTH_POLL_MAX_MS = 30_000;
    private static final int HEALTH_POLL_INTERVAL_MS = 500;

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
            if (probeHealth(url)) {
                resolvedUrl = url;
                LOG.infov("floci-duck is available at pre-configured URL: {0}", url);
                return true;
            }
        }
        return false;
    }

    private boolean probeHealth(String baseUrl) {
        try {
            HttpURLConnection conn = (HttpURLConnection) URI.create(baseUrl + "/health").toURL().openConnection();
            conn.setConnectTimeout(500);
            conn.setReadTimeout(500);
            return conn.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        }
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

    private void startContainer() {
        String image = config.services().duck().defaultImage();
        LOG.infov("Starting floci-duck container using image {0}", image);

        String containerName = ContainerStorageHelper.dockerName(config, CONTAINER_NAME);
        ContainerStorageHelper.removeStaleContainer(config, lifecycleManager, containerName);

        ContainerSpec spec = containerBuilder.newContainer(image)
                .withName(containerName)
                .withInit()
                .withEnv("FLOCI_DUCK_S3_ACCESS_KEY", "test")
                .withEnv("FLOCI_DUCK_S3_SECRET_KEY", "test")
                .withEnv("FLOCI_DUCK_S3_REGION", config.defaultRegion())
                .withDynamicPort(DUCK_PORT)
                .withDockerNetwork(config.services().dockerNetwork())
                .withEmbeddedDns()
                .withHostDockerInternalOnLinux()
                .withLogRotation()
                .build();

        ContainerInfo info = lifecycleManager.createAndStart(spec);
        EndpointInfo endpoint = info.getEndpoint(DUCK_PORT);
        containerId = info.containerId();

        String url = "http://" + endpoint;
        LOG.infov("floci-duck container started, waiting for health check at {0}", url);
        waitForHealth(url);

        resolvedUrl = url;
        LOG.infov("floci-duck is ready at {0}", resolvedUrl);
    }

    private void waitForHealth(String baseUrl) {
        String healthUrl = baseUrl + "/health";
        long deadline = System.currentTimeMillis() + HEALTH_POLL_MAX_MS;

        while (System.currentTimeMillis() < deadline) {
            try {
                HttpURLConnection conn = (HttpURLConnection) URI.create(healthUrl).toURL().openConnection();
                conn.setConnectTimeout(2000);
                conn.setReadTimeout(2000);
                if (conn.getResponseCode() == 200) {
                    return;
                }
            } catch (Exception ignored) {
            }
            try {
                Thread.sleep(HEALTH_POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while waiting for floci-duck", e);
            }
        }
        throw new RuntimeException("floci-duck did not become healthy within " + HEALTH_POLL_MAX_MS + " ms");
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
