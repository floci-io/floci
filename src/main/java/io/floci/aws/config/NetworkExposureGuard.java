package io.floci.aws.config;

import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigValue;
import org.eclipse.microprofile.config.spi.ConfigSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.UnknownHostException;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Refuses to start Floci on an address outside loopback unless
 * {@code floci.security.allow-unsafe-network-exposure} is set: anyone who can reach Floci's port
 * can call its APIs. The same consent covers {@code floci.docker.published-port-bind-address}, the
 * address container ports Floci publishes bind, since anyone who can reach those reaches the engines
 * and consoles behind them.
 *
 * <p>The check runs before every other startup observer and before Quarkus opens its HTTP socket.
 * In TLS mode {@link TlsProxyServer} owns the public port and applies the same check before it binds.
 */
@ApplicationScoped
public class NetworkExposureGuard {

    private static final String HTTP_HOST = "quarkus.http.host";
    /** Quarkus's own production default, for a configuration that sets no host at all. */
    private static final String QUARKUS_DEFAULT_HOST = "0.0.0.0";
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    // Starts with a hex digit or a colon, which InetAddress parses as a literal and never resolves.
    private static final Pattern IPV6 = Pattern.compile("[0-9a-fA-F]*:[0-9a-fA-F:.]*");
    private static final Pattern HOSTNAME = Pattern.compile(
            "(?=.{1,253}$)[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?"
                    + "(?:\\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*");

    private final EmulatorConfig config;
    private final Config mpConfig;

    @Inject
    public NetworkExposureGuard(EmulatorConfig config, Config mpConfig) {
        this.config = config;
        this.mpConfig = mpConfig;
    }

    void onStart(@Observes @Priority(Interceptor.Priority.PLATFORM_BEFORE) StartupEvent ignored) {
        requireConsent(publicHost(mpConfig), config.security());
        requirePublishConsent(config.docker().publishedPortBindAddress().orElse(null), config.security());
        requireImdsConsent(configuredImdsHost(config), config.security());
        requireTaskCredentialsConsent(configuredTaskCredentialsHost(config), config.security());
    }

    private static String configuredImdsHost(EmulatorConfig config) {
        EmulatorConfig.ServicesConfig services = config.services();
        EmulatorConfig.Ec2ServiceConfig ec2 = services == null ? null : services.ec2();
        Optional<String> host = ec2 == null ? null : ec2.imdsHost();
        return host == null ? null : host.orElse(null);
    }

    private static String configuredTaskCredentialsHost(EmulatorConfig config) {
        EmulatorConfig.ServicesConfig services = config.services();
        EmulatorConfig.EcsServiceConfig ecs = services == null ? null : services.ecs();
        EmulatorConfig.EcsTaskRoleCredentialsConfig credentials = ecs == null ? null : ecs.taskRoleCredentials();
        Optional<String> host = credentials == null ? null : credentials.host();
        return host == null ? null : host.orElse(null);
    }

    /**
     * The address Floci's public listener binds: Quarkus itself, or {@link TlsProxyServer} in TLS
     * mode. {@link TlsConfigSource} pins {@code quarkus.http.host} to loopback for the internal
     * backends, so when the effective value is that pin the configured host is the next source's.
     */
    public static String publicHost(Config config) {
        ConfigValue effective = config.getConfigValue(HTTP_HOST);
        if (effective.getValue() != null && !TlsConfigSource.NAME.equals(effective.getSourceName())) {
            return effective.getValue();
        }
        for (ConfigSource source : config.getConfigSources()) {
            String host = source.getValue(HTTP_HOST);
            if (host != null && !TlsConfigSource.NAME.equals(source.getName())) {
                return host;
            }
        }
        return QUARKUS_DEFAULT_HOST;
    }

    static void requireConsent(String host, EmulatorConfig.SecurityConfig security) {
        if (!isValidHost(host)) {
            throw new IllegalStateException("Refusing to listen on malformed host: " + host);
        }
        if (isLoopback(host) || security.allowUnsafeNetworkExposure()) {
            return;
        }
        throw new IllegalStateException("Refusing to listen on " + host
                + ": it is not a loopback address, so anyone who can reach it can call Floci's APIs."
                + " Set quarkus.http.host (QUARKUS_HTTP_HOST) to 127.0.0.1, or set"
                + " floci.security.allow-unsafe-network-exposure (FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE)"
                + " to true to allow it.");
    }

    /**
     * Refuses a configured published-port address that is not an IP address, which is all Docker binds, or one
     * outside loopback without consent. Null, the key unset, needs nothing: published ports then follow Floci's own
     * listener, which {@link #requireConsent} already judged.
     */
    static void requirePublishConsent(String configured, EmulatorConfig.SecurityConfig security) {
        if (configured == null) {
            return;
        }
        String address = configured.strip();
        if (!isIpLiteral(address)) {
            throw new IllegalStateException("Refusing to publish container ports on malformed address: " + configured
                    + ". floci.docker.published-port-bind-address (FLOCI_DOCKER_PUBLISHED_PORT_BIND_ADDRESS)"
                    + " takes an IP address, such as 127.0.0.1 or 0.0.0.0.");
        }
        if (isLoopback(address) || security.allowUnsafeNetworkExposure()) {
            return;
        }
        throw new IllegalStateException("Refusing to publish container ports on " + address
                + ": it is not a loopback address, so anyone who can reach it can reach the engines and consoles"
                + " Floci starts. Set floci.docker.published-port-bind-address"
                + " (FLOCI_DOCKER_PUBLISHED_PORT_BIND_ADDRESS) to 127.0.0.1, or set"
                + " floci.security.allow-unsafe-network-exposure (FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE)"
                + " to true to allow it.");
    }

