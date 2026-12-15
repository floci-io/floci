package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver.OwnPortPublication;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * The host address a container port Floci publishes binds when its caller names none.
 *
 * <p>What Floci starts can be open by design: an OpenSearch domain runs without its security plugin, the web
 * console has no login, and a database backend in a native run sits behind Floci's own auth proxy. Published on
 * every interface, each is reachable from the LAN even when the operator kept Floci's API on loopback. So, unless
 * {@code floci.docker.published-port-bind-address} names an address, a publish follows Floci's own listener:
 * loopback when Floci listens on loopback, every interface when its operator consented to more. In a container
 * Floci always listens on every interface and the real exposure is how its own port is published, so there the
 * publish follows that: loopback when every binding of Floci's port is on loopback or the port is not published at
 * all, every interface otherwise.
 *
 * <p>Resolved once, on the first publish, because Docker is not reachable when configuration is read.
 */
@ApplicationScoped
public class PublishedPortAddress {

    private static final Logger LOG = Logger.getLogger(PublishedPortAddress.class);

    /** The address a publish binds while Floci is reachable on loopback only. */
    public static final String LOOPBACK = "127.0.0.1";
    /** IPv6 loopback, for a publish that must admit IPv6 clients only. */
    public static final String IPV6_LOOPBACK = "::1";
    /** Every IPv4 address of the host, Docker's IPv4-only wildcard form. */
    public static final String IPV4_EVERY_INTERFACE = "0.0.0.0";
    /** Every IPv6 address of the host, Docker's IPv6-only wildcard form. */
    public static final String IPV6_EVERY_INTERFACE = "::";

    private static final String HTTP_PORT = "quarkus.http.port";

    private final Supplier<Decision> resolver;
    private final boolean announce;
    private final Object lock = new Object();
    private volatile Decision decision;

    @Inject
    public PublishedPortAddress(EmulatorConfig config, Config mpConfig, ContainerDetector containerDetector,
                                CurrentContainerNetworkResolver networkResolver, SshDockerEndpoint sshEndpoint) {
        this(config, () -> NetworkExposureGuard.publicHost(mpConfig), () -> apiPort(config, mpConfig),
                containerDetector, networkResolver, sshEndpoint);
    }

    PublishedPortAddress(EmulatorConfig config, Supplier<String> publicHost, IntSupplier apiPort,
                         ContainerDetector containerDetector, CurrentContainerNetworkResolver networkResolver,
                         SshDockerEndpoint sshEndpoint) {
        this(() -> decide(config, publicHost, apiPort, containerDetector, networkResolver, sshEndpoint), true);
    }

    private PublishedPortAddress(Supplier<Decision> resolver, boolean announce) {
        this.resolver = resolver;
        this.announce = announce;
    }

    /** Docker's own default, every interface, for a lifecycle manager built outside CDI. */
    static PublishedPortAddress everyInterface() {
        Decision everyInterface = new Decision(null, "Docker's own default", true);
        return new PublishedPortAddress(() -> everyInterface, false);
    }

    /** A fixed address, for a lifecycle manager built outside CDI. */
    static PublishedPortAddress fixed(String hostIp) {
        Decision fixed = new Decision(hostIp, "a fixed address", true);
        return new PublishedPortAddress(() -> fixed, false);
    }

    /**
     * Whether a binding on {@code address} is on every interface: null or blank, Docker's default, or either of
     * Docker's wildcard forms.
     */
    public static boolean isEveryInterface(String address) {
        return address == null || address.isBlank() || IPV4_EVERY_INTERFACE.equals(address)
                || IPV6_EVERY_INTERFACE.equals(address);
    }

