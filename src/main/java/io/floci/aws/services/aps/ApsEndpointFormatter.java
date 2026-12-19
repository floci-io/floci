package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.tls.TlsCertificateGenerator;

import java.net.URI;
import java.util.Optional;

/**
 * Builds the {@code prometheusEndpoint} a workspace reports.
 *
 * <p>Under the default {@code floci} strategy the endpoint is an aps-workspaces host that resolves to
 * Floci, {@code <scheme>://aps-workspaces.<region>.<suffix>[:<port>]/workspaces/<id>/}, so a client
 * that sends a signed request to the endpoint it was given reaches the workspace's
 * Prometheus-compatible APIs. The suffix is {@code FLOCI_HOSTNAME} when set and
 * {@code localhost.floci.io} otherwise, as load balancer DNS names are; scheme and port come from the
 * effective base URL. With the defaults that is
 * {@code http://aps-workspaces.<region>.localhost.floci.io:4566/workspaces/<id>/}.
 *
 * <p>The {@code aws} strategy keeps AWS's form,
 * {@code https://aps-workspaces.<region>.<dnsSuffix>/workspaces/<id>/}, for clients that compare or
 * parse the hostname.
 */
final class ApsEndpointFormatter {

    private static final String DEFAULT_BASE_URL = "http://localhost:4566";
    private static final String HOST_PREFIX = "aps-workspaces";

    private final boolean awsForm;
    private final boolean secure;
    private final String suffix;
    private final int port;

    ApsEndpointFormatter(boolean awsForm, String hostname, String effectiveBaseUrl) {
        this.awsForm = awsForm;
        URI base = URI.create(effectiveBaseUrl == null || effectiveBaseUrl.isBlank()
                ? DEFAULT_BASE_URL : effectiveBaseUrl.strip());
        this.secure = "https".equalsIgnoreCase(base.getScheme());
        this.port = base.getPort();
        boolean usable = hostname != null && !hostname.isBlank() && !TlsCertificateGenerator.isIpAddress(hostname);
        this.suffix = usable ? hostname.strip() : EmbeddedDnsServer.DEFAULT_SUFFIX;
    }

    static ApsEndpointFormatter from(EmulatorConfig config) {
        EmulatorConfig.ApsServiceConfig aps = config.services() == null ? null : config.services().aps();
        boolean awsForm = aps != null && aps.endpointStrategy() == EmulatorConfig.ApsServiceConfig.EndpointStrategy.AWS;
        Optional<String> hostname = config.hostname();
        return new ApsEndpointFormatter(awsForm, hostname == null ? null : hostname.orElse(null),
                config.effectiveBaseUrl());
    }

    String format(String workspaceId, String region) {
        String path = "/workspaces/" + workspaceId + "/";
        if (awsForm) {
            return "https://" + host(region) + path;
        }
        return (secure ? "https" : "http") + "://" + host(region) + (port > 0 ? ":" + port : "") + path;
    }

    /** The endpoint's host in a Region. */
    String host(String region) {
        return awsForm ? AwsEndpoints.host(HOST_PREFIX, region) : HOST_PREFIX + "." + region + "." + suffix;
    }

    /**
     * Whether the host is one of Floci's own, which its certificate has to name. AWS's form reaches Floci only
     * through DNS spoofing, whose certificate names already cover it.
     */
    boolean servesOwnHost() {
        return !awsForm;
    }
}
