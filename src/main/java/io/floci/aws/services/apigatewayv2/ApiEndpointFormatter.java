package io.floci.aws.services.apigatewayv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.tls.TlsCertificateGenerator;

import java.net.URI;
import java.util.Optional;

/**
 * Builds the {@code ApiEndpoint} an HTTP or WebSocket API reports.
 *
 * <p>Under the default {@code floci} strategy the endpoint is an execute-api host the router accepts,
 * {@code <scheme>://<apiId>.execute-api.<region>.<suffix>[:<port>]}, so a client that calls the
 * endpoint it was given reaches Floci. The suffix is {@code FLOCI_HOSTNAME} when set and
 * {@code localhost.floci.io} otherwise, as load balancer DNS names are; scheme and port come from the
 * effective base URL, so TLS gives {@code https}/{@code wss}. With the defaults that is
 * {@code http://<apiId>.execute-api.<region>.localhost.floci.io:4566}. Both suffixes are routed by
 * {@link io.floci.aws.services.apigateway.ApiGatewayExecuteApiHostFilter} and the WebSocket handler.
 *
 * <p>The {@code aws} strategy keeps AWS's form, {@code https://<apiId>.execute-api.<region>.<dnsSuffix>}
 * (or {@code wss://}), for clients that compare or parse the hostname.
 */
final class ApiEndpointFormatter {

    private static final String DEFAULT_BASE_URL = "http://localhost:4566";

    private final boolean awsForm;
    private final boolean secure;
    private final String suffix;
    private final int port;

    ApiEndpointFormatter(boolean awsForm, String hostname, String effectiveBaseUrl) {
        this.awsForm = awsForm;
        URI base = URI.create(effectiveBaseUrl == null || effectiveBaseUrl.isBlank()
                ? DEFAULT_BASE_URL : effectiveBaseUrl.strip());
        this.secure = "https".equalsIgnoreCase(base.getScheme());
        this.port = base.getPort();
        boolean usable = hostname != null && !hostname.isBlank() && !TlsCertificateGenerator.isIpAddress(hostname);
        this.suffix = usable ? hostname.strip() : EmbeddedDnsServer.DEFAULT_SUFFIX;
    }

    static ApiEndpointFormatter from(EmulatorConfig config) {
        EmulatorConfig.ApiGatewayV2ServiceConfig v2 = config.services() == null
                ? null : config.services().apigatewayv2();
        boolean awsForm = v2 != null
                && v2.endpointStrategy() == EmulatorConfig.ApiGatewayV2ServiceConfig.EndpointStrategy.AWS;
        Optional<String> hostname = config.hostname();
        return new ApiEndpointFormatter(awsForm, hostname == null ? null : hostname.orElse(null),
                config.effectiveBaseUrl());
    }

    String format(String apiId, String region, boolean websocket) {
        if (awsForm) {
            return (websocket ? "wss://" : "https://") + AwsEndpoints.executeApiHost(apiId, region);
        }
        String scheme = websocket ? (secure ? "wss" : "ws") : (secure ? "https" : "http");
        String host = apiId + ".execute-api." + region + "." + suffix;
        return scheme + "://" + host + (port > 0 ? ":" + port : "");
    }
}
