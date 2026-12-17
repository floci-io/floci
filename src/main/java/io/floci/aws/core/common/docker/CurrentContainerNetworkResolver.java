package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerClients;
import io.floci.core.docker.NetworkOwnership;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * AWS network-membership notifications and address discovery over the shared resolver. The qualified superclass
 * name distinguishes this emulator-owned extension; shared selection, identity and port resolution stay in core.
 * The selected alternative also serves injection points typed as the shared resolver.
 */
@Alternative
@Priority(1)
@ApplicationScoped
public class CurrentContainerNetworkResolver extends io.floci.core.docker.CurrentContainerNetworkResolver {

    private static final Logger LOG = Logger.getLogger(CurrentContainerNetworkResolver.class);

    private final DockerClients dockerClients;
    private final ContainerDetector containerDetector;
    private final List<Runnable> membershipListeners = new CopyOnWriteArrayList<>();

    /** Used only to construct the CDI client proxy; calls delegate to the injected instance. */
    protected CurrentContainerNetworkResolver() {
        this((DockerClients) null, null, null);
    }

    @Inject
    public CurrentContainerNetworkResolver(DockerClients dockerClients, ContainerDetector containerDetector,
                                           NetworkOwnership networkOwnership) {
        super(dockerClients, containerDetector, networkOwnership);
        this.dockerClients = dockerClients;
        this.containerDetector = containerDetector;
    }

    public CurrentContainerNetworkResolver(DockerClient dockerClient, ContainerDetector containerDetector,
                                           NetworkOwnership networkOwnership) {
        this(() -> dockerClient, containerDetector, networkOwnership);
    }

    public CurrentContainerNetworkResolver(DockerClient dockerClient, ContainerDetector containerDetector) {
        this(dockerClient, containerDetector, new AwsNetworkOwnership());
    }

    /**
     * Floci's address on every Docker network it is on, read fresh after network membership changes.
     *
     * @throws IllegalStateException when Docker cannot inspect the container, so callers do not treat a failed
     *     lookup as an empty set of addresses
     */
    public Map<String, String> resolveContainerAddresses() {
        if (!containerDetector.isRunningInContainer()) {
            return Map.of();
        }
        String containerId = currentContainerId();
        if (containerId.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, ContainerNetwork> networks = dockerClients.client().inspectContainerCmd(containerId).exec()
                    .getNetworkSettings().getNetworks();
            Map<String, String> addresses = new LinkedHashMap<>();
            if (networks != null) {
                networks.forEach((name, network) -> {
                    if (network != null && network.getIpAddress() != null && !network.getIpAddress().isBlank()) {
                        addresses.put(name, network.getIpAddress());
                    }
                });
            }
            return addresses;
        } catch (Exception e) {
            throw new IllegalStateException("Could not inspect Floci's Docker container " + containerId
                    + " for its network addresses: " + e.getMessage(), e);
        }
    }

    /** Runs the listener when Floci joins or leaves a Docker network. */
    public void onMembershipChange(Runnable listener) {
        membershipListeners.add(listener);
    }

    public void removeMembershipListener(Runnable listener) {
        membershipListeners.remove(listener);
    }

    /** Called by the components which connect or disconnect Floci's own container. */
    public void membershipChanged() {
        for (Runnable listener : membershipListeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                LOG.warnv(e, "A listener for Floci''s network membership failed: {0}", e.getMessage());
            }
        }
    }

    // The core resolver's package-private lookup is not a hook for this strict AWS address inspection.
    protected String currentContainerId() {
        try {
            return Files.readString(Path.of("/etc/hostname")).trim();
        } catch (Exception e) {
            LOG.debugv("Could not read the current Docker container hostname: {0}", e.getMessage());
            return "";
        }
    }
}