    /**
     * Refuses a configured {@code floci.services.ec2.imds-host} that is malformed, or outside loopback without
     * consent: anyone who can reach the metadata server can read the instance credentials it serves. Null, the key
     * unset, needs nothing: the server then follows Floci's own listener, which {@link #requireConsent} already judged.
     */
    public static void requireImdsConsent(String configured, EmulatorConfig.SecurityConfig security) {
        if (configured == null) {
            return;
        }
        if (!isValidHost(configured)) {
            throw new IllegalStateException("Refusing to serve instance metadata on malformed host: " + configured);
        }
        if (isLoopback(configured) || security.allowUnsafeNetworkExposure()) {
            return;
        }
        throw new IllegalStateException("Refusing to serve instance metadata on " + configured.strip()
                + ": it is not a loopback address, so anyone who can reach it can read the instance credentials it"
                + " serves. Unset floci.services.ec2.imds-host (FLOCI_SERVICES_EC2_IMDS_HOST) to follow Floci's"
                + " own listener, set it to 127.0.0.1, or set floci.security.allow-unsafe-network-exposure"
                + " (FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE) to true to allow it.");
    }

    /**
     * Refuses a configured {@code floci.services.ecs.task-role-credentials.host} that is malformed, or outside loopback
     * without consent: the credentials server has no authentication of its own, so anyone who can reach it and learns
     * a task's path can read that task's role credentials. Null or blank, the key unset, needs nothing: the server then
     * listens only where the task networks' proxies forward to.
     */
    public static void requireTaskCredentialsConsent(String configured, EmulatorConfig.SecurityConfig security) {
        if (configured == null || configured.isBlank()) {
            return;
        }
        if (!isValidHost(configured)) {
            throw new IllegalStateException("Refusing to serve ECS task-role credentials on malformed host: "
                    + configured);
        }
        if (isLoopback(configured) || security.allowUnsafeNetworkExposure()) {
            return;
        }
        throw new IllegalStateException("Refusing to serve ECS task-role credentials on " + configured.strip()
                + ": it is not a loopback address, so anyone who can reach it can read the task-role credentials it"
                + " serves. Unset floci.services.ecs.task-role-credentials.host"
                + " (FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_HOST) to listen only where the task networks' proxies"
                + " forward, set it to 127.0.0.1, or set floci.security.allow-unsafe-network-exposure"
                + " (FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE) to true to allow it.");
    }

    /** True for {@code 0.0.0.0}, {@code ::} and the bracketed {@code [::]}: a host that binds every address. */
    public static boolean isWildcard(String host) {
        String literal = unbracket(host.strip());
        if (IPV4.matcher(literal).matches()) {
            return isValidHost(literal) && literal.matches("0+\\.0+\\.0+\\.0+");
        }
        if (!IPV6.matcher(literal).matches()) {
            return false;
        }
        try {
            return InetAddress.getByName(literal).isAnyLocalAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /** Whether {@code address}, an IP literal, is assigned to one of this host's network interfaces. */
    public static boolean isAddressOfThisHost(String address) {
        try {
            return NetworkInterface.getByInetAddress(InetAddress.getByName(address)) != null;
        } catch (IOException e) {
            return false;
        }
    }

    /** {@code host} without the brackets of a bracketed IPv6 literal such as {@code [::1]}; any other host as is. */
    public static String unbracket(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    /** True for 127.0.0.0/8, ::1 and localhost. Only IP literals are parsed; no name is resolved. */
    public static boolean isLoopback(String host) {
        String literal = unbracket(host.strip());
        if (literal.equalsIgnoreCase("localhost")) {
            return true;
        }
        if (IPV4.matcher(literal).matches()) {
            return literal.startsWith("127.");
        }
        if (!IPV6.matcher(literal).matches()) {
            return false;
        }
        try {
            return InetAddress.getByName(literal).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /**
     * An IPv4 or unbracketed IPv6 literal, the forms Docker takes as a binding's host address. A dotted part with a
     * leading zero is refused: Docker does not read it as the address it seems to be, so {@code 127.000.000.001}
     * would pass as loopback here and bind elsewhere there.
     */
    public static boolean isIpLiteral(String address) {
        if (hasLeadingZeroOctet(address)) {
            return false;
        }
        if (IPV4.matcher(address).matches()) {
            return isValidHost(address);
        }
        return !address.startsWith("[") && address.indexOf(':') >= 0 && isValidHost(address);
    }

    /** Whether the dotted IPv4 form, alone or ending an IPv6 literal, has a part such as {@code 01}. */
    private static boolean hasLeadingZeroOctet(String address) {
        String dotted = address.substring(address.lastIndexOf(':') + 1);
        for (String part : dotted.split("\\.", -1)) {
            if (dotted.indexOf('.') >= 0 && part.length() > 1 && part.charAt(0) == '0') {
                return true;
            }
        }
        return false;
    }

    private static boolean isValidHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String literal = host.strip();
        boolean bracketed = literal.startsWith("[") || literal.endsWith("]");
        if (bracketed) {
            if (!(literal.startsWith("[") && literal.endsWith("]"))) {
                return false;
            }
            literal = literal.substring(1, literal.length() - 1);
        }
        if (IPV4.matcher(literal).matches()) {
            for (String part : literal.split("\\.")) {
                if (Integer.parseInt(part) > 255) {
                    return false;
                }
            }
            return !bracketed;
        }
        if (literal.indexOf(':') >= 0) {
            if (!IPV6.matcher(literal).matches()) {
                return false;
            }
            try {
                return InetAddress.getByName(literal).getHostAddress() != null;
            } catch (UnknownHostException e) {
                return false;
            }
        }
        return !bracketed && HOSTNAME.matcher(literal).matches();
    }
}
