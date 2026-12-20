package io.floci.aws.services.cloudfront;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.RequestSourceAddress;
import io.floci.aws.core.common.auth.SigV4SignedRequest;
import io.floci.aws.services.apigateway.ApiGatewayExecuteApiHostFilter;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.cloudfront.model.CloudFrontOriginAccessIdentity;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.cloudfront.model.OriginAccessControl;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.lambdaweb.LambdaWebIamAuth;
import io.floci.aws.services.lambdaweb.LambdaWebService;
import io.floci.aws.services.s3.ByteRange;
import io.floci.aws.services.s3.S3PresignRelay;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.quarkus.vertx.http.HttpServer;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.OPTIONS;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.server.core.CurrentRequestManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.net.IDN;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Serves viewer requests routed to a CloudFront distribution (via {@link CloudFrontDistributionFilter})
 * by resolving the matching cache behavior + origin and returning the origin content, implemented to
 * the AWS CloudFront data-plane spec.
 *
 * <p>The internal path is {@code /_cloudfront/{distId}/{proxy:.*}}; {@code proxy} is the viewer's path
 * relative to the distribution. Routing (behavior/path-pattern matching, default-root-object, origin
 * path) is delegated to {@link CloudFrontRequestRouter}. This controller performs the origin I/O:
 *
 * <ul>
 *   <li>S3 origins are read in-process through {@link S3Service} (the bucket is derived from the
 *       origin domain name).</li>
 *   <li>Custom origins are fetched over HTTP(S) with {@link CloudFrontOriginHttpClient}, carrying the
 *       viewer headers, cookies and query strings the matched behavior forwards, as decided by
 *       {@link CloudFrontOriginRequestBuilder}.</li>
 *   <li>When an origin returns an error status, a matching {@code CustomErrorResponse} is applied —
 *       most importantly the single-page-app fallback that rewrites 403/404 to 200 {@code /index.html}.
 *       If the configured error page is itself missing, the received status is returned (no loop).</li>
 * </ul>
 *
 * <p>Viewer-protocol-policy enforcement is intentionally out of scope for this layer: the emulator
 * is HTTP-first. Every CloudFront viewer method (GET, HEAD, OPTIONS, POST, PUT, PATCH, DELETE) is
 * served when the matched behavior's {@code AllowedMethods} includes it. POST, PUT, PATCH and DELETE
 * are forwarded to custom origins with the viewer request body and {@code Authorization} header. A
 * read to an in-process S3 origin whose forwarded query carries a parameter S3 reads as a presign, or a
 * write whose forwarded query carries a complete presign, goes to Floci's S3 under the origin's host,
 * which answers it as the bucket's endpoint would; other POST, PUT, PATCH and DELETE requests to an S3
 * origin are refused.
 */
@Path("/_cloudfront/{distId}")
public class CloudFrontServingController {

