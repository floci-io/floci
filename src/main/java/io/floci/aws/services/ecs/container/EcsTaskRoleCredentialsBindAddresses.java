package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.core.docker.ContainerDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Where {@link EcsTaskRoleCredentialsServer} listens: only where the {@link EcsCredentialsProxy} containers forward to,
 * since the server has no authentication of its own. A configured {@code floci.services.ecs.task-role-credentials.host}
 * is the one address, with the consent an address outside loopback needs. Unset, the addresses are
 * <ul>
 *   <li>in a container whose API listens on a wildcard, as the Docker image's does, every address: a proxy reaches
 *   Floci at its address on the proxy's Docker network, and Floci publishes this port nowhere, so the container's own
 *   networks are the boundary;</li>
 *   <li>otherwise never every address, not even with the API on a wildcard natively, but loopback, where Docker
 *   Desktop delivers {@code host.docker.internal}, the {@code docker0} bridge address, where {@code host-gateway}
 *   points on Linux, Floci's own Docker network addresses when it runs in a container, and the Docker host override
 *   when it is an address of this host.</li>
 * </ul>
 */
@ApplicationScoped
public class EcsTaskRoleCredentialsBindAddresses {

    private static final Logger LOG = Logger.getLogger(EcsTaskRoleCredentialsBindAddresses.class);
    static final String LOOPBACK = "127.0.0.1";

    private final EmulatorConfig config;
    private final Supplier<String> apiHost;
    private final ContainerDetector containerDetector;
    private final DockerBridgeAddress dockerBridge;
    private final CurrentContainerNetworkResolver currentContainer;
    private final Predicate<String> hostAddress;

    @Inject
    public EcsTaskRoleCredentialsBindAddresses(EmulatorConfig config, Config mpConfig,
                                               ContainerDetector containerDetector, DockerBridgeAddress dockerBridge,
                                               CurrentContainerNetworkResolver currentContainer) {
        this(config, () -> NetworkExposureGuard.publicHost(mpConfig), containerDetector, dockerBridge,
                currentContainer, NetworkExposureGuard::isAddressOfThisHost);
    }

    /**
     * {@code apiHost} gives the API's host, {@code currentContainer}, when not null, Floci's address on each Docker
     * network it is on, and {@code hostAddress} tells whether an IP literal is assigned to one of this host's
     * interfaces.
     */
    EcsTaskRoleCredentialsBindAddresses(EmulatorConfig config, Supplier<String> apiHost,
                                        ContainerDetector containerDetector, DockerBridgeAddress dockerBridge,
                                        CurrentContainerNetworkResolver currentContainer,
                                        Predicate<String> hostAddress) {
        this.config = config;
        this.apiHost = apiHost;
        this.containerDetector = containerDetector;
        this.dockerBridge = dockerBridge;
        this.currentContainer = currentContainer;
        this.hostAddress = hostAddress;
    }

    /** For a server built outside CDI: its API host taken as loopback, and no Docker network addresses of its own. */
    static EcsTaskRoleCredentialsBindAddresses forThisHost(EmulatorConfig config) {
        return new EcsTaskRoleCredentialsBindAddresses(config, () -> LOOPBACK, new ContainerDetector(),
                new DockerBridgeAddress(), null, NetworkExposureGuard::isAddressOfThisHost);
    }

    /**
     * The resolver to watch for Floci joining Docker networks, whose addresses {@link #resolve} then gains; null when
     * the addresses do not follow Floci's networks.
     */
    CurrentContainerNetworkResolver membershipSource() {
        boolean followsNetworks = explicitHost().isEmpty() && containerDetector.isRunningInContainer()
                && !NetworkExposureGuard.isWildcard(apiHost.get().strip());
        return followsNetworks ? currentContainer : null;
    }

    /**
     * The addresses to listen on, without repeats.
     *
     * @throws NetworksUnreadable when Docker cannot tell which networks Floci is on, carrying the other addresses
     * @throws IllegalStateException when the configured host is malformed, or outside loopback without consent
     */
    public List<String> resolve() {
        Optional<String> explicit = explicitHost();
        if (explicit.isPresent()) {
            NetworkExposureGuard.requireTaskCredentialsConsent(explicit.get(), config.security());
            return List.of(NetworkExposureGuard.unbracket(explicit.get()));
        }
        boolean inContainer = containerDetector.isRunningInContainer();
        String api = NetworkExposureGuard.unbracket(apiHost.get().strip());
        if (inContainer && NetworkExposureGuard.isWildcard(api)) {
            return List.of(api);
        }
        Set<String> addresses = new LinkedHashSet<>();
        addresses.add(LOOPBACK);
        dockerBridge.resolve().ifPresent(addresses::add);
        IllegalStateException unreadable = null;
        if (inContainer) {
            try {
                addresses.addAll(ownContainerAddresses());
            } catch (IllegalStateException e) {
                unreadable = e;
            }
        }
        hostOverride().filter(override -> !addresses.contains(override)).ifPresent(addresses::add);
        if (unreadable != null) {
            throw new NetworksUnreadable(List.copyOf(addresses), unreadable);
        }
        return List.copyOf(addresses);
    }

    /**
     * Floci's Docker networks could not be read, so {@link #resolve} could not give the addresses on them.
     * {@link #addresses} are the ones it could, which do not depend on Docker.
     */
    static final class NetworksUnreadable extends IllegalStateException {

        private final transient List<String> addresses;

        NetworksUnreadable(List<String> addresses, IllegalStateException cause) {
            super(cause.getMessage(), cause);
            this.addresses = List.copyOf(addresses);
        }

        List<String> addresses() {
            return addresses;
        }
    }

    private Optional<String> explicitHost() {
        return config.services().ecs().taskRoleCredentials().host().map(String::strip).filter(host -> !host.isEmpty());
    }

    /**
     * Floci's addresses on its Docker networks that this host holds.
     *
     * @throws IllegalStateException when Docker cannot inspect Floci's container
     */
    private List<String> ownContainerAddresses() {
        if (currentContainer == null) {
            return List.of();
        }
        Collection<String> byNetwork = currentContainer.resolveContainerAddresses().values();
        return byNetwork.stream()
                .map(address -> address == null ? "" : address.strip())
                .filter(NetworkExposureGuard::isIpLiteral)
                .filter(address -> !NetworkExposureGuard.isWildcard(address))
                .filter(hostAddress)
                .toList();
    }

    /**
     * The Docker host override when proxies connect to it at an address of this host. One that is not an IP address,
     * a wildcard or not this host's is reached through another address, and one outside loopback needs consent.
     */
    private Optional<String> hostOverride() {
        Optional<String> override = config.docker().hostOverride().map(String::strip)
                .filter(NetworkExposureGuard::isIpLiteral)
                .filter(address -> !NetworkExposureGuard.isWildcard(address));
        if (override.isEmpty() || NetworkExposureGuard.isLoopback(override.get())) {
            return override;
        }
        String address = override.get();
        if (!hostAddress.test(address)) {
            return Optional.empty();
        }
        if (!config.security().allowUnsafeNetworkExposure()) {
            LOG.warnv("ECS task-role credentials server does not listen on the Docker host override {0}: it is not"
                    + " a loopback address, so anyone who can reach it could read task-role credentials. Set"
                    + " floci.security.allow-unsafe-network-exposure (FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE)"
                    + " to true to allow it.", address);
            return Optional.empty();
        }
        return override;
    }
}
