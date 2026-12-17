package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Where the IMDS server listens, so it is never reachable from anywhere Floci's API is not. A configured
 * {@code floci.services.ec2.imds-host} is the one address, with the consent an address outside loopback needs.
 * Unset, IMDS follows the API: everywhere when the API listens everywhere, and otherwise on the API's host plus the
 * addresses Floci's metadata relays forward to, which are
 * <ul>
 *   <li>natively, the {@code docker0} bridge address, where {@code host.docker.internal} points, unless
 *   {@code floci.dns.bridge-listener-enabled} turns the bridge listeners off, DNS's with it, and the Docker host
 *   override when it is an address of this host;</li>
 *   <li>in a container, Floci's own address on each Docker network it is on, which changes as it joins and leaves
 *   them.</li>
 * </ul>
 */
@ApplicationScoped
public class Ec2MetadataBindAddresses {

    private static final Logger LOG = Logger.getLogger(Ec2MetadataBindAddresses.class);

    private final EmulatorConfig config;
    private final Config mpConfig;
    private final ContainerDetector containerDetector;
    private final DockerBridgeAddress dockerBridge;
    private final CurrentContainerNetworkResolver currentContainer;
    private final Predicate<String> hostAddress;

    @Inject
    public Ec2MetadataBindAddresses(EmulatorConfig config, Config mpConfig, ContainerDetector containerDetector,
                                    DockerBridgeAddress dockerBridge,
                                    CurrentContainerNetworkResolver currentContainer) {
        this(config, mpConfig, containerDetector, dockerBridge, currentContainer,
                Ec2MetadataBindAddresses::isAddressOfThisHost);
    }

    /** {@code hostAddress} tells whether an IP literal is assigned to one of this host's interfaces. */
    Ec2MetadataBindAddresses(EmulatorConfig config, Config mpConfig, ContainerDetector containerDetector,
                             DockerBridgeAddress dockerBridge, CurrentContainerNetworkResolver currentContainer,
                             Predicate<String> hostAddress) {
        this.config = config;
        this.mpConfig = mpConfig;
        this.containerDetector = containerDetector;
        this.dockerBridge = dockerBridge;
        this.currentContainer = currentContainer;
        this.hostAddress = hostAddress;
    }

    /** The resolver to watch for Floci joining and leaving networks; null when the addresses never change. */
    CurrentContainerNetworkResolver membershipSource() {
        return explicitHost().isEmpty() && containerDetector.isRunningInContainer() ? currentContainer : null;
    }

    /**
     * The addresses to listen on now, the API's host first. One wildcard address stands for every address.
     *
     * @throws NetworksUnreadable when Docker cannot tell which networks Floci is on, carrying the other addresses
     */
    public List<String> resolve() {
        Optional<String> explicit = explicitHost();
        if (explicit.isPresent()) {
            NetworkExposureGuard.requireImdsConsent(explicit.get(), config.security());
            return List.of(unbracket(explicit.get()));
        }
        boolean inContainer = containerDetector.isRunningInContainer();
        String apiHost = NetworkExposureGuard.publicHost(mpConfig);
        if (NetworkExposureGuard.isWildcard(apiHost)) {
            return select(apiHost, List.of());
        }
        List<String> relayTargets = new ArrayList<>();
        if (inContainer) {
            try {
                relayTargets.addAll(currentContainer.resolveContainerAddresses().values());
            } catch (IllegalStateException e) {
                throw new NetworksUnreadable(select(apiHost, List.of()), e);
            }
        } else {
            if (config.dns().bridgeListenerEnabled()) {
                dockerBridge.resolve().ifPresent(relayTargets::add);
            }
            hostOverride(apiHost, relayTargets).ifPresent(relayTargets::add);
        }
        return select(apiHost, relayTargets);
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
        return config.services().ec2().imdsHost().map(String::strip).filter(host -> !host.isEmpty());
    }

    /**
     * Natively, the Docker host override when it is an address of this host that IMDS does not listen on yet: EC2
     * instances reach Floci there. One that is not an IP address or not this host's, as behind rootless networking,
     * is reached through another address, and one outside loopback needs the consent an explicit host does.
     */
    private Optional<String> hostOverride(String apiHost, List<String> relayTargets) {
        Optional<String> override = config.effectiveDockerHostOverride().map(String::strip)
                .filter(NetworkExposureGuard::isIpLiteral);
        if (override.isEmpty() || override.get().equals(unbracket(apiHost.strip()))
                || relayTargets.contains(override.get())) {
            return Optional.empty();
        }
        String address = override.get();
        boolean loopback = NetworkExposureGuard.isLoopback(address);
        if (!loopback && !hostAddress.test(address)) {
            return Optional.empty();
        }
        if (!loopback && !config.security().allowUnsafeNetworkExposure()) {
            LOG.warnv("EC2 IMDS server does not listen on the Docker host override {0}: it is not a loopback"
                    + " address or the API''s host, so anyone who can reach it could read the instance credentials"
                    + " IMDS serves. Set quarkus.http.host (QUARKUS_HTTP_HOST) to it, or set"
                    + " floci.security.allow-unsafe-network-exposure (FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE)"
                    + " to true to allow it.", address);
            return Optional.empty();
        }
        return override;
    }

    private static boolean isAddressOfThisHost(String address) {
        try {
            return NetworkInterface.getByInetAddress(InetAddress.getByName(address)) != null;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * The API's host alone when it is a wildcard; otherwise it, then each address a metadata relay forwards to, in
     * order and without repeats.
     */
    static List<String> select(String apiHost, Collection<String> relayTargets) {
        String api = unbracket(apiHost.strip());
        if (NetworkExposureGuard.isWildcard(api)) {
            return List.of(api);
        }
        Set<String> addresses = new LinkedHashSet<>();
        addresses.add(api);
        addresses.addAll(relayTargets);
        return List.copyOf(addresses);
    }

    private static String unbracket(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }
}
