package io.floci.aws.services.codeartifact;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ContainerTeardown;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.PerKeyContainerPool;
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.core.common.docker.RunLabelledContainers;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Reception;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Starts and stops one Verdaccio container per CodeArtifact npm repository, unlike Reposilite's one
 * shared instance. The HTTP protocol lives in {@link VerdaccioSidecarClient}. Implements
 * {@link ContainerTeardown} so reset, nuke, and shutdown stop every container this manager started.
 */
@ApplicationScoped
public class VerdaccioSidecarManager implements ContainerTeardown {

    private static final Logger LOG = Logger.getLogger(VerdaccioSidecarManager.class);
    private static final int VERDACCIO_PORT = 4873;
    private static final String HEALTH_PATH = "/-/ping";
    private static final String CONFIG_REMOTE_DIR = "/verdaccio/conf";
    private static final String CONFIG_FILE_NAME = "config.yaml";

    /**
     * Open access for both read and publish (real CodeArtifact auth is already enforced before a
     * request reaches this container) and no uplinks, matching the Maven proxy's own deliberate
     * choice not to resolve upstream repositories or external connections.
     */
    private static final String CONFIG_YAML = """
            storage: /verdaccio/storage/data
            plugins: /verdaccio/plugins
            auth:
              htpasswd:
                file: /verdaccio/storage/htpasswd
            uplinks: {}
            packages:
              '**':
                access: $all
                publish: $all
                unpublish: $all
            listen: 0.0.0.0:4873
            # Verdaccio's own documented default (10mb) is for a small JSON document, not a real
            # npm publish's packument-with-embedded-tarball body; discovered by hand-testing a
            # multi-GB publish end to end, which Verdaccio rejected outright with its own "request
            # entity too large" below this value. Raising it past CodeArtifactService
            # .MAX_ASSET_FILE_SIZE_BYTES is still worthwhile even though it alone doesn't reach
            # that real AWS quota: past roughly a 500 MB asset, Verdaccio's own Node/V8 runtime hits
            # its hard maximum JavaScript string length converting the received body to one string
            # before parsing it, and crashes outright: a real, documented, npm-protocol-specific
            # ceiling no Verdaccio config can move (see docs/services/codeartifact.md's own Known
            # limitations entry).
            max_body_size: 5gb
            log:
              type: stdout
              format: pretty
              level: warn
            """;

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final PerKeyContainerPool pool;
    private final SidecarRepositoryLease lease;
    private final RunLabelledContainers runContainers;

    @Inject
    public VerdaccioSidecarManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                    EmulatorConfig config, @Named("codeartifact") RunLabelledContainers runContainers) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
        this.runContainers = runContainers;
        this.pool = new PerKeyContainerPool(lifecycleManager, HEALTH_PATH);
        this.lease = new SidecarRepositoryLease("Verdaccio", pool);
    }

    /**
     * Base URL of a ready Verdaccio for this repository, starting its container on first use.
     * {@code publicUrl} becomes {@code VERDACCIO_PUBLIC_URL}, so the {@code dist.tarball} links it
     * returns point back through Floci's proxy.
     */
    public String ensureReady(String npmRepositoryId, String publicUrl) {
        return pool.ensureReady(npmRepositoryId, () -> startContainer(npmRepositoryId, publicUrl));
    }

    /** Stops and removes the container for one npm repository, if one was ever started. */
    public void release(String npmRepositoryId) {
        lease.release(npmRepositoryId);
    }

    /** Only a repository resolved under CodeArtifactService's deletion lock may admit an id. */
    public void registerRepository(String npmRepositoryId) {
        lease.registerRepository(npmRepositoryId);
    }

    /** Registers a call that may use this repository's sidecar before it touches the container. */
    public void beginUse(String npmRepositoryId) {
        lease.beginUse(npmRepositoryId);
    }

    /** Completes a prior {@link #beginUse}, stopping a released container after its last use. */
    public void endUse(String npmRepositoryId) {
        lease.endUse(npmRepositoryId);
    }

    /**
     * Whether this npm repository's own Verdaccio container is already running, without starting
     * one for a repository that has never used npm at all. Every CodeArtifact repository gets an
     * npm sidecar id at creation regardless of whether it is ever actually used through npm (see
     * {@code CodeArtifactService#ensureFormatContainerId}'s own callers), so a caller that only
     * wants to ask an already-running container what it holds must check this first rather than
     * provision a brand-new container just to find it has nothing.
     */
    public boolean isRunning(String npmRepositoryId) {
        return pool.isTracked(npmRepositoryId);
    }

    private PerKeyContainerPool.StartedContainer startContainer(String npmRepositoryId, String publicUrl) {
        String image = config.services().codeartifact().npmImage();
        runContainers.removeLeftovers();
        String containerName = ContainerStorageHelper.dockerName(config, "floci-verdaccio-" + npmRepositoryId
                + "-" + UUID.randomUUID());

        // Loopback-only: this container has no auth of its own (open $all access, matching the
        // Maven proxy's own deliberate choice not to resolve upstreams), so the Bearer check in
        // CodeArtifactNpmDataPlane is the only thing standing between a client and the backing
        // storage. Publishing this to every interface would let anyone who can reach the host
        // bypass that check entirely.
        ContainerSpec spec = containerBuilder.newContainer(image)
                .withName(containerName)
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("codeartifact", npmRepositoryId, null, null))
                .withLabels(runContainers.labels())
                .withEnv("VERDACCIO_PUBLIC_URL", publicUrl)
                .withLoopbackPortBinding(VERDACCIO_PORT, 0)
                .withDockerNetwork(config.services().dockerNetwork())
                .withEmbeddedDns()
                .withLogRotation()
                .build();
        String containerId = lifecycleManager.create(spec);
        try {
            copyConfig(containerId, RetryingTarCopier.DEFAULT_BACKOFF_MS);
            ContainerInfo info = lifecycleManager.startCreated(containerId, spec);
            EndpointInfo endpoint = info.getEndpoint(VERDACCIO_PORT);
            String url = "http://" + endpoint;
            LOG.infov("Verdaccio sidecar for npm repository {0} is ready at {1}", npmRepositoryId, url);
            return new PerKeyContainerPool.StartedContainer(containerId, url);
        } catch (RuntimeException e) {
            lifecycleManager.stopAndRemove(containerId, null);
            throw e;
        }
    }

    /**
     * Copies {@code config.yaml} into the created, not yet started, container. A copy rather than
     * a bind mount for the same reason {@code ContainerLifecycleManager} copies in the CA bundle:
     * when Floci itself runs in Docker, its own persistent path is not a host path the daemon can
     * mount into a sibling container.
     */
    void copyConfig(String containerId, long backoffMillis) {
        RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId, CONFIG_REMOTE_DIR,
                CONFIG_FILE_NAME, CONFIG_YAML.getBytes(StandardCharsets.UTF_8), 0644,
                RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, backoffMillis);
    }

    // Priority below APPLICATION (2000) so the lease knows it is a shutdown before EmulatorLifecycle.onStop
    // runs the teardowns.
    void onShutdown(@Observes(notifyObserver = Reception.IF_EXISTS) @Priority(1000) ShutdownEvent ignored) {
        lease.beginShutdown();
    }

    @Override
    public void stopManagedContainers() {
        lease.stopManagedContainers();
    }
}