    /**
     * Whether two IP literals name the same address, whatever form each is written in ({@code ::1} and
     * {@code 0:0:0:0:0:0:0:1}). Anything that is not an IP literal compares as text; no name is resolved.
     */
    public static boolean sameAddress(String a, String b) {
        if (Objects.equals(a, b)) {
            return true;
        }
        if (a == null || b == null || !isIpLiteral(a) || !isIpLiteral(b)) {
            return false;
        }
        try {
            return InetAddress.getByName(a).equals(InetAddress.getByName(b));
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /**
     * An IPv4 or unbracketed IPv6 literal, which {@link InetAddress#getByName} parses without a lookup. A dotted
     * form with a part over 255 or a leading zero is not one: {@code getByName} could look it up as a name.
     */
    private static boolean isIpLiteral(String address) {
        if (address.indexOf(':') >= 0) {
            return address.matches("[0-9a-fA-F:.]+");
        }
        if (!address.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            return false;
        }
        for (String part : address.split("\\.")) {
            if (Integer.parseInt(part) > 255 || part.length() > 1 && part.charAt(0) == '0') {
                return false;
            }
        }
        return true;
    }

    /**
     * The host to reach a port published on {@code hostIp} at, when only that address answers: the address itself,
     * bracketed when IPv6. Empty for every interface and for {@link #LOOPBACK}, where {@code localhost} (or the
     * daemon's host) reaches the port.
     */
    public static Optional<String> specificHost(String hostIp) {
        if (isEveryInterface(hostIp) || LOOPBACK.equals(hostIp)) {
            return Optional.empty();
        }
        return Optional.of(hostIp.indexOf(':') >= 0 ? "[" + hostIp + "]" : hostIp);
    }

    /**
     * The port Floci's API is served on in its own container: the TLS front's port in TLS mode, otherwise
     * Quarkus's own, which an operator can set apart from {@code floci.port}.
     */
    static int apiPort(EmulatorConfig config, Config mpConfig) {
        return config.tls().enabled()
                ? config.port()
                : mpConfig.getOptionalValue(HTTP_PORT, Integer.class).orElse(config.port());
    }

    /** The address to bind, {@link #LOOPBACK} or a configured one, or null for every interface. */
    public String defaultHostIp() {
        Decision known = decision;
        if (known != null) {
            return known.hostIp();
        }
        synchronized (lock) {
            known = decision;
            if (known != null) {
                return known.hostIp();
            }
            known = resolver.get();
            if (known.settled()) {
                decision = known;
                if (announce) {
                    LOG.infov("Container ports Floci publishes without an address of their own bind {0},"
                                    + " following {1}",
                            known.hostIp() == null ? "every interface" : known.hostIp(), known.reason());
                }
            }
            return known.hostIp();
        }
    }

    private static Decision decide(EmulatorConfig config, Supplier<String> publicHost, IntSupplier apiPort,
                                   ContainerDetector containerDetector, CurrentContainerNetworkResolver networkResolver,
                                   SshDockerEndpoint sshEndpoint) {
        Optional<String> configured = config.docker().publishedPortBindAddress()
                .map(String::strip)
                .filter(address -> !address.isEmpty());
        if (configured.isPresent()) {
            return new Decision(configured.get(), "floci.docker.published-port-bind-address", true);
        }
        if (containerDetector.isRunningInContainer()) {
            int port = apiPort.getAsInt();
            Optional<OwnPortPublication> own = networkResolver.resolveOwnPortPublication(port);
            if (own.isEmpty()) {
                // Not kept: a later publish asks again, so a passing failure does not widen every later one.
                LOG.warnv("Could not inspect Floci''s own container to see how its port {0} is published (the"
                        + " warning before this one gives the cause), so this container port falls back to every"
                        + " interface. Floci finds its container by the id in"
                        + " /etc/hostname, which a hostname set on the container replaces. Set"
                        + " floci.docker.published-port-bind-address (FLOCI_DOCKER_PUBLISHED_PORT_BIND_ADDRESS)"
                        + " to choose the address.", String.valueOf(port));
                return new Decision(null, "a Floci container that could not be inspected", false);
            }
            if (!own.get().hostNetwork()) {
                return followPublication(port, own.get().hostIps());
            }
        }
        String host = publicHost.get();
        String reason = "Floci's own listener on " + host;
        if (!NetworkExposureGuard.isLoopback(host)) {
            return new Decision(null, reason, true);
        }
        if (sshEndpoint.isRemote()) {
            LOG.warnv("Floci listens on {0}, but its Docker daemon is reached over SSH, where a port bound on"
                    + " loopback is out of Floci''s reach, so container ports it publishes bind every interface of"
                    + " that host. Set floci.docker.published-port-bind-address"
                    + " (FLOCI_DOCKER_PUBLISHED_PORT_BIND_ADDRESS) to choose the address.", host);
            return new Decision(null, "a Docker daemon reached over SSH", true);
        }
        return new Decision(LOOPBACK, reason, true);
    }

    /**
     * Follows how Docker publishes Floci's own port: loopback when every binding is on loopback or there is none,
     * every interface otherwise. A port on one LAN address is not followed to that address: the endpoints services
     * report name {@code localhost}, which a port bound there only would not answer, and anything beyond loopback is
     * already exposure the operator chose.
     */
    private static Decision followPublication(int port, List<String> hostIps) {
        if (hostIps.isEmpty()) {
            return new Decision(LOOPBACK, "Floci's own port " + port + ", which its container does not publish",
                    true);
        }
        String reason = "Floci's own port " + port + ", published on "
                + String.join(", ", hostIps.stream().map(ip -> ip.isBlank() ? "every interface" : ip).toList());
        boolean loopbackOnly = hostIps.stream().allMatch(ip -> !ip.isBlank() && NetworkExposureGuard.isLoopback(ip));
        return new Decision(loopbackOnly ? LOOPBACK : null, reason, true);
    }

    /**
     * @param hostIp the address to bind, or null for every interface
     * @param settled whether the answer holds for the rest of the process; one reached because Docker could not
     *        be asked does not, so the next publish asks again
     */
    private record Decision(String hostIp, String reason, boolean settled) {
    }
}