    private static final Logger LOG = Logger.getLogger(CloudFrontServingController.class);
    private static final String DEFAULT_CONTENT_TYPE = "application/octet-stream";
    private static final DateTimeFormatter HTTP_DATE = DateTimeFormatter.RFC_1123_DATE_TIME
            .withZone(ZoneOffset.UTC);
    private static final Set<String> FORBIDDEN_POLICY_RESPONSE_HEADERS = Set.of(
            "connection", "content-length", "keep-alive", "proxy-authenticate",
            "proxy-authorization", "proxy-connection", "te", "trailer",
            "transfer-encoding", "upgrade", "via");
    private static final Set<String> NON_FORWARDED_RESPONSE_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "proxy-connection", "te", "trailer", "transfer-encoding", "upgrade", "via",
            "content-length", "content-type");

    private static final java.util.Set<String> CLOUDFRONT_SIGNING_PARAMS =
            java.util.Set.of("Expires", "Signature", "Key-Pair-Id", "Policy", "Hash-Algorithm");
    /** Viewer methods that can carry a request body and that CloudFront never caches. */
    private static final Set<String> BODY_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
    /**
     * Viewer headers Floci's own listener reads as the request's host or scheme. S3 on AWS routes on
     * {@code Host} alone, so a presigned request relayed to Floci's S3 drops them, or a viewer could
     * steer it to another bucket or host than the origin's.
     */
    private static final Set<String> ROUTING_HINT_HEADERS = Set.of(
            "x-forwarded-host", "forwarded", "x-forwarded-port", "x-forwarded-proto");
    /** The 504 body CloudFront returns when the origin did not answer in time. */
    static final String ORIGIN_TIMEOUT_MESSAGE = "The origin didn't respond before the request expired.";

    private final CloudFrontService service;
    private final S3Service s3Service;
    private final LambdaWebService lambdaWebService;
    private final ApiGatewayService apiGatewayService;
    private final ApiGatewayV2Service apiGatewayV2Service;
    private final ApiGatewayExecuteApiHostFilter executeApiHostFilter;
    private final String flociHostname;
    private final int flociPort;
    private final LambdaWebIamAuth lambdaWebIamAuth;
    private final CurrentVertxRequest currentVertxRequest;
    private final HttpServer httpServer;
    private final TlsProxyServer tlsProxyServer;
    private final S3PresignRelay presignRelay;
    private final IamEnforcementFilter iamEnforcementFilter;
    private final CloudFrontLambdaEdgeInvoker lambdaEdge;
    private final CloudFrontFunctionInvoker functions;
    private final CloudFrontOriginHttpClient httpClient;
    private final CloudFrontOriginHttpClient flociClient = CloudFrontOriginHttpClient.toFloci();

    @Inject
    public CloudFrontServingController(CloudFrontService service, S3Service s3Service,
                                       LambdaWebService lambdaWebService, LambdaWebIamAuth lambdaWebIamAuth,
                                       ApiGatewayService apiGatewayService, ApiGatewayV2Service apiGatewayV2Service,
                                       ApiGatewayExecuteApiHostFilter executeApiHostFilter,
                                       EmulatorConfig emulatorConfig, CurrentVertxRequest currentVertxRequest,
                                       HttpServer httpServer, TlsProxyServer tlsProxyServer,
                                       S3PresignRelay presignRelay, IamEnforcementFilter iamEnforcementFilter,
                                       CloudFrontLambdaEdgeInvoker lambdaEdge,
                                       CloudFrontFunctionInvoker functions) {
        this.service = service;
        this.lambdaEdge = lambdaEdge;
        this.functions = functions;
        this.presignRelay = presignRelay;
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.s3Service = s3Service;
        this.lambdaWebService = lambdaWebService;
        this.apiGatewayService = apiGatewayService;
        this.apiGatewayV2Service = apiGatewayV2Service;
        this.executeApiHostFilter = executeApiHostFilter;
        this.flociHostname = emulatorConfig.hostname().orElse("localhost");
        this.flociPort = emulatorConfig.port();
        this.lambdaWebIamAuth = lambdaWebIamAuth;
        this.currentVertxRequest = currentVertxRequest;
        this.httpServer = httpServer;
        this.tlsProxyServer = tlsProxyServer;
        this.httpClient = new CloudFrontOriginHttpClient(
                emulatorConfig.services().cloudfront().allowedPrivateOriginHosts().orElse(List.of()));
    }

    @PreDestroy
    void closeHttpClient() {
        for (CloudFrontOriginHttpClient client : List.of(httpClient, flociClient)) {
            try {
                client.close();
            } catch (Exception e) {
                LOG.debugv("Could not close CloudFront origin HTTP client: {0}", e.getMessage());
            }
        }
    }

    @GET
    @Path("/{proxy:.*}")
    public Response get(@PathParam("distId") String distId, @PathParam("proxy") String proxy,
                        @Context HttpHeaders headers, @Context UriInfo uriInfo) {
        HttpServerRequest request = currentVertxRequest.getCurrent().request();
        String rawViewerPath = rawViewerPath(request.uri());
        return serve(distId, rawViewerPath, decodedViewerPath(rawViewerPath),
                uriInfo.getRequestUri().getScheme(),
                 RequestHost.of(request),
                 headers.getHeaderString(HttpHeaders.AUTHORIZATION),
                 request.getHeader("Origin"), "GET", null,
                 request.getHeader("Pragma"), null);
    }

    @HEAD
    @Path("/{proxy:.*}")
    public Response head(@PathParam("distId") String distId, @PathParam("proxy") String proxy,
                         @Context HttpHeaders headers, @Context UriInfo uriInfo) {
        HttpServerRequest request = currentVertxRequest.getCurrent().request();
        String rawViewerPath = rawViewerPath(request.uri());
        return serve(distId, rawViewerPath, decodedViewerPath(rawViewerPath),
                uriInfo.getRequestUri().getScheme(),
                 RequestHost.of(request),
                 headers.getHeaderString(HttpHeaders.AUTHORIZATION),
                 request.getHeader("Origin"), "HEAD", null,
                 request.getHeader("Pragma"), null);
    }

    @OPTIONS
    @Path("/{proxy:.*}")
    public Response options(@PathParam("distId") String distId, @PathParam("proxy") String proxy,
                            @Context HttpHeaders headers, @Context UriInfo uriInfo) {
        HttpServerRequest request = currentVertxRequest.getCurrent().request();
        String rawViewerPath = rawViewerPath(request.uri());
        return serve(distId, rawViewerPath, decodedViewerPath(rawViewerPath),
                uriInfo.getRequestUri().getScheme(),
                RequestHost.of(request),
                 headers.getHeaderString(HttpHeaders.AUTHORIZATION),
                 request.getHeader("Origin"), "OPTIONS",
                 request.getHeader("Access-Control-Request-Method"),
                 request.getHeader("Pragma"), null);
    }

    @POST
    @Path("/{proxy:.*}")
    @Consumes(MediaType.WILDCARD)
    public Response post(@PathParam("distId") String distId, @PathParam("proxy") String proxy,
                         @Context HttpHeaders headers, @Context UriInfo uriInfo, InputStream body) {
        return serveWithBody(distId, "POST", headers, uriInfo, body);
    }

    @PUT
    @Path("/{proxy:.*}")
    @Consumes(MediaType.WILDCARD)
    public Response put(@PathParam("distId") String distId, @PathParam("proxy") String proxy,
                        @Context HttpHeaders headers, @Context UriInfo uriInfo, InputStream body) {
        return serveWithBody(distId, "PUT", headers, uriInfo, body);
    }

    @PATCH
    @Path("/{proxy:.*}")
    @Consumes(MediaType.WILDCARD)
    public Response patch(@PathParam("distId") String distId, @PathParam("proxy") String proxy,
                          @Context HttpHeaders headers, @Context UriInfo uriInfo, InputStream body) {
        return serveWithBody(distId, "PATCH", headers, uriInfo, body);
    }

    @DELETE
    @Path("/{proxy:.*}")
    @Consumes(MediaType.WILDCARD)
    public Response delete(@PathParam("distId") String distId, @PathParam("proxy") String proxy,
                           @Context HttpHeaders headers, @Context UriInfo uriInfo, InputStream body) {
        return serveWithBody(distId, "DELETE", headers, uriInfo, body);
    }

    private Response serveWithBody(String distId, String method, HttpHeaders headers,
                                   UriInfo uriInfo, InputStream body) {
        HttpServerRequest request = currentVertxRequest.getCurrent().request();
        String rawViewerPath = rawViewerPath(request.uri());
        return serve(distId, rawViewerPath, decodedViewerPath(rawViewerPath),
                uriInfo.getRequestUri().getScheme(),
                 RequestHost.of(request),
                 headers.getHeaderString(HttpHeaders.AUTHORIZATION),
                 request.getHeader("Origin"), method, null,
                 request.getHeader("Pragma"),
                 viewerBody(body, headers.getHeaderString("Transfer-Encoding"),
                        headers.getHeaderString(HttpHeaders.CONTENT_LENGTH)));
    }

    /**
     * The viewer's request body and its length. It is {@code -1} when the body comes chunked, which
     * takes precedence over any {@code Content-Length} as HTTP has it, and otherwise the
     * {@code Content-Length}. With neither header an HTTP/1.1 request has no body, but an HTTP/2 one
     * can still send one, so the body is looked at: one that is already at its end is empty, and one
     * that is not is forwarded chunked.
     */
    static ViewerBody viewerBody(InputStream body, String transferEncoding, String contentLength) {
        InputStream stream = body != null ? body : InputStream.nullInputStream();
        if (transferEncoding != null) {
            return new ViewerBody(stream, -1);
        }
        if (contentLength != null && !contentLength.isBlank()) {
            try {
                return new ViewerBody(stream, Long.parseLong(contentLength.trim()));
            } catch (NumberFormatException e) {
                LOG.debugv("Treating an invalid viewer Content-Length as chunked: {0}", e.getMessage());
                return new ViewerBody(stream, -1);
            }
        }
        PushbackInputStream peekable = new PushbackInputStream(stream, 1);
        try {
            int first = peekable.read();
            if (first < 0) {
                return new ViewerBody(InputStream.nullInputStream(), 0);
            }
            peekable.unread(first);
        } catch (IOException e) {
            LOG.debugv("Could not read the start of a viewer request body: {0}", e.getMessage());
        }
        return new ViewerBody(peekable, -1);
    }

    /**
     * The distribution {@link CloudFrontDistributionFilter} resolved for this request, a tenant's copy for a tenant's
     * domain, or a fresh lookup when the filter did not route it.
     */
    private Distribution resolvedDistribution(String viewerHost) {
        RoutingContext routingContext = currentVertxRequest.getCurrent();
        Object resolved = routingContext == null ? null
                : routingContext.get(CloudFrontDistributionFilter.DISTRIBUTION_KEY);
        return resolved instanceof Distribution dist ? dist : service.findByHost(viewerHost);
    }

    private Response serve(String distId, String rawViewerPath, String decodedViewerPath,
                            String viewerScheme, String viewerHost,
                            String viewerAuthorization,
                            String viewerOrigin, String method,
                            String accessControlRequestMethod,
                            String pragma,
                            ViewerBody viewerBody) {
        boolean includeBody = !"HEAD".equals(method);
        boolean preflightRequest = "OPTIONS".equals(method)
                && viewerOrigin != null && !viewerOrigin.isBlank()
                && accessControlRequestMethod != null && !accessControlRequestMethod.isBlank();
        Distribution dist = resolvedDistribution(viewerHost);
        if (dist == null || !distId.equals(dist.getId())) {
            return textError(404, "Distribution not found.");
        }
        DistributionConfig config = dist.getConfig();
        if (config == null) {
            return textError(502, "Distribution has no configuration.");
        }
        if (!config.isEnabled()) {
            return textError(404, "Distribution is disabled.");
        }

        String normalized = CloudFrontRequestRouter.normalizePath(decodedViewerPath);

        if (!CloudFrontRequestRouter.matchAllowedMethods(config, normalized).contains(method)) {
            return textError(403, "Invalid method.");
        }

        // The response-headers policy of the behavior that matches the request applies to the final
        // response CloudFront returns to the viewer, including any custom-error page substituted below.
        String policyId = CloudFrontRequestRouter.matchResponseHeadersPolicyId(config, normalized);
        ResponseHeadersPolicyConfigCodec.Directives directives = responseHeaderDirectives(
                policyId, viewerOrigin, preflightRequest, pragma);

        List<String> trustedKeyGroups =
                CloudFrontRequestRouter.trustedKeyGroupsFor(config, normalized);
        if (!trustedKeyGroups.isEmpty()) {
            CloudFrontSignatureVerifier.Result verdict = verifySignedRequest(
                    dist, currentVertxRequest.getCurrent().request(), rawViewerPath, trustedKeyGroups);
            if (!verdict.allowed()) {
                LOG.debugv("CloudFront denied a request for distribution {0}, path {1}: {2}",
                        dist.getId(), rawViewerPath, verdict.reason());
                return textError(403, "Access denied: " + verdict.reason());
            }
        }

        CloudFrontOriginRequestBuilder.ViewerRequest viewer =
                viewerRequest(currentVertxRequest.getCurrent().request(), method, viewerScheme);
        String requestId = CloudFrontFunctionInvoker.newRequestId();
        String viewerRequestFunction =
                CloudFrontRequestRouter.matchFunctionArn(config, normalized, "viewer-request");
        String viewerRequestLambda =
                CloudFrontRequestRouter.matchLambdaFunctionArn(config, normalized, "viewer-request");
        CloudFrontViewerRequestResult edge = null;
        if (viewerRequestFunction != null) {
            edge = functions.viewerRequest(viewerRequestFunction, dist, viewerHost,
                    new CloudFrontViewerRequestResult.Request(rawViewerPath, viewer), requestId);
        } else if (viewerRequestLambda != null) {
            edge = lambdaEdge.viewerRequest(viewerRequestLambda, dist, viewerHost,
                    new CloudFrontViewerRequestResult.Request(rawViewerPath, viewer));
        }
        if (edge != null) {
            if (edge.response() != null) {
                // A generated response goes to the viewer as it is: custom error responses do not apply.
                return toResponse(generatedResponse(edge.response()), includeBody, directives);
            }
            rawViewerPath = edge.request().uri();
            decodedViewerPath = decodedViewerPath(rawViewerPath);
            viewer = edge.request().viewer();
        }

        // The behavior and its origin stay the ones the viewer's path matched; the request the
        // viewer-request function returned decides what is asked of that origin.
        OriginResponse origin = route(dist, normalized, rawViewerPath, decodedViewerPath,
                viewer, viewerScheme, viewerAuthorization, method, viewerBody);
        String viewerResponseFunction =
                CloudFrontRequestRouter.matchFunctionArn(config, normalized, "viewer-response");
        ViewerResponseStep viewerResponse = null;
        // CloudFront does not invoke viewer-response functions when the origin answered 400 or higher,
        // including when a custom error response replaces that origin response.
        if (viewerResponseFunction != null && origin.status() < 400) {
            CloudFrontViewerRequestResult.Request forwarded =
                    new CloudFrontViewerRequestResult.Request(rawViewerPath, viewer);
            viewerResponse = (status, headers) -> functions.viewerResponse(
                    viewerResponseFunction, dist, viewerHost, forwarded, status, headers, requestId);
        }

        if (origin.status() >= 400) {
            Response fallback;
            try {
                fallback = applyCustomError(
                        dist, origin, viewerScheme, viewerAuthorization, includeBody, directives, viewerResponse);
            } catch (RuntimeException e) {
                origin.closeStream();
                throw e;
            }
            if (fallback != null) {
                return fallback;
            }
        }
        return toResponse(origin, includeBody, directives, viewerResponse);
    }

    /** Resolves the response-headers policy for a behavior into the headers it contributes, if any. */
    private ResponseHeadersPolicyConfigCodec.Directives responseHeaderDirectives(
            String policyId, String viewerOrigin, boolean preflightRequest, String pragma) {
        if (policyId == null || policyId.isBlank()) {
            return null;
        }
        try {
            return ResponseHeadersPolicyConfigCodec.directives(
                    service.getResponseHeadersPolicy(policyId).getConfig(), viewerOrigin,
                    preflightRequest, isManagedPreflightPolicy(policyId), pragma);
        } catch (AwsException e) {
            // New distribution writes reject dangling references. A persisted legacy record can still
            // contain one, so keep serving it without policy headers but make the corruption visible.
            LOG.warnv("Distribution references missing response headers policy {0}", policyId);
            return null;
        }
    }

    private static boolean isManagedPreflightPolicy(String policyId) {
        return CloudFrontService.MANAGED_CORS_PREFLIGHT_POLICY_ID.equals(policyId)
                || CloudFrontService.MANAGED_CORS_PREFLIGHT_AND_SECURITY_POLICY_ID.equals(policyId);
    }

    /**
     * Verifies the live request against the behavior's trusted key groups, resolving a Key-Pair-Id
     * only when its public key belongs to one of those groups.
     */
    private CloudFrontSignatureVerifier.Result verifySignedRequest(
            Distribution distribution,
            HttpServerRequest request,
            String rawViewerPath,
            List<String> trustedKeyGroups) {
        Map<String, String> query = new LinkedHashMap<>();
        for (String name : request.params().names()) {
            query.put(name, request.getParam(name));
        }
        Map<String, String> cookies = parseCookies(request.getHeader("Cookie"));
        String resourceUrl =
                buildResourceUrl(distribution, request, rawViewerPath);
        return CloudFrontSignatureVerifier.verify(
                resourceUrl,
                query,
                cookies,
                RequestSourceAddress.of(request),
                keyPairId -> service.trustedPublicKeyPem(
                        keyPairId, trustedKeyGroups),
                java.time.Instant.now());
    }

    /**
     * Rebuilds the URL exactly as a signer sees it, preserving the encoded path and application
     * query while excluding CloudFront's signing parameters.
     */
    private static String buildResourceUrl(
            Distribution distribution,
            io.vertx.core.http.HttpServerRequest request,
            String rawViewerPath) {
        String scheme = request.scheme() != null ? request.scheme() : "https";
        String host = RequestHost.of(request);
        if (host == null || host.isBlank()) {
            host = distribution.getDomainName();
        }
        return scheme + "://" + host + rawViewerPath
                + rawAppQuery(request.query());
    }

    private static String rawAppQuery(String rawQuery) {
        String appQuery = stripCloudFrontSigningParams(rawQuery);
        return appQuery.isEmpty() ? "" : "?" + appQuery;
    }

    static String stripCloudFrontSigningParams(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        StringBuilder appQuery = new StringBuilder();
        boolean emitted = false;
        for (String pair : rawQuery.split("&", -1)) {
            int eq = pair.indexOf('=');
            String rawName = eq >= 0 ? pair.substring(0, eq) : pair;
            String decodedName = decodeQueryName(rawName);
            if (decodedName != null
                    && CLOUDFRONT_SIGNING_PARAMS.contains(decodedName)) {
                continue;
            }
            if (emitted) {
                appQuery.append('&');
            }
            appQuery.append(pair);
            emitted = true;
        }
        return appQuery.toString();
    }

    private static String decodeQueryName(String rawName) {
        try {
            return java.net.URLDecoder.decode(
                    rawName, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            LOG.debugv(
                    "Preserving malformed CloudFront query parameter name {0}: {1}",
                    rawName, e.getMessage());
            return null;
        }
    }

    private static Map<String, String> parseCookies(String cookieHeader) {
        Map<String, String> cookies = new LinkedHashMap<>();
        if (cookieHeader == null || cookieHeader.isBlank()) {
            return cookies;
        }
        for (String part : cookieHeader.split(";")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                cookies.put(
                        part.substring(0, eq).trim(),
                        part.substring(eq + 1).trim());
            }
        }
        return cookies;
    }

    /** Selects an origin with the normalized path, then forwards the original viewer path. */
    private OriginResponse route(Distribution distribution, String normalized,
                                 String rawViewerPath, String decodedViewerPath,
                                 CloudFrontOriginRequestBuilder.ViewerRequest viewer,
                                 String viewerScheme, String viewerAuthorization,
                                 String method,
                                 ViewerBody viewerBody) {
        DistributionConfig config = distribution.getConfig();
        String originId = CloudFrontRequestRouter.matchTargetOriginId(config, normalized);
        Origin origin = CloudFrontRequestRouter.findOrigin(config, originId);
        if (origin == null) {
            return OriginResponse.error(502, "No origin matched the request.");
        }
        if (CloudFrontRequestRouter.isS3Origin(origin)) {
            if ("OPTIONS".equals(method)) {
                return fetchS3Preflight(origin, headerValue(viewer, "Origin"),
                        headerValue(viewer, "Access-Control-Request-Method"),
                        headerValue(viewer, "Access-Control-Request-Headers"));
            }
            if (presignParameters(viewer.rawQuery()).keySet().stream()
                    .anyMatch(SigV4SignedRequest.PRESIGN_SIGNAL_PARAMETERS::contains)) {
                CloudFrontOriginRequestBuilder.OriginRequest originRequest = CloudFrontOriginRequestBuilder.build(
                        viewer, forwarding(config, normalized),
                        distribution.getDomainName());
                Map<String, String> forwarded = presignParameters(originRequest.rawQuery());
                boolean signal = forwarded.keySet().stream()
                        .anyMatch(SigV4SignedRequest.PRESIGN_SIGNAL_PARAMETERS::contains);
                // A write is relayed only with a complete presign: one S3 would read as unsigned (a lone
                // X-Amz-Date, a blank signature) stays an unsigned write, which is refused below.
                boolean complete = SigV4SignedRequest.REQUIRED_PRESIGN_PARAMETERS.stream()
                        .allMatch(name -> !forwarded.getOrDefault(name, "").isBlank());
                if (signal && (!BODY_METHODS.contains(method) || complete)) {
                    // S3 checks a forwarded presigned query itself, against the origin's own host, so the
                    // request goes to Floci's S3 as it would reach the bucket's endpoint, reads included:
                    // an expired URL, or a tampered one when S3 verifies signatures, is refused there
                    // rather than served from here. The raw path is kept, repeated slashes included: it
                    // names the key the signature covers.
                    String forwardPath = CloudFrontRequestRouter.resolveForwardUri(
                            origin.getOriginPath(), rawViewerPath, config.getDefaultRootObject());
                    CloudFrontOriginRequestBuilder.OriginRequest toS3 = new CloudFrontOriginRequestBuilder.OriginRequest(
                            originRequest.headers().stream()
                                    .filter(header -> !ROUTING_HINT_HEADERS.contains(
                                            header.name().toLowerCase(Locale.ROOT)))
                                    .toList(),
                            originRequest.rawQuery());
                    return fetchFromOrigin(origin, toS3, method, viewerBody,
                            local -> s3PresignedTarget(origin, forwardPath, toS3, local));
                }
            }
            if (BODY_METHODS.contains(method)) {
                // AWS forwards these methods and S3 evaluates them against the bucket policy (OAC
                // supports PUT and DELETE). The in-process origin authorizes only presigned writes, so
                // any other write is answered as S3 answers a request that holds no write grant.
                LOG.debugv("CloudFront does not forward unsigned {0} requests to in-process S3 origin {1}",
                        method, origin.getId());
                return OriginResponse.error(403, "Access Denied");
            }
            String key = CloudFrontRequestRouter.resolveOriginKey(
                    origin.getOriginPath(), decodedViewerPath, config.getDefaultRootObject());
            return fetchFromS3(distribution, origin, key, viewerAuthorization, !"HEAD".equals(method),
                    new ViewerRange(headerValue(viewer, "Range"), headerValue(viewer, "If-Range")));
        }
        String forwardUri = CloudFrontRequestRouter.resolveForwardUri(
                origin.getOriginPath(), rawViewerPath, config.getDefaultRootObject());
        CloudFrontOriginRequestBuilder.OriginRequest originRequest =
                CloudFrontOriginRequestBuilder.build(
                        viewer, forwarding(config, normalized), distribution.getDomainName());
        return fetchFromCustomOrigin(
                distribution, origin, forwardUri, originRequest, viewerScheme, method, viewerBody);
    }

    /** The live viewer request, with CloudFront's signing parameters removed from its query. */
    private static CloudFrontOriginRequestBuilder.ViewerRequest viewerRequest(
            HttpServerRequest request, String method, String viewerScheme) {
        List<CloudFrontOriginRequestBuilder.Header> headers = new ArrayList<>();
        for (Map.Entry<String, String> header : request.headers()) {
            headers.add(new CloudFrontOriginRequestBuilder.Header(header.getKey(), header.getValue()));
        }
        String appQuery = stripCloudFrontSigningParams(request.query());
        SocketAddress client = RequestSourceAddress.socketAddressOf(request);
        return new CloudFrontOriginRequestBuilder.ViewerRequest(method, headers,
                appQuery.isEmpty() ? null : appQuery,
                client != null ? client.host() : null,
                client != null ? client.port() : -1,
                viewerScheme, httpVersion(request.version()));
    }

    private static String headerValue(CloudFrontOriginRequestBuilder.ViewerRequest viewer, String name) {
        for (CloudFrontOriginRequestBuilder.Header header : viewer.headers()) {
            if (header.name().equalsIgnoreCase(name)) {
                return header.value();
            }
        }
        return null;
    }

    /** A response a viewer-request function generated, as the response CloudFront sends the viewer. */
    private static OriginResponse generatedResponse(CloudFrontViewerRequestResult.Generated generated) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        String contentType = null;
        for (Map.Entry<String, List<String>> header : generated.headers().entrySet()) {
            if ("content-type".equalsIgnoreCase(header.getKey())) {
                contentType = header.getValue().isEmpty() ? null : header.getValue().get(0);
            } else {
                headers.put(header.getKey(), header.getValue());
            }
        }
        return new OriginResponse(generated.status(), contentType, generated.body(), generated.body().length,
                headers);
    }

    private static String httpVersion(HttpVersion version) {
        if (version == null) {
            return null;
        }
        return switch (version) {
            case HTTP_1_0 -> "1.0";
            case HTTP_1_1 -> "1.1";
            case HTTP_2 -> "2.0";
            case HTTP_3 -> "3.0";
        };
    }

    /**
     * Resolves what the matched behavior forwards: legacy {@code ForwardedValues} when it has no cache
     * policy, otherwise its cache policy parameters and origin request policy.
     */
    private CloudFrontOriginRequestBuilder.Forwarding forwarding(
            DistributionConfig config, String normalized) {
        CloudFrontRequestRouter.BehaviorForwarding behavior =
                CloudFrontRequestRouter.matchForwarding(config, normalized);
        boolean optionsCached = behavior.cachedMethods() != null
                && behavior.cachedMethods().contains("OPTIONS");
        if (behavior.cachePolicyId() == null || behavior.cachePolicyId().isBlank()) {
            return CloudFrontOriginRequestBuilder.Forwarding.legacy(
                    behavior.forwardedValues(), optionsCached);
        }
        return CloudFrontOriginRequestBuilder.Forwarding.policies(
                cachePolicyParameters(behavior.cachePolicyId()),
                originRequestPolicyConfig(behavior.originRequestPolicyId()), optionsCached);
    }

    private Map<?, ?> cachePolicyParameters(String cachePolicyId) {
        try {
            Map<String, Object> config = service.getCachePolicy(cachePolicyId).getConfig();
            return config != null
                    && config.get("ParametersInCacheKeyAndForwardedToOrigin") instanceof Map<?, ?> parameters
                    ? parameters : null;
        } catch (AwsException e) {
            // Amplify-only managed policies and unknown ids forward no viewer values.
            LOG.debugv("Cache policy {0} is not defined; it forwards no viewer values", cachePolicyId);
            return null;
        }
    }

    private Map<?, ?> originRequestPolicyConfig(String originRequestPolicyId) {
        if (originRequestPolicyId == null || originRequestPolicyId.isBlank()) {
            return null;
        }
        try {
            return service.getOriginRequestPolicy(originRequestPolicyId).getConfig();
        } catch (AwsException e) {
            // Distribution writes do not validate this reference, so keep serving without the policy
            // but make the dangling id visible.
            LOG.warnv("Distribution references missing origin request policy {0}", originRequestPolicyId);
            return null;
        }
    }

    private OriginResponse fetchFromS3(
            Distribution distribution,
            Origin origin,
            String key,
            String viewerAuthorization,
            boolean includeBody,
            ViewerRange viewerRange) {
        String bucket = CloudFrontRequestRouter.bucketFromS3Domain(origin.getDomainName());
        if (bucket == null) {
            return OriginResponse.error(502, "Could not determine S3 bucket for origin.");
        }
        OriginResponse response;
        try {
            authorizeS3OriginRead(
                    distribution, origin, bucket, key, viewerAuthorization);
            if (includeBody) {
                // The body is streamed to the viewer, so an object of any size is served without
                // being read into the heap; the metadata and the stream come from one snapshot.
                response = s3ObjectResponse(s3Service.openObject(bucket, key, null), viewerRange);
            } else {
                response = s3HeadResponse(s3Service.headObject(bucket, key), viewerRange);
            }
        } catch (AwsException e) {
            response = OriginResponse.error(e.getHttpStatus(), e.getMessage());
        }
        try {
            return withS3CorsHeaders(
                    bucket, origin, includeBody ? "GET" : "HEAD", response);
        } catch (RuntimeException e) {
            response.closeStream();
            throw e;
        }
    }

    /**
     * The GET of an S3 object, answered as S3 answers the viewer's {@code Range}: the one range it
     * asks for, or 416 when that range starts past the end of the object. CloudFront serves the
     * whole object, as for no {@code Range} at all, when the header is not one valid range, which
     * covers several ranges, since S3 serves one range per request, and when an {@code If-Range}
     * no longer describes the object.
     */
    private static OriginResponse s3ObjectResponse(S3Service.ObjectRead read, ViewerRange viewerRange) {
        S3Object obj = read.object();
        ByteRange.Resolution resolution = resolveRange(viewerRange, obj);
        return switch (resolution.outcome()) {
            case PART -> {
                ByteRange range = resolution.range();
                Map<String, List<String>> headers = s3ObjectHeaders(obj);
                putHeader(headers, "Content-Range", range.contentRange(obj.getSize()));
                yield new OriginResponse(206, contentType(obj), null, range.slice(read.body()),
                        range.length(), headers);
            }
            case NOT_SATISFIABLE -> {
                closeUnsent(read);
                yield rangeNotSatisfiable(obj.getSize());
            }
            case WHOLE -> new OriginResponse(
                    200, contentType(obj), null, read.body(), obj.getSize(), s3ObjectHeaders(obj));
        };
    }

    /**
     * The HEAD of an S3 object, answered as HeadObject answers a {@code Range}: "If the Range is
     * satisfiable, only the ContentLength is affected in the response. If the Range is not
     * satisfiable, S3 returns a 416". A header that is not one valid range is ignored, as for a GET.
     */
    private static OriginResponse s3HeadResponse(S3Object meta, ViewerRange viewerRange) {
        ByteRange.Resolution resolution = resolveRange(viewerRange, meta);
        return switch (resolution.outcome()) {
            case PART -> new OriginResponse(
                    200, contentType(meta), null, resolution.range().length(), s3ObjectHeaders(meta));
            case NOT_SATISFIABLE -> rangeNotSatisfiable(meta.getSize());
            case WHOLE -> new OriginResponse(
                    200, contentType(meta), null, meta.getSize(), s3ObjectHeaders(meta));
        };
    }

    /** The viewer's {@code Range} resolved against an object, unless its {@code If-Range} no longer matches it. */
    private static ByteRange.Resolution resolveRange(ViewerRange viewerRange, S3Object obj) {
        String rangeHeader = ByteRange.rangeApplies(viewerRange.ifRange(), obj.getETag(), obj.getLastModified())
                ? viewerRange.range() : null;
        return ByteRange.resolve(rangeHeader, obj.getSize());
    }

    private static OriginResponse rangeNotSatisfiable(long size) {
        return OriginResponse.error(416, ByteRange.NOT_SATISFIABLE_MESSAGE)
                .withHeaders(Map.of("Content-Range", List.of(ByteRange.unsatisfiedContentRange(size))));
    }

    private static void closeUnsent(S3Service.ObjectRead read) {
        try {
            read.close();
        } catch (IOException e) {
            LOG.debugv("Could not close an unsent S3 object: {0}", e.getMessage());
        }
    }

    private void authorizeS3OriginRead(
            Distribution distribution,
            Origin origin,
            String bucket,
            String key,
            String viewerAuthorization) {
        String oacId = origin.getOriginAccessControlId();
        if (oacId != null && !oacId.isBlank()) {
            OriginAccessControl oac = service.getOriginAccessControl(oacId);
            String signingBehavior = oac.getSigningBehavior();
            boolean viewerSigned = viewerAuthorization != null && !viewerAuthorization.isBlank();
            boolean cloudFrontSigns = "always".equalsIgnoreCase(signingBehavior)
                    || ("no-override".equalsIgnoreCase(signingBehavior) && !viewerSigned);
            if (cloudFrontSigns) {
                s3Service.authorizeCloudFrontOacGetObject(
                        bucket, key, distribution.getArn());
                return;
            }
            if ("no-override".equalsIgnoreCase(signingBehavior) && viewerSigned) {
                // A viewer signing with temporary credentials sends the session token beside its signature.
                s3Service.authorizeCloudFrontViewerGetObject(bucket, key, viewerAuthorization,
                        currentVertxRequest.getCurrent().request().getHeader("X-Amz-Security-Token"));
                authorizeViewerIdentity(bucket, key, viewerAuthorization);
                return;
            }
            s3Service.authorizeAnonymousGetObject(bucket, key);
            return;
        }

        String oaiId = originAccessIdentityId(origin);
        if (oaiId != null) {
            CloudFrontOriginAccessIdentity oai = service.getCloudFrontOriginAccessIdentity(oaiId);
            s3Service.authorizeCloudFrontOaiGetObject(
                    bucket, key, oaiId, oai.getS3CanonicalUserId());
            return;
        }
        s3Service.authorizeAnonymousGetObject(bucket, key);
    }

    /**
     * Under IAM enforcement, a viewer signature CloudFront forwards to an S3 origin also stands for its principal's
     * identity policies, as S3 evaluates it on AWS: the read's action, and for a key that does not exist, the one the
     * S3 API reference says tells it apart ({@link IamAuthorizedActions#missingObject}), as S3 answers a signed read of
     * a missing key. Both come from the generated table. {@code IamEnforcementFilter} maps no action to the
     * viewer's request itself, since CloudFront evaluates no viewer signature. The read reaches S3 from CloudFront, not
     * over the viewer's connection, so the viewer's address and transport are not its own. S3's bucket policy is
     * checked by {@link S3Service#authorizeCloudFrontViewerGetObject}.
     */
    private void authorizeViewerIdentity(String bucket, String key, String viewerAuthorization) {
        if (!iamEnforcementFilter.enforces()) {
            return;
        }
        String partition = s3Service.bucketPartition(bucket);
        try {
            iamEnforcementFilter.authorizeForwardedEntryResource(viewerAuthorization,
                    IamAuthorizedActions.actionFor("s3", "GetObject"), S3ResourceArns.object(partition, bucket, key));
            Optional<String> listing = IamAuthorizedActions.missingObject("s3", "GetObject");
            if (listing.isPresent() && s3Service.currentObjectMissing(bucket, key)) {
                iamEnforcementFilter.authorizeForwardedEntryResource(viewerAuthorization, listing.get(),
                        S3ResourceArns.bucket(partition, bucket));
            }
        } catch (AwsException e) {
            if ("AccessDenied".equals(e.getErrorCode())) {
                throw new AwsException("AccessDenied", "Access Denied", 403);
            }
            throw e;
        }
    }

    private OriginResponse fetchS3Preflight(Origin origin, String viewerOrigin,
                                            String requestMethod, String requestHeaders) {
        String bucket = CloudFrontRequestRouter.bucketFromS3Domain(origin.getDomainName());
        if (bucket == null) {
            return OriginResponse.error(502, "Could not determine S3 bucket for origin.");
        }
        String configuredOrigin = originCustomHeader(origin, "Origin");
        String originHeader = configuredOrigin == null || configuredOrigin.isBlank()
                ? viewerOrigin
                : configuredOrigin;
        if (originHeader == null || originHeader.isBlank()
                || requestMethod == null || requestMethod.isBlank()) {
            return OriginResponse.error(403, "This CORS request is not allowed.");
        }
        List<String> requestedHeaders = splitHeaderValues(requestHeaders);
        return s3Service.evaluateCors(bucket, originHeader, requestMethod, requestedHeaders)
                .map(cors -> {
                    Map<String, List<String>> headers = new LinkedHashMap<>();
                    boolean wildcardOrigin = "*".equals(cors.allowedOrigin());
                    putHeader(headers, "Access-Control-Allow-Origin", cors.allowedOrigin());
                    putHeader(headers, "Access-Control-Allow-Methods",
                            String.join(", ", cors.allowedMethods()));
                    if (!wildcardOrigin) {
                        putHeader(headers, "Access-Control-Allow-Credentials", "true");
                    }
                    if (cors.maxAgeSeconds() > 0) {
                        putHeader(headers, "Access-Control-Max-Age",
                                Integer.toString(cors.maxAgeSeconds()));
                    }
                    if (cors.allowHeaders() != null) {
                        putHeader(headers, "Access-Control-Allow-Headers", cors.allowHeaders());
                    }
                    if (!cors.exposeHeaders().isEmpty()) {
                        putHeader(headers, "Access-Control-Expose-Headers",
                                String.join(", ", cors.exposeHeaders()));
                    }
                    if (!wildcardOrigin) {
                        mergeVary(
                                headers,
                                List.of(
                                        "Origin",
                                        "Access-Control-Request-Headers",
                                        "Access-Control-Request-Method"));
                    }
                    return new OriginResponse(200, null, new byte[0], 0, headers);
                })
                .orElseGet(() -> OriginResponse.error(403,
                        "This CORS request is not allowed."));
    }

    /**
     * Fetches from a custom (non-S3) origin. {@code forwardUri} already includes the origin path;
     * {@code originRequest} carries the forwarded query and headers.
     */
    private OriginResponse fetchFromCustomOrigin(Distribution distribution, Origin origin, String forwardUri,
                                                 CloudFrontOriginRequestBuilder.OriginRequest originRequest,
                                                 String viewerScheme, String method, ViewerBody viewerBody) {
        return fetchFromOrigin(origin, originRequest, method, viewerBody,
                local -> customOriginTarget(distribution, origin, forwardUri, originRequest, viewerScheme, local));
    }

    /**
     * Sends the origin request to the target {@code targets} picks for the address the viewer reached
     * Floci at, and answers a failure to reach it as CloudFront does.
     */
    private OriginResponse fetchFromOrigin(Origin origin, CloudFrontOriginRequestBuilder.OriginRequest originRequest,
                                           String method, ViewerBody viewerBody,
                                           Function<SocketAddress, CustomOriginTarget> targets) {
        boolean includeBody = !"HEAD".equals(method);
        try {
            CustomOriginTarget target = targets.apply(currentVertxRequest.getCurrent().request().localAddress());
            if (target.refusal() != null) {
                return target.refusal();
            }
            HttpRequest.Builder rb = HttpRequest.newBuilder()
                    .uri(target.uri());
            rb.method(method, HttpRequest.BodyPublishers.noBody());
            // Both bodies are streamed, so neither has to fit in memory: the viewer's goes out with its
            // own Content-Length, or chunked as it came, and the origin's comes back as it arrives.
            ViewerBody requestBody = originRequestBody(method, viewerBody);
            CloudFrontOriginHttpClient.OpenResponse resp = target.client().open(
                    rb.build(), originRequest.headers(),
                    target.originHeaders(), requestBody != null ? requestBody.stream() : null,
                    requestBody != null ? requestBody.length() : -1, originTimeouts(origin));
            String ct = resp.headers().firstValue("content-type").orElse(DEFAULT_CONTENT_TYPE);
            long contentLength = resp.contentLength();
            if (!includeBody) {
                resp.body().close();
                return new OriginResponse(resp.statusCode(), ct, null, contentLength, resp.headers().map());
            }
            return new OriginResponse(resp.statusCode(), ct, null, resp.body(), contentLength, resp.headers().map());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warnv("CloudFront custom origin fetch was interrupted for host {0}",
                    safeOriginName(origin));
            return OriginResponse.error(502, "Bad Gateway.");
        } catch (CloudFrontOriginTimeoutException e) {
            LOG.warnv("CloudFront custom origin timed out for host {0}", safeOriginName(origin));
            return OriginResponse.error(504, ORIGIN_TIMEOUT_MESSAGE);
        } catch (CloudFrontOriginHttpClient.BlockedOriginHostException e) {
            LOG.warnv("CloudFront custom origin host {0} resolves to a private or reserved address;"
                    + " list it in floci.services.cloudfront.allowed-private-origin-hosts to allow it",
                    safeOriginName(origin));
            return OriginResponse.error(502, "Bad Gateway.");
        } catch (Exception e) {
            // Do not log the target URI: forwarded query strings can contain credentials or tokens.
            LOG.warnv("CloudFront custom origin fetch failed for host {0}: {1}",
                    safeOriginName(origin), e.getClass().getSimpleName());
            return OriginResponse.error(502, "Bad Gateway.");
        }
    }

    /**
     * Where a request to a custom origin goes: its URI, the client that reaches it, and the origin
     * headers that replace every same-named forwarded header. A non-null {@code refusal} is the
     * answer the viewer gets instead, as the origin cannot be asked.
     */
    private record CustomOriginTarget(URI uri, CloudFrontOriginHttpClient client,
                                      Map<String, String> originHeaders, OriginResponse refusal) {

        static CustomOriginTarget refused(OriginResponse refusal) {
            return new CustomOriginTarget(null, null, Map.of(), refusal);
        }
    }

    private CustomOriginTarget customOriginTarget(Distribution distribution, Origin origin, String forwardUri,
                                                  CloudFrontOriginRequestBuilder.OriginRequest originRequest,
                                                  String viewerScheme, SocketAddress localAddress) {
        // Floci serves its own Web Function and execute-api endpoints, whatever port and protocol the origin names.
        String webEndpoint = webFunctionEndpoint(origin);
        String executeApiHost = webEndpoint == null ? executeApiHost(origin) : null;
        String selfHost = webEndpoint == null && executeApiHost == null ? selfHost(origin, viewerScheme) : null;
        boolean inProcess = webEndpoint != null || executeApiHost != null || selfHost != null;
        if (inProcess && originRequest.headers().stream()
                .anyMatch(header -> "Host".equalsIgnoreCase(header.name()))) {
            // CloudFront checks the endpoint's certificate against the forwarded viewer Host, which it never
            // names, and a self origin would route the distribution's own Host back to the distribution.
            LOG.debugv("CloudFront forwards the viewer Host to in-process origin {0}", origin.getId());
            return CustomOriginTarget.refused(OriginResponse.error(502, "Bad Gateway."));
        }
        // Dot segments would be resolved after the host filter's check and escape the API's stage.
        String originPath = executeApiHost != null ? CloudFrontRequestRouter.normalizePath(rawPath(forwardUri))
                : selfHost != null ? selfOriginPath(origin, rawPath(forwardUri)) : forwardUri;
        if (executeApiHost != null && !executeApiHostFilter.routes(executeApiHost, originPath)) {
            byte[] notFound = ApiGatewayExecuteApiHostFilter.NOT_FOUND_BODY.getBytes(StandardCharsets.UTF_8);
            return CustomOriginTarget.refused(
                    new OriginResponse(404, MediaType.APPLICATION_JSON, notFound, notFound.length, Map.of()));
        }
        URI target = inProcess
                ? flociListenerUri(localAddress, originPath, originRequest.rawQuery())
                : buildCustomOriginUri(origin, viewerScheme, forwardUri, originRequest.rawQuery());
        Map<String, String> originHeaders = originCustomHeaders(origin);
        if (executeApiHost != null) {
            originHeaders.put("Host", executeApiHost);
        }
        if (selfHost != null) {
            originHeaders.put("Host", selfHost);
        }
        if (webEndpoint != null) {
            originHeaders.put("Host", webEndpoint);
            if (alwaysAmzAuth(origin)) {
                originHeaders.putAll(lambdaWebIamAuth.cloudFrontSignature(distribution.getArn()));
            }
        }
        return new CustomOriginTarget(target, inProcess ? flociClient : httpClient, originHeaders, null);
    }

    /**
     * Origin custom headers: CloudFront adds these to every request it forwards to the origin
     * (overriding any same-named viewer header), which is how a distribution restricts an origin
     * to CloudFront-only traffic via a shared secret header.
     */
    private static Map<String, String> originCustomHeaders(Origin origin) {
        Map<String, String> originHeaders = new LinkedHashMap<>();
        List<Map<String, String>> customHeaders = origin.getCustomHeaders();
        if (customHeaders != null) {
            for (Map<String, String> header : customHeaders) {
                String name = header.get("HeaderName");
                String value = header.get("HeaderValue");
                if (name != null && value != null) {
                    originHeaders.put(name, value);
                }
            }
        }
        return originHeaders;
    }

    /**
     * Where a presigned request to an S3 origin goes: Floci's own listener, under the origin's domain
     * name as {@code Host}, which is the host S3 verifies the presigned signature against. A forwarded
     * viewer {@code Host} would route the request back to the distribution, so it is refused.
     */
    private CustomOriginTarget s3PresignedTarget(Origin origin, String forwardPath,
                                             CloudFrontOriginRequestBuilder.OriginRequest originRequest,
                                             SocketAddress localAddress) {
        if (originRequest.headers().stream().anyMatch(header -> "Host".equalsIgnoreCase(header.name()))) {
            LOG.debugv("CloudFront forwards the viewer Host to S3 origin {0}", origin.getId());
            return CustomOriginTarget.refused(OriginResponse.error(502, "Bad Gateway."));
        }
        String host = origin.getDomainName() == null ? "" : origin.getDomainName().trim();
        if (!isS3RestEndpoint(host)) {
            // Only an S3 REST endpoint names the bucket in its host; any other host would route the
            // request somewhere other than the origin's bucket on Floci's listener.
            LOG.debugv("S3 origin {0} has no S3 REST endpoint to send a presigned request to", origin.getId());
            return CustomOriginTarget.refused(OriginResponse.error(502, "Bad Gateway."));
        }
        Map<String, String> originHeaders = originCustomHeaders(origin);
        // The relay's own headers replace any of the same name, whatever its case, from the origin's custom
        // headers; sent even when empty, they also replace a viewer's, since a forwarded header of a name the
        // origin headers carry is dropped.
        originHeaders.keySet().removeIf(name -> name.equalsIgnoreCase(S3PresignRelay.HEADER)
                || name.equalsIgnoreCase(S3PresignRelay.VIEWER_PORT_HEADER));
        originHeaders.put("Host", host);
        originHeaders.put(S3PresignRelay.HEADER, presignRelay.token());
        Integer viewerPort = viewerPort();
        originHeaders.put(S3PresignRelay.VIEWER_PORT_HEADER, viewerPort == null ? "" : viewerPort.toString());
        return new CustomOriginTarget(flociListenerUri(localAddress, forwardPath, originRequest.rawQuery()),
                flociClient, originHeaders, null);
    }

    /**
     * The port the viewer sent the request to, from its {@code Host}, or null when it names none. A client reaching
     * Floci through a mapped port signs a presigned URL for Floci's host with that port, not the listener's.
     */
    private Integer viewerPort() {
        if (currentVertxRequest == null || currentVertxRequest.getCurrent() == null) {
            return null;
        }
        String host = RequestHost.of(currentVertxRequest.getCurrent().request());
        int colon = host == null ? -1 : host.lastIndexOf(':');
        if (colon < 0 || host.endsWith("]")) {
            return null;
        }
        try {
            int port = Integer.parseInt(host.substring(colon + 1));
            return port > 0 && port <= 65535 ? port : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Whether {@code host} is a virtual-hosted S3 REST endpoint ({@code bucket.s3.region.amazonaws.com},
     * {@code bucket.s3.amazonaws.com}): the host S3 reads the bucket from and verifies a presign against.
     * A website endpoint, a bare bucket name and any other host are not.
     */
    private static boolean isS3RestEndpoint(String host) {
        String bucket = CloudFrontRequestRouter.bucketFromS3Domain(host);
        // Judge the endpoint after the bucket, not the whole host: a bucket's own name may contain
        // ".s3-website" (assets.s3-website-images.s3.us-east-2.amazonaws.com is a REST endpoint).
        return bucket != null && !bucket.isEmpty() && !bucket.equals(host)
                && !host.substring(bucket.length() + 1).toLowerCase(Locale.ROOT).startsWith("s3-website");
    }

    /**
     * The SigV4 presigned-URL parameters a raw query string carries, by decoded name, each with its raw
     * value (blank when the parameter has none).
     */
    private static Map<String, String> presignParameters(String rawQuery) {
        Map<String, String> found = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return found;
        }
        for (String pair : rawQuery.split("&", -1)) {
            int eq = pair.indexOf('=');
            String name = decodeQueryName(eq >= 0 ? pair.substring(0, eq) : pair);
            if (name != null && SigV4SignedRequest.PRESIGN_PARAMETERS.contains(name)) {
                found.putIfAbsent(name, eq >= 0 ? pair.substring(eq + 1) : "");
            }
        }
        return found;
    }

    /**
     * A custom origin a viewer's WebSocket handshake is tunneled to: the URI and the address it
     * resolved to, the headers the origin request carries before the upgrade fields, and the origin's
     * connection, response and response completion timeouts for the handshake.
     */
    record WebSocketOrigin(URI uri, InetAddress address,
                           List<CloudFrontOriginRequestBuilder.Header> headers,
                           Duration connectTimeout, Duration responseTimeout,
                           Duration responseCompletionTimeout) {
    }

    /**
     * Resolves the origin of a viewer's WebSocket handshake as {@link #serve} resolves an ordinary GET:
     * the same distribution, allowed methods, signed-request check, cache behavior, origin request
     * policy and origin custom headers. It is null when the handshake is to be answered as an ordinary
     * GET instead, which gives the viewer the answer CloudFront gives: an unknown or disabled
     * distribution, a refused method or signature, an S3 origin, or a custom origin that cannot be
     * asked. Reads the request's headers only, so it can run off the event loop.
     */
    WebSocketOrigin webSocketOrigin(HttpServerRequest request) {
        try {
            Distribution dist = service.findByHost(RequestHost.of(request));
            DistributionConfig config = dist != null ? dist.getConfig() : null;
            if (config == null || !config.isEnabled()) {
                return null;
            }
            String rawViewerPath = rawViewerPath(request.uri());
            String normalized = CloudFrontRequestRouter.normalizePath(decodedViewerPath(rawViewerPath));
            if (!CloudFrontRequestRouter.matchAllowedMethods(config, normalized).contains("GET")) {
                return null;
            }
            List<String> trustedKeyGroups = CloudFrontRequestRouter.trustedKeyGroupsFor(config, normalized);
            if (!trustedKeyGroups.isEmpty()
                    && !verifySignedRequest(dist, request, rawViewerPath, trustedKeyGroups).allowed()) {
                return null;
            }
            Origin origin = CloudFrontRequestRouter.findOrigin(config,
                    CloudFrontRequestRouter.matchTargetOriginId(config, normalized));
            if (origin == null || CloudFrontRequestRouter.isS3Origin(origin)) {
                return null;
            }
            String viewerScheme = request.scheme();
            String forwardUri = CloudFrontRequestRouter.resolveForwardUri(
                    origin.getOriginPath(), rawViewerPath, config.getDefaultRootObject());
            CloudFrontOriginRequestBuilder.OriginRequest originRequest =
                    CloudFrontOriginRequestBuilder.build(viewerRequest(request, "GET", viewerScheme),
                            forwarding(config, normalized), dist.getDomainName());
            CustomOriginTarget target = customOriginTarget(dist, origin, forwardUri, originRequest,
                    viewerScheme, request.localAddress());
            if (target.refusal() != null) {
                return null;
            }
            InetAddress address = target.client().resolve(target.uri().getHost());
            CloudFrontOriginHttpClient.OriginTimeouts timeouts = originTimeouts(origin);
            return new WebSocketOrigin(target.uri(), address,
                    CloudFrontOriginHttpClient.originRequestHeaders(originRequest.headers(), target.originHeaders()),
                    timeouts.connectTimeout(), timeouts.responseTimeout(), timeouts.responseCompletionTimeout());
        } catch (IOException | RuntimeException e) {
            // The ordinary GET meets the same failure and answers it as CloudFront does.
            LOG.debugv("CloudFront answers a WebSocket handshake as a GET: {0}", e.getClass().getSimpleName());
            return null;
        }
    }

    /** Whether the origin's access control is always-amz-auth, the one a Web Function origin is signed under. */
    private boolean alwaysAmzAuth(Origin origin) {
        String oacId = origin.getOriginAccessControlId();
        return oacId != null && !oacId.isBlank()
                && "always-amz-auth".equals(service.getOriginAccessControl(oacId).getSigningBehavior());
    }

    private String webFunctionEndpoint(Origin origin) {
        try {
            return lambdaWebService.endpointDomain(normalizeOriginHost(origin.getDomainName())).orElse(null);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The origin's host when it names this Floci: its hostname, {@code localhost} or a loopback
     * address, on the port Floci listens on for the protocol the request would use. Such an origin,
     * typically a path-style S3 bucket, is served in-process, so the private-address guard that
     * protects the other custom origins does not refuse it.
     */
    private String selfHost(Origin origin, String viewerScheme) {
        String host;
        try {
            host = normalizeOriginHost(origin.getDomainName());
        } catch (IllegalArgumentException ignored) {
            // An invalid domain cannot name Floci; the normal origin fetch rejects it.
            return null;
        }
        boolean flociHost = host.equalsIgnoreCase(flociHostname) || host.equalsIgnoreCase("localhost")
                || host.equals("127.0.0.1") || host.equals("::1");
        if (!flociHost) {
            return null;
        }
        int port = buildCustomOriginUri(origin, viewerScheme, "/", null).getPort();
        return port == flociPort || port == httpServer.getPort() || tlsProxyServer.reservesPort(port)
                ? origin.getDomainName().trim() : null;
    }

    /**
     * The path a self origin is asked for. CloudFront sends the viewer's path to the origin as it
     * came, but Floci's listener resolves dot segments, so they would climb out of the bucket the
     * origin path names. Resolving them within the viewer's part first keeps the request inside it.
     */
    private static String selfOriginPath(Origin origin, String forwardPath) {
        String prefix = CloudFrontRequestRouter.joinPath(origin.getOriginPath(), "");
        prefix = prefix.substring(0, prefix.length() - 1);
        String viewerPath = forwardPath.substring(prefix.length());
        return CloudFrontRequestRouter.normalizePath(prefix + CloudFrontRequestRouter.normalizePath(viewerPath));
    }

    /**
     * The origin's host when it is an execute-api endpoint of an HTTP or REST API that exists in this
     * Floci, which the execute-api host filter then routes, and null otherwise.
     */
    private String executeApiHost(Origin origin) {
        String host;
        try {
            host = normalizeOriginHost(origin.getDomainName());
        } catch (IllegalArgumentException ignored) {
            // An invalid domain cannot name a local API; the normal origin fetch rejects it.
            return null;
        }
        String apiId = ApiGatewayExecuteApiHostFilter.extractApiId(host, flociHostname);
        if (apiId == null) {
            return null;
        }
        try {
            boolean exists = apiGatewayV2Service.findApiOwner(apiId).isPresent()
                    || apiGatewayService.findRestApiOwner(apiId).isPresent();
            return exists ? host : null;
        } catch (AwsException e) {
            LOG.debugv("CloudFront execute-api origin id is ambiguous: {0}", apiId);
            return null;
        }
    }

    private static String rawPath(String forwardUri) {
        int query = forwardUri.indexOf('?');
        return query < 0 ? forwardUri : forwardUri.substring(0, query);
    }

    /**
     * The plain HTTP port at the address the viewer reached Floci at, which also serves the Web
     * Function endpoints. A viewer over TLS reached the HTTPS port instead.
     */
    private URI flociListenerUri(SocketAddress local, String forwardUri, String rawQuery) {
        String host = local.hostAddress().indexOf(':') >= 0 ? "[" + local.hostAddress() + "]" : local.hostAddress();
        return buildCustomOriginUri("http", host, httpServer.getPort(), forwardUri, rawQuery);
    }

    /**
     * The origin's connection settings for one request: {@code Origin.ConnectionTimeout},
     * {@code CustomOriginConfig.OriginReadTimeout}, {@code CustomOriginConfig.OriginKeepaliveTimeout},
     * {@code Origin.ConnectionAttempts} and {@code Origin.ResponseCompletionTimeout}. A value
     * outside the range AWS accepts falls back to the AWS default, since the model can be built
     * programmatically or loaded from persisted state without the API validation.
     */
    private static CloudFrontOriginHttpClient.OriginTimeouts originTimeouts(Origin origin) {
        int connectSeconds = clampToDefault(origin.getConnectionTimeout(),
                CloudFrontOriginTimeouts.MIN_CONNECTION_TIMEOUT_SECONDS,
                CloudFrontOriginTimeouts.MAX_CONNECTION_TIMEOUT_SECONDS,
                CloudFrontOriginTimeouts.DEFAULT_CONNECTION_TIMEOUT_SECONDS);
        int readSeconds = clampToDefault(
                intOrDefault(origin.getCustomOriginConfig(), "OriginReadTimeout",
                        CloudFrontOriginTimeouts.DEFAULT_ORIGIN_READ_TIMEOUT_SECONDS),
                CloudFrontOriginTimeouts.MIN_ORIGIN_READ_TIMEOUT_SECONDS,
                CloudFrontOriginTimeouts.MAX_ORIGIN_READ_TIMEOUT_SECONDS,
                CloudFrontOriginTimeouts.DEFAULT_ORIGIN_READ_TIMEOUT_SECONDS);
        int attempts = clampToDefault(origin.getConnectionAttempts(),
                CloudFrontOriginTimeouts.MIN_CONNECTION_ATTEMPTS,
                CloudFrontOriginTimeouts.MAX_CONNECTION_ATTEMPTS,
                CloudFrontOriginTimeouts.DEFAULT_CONNECTION_ATTEMPTS);
        int keepAliveSeconds = clampToDefault(
                intOrDefault(origin.getCustomOriginConfig(), "OriginKeepaliveTimeout",
                        CloudFrontOriginTimeouts.DEFAULT_ORIGIN_KEEPALIVE_TIMEOUT_SECONDS),
                CloudFrontOriginTimeouts.MIN_ORIGIN_KEEPALIVE_TIMEOUT_SECONDS,
                CloudFrontOriginTimeouts.MAX_ORIGIN_KEEPALIVE_TIMEOUT_SECONDS,
                CloudFrontOriginTimeouts.DEFAULT_ORIGIN_KEEPALIVE_TIMEOUT_SECONDS);
        Integer completionSeconds = origin.getResponseCompletionTimeout();
        Duration completionTimeout = (completionSeconds == null || completionSeconds <= 0)
                ? CloudFrontOriginTimeouts.DEFAULT_RESPONSE_COMPLETION_TIMEOUT
                : Duration.ofSeconds(completionSeconds);
        return new CloudFrontOriginHttpClient.OriginTimeouts(
                Duration.ofSeconds(connectSeconds), Duration.ofSeconds(readSeconds), attempts,
                completionTimeout, Duration.ofSeconds(keepAliveSeconds));
    }

    private static int clampToDefault(int value, int min, int max, int fallback) {
        return value < min || value > max ? fallback : value;
    }

    /**
     * The body CloudFront sends to the origin: POST, PUT and PATCH always carry one (possibly empty, so
     * the origin still sees {@code Content-Length: 0}); DELETE carries one only when the viewer sent it.
     */
    private static ViewerBody originRequestBody(String method, ViewerBody viewerBody) {
        if (viewerBody == null || !BODY_METHODS.contains(method)) {
            return null;
        }
        if ("DELETE".equals(method) && viewerBody.length() == 0) {
            return null;
        }
        return viewerBody;
    }

    /** A viewer request body, read as it is forwarded, and its length, {@code -1} when it comes chunked. */
    record ViewerBody(InputStream stream, long length) {
    }

    /** The viewer's {@code Range} and the {@code If-Range} that qualifies it, either one possibly absent. */
    private record ViewerRange(String range, String ifRange) {
        static final ViewerRange NONE = new ViewerRange(null, null);
    }

    private static String originAccessIdentityId(Origin origin) {
        Map<String, String> config = origin.getS3OriginConfig();
        String value = config != null ? config.get("OriginAccessIdentity") : null;
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.startsWith("/") ? value.substring(1) : value;
        String prefix = "origin-access-identity/cloudfront/";
        if (!normalized.startsWith(prefix)
                || normalized.length() == prefix.length()
                || normalized.substring(prefix.length()).contains("/")) {
            throw new AwsException(
                    "InvalidArgument", "The S3 origin access identity is invalid.", 400);
        }
        return normalized.substring(prefix.length());
    }

    static URI buildCustomOriginUri(String protocol, String domainName, int port,
                                    String forwardUri, String rawQuery) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Custom origin port is outside the valid range");
        }
        String host = normalizeOriginHost(domainName);
        String path = forwardUri == null || forwardUri.isBlank() ? "/" : forwardUri;
        if (!path.startsWith("/") || path.indexOf('?') >= 0 || path.indexOf('#') >= 0) {
            throw new IllegalArgumentException("Custom origin path is invalid");
        }
        String authorityHost = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        return URI.create(protocol + "://" + authorityHost + ":" + port + path
                + (rawQuery == null || rawQuery.isEmpty() ? "" : "?" + rawQuery));
    }

    static URI buildCustomOriginUri(Origin origin, String viewerScheme,
                                    String forwardUri, String rawQuery) {
        Map<String, Object> config = origin.getCustomOriginConfig();
        String policy = config != null ? str(config.get("OriginProtocolPolicy")) : "";
        boolean useHttps = "https-only".equalsIgnoreCase(policy)
                || ("match-viewer".equalsIgnoreCase(policy)
                        && "https".equalsIgnoreCase(viewerScheme));
        String protocol = useHttps ? "https" : "http";
        int port = useHttps
                ? intOrDefault(config, "HTTPSPort", 443)
                : intOrDefault(config, "HTTPPort", 80);
        return buildCustomOriginUri(
                protocol, origin.getDomainName(), port, forwardUri, rawQuery);
    }

    static String rawViewerPath(String requestUri) {
        if (requestUri == null || requestUri.isBlank()) {
            return "/";
        }
        int query = requestUri.indexOf('?');
        String path = query >= 0 ? requestUri.substring(0, query) : requestUri;
        if (path.startsWith("http://") || path.startsWith("https://")) {
            path = URI.create(path).getRawPath();
        }
        if (path == null || path.isEmpty()) {
            return "/";
        }
        return path.startsWith("/") ? path : "/" + path;
    }

    static String decodedViewerPath(String rawViewerPath) {
        return URI.create("http://viewer.invalid" + rawViewerPath).getPath();
    }

    static String normalizeOriginHost(String domainName) {
        if (domainName == null || domainName.isBlank()) {
            throw new IllegalArgumentException("Custom origin domain name is empty");
        }
        URI authority = URI.create("//" + domainName.trim());
        if (authority.getRawUserInfo() != null
                || (authority.getRawPath() != null && !authority.getRawPath().isEmpty())
                || authority.getRawQuery() != null || authority.getRawFragment() != null
                || authority.getHost() == null) {
            throw new IllegalArgumentException("Custom origin domain name is not a valid authority");
        }
        return normalizeHost(authority.getHost());
    }

    static String normalizeHost(String host) {
        String normalized = NetworkExposureGuard.unbracket(host.trim());
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Custom origin host is empty");
        }
        if (normalized.indexOf(':') < 0) {
            normalized = IDN.toASCII(normalized);
        }
        return normalized.toLowerCase(Locale.ROOT);
    }

    private static String safeOriginName(Origin origin) {
        try {
            return normalizeOriginHost(origin.getDomainName());
        } catch (RuntimeException e) {
            return "<invalid>";
        }
    }

    /**
     * Applies a matching {@code CustomErrorResponse} to an origin error, per the AWS CloudFront spec.
     * Returns {@code null} when no custom handling applies, so the caller returns the original origin
     * response unchanged. Otherwise:
     *
     * <ul>
     *   <li>with no {@code ResponsePagePath}, the origin body is kept but the status is overridden by
     *       {@code ResponseCode};</li>
     *   <li>with a {@code ResponsePagePath}, the page is fetched through behavior/origin routing and,
     *       on success, returned with {@code ResponseCode} (the single-page-app 403/404 -&gt; 200
     *       {@code /index.html} fallback);</li>
     *   <li>if the custom error page is itself unavailable, CloudFront returns the status code it
     *       received from the origin that holds the error pages — not the original status — and does
     *       not recurse (no loop).</li>
     * </ul>
     */
    private Response applyCustomError(
            Distribution distribution,
            OriginResponse origin,
            String viewerScheme,
            String viewerAuthorization,
            boolean includeBody,
            ResponseHeadersPolicyConfigCodec.Directives directives,
            ViewerResponseStep viewerResponse) {
        DistributionConfig config = distribution.getConfig();
        Map<String, Object> cer = matchCustomError(config, origin.status());
        if (cer == null) {
            return null;
        }
        int responseCode = parseIntOr(cer.get("ResponseCode"), origin.status());
        String pagePath = str(cer.get("ResponsePagePath"));
        if (pagePath.isBlank()) {
            // ResponseCode override with no custom page: keep the origin body, change the status.
            return toResponse(origin.withStatus(responseCode), includeBody, directives, viewerResponse);
        }

        String errNormalized = CloudFrontRequestRouter.normalizePath(pagePath);
        String errOriginId = CloudFrontRequestRouter.matchTargetOriginId(config, errNormalized);
        Origin errOrigin = CloudFrontRequestRouter.findOrigin(config, errOriginId);
        if (errOrigin == null) {
            return null;
        }

        // The custom error page replaces the origin's error response, which is not sent.
        origin.closeStream();
        OriginResponse page;
        if (CloudFrontRequestRouter.isS3Origin(errOrigin)) {
            String key = CloudFrontRequestRouter.resolveOriginKey(errOrigin.getOriginPath(), errNormalized, null);
            // The viewer's Range is for the object it asked for, not for the page served instead.
            page = fetchFromS3(
                    distribution, errOrigin, key, viewerAuthorization, includeBody, ViewerRange.NONE);
        } else {
            String forwardUri = CloudFrontRequestRouter.resolveForwardUri(errOrigin.getOriginPath(), errNormalized, null);
            page = fetchFromCustomOrigin(
                    distribution, errOrigin, forwardUri, CloudFrontOriginRequestBuilder.OriginRequest.empty(),
                    viewerScheme, includeBody ? "GET" : "HEAD", null);
        }
        if (page.status() >= 400) {
            // Custom error page unavailable → return the status received from the error-page origin
            // (AWS behavior), without recursively applying custom error handling.
            return toResponse(page, includeBody, directives, viewerResponse);
        }
        return toResponse(page.withStatus(responseCode), includeBody, directives, viewerResponse);
    }

    private Map<String, Object> matchCustomError(DistributionConfig config, int status) {
        List<Map<String, Object>> list = config.getCustomErrorResponses();
        if (list == null) {
            return null;
        }
        for (Map<String, Object> cer : list) {
            if (parseIntOr(cer.get("ErrorCode"), -1) == status) {
                return cer;
            }
        }
        return null;
    }

    private Response toResponse(OriginResponse origin, boolean includeBody,
                                ResponseHeadersPolicyConfigCodec.Directives directives) {
        return toResponse(origin, includeBody, directives, null);
    }

    private Response toResponse(OriginResponse origin, boolean includeBody,
                                ResponseHeadersPolicyConfigCodec.Directives directives,
                                ViewerResponseStep viewerResponse) {
        try {
            HeaderCollection collected = collectResponseHeaders(origin, includeBody);
            applyResponseHeadersPolicy(collected.headers(), directives, collected.forbiddenPolicyHeaders());
            int status = origin.status();
            Map<String, HeaderValues> headers = collected.headers();
            byte[] replacementBody = null;
            if (viewerResponse != null) {
                Map<String, List<String>> current = new LinkedHashMap<>();
                headers.values().forEach(header -> current.put(header.name(), header.values()));
                CloudFrontFunctionInvoker.ViewerResponse edited = viewerResponse.apply(status, current);
                if (edited.error() != null) {
                    origin.closeStream();
                    return toResponse(generatedResponse(edited.error()), includeBody, null);
                }
                status = edited.status();
                headers = viewerResponseHeaders(edited.headers(), headers);
                if (edited.body() != null) {
                    replacementBody = edited.body();
                    headers.put("content-length", new HeaderValues("Content-Length",
                            new ArrayList<>(List.of(Integer.toString(replacementBody.length)))));
                }
            }
            Response.ResponseBuilder rb = Response.status(status);
            for (HeaderValues header : headers.values()) {
                if ("date".equalsIgnoreCase(header.name())) {
                    currentVertxRequest.getCurrent().response()
                            .putHeader(header.name(), header.values());
                } else {
                    header.values().forEach(value -> rb.header(header.name(), value));
                }
            }
            if (replacementBody != null) {
                origin.closeStream();
                if (includeBody) {
                    rb.entity(replacementBody);
                }
            } else if (includeBody && origin.stream() != null) {
                // A disconnected viewer can skip StreamingOutput entirely, so its finally block
                // alone cannot release the origin connection.
                CurrentRequestManager.get().registerCompletionCallback(ignored -> origin.closeStream());
                InputStream body = origin.stream();
                StreamingOutput entity = output -> {
                    try (InputStream in = body) {
                        streamToViewer(in, output);
                    }
                };
                rb.entity(entity);
            } else {
                if (origin.stream() != null) {
                    // A body that will not be sent, as for a HEAD, still holds its source open.
                    origin.closeStream();
                }
                if (includeBody && origin.body() != null) {
                    rb.entity(origin.body());
                }
            }
            return rb.build();
        } catch (RuntimeException e) {
            origin.closeStream();
            throw e;
        }
    }

    /**
     * Copies the origin's body to the viewer, flushing every chunk, so the viewer's response
     * starts before the body is over, as CloudFront's does. A response the origin never completes
     * ends with the bytes that did arrive and a closed connection, the way CloudFront ends it,
     * instead of an error page that hides what the viewer already received.
     */
    private static void streamToViewer(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) >= 0) {
            out.write(buffer, 0, read);
            out.flush();
        }
    }

    /**
     * Collects the origin's end-to-end response headers case-insensitively while preserving every
     * value (notably multiple {@code Set-Cookie} fields). Hop-by-hop fields and every field named by
     * the origin's {@code Connection} header stay out of the viewer response.
     */
    private static HeaderCollection collectResponseHeaders(OriginResponse origin, boolean includeBody) {
        Set<String> excludedOriginHeaders = new HashSet<>(NON_FORWARDED_RESPONSE_HEADERS);
        Set<String> forbiddenPolicyHeaders = new HashSet<>(FORBIDDEN_POLICY_RESPONSE_HEADERS);
        origin.headers().forEach((name, values) -> {
            if ("connection".equalsIgnoreCase(name)) {
                values.forEach(value -> {
                    for (String token : value.split(",")) {
                        String normalized = normalizeHeaderName(token);
                        if (!normalized.isEmpty()) {
                            excludedOriginHeaders.add(normalized);
                        }
                    }
                });
            }
        });

        Map<String, HeaderValues> headers = new LinkedHashMap<>();
        origin.headers().forEach((name, values) -> {
            String normalized = normalizeHeaderName(name);
            if (!normalized.isEmpty() && !excludedOriginHeaders.contains(normalized)) {
                HeaderValues existing = headers.computeIfAbsent(normalized,
                        ignored -> new HeaderValues(name, new ArrayList<>()));
                existing.values().addAll(values);
            }
        });
        if (origin.contentType() != null) {
            setHeader(headers, "Content-Type", origin.contentType());
        }
        // A byte body sets its own length; a HEAD response and a streamed body need it stated.
        if ((!includeBody || origin.stream() != null) && origin.contentLength() >= 0) {
            setHeader(headers, "Content-Length", Long.toString(origin.contentLength()));
        }
        return new HeaderCollection(headers, forbiddenPolicyHeaders);
    }

    /** Applies removals first, then policy additions with their origin-override semantics. */
    private static void applyResponseHeadersPolicy(
            Map<String, HeaderValues> headers,
            ResponseHeadersPolicyConfigCodec.Directives directives,
            Set<String> forbiddenPolicyHeaders) {
        if (directives == null) {
            return;
        }
        boolean replaceServer = false;
        boolean replaceDate = false;
        for (String name : directives.remove()) {
            String normalized = normalizeHeaderName(name);
            if (ResponseHeadersPolicyValidator.isForbiddenRemoval(normalized)) {
                continue;
            }
            headers.remove(normalized);
            replaceServer |= "server".equals(normalized);
            replaceDate |= "date".equals(normalized);
        }
        boolean hasOriginCorsHeader = headers.keySet().stream()
                .anyMatch(CloudFrontServingController::isCorsHeader);
        for (ResponseHeadersPolicyConfigCodec.PolicyHeader header : directives.add()) {
            String normalized = normalizeHeaderName(header.name());
            if (normalized.isEmpty() || forbiddenPolicyHeaders.contains(normalized)) {
                continue;
            }
            // OriginOverride=false is group-wide for CORS: if the origin supplied any CORS header,
            // CloudFront keeps the origin's CORS response and adds none of the policy's CORS fields.
            if (header.cors() && !header.override() && hasOriginCorsHeader) {
                continue;
            }
            if (header.override() || !headers.containsKey(normalized)) {
                setHeader(headers, header.name(), header.value());
            }
        }
        if (directives.serverTiming()) {
            mergeServerTiming(headers);
        }
        if (replaceServer && !headers.containsKey("server")) {
            setHeader(headers, "Server", "CloudFront");
        }
        if (replaceDate && !headers.containsKey("date")) {
            setHeader(headers, "Date", HTTP_DATE.format(Instant.now()));
        }
    }

    private static void mergeServerTiming(Map<String, HeaderValues> headers) {
        String cloudFrontMetrics = "cdn-cache-miss,cdn-pop;desc=\"local\"";
        HeaderValues origin = headers.get("server-timing");
        if (origin == null || origin.values().isEmpty()) {
            setHeader(headers, "Server-Timing", cloudFrontMetrics);
            return;
        }
        setHeader(headers, "Server-Timing",
                String.join(", ", origin.values()) + ", " + cloudFrontMetrics);
    }

    /** The headers a viewer-response function returned, keeping the origin's content type and length when left out. */
    private static Map<String, HeaderValues> viewerResponseHeaders(Map<String, List<String>> edited,
                                                                   Map<String, HeaderValues> original) {
        Map<String, HeaderValues> headers = new LinkedHashMap<>();
        edited.forEach((name, values) -> {
            String normalized = normalizeHeaderName(name);
            if (!normalized.isEmpty() && !NON_FORWARDED_RESPONSE_HEADERS.contains(normalized)) {
                headers.computeIfAbsent(normalized, ignored -> new HeaderValues(name, new ArrayList<>()))
                        .values().addAll(values);
            }
        });
        List<String> contentType = edited.entrySet().stream()
                .filter(entry -> "content-type".equalsIgnoreCase(entry.getKey()))
                .map(Map.Entry::getValue).findFirst().orElse(null);
        if (contentType != null && !contentType.isEmpty()) {
            headers.put("content-type", new HeaderValues("Content-Type", contentType));
        } else if (original.containsKey("content-type")) {
            headers.put("content-type", original.get("content-type"));
        }
        if (original.containsKey("content-length")) {
            headers.put("content-length", original.get("content-length"));
        }
        return headers;
    }

    /** A viewer-response function, applied to the status and headers CloudFront is about to send. */
    @FunctionalInterface
    private interface ViewerResponseStep {
        CloudFrontFunctionInvoker.ViewerResponse apply(int status, Map<String, List<String>> headers);
    }

    private static void setHeader(Map<String, HeaderValues> headers, String name, String value) {
        headers.put(normalizeHeaderName(name),
                new HeaderValues(name, new ArrayList<>(List.of(value == null ? "" : value))));
    }

    private static String normalizeHeaderName(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isCorsHeader(String name) {
        return normalizeHeaderName(name).startsWith("access-control-");
    }

    private Response textError(int status, String message) {
        return Response.status(status)
                .type(MediaType.TEXT_PLAIN)
                .entity(message == null ? "" : message)
                .build();
    }

    private static String contentType(S3Object obj) {
        return obj.getContentType() != null ? obj.getContentType() : DEFAULT_CONTENT_TYPE;
    }

    private static Map<String, List<String>> s3ObjectHeaders(S3Object object) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        putHeader(headers, "Accept-Ranges", "bytes");
        putHeader(headers, "ETag", object.getETag());
        if (object.getLastModified() != null) {
            putHeader(headers, "Last-Modified", HTTP_DATE.format(object.getLastModified()));
        }
        putHeader(headers, "Cache-Control", object.getCacheControl());
        putHeader(headers, "Content-Encoding", object.getContentEncoding());
        putHeader(headers, "Content-Disposition", object.getContentDisposition());
        putHeader(headers, "x-amz-storage-class", object.getStorageClass());
        if (object.getMetadata() != null) {
            object.getMetadata().forEach((name, value) ->
                    putHeader(headers, "x-amz-meta-" + name, value));
        }
        return headers;
    }

    private OriginResponse withS3CorsHeaders(
            String bucket, Origin origin, String method, OriginResponse response) {
        String configuredOrigin = originCustomHeader(origin, "Origin");
        if (configuredOrigin == null || configuredOrigin.isBlank()) {
            return response;
        }

        Map<String, List<String>> headers = new LinkedHashMap<>(response.headers());
        s3Service.evaluateCors(bucket, configuredOrigin, method, List.of()).ifPresent(cors -> {
            // A rule whose AllowedOrigin is "*" echoes "*" rather than the request origin, and the
            // CORS spec forbids pairing that with Access-Control-Allow-Credentials: true — browsers
            // reject the combination outright for credentialed requests. Verified against real S3:
            // with AllowedOrigins ["*"] it returns only Allow-Origin/Allow-Methods/Max-Age, while a
            // concrete AllowedOrigin additionally returns Allow-Credentials: true and Vary.
            boolean wildcardOrigin = "*".equals(cors.allowedOrigin());
            putHeaderReplacing(headers, "Access-Control-Allow-Origin", cors.allowedOrigin());
            putHeaderReplacing(
                    headers,
                    "Access-Control-Allow-Methods",
                    String.join(", ", cors.allowedMethods()));
            if (!wildcardOrigin) {
                putHeaderReplacing(headers, "Access-Control-Allow-Credentials", "true");
            }
            if (cors.maxAgeSeconds() > 0) {
                putHeaderReplacing(
                        headers,
                        "Access-Control-Max-Age",
                        Integer.toString(cors.maxAgeSeconds()));
            }
            if (!cors.exposeHeaders().isEmpty()) {
                putHeaderReplacing(
                        headers,
                        "Access-Control-Expose-Headers",
                        String.join(", ", cors.exposeHeaders()));
            }
            // Vary is likewise omitted for a wildcard rule: the response is byte-identical for every
            // origin, so there is nothing to vary on. Real S3 returns Vary only in the concrete case.
            if (!wildcardOrigin) {
                mergeVary(
                        headers,
                        List.of(
                                "Origin",
                                "Access-Control-Request-Headers",
                                "Access-Control-Request-Method"));
            }
        });
        return response.withHeaders(headers);
    }

    private static String originCustomHeader(Origin origin, String requestedName) {
        if (origin.getCustomHeaders() == null) {
            return null;
        }
        for (Map<String, String> header : origin.getCustomHeaders()) {
            String name = header.get("HeaderName");
            if (name != null && name.equalsIgnoreCase(requestedName)) {
                return header.get("HeaderValue");
            }
        }
        return null;
    }

    private static void putHeaderReplacing(
            Map<String, List<String>> headers, String name, String value) {
        headers.keySet().removeIf(existing -> existing.equalsIgnoreCase(name));
        putHeader(headers, name, value);
    }

    private static void mergeVary(
            Map<String, List<String>> headers, List<String> requiredTokens) {
        String varyKey = headers.keySet().stream()
                .filter(name -> "Vary".equalsIgnoreCase(name))
                .findFirst()
                .orElse("Vary");
        List<String> tokens = new ArrayList<>();
        headers.getOrDefault(varyKey, List.of()).stream()
                .flatMap(value -> java.util.Arrays.stream(value.split(",")))
                .map(String::trim)
                .filter(token -> !token.isEmpty())
                .forEach(token -> addCaseInsensitive(tokens, token));
        for (String requiredToken : requiredTokens) {
            addCaseInsensitive(tokens, requiredToken);
        }
        headers.put(varyKey, List.of(String.join(", ", tokens)));
    }

    private static void addCaseInsensitive(List<String> values, String candidate) {
        if (values.stream().noneMatch(candidate::equalsIgnoreCase)) {
            values.add(candidate);
        }
    }

    private static void putHeader(Map<String, List<String>> headers, String name, String value) {
        if (value != null) {
            headers.put(name, List.of(value));
        }
    }

    private static List<String> splitHeaderValues(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (String item : value.split(",")) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) {
                values.add(trimmed);
            }
        }
        return values;
    }

    private static String str(Object value) {
        return value != null ? value.toString() : "";
    }

    private static int intOrDefault(Map<String, Object> map, String key, int dflt) {
        return map == null ? dflt : parseIntOr(map.get(key), dflt);
    }

    private static int parseIntOr(Object value, int dflt) {
        if (value == null) {
            return dflt;
        }
        try {
            return Integer.parseInt(value.toString().trim());
        } catch (NumberFormatException e) {
            LOG.debugv("Ignoring non-integer CloudFront configuration value {0}: {1}", value, e.getMessage());
            return dflt;
        }
    }

    private record HeaderValues(String name, List<String> values) {
    }

    private record HeaderCollection(Map<String, HeaderValues> headers,
                                    Set<String> forbiddenPolicyHeaders) {
    }

    /**
     * The result of fetching from an origin, including end-to-end response headers. An origin's
     * content, from an S3 object or a custom origin, is an open {@code stream} instead of
     * {@code body}, so it never passes through the heap; the viewer response writes and closes it.
     * {@code body} holds the bytes of a response Floci makes itself, such as an error.
     */
    private record OriginResponse(int status, String contentType, byte[] body, InputStream stream,
                                  long contentLength, Map<String, List<String>> headers) {
        OriginResponse(int status, String contentType, byte[] body, long contentLength,
                       Map<String, List<String>> headers) {
            this(status, contentType, body, null, contentLength, headers);
        }

        static OriginResponse error(int status, String message) {
            byte[] b = message == null ? new byte[0] : message.getBytes(StandardCharsets.UTF_8);
            return new OriginResponse(status, MediaType.TEXT_PLAIN, b, b.length, Map.of());
        }

        OriginResponse withStatus(int newStatus) {
            return new OriginResponse(newStatus, contentType, body, stream, contentLength, headers);
        }

        OriginResponse withHeaders(Map<String, List<String>> newHeaders) {
            return new OriginResponse(status, contentType, body, stream, contentLength, newHeaders);
        }

        /** Closes the stream of a response that will not be written. */
        void closeStream() {
            if (stream == null) {
                return;
            }
            try {
                stream.close();
            } catch (IOException e) {
                LOG.debugv("Could not close an unsent origin body: {0}", e.getMessage());
            }
        }
    }
}
