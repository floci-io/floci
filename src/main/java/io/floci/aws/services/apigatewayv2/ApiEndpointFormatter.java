package io.floci.aws.services.apigatewayv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;

import java.net.URI;

/**
 * Builds the {@code ApiEndpoint} an HTTP or WebSocket API reports.
 *
 * <p>Under the default {@code floci} strategy the endpoint is Floci's own execute-api host under its
 * effective base URL, {@code <scheme>://<apiId>.execute-api.<region>.<base host>[:<port>]}, the same
 * way Lambda Function URLs are named ({@code <id>.lambda-url.<region>.<base host>}), so a client that
 * calls the endpoint it was given reaches Floci. With the default base URL that is
 * {@code http://<apiId>.execute-api.<region>.localhost:4566}; {@code FLOCI_HOSTNAME} replaces the
 * host, and TLS switches the scheme to {@code https}/{@code wss}. A base URL whose host is an IP
 * literal cannot carry the labels, so {@code localhost.floci.io} is used in its place. Every one of
 * these hosts is routed by {@link io.floci.aws.services.apigateway.ApiGatewayExecuteApiHostFilter},
 * the WebSocket handler and CloudFront's local origin lookup, which all take the suffix from
 * {@link #executeApiSuffix(EmulatorConfig)}.
 *
 * <p>The {@code aws} strategy keeps AWS's form, {@code https://<apiId>.execute-api.<region>.<dnsSuffix>}
 * (or {@code wss://}), for clients that compare or parse the hostname.
 */
public final class ApiEndpointFormatter {

    private static final String DEFAULT_BASE_URL = "http://localhost:4566";

    private final boolean awsForm;
    private final boolean secure;
    private final String suffix;
    private final int port;

    ApiEndpointFormatter(boolean awsForm, String effectiveBaseUrl) {
        this.awsForm = awsForm;
        URI base = baseUri(effectiveBaseUrl);
        this.secure = "https".equalsIgnoreCase(base.getScheme());
        this.port = base.getPort();
        this.suffix = suffixOf(base);
    }

    /**
     * The host an execute-api name sits under in this deployment: the effective base URL's host, or
     * {@code localhost.floci.io} when that host is an IP literal.
     */
    public static String executeApiSuffix(EmulatorConfig config) {
        return suffixOf(baseUri(config.effectiveBaseUrl()));
    }

    static ApiEndpointFormatter from(EmulatorConfig config) {
        EmulatorConfig.ApiGatewayV2ServiceConfig v2 = config.services() == null
                ? null : config.services().apigatewayv2();
        boolean awsForm = v2 != null
                && v2.endpointStrategy() == EmulatorConfig.ApiGatewayV2ServiceConfig.EndpointStrategy.AWS;
        return new ApiEndpointFormatter(awsForm, config.effectiveBaseUrl());
    }

    String format(String apiId, String region, boolean websocket) {
        if (awsForm) {
            return (websocket ? "wss://" : "https://") + AwsEndpoints.executeApiHost(apiId, region);
        }
        String scheme = websocket ? (secure ? "wss" : "ws") : (secure ? "https" : "http");
        String host = apiId + ".execute-api." + region + "." + suffix;
        return scheme + "://" + host + (port > 0 ? ":" + port : "");
    }

    private static URI baseUri(String effectiveBaseUrl) {
        return URI.create(effectiveBaseUrl == null || effectiveBaseUrl.isBlank()
                ? DEFAULT_BASE_URL : effectiveBaseUrl.strip());
    }

    private static String suffixOf(URI base) {
        String host = base.getHost();
        return host == null || host.isEmpty() || isIpLiteral(host) ? EmbeddedDnsServer.DEFAULT_SUFFIX : host;
    }

    private static boolean isIpLiteral(String host) {
        return host.startsWith("[") || host.contains(":") || host.matches("\\d{1,3}(\\.\\d{1,3}){3}");
    }
}
