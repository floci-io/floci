package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Ports;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * How Floci's own container publishes one of its ports, which {@link PublishedPortAddress} reads to bind the ports
 * of the containers Floci starts no more widely than Floci itself listens. Floci's container is the one floci-core's
 * {@link CurrentContainerNetworkResolver} finds by the id in {@code /etc/hostname}.
 */
@ApplicationScoped
public class OwnPortPublications {

    private static final Logger LOG = Logger.getLogger(OwnPortPublications.class);

    private final DockerClient dockerClient;
    private final CurrentContainerNetworkResolver networkResolver;

    @Inject
    public OwnPortPublications(DockerClient dockerClient, CurrentContainerNetworkResolver networkResolver) {
        this.dockerClient = dockerClient;
        this.networkResolver = networkResolver;
    }

    /**
     * How Floci's own container publishes {@code containerPort}: whether it shares the host's network,
     * and the host addresses Docker bound the port on, none when it is not published. Empty when Floci
     * is not in a container or its container cannot be inspected. Not cached; its one caller keeps the
     * answer.
     */
    public Optional<OwnPortPublication> resolve(int containerPort) {
        Optional<String> containerId = networkResolver.resolveContainerId();
        if (containerId.isEmpty()) {
            LOG.warn("Could not determine Floci's own container id from /etc/hostname");
            return Optional.empty();
        }
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId.get()).exec();
            HostConfig hostConfig = inspect.getHostConfig();
            boolean hostNetwork = hostConfig != null && "host".equals(hostConfig.getNetworkMode());
            Ports ports = inspect.getNetworkSettings() == null ? null : inspect.getNetworkSettings().getPorts();
            Ports.Binding[] bindings = ports == null || ports.getBindings() == null
                    ? null
                    : ports.getBindings().get(ExposedPort.tcp(containerPort));
            List<String> hostIps = new ArrayList<>();
            if (bindings != null) {
                for (Ports.Binding binding : bindings) {
                    if (binding != null) {
                        hostIps.add(binding.getHostIp() == null ? "" : binding.getHostIp());
                    }
                }
            }
            return Optional.of(new OwnPortPublication(hostNetwork, List.copyOf(hostIps)));
        } catch (Exception e) {
            LOG.warnv(e, "Could not inspect Floci''s own container {0} for port {1}: {2}", containerId.get(),
                    String.valueOf(containerPort), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * How Floci's own container publishes one port.
     *
     * @param hostNetwork whether the container shares the host's network, where nothing is published
     * @param hostIps the host address of each binding, blank for one Docker reports without an address
     */
    public record OwnPortPublication(boolean hostNetwork, List<String> hostIps) {
    }
}
