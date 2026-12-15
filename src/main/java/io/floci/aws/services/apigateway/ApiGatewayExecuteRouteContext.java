package io.floci.aws.services.apigateway;

import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestSourceAddress;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.UriInfo;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Carries routing information established by pre-matching execute-api filters to the
 * execute controller without changing the AWS-compatible request.
 */
@RequestScoped
public class ApiGatewayExecuteRouteContext {

    private final CurrentVertxRequest currentVertxRequest;
    private final ProxyPeerAddresses proxyPeers;

    public ApiGatewayExecuteRouteContext() {
        this(null, null);
    }

    @Inject
    public ApiGatewayExecuteRouteContext(CurrentVertxRequest currentVertxRequest, ProxyPeerAddresses proxyPeers) {
        this.currentVertxRequest = currentVertxRequest;
        this.proxyPeers = proxyPeers;
    }

    /**
     * The address the request was made from, as {@link RequestSourceAddress} reads it: with TLS on, the client
     * Floci's TLS proxy accepted rather than the loopback end of the proxy's own connection. Null when the request's
     * connection names none, which a policy condition on {@code aws:SourceIp} must not take for loopback; loopback
     * off a request.
     */
    String sourceIp() {
        RoutingContext context = currentVertxRequest != null ? currentVertxRequest.getCurrent() : null;
        return context != null ? RequestSourceAddress.of(context.request(), proxyPeers) : "127.0.0.1";
    }

    /**
     * The connection the request arrived on, as a policy's global condition keys read it: the address {@link #sourceIp}
     * reads, {@code secure}, whether the request was sent using TLS, and the keys the caller provides in the headers it
     * sent ({@link RequestConnection#headerKeys}), none off a request.
     */
    RequestConnection connection(boolean secure) {
        RoutingContext context = currentVertxRequest != null ? currentVertxRequest.getCurrent() : null;
        return new RequestConnection(sourceIp(), secure,
                context != null ? RequestConnection.headerKeys(context.request()) : Map.of());
    }

    String receivedPath() {
        RoutingContext context = currentVertxRequest != null ? currentVertxRequest.getCurrent() : null;
        return context != null ? context.request().path() : null;
    }

    String localIp() {
        RoutingContext context = currentVertxRequest != null ? currentVertxRequest.getCurrent() : null;
        return context != null ? context.request().connection().localAddress().hostAddress() : "127.0.0.1";
    }

    private final Instant requestTime = Instant.now();
    private final String extendedRequestId = UUID.randomUUID().toString();
    private String requestId;

    String requestId(HttpHeaders headers) {
        return requestIdFromOverride(headers != null ? headers.getHeaderString("x-amzn-RequestId") : null);
    }

    String requestIdFromOverride(String override) {
        if (requestId != null) {
            return requestId;
        }
        requestId = UUID.randomUUID().toString();
        if (override == null) {
            return requestId;
        }
        try {
            if (UUID.fromString(override).toString().equalsIgnoreCase(override)) {
                requestId = override;
            } else {
                requestId += "_REPLACED_INVALID_REQUEST_ID";
            }
        } catch (IllegalArgumentException ignored) {
            // AWS replaces invalid overrides and marks them in the request ID.
            requestId += "_REPLACED_INVALID_REQUEST_ID";
        }
        return requestId;
    }

    String extendedRequestId() {
        return extendedRequestId;
    }

    Instant requestTime() {
        return requestTime;
    }

    private String httpApiRegion;
    private boolean restApiRoute;
    private String signedRequestPath;
    private String rewrittenRequestPath;
    private ApiGatewayService.CustomDomainRoute mappedDomain;

    void routeToMappedApi(ApiGatewayService.CustomDomainRoute domain, boolean restApi) {
        mappedDomain = domain;
        if (restApi) {
            routeToRestApi();
        } else {
            routeToHttpApi(domain.region());
        }
    }

    ApiGatewayService.CustomDomainRoute mappedDomain() {
        return mappedDomain;
    }

    void routeToHttpApi(String region) {
        this.httpApiRegion = region;
    }

    String httpApiRegion() {
        return httpApiRegion;
    }

    void routeToRestApi() {
        this.restApiRoute = true;
    }

    boolean isRestApiRoute() {
        return restApiRoute;
    }

    /**
     * Records the raw path as the client sent it, before a pre-matching filter rewrote the request
     * URI onto the internal {@code /execute-api/...} form. SigV4 covers the path the caller signed,
     * so AWS_IAM verification has to rebuild its canonical request from this value rather than from
     * the rewritten {@link UriInfo}.
     */
    void recordSignedRequestPath(String rawPath) {
        this.signedRequestPath = rawPath;
    }

    String signedRequestPath() {
        return signedRequestPath;
    }

    /** Retains the intended execute-api path before the routing workaround adds an escape layer. */
    void recordRewrittenRequestPath(String rawPath) {
        this.rewrittenRequestPath = rawPath;
    }

    String rewrittenRequestPath() {
        return rewrittenRequestPath;
    }
}
