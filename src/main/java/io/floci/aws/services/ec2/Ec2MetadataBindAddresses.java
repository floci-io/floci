package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Where the IMDS server listens, so it is never reachable from anywhere Floci's API is not. A configured
 * {@code floci.services.ec2.imds-host} is the one address, with the consent an address outside loopback needs.
 * Unset, IMDS follows the API: everywhere when the API listens everywhere, and otherwise on the API's host plus the
 * addresses Floci's metadata relays forward to, which are
 * <ul>
 *   <li>natively, the {@code docker0} bridge address, where {@code host.docker.internal} points, unless
 *   {@code floci.dns.bridge-listener-enabled} turns the bridge listeners off, DNS's with it;</li>
 *   <li>in a container, Floci's own address on each Docker network it is on, which changes as it joins and leaves
 *   them.</li>
 * </ul>
 */
@ApplicationScoped
public class Ec2MetadataBindAddresses {

    private final EmulatorConfig config;
    private final Config mpConfig;
    private final ContainerDetector containerDetector;
    private final DockerBridgeAddress dockerBridge;
    private final CurrentContainerNetworkResolver currentContainer;

    @Inject
    public Ec2MetadataBindAddresses(EmulatorConfig config, Config mpConfig, ContainerDetector containerDetector,
                                    DockerBridgeAddress dockerBridge,
                                    CurrentContainerNetworkResolver currentContainer) {
        this.config = config;
        this.mpConfig = mpConfig;
        this.containerDetector = containerDetector;
        this.dockerBridge = dockerBridge;
        this.currentContainer = currentContainer;
    }

    /** The resolver to watch for Floci joining and leaving networks; null when the addresses never change. */
    CurrentContainerNetworkResolver membershipSource() {
        return explicitHost().isEmpty() && containerDetector.isRunningInContainer() ? currentContainer : null;
    }

    /** The addresses to listen on now, the API's host first. One wildcard address stands for every address. */
    public List<String> resolve() {
        Optional<String> explicit = explicitHost();
        if (explicit.isPresent()) {
            NetworkExposureGuard.requireImdsConsent(explicit.get(), config.security());
            return List.of(explicit.get());
        }
        boolean inContainer = containerDetector.isRunningInContainer();
        String apiHost = NetworkExposureGuard.publicHost(mpConfig);
        if (NetworkExposureGuard.isWildcard(apiHost)) {
            return select(apiHost, List.of(), Optional.empty());
        }
        Collection<String> networkAddresses = inContainer
                ? currentContainer.resolveContainerAddresses().values() : List.of();
        Optional<String> bridge = !inContainer && config.dns().bridgeListenerEnabled()
                ? dockerBridge.resolve() : Optional.empty();
        return select(apiHost, networkAddresses, bridge);
    }

    private Optional<String> explicitHost() {
        return config.services().ec2().imdsHost().map(String::strip).filter(host -> !host.isEmpty());
    }

    /**
     * The API's host alone when it is a wildcard; otherwise it, then the bridge address, then each network address,
     * without repeats.
     */
    static List<String> select(String apiHost, Collection<String> networkAddresses, Optional<String> bridge) {
        String api = unbracket(apiHost.strip());
        if (NetworkExposureGuard.isWildcard(api)) {
            return List.of(api);
        }
        Set<String> addresses = new LinkedHashSet<>();
        addresses.add(api);
        bridge.ifPresent(addresses::add);
        addresses.addAll(networkAddresses);
        return List.copyOf(addresses);
    }

    private static String unbracket(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }
}
