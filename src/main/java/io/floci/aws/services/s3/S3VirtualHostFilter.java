package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LocalStackParity;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.AwsRequestIds;
import io.floci.aws.core.common.DomainNames;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.RequestUriRewrite;
import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.lifecycle.ControlPlaneNotFoundFilter;
import io.floci.aws.services.apigateway.ApiGatewayCustomDomainFilter;
import io.floci.aws.services.cloudfront.CloudFrontDistributionFilter;
import io.floci.aws.services.cognito.CognitoCustomDomainFilter;
import io.floci.aws.services.s3.model.S3AccessPoint;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.ext.Provider;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

@Provider
@PreMatching
@ApplicationScoped
public class S3VirtualHostFilter implements ContainerRequestFilter {

    public static final String ORIGINAL_REQUEST_URI_PROPERTY = S3VirtualHostFilter.class.getName() + ".originalRequestUri";

    private final String baseHostname;
    private final Instance<S3Service> s3ServiceInstance;
    private final Instance<S3AccessPointService> accessPointServiceInstance;
    private final RequestContext requestState;
    private final CurrentVertxRequest currentVertxRequest;

    /**
     * Hostname suffixes for which a bare {@code s3.<suffix>} Host header is Floci's own
     * S3 service endpoint (bucketless) rather than a bucket literally named {@code s3}.
     * Derived from the same source of truth the embedded DNS server uses: the always-on
     * builtins ({@code localhost.floci.io}, {@code localhost.localstack.cloud}) plus the
     * configured {@code floci.hostname} and any {@code floci.dns.extra-suffixes},
     * alongside plain {@code localhost}. Stored lowercase for case-insensitive matching.
     */
    private final Set<String> serviceHostSuffixes;

    /**
     * Host labels belonging to other AWS services that virtual-host under the same endpoint
     * host as S3. A hostname carrying one of these is that service's, never an S3 bucket
     * whose name happens to contain dots — see {@link #bucketFromPrefix}.
     *
     * <p>Every entry names a service that Floci itself routes by {@code Host} in a
     * <em>regionless</em> form, which {@link #isForeignRegionalHost} cannot catch. A label is only
     * justified when some filter in this repository claims that hostname; a speculative entry
     * costs real bucket names, because {@code my.elb.logs} — AWS's own load-balancer
     * access-log naming convention — is a perfectly legal bucket.
     */
    private static final Set<String> NON_S3_SERVICE_LABELS = Set.of(
            "execute-api",      // ApiGatewayExecuteApiHostFilter: <api-id>.execute-api[.<region>].<host>
            "lambda-url",       // LambdaUrlRoutingFilter: <url-id>.lambda-url.<region>.<host>
            "lambda-web",       // LambdaWebDataPlane: <id>.<shard>.lambda-web.<region>.<host>, <id>.lambda-web.global.<host>
            "events-webhook",   // EventBridgeV2WebhookDataPlane: <id>.c01.events-webhook.<region>.<host>
            "emr-serverless",   // emr-serverless.<host>, an EMR Serverless endpoint, never a bucket
            "cloudfront");      // CloudFrontDistributionFilter: <dist-id>.cloudfront.net

    /**
     * The label that makes an S3 endpoint host IPv6-capable: {@code s3.dualstack.<region>},
     * {@code s3-fips.dualstack.<region>}, {@code s3-accelerate.dualstack}.
     */
    private static final String DUALSTACK = "dualstack";

    @Inject
    public S3VirtualHostFilter(EmulatorConfig config, ContainerDetector containerDetector,
                               Instance<S3Service> s3ServiceInstance,
                               Instance<S3AccessPointService> accessPointServiceInstance,
                               RequestContext requestState,
                               CurrentVertxRequest currentVertxRequest) {
        this.baseHostname = config.hostname()
                .orElseGet(() -> containerDetector.isRunningInContainer()
                        ? EmbeddedDnsServer.DEFAULT_SUFFIX
                        : extractHostnameFromUrl(config.baseUrl()));
        this.serviceHostSuffixes = buildServiceHostSuffixes(config.hostname(), LocalStackParity.withDnsSuffixes(config.dns().extraSuffixes()));
        this.s3ServiceInstance = s3ServiceInstance;
        this.accessPointServiceInstance = accessPointServiceInstance;
        this.requestState = requestState;
        this.currentVertxRequest = currentVertxRequest;
    }

    S3VirtualHostFilter() {
        this(Optional.empty(), Optional.empty());
    }

    S3VirtualHostFilter(Optional<String> hostname, Optional<List<String>> extraSuffixes) {
        this.baseHostname = hostname.orElse("localhost");
        this.serviceHostSuffixes = buildServiceHostSuffixes(hostname, extraSuffixes);
        this.s3ServiceInstance = null;
        this.accessPointServiceInstance = null;
        this.requestState = new RequestContext();
        this.currentVertxRequest = null;
    }

    S3VirtualHostFilter(Instance<S3Service> s3ServiceInstance) {
        this.baseHostname = "localhost";
        this.serviceHostSuffixes = buildServiceHostSuffixes(Optional.empty(), Optional.empty());
        this.s3ServiceInstance = s3ServiceInstance;
        this.accessPointServiceInstance = null;
        this.requestState = new RequestContext();
        this.currentVertxRequest = null;
    }

    S3VirtualHostFilter(Instance<S3Service> s3ServiceInstance,
                        Instance<S3AccessPointService> accessPointServiceInstance,
                        RequestContext requestState) {
        this.baseHostname = "localhost";
        this.serviceHostSuffixes = buildServiceHostSuffixes(Optional.empty(), Optional.empty());
        this.s3ServiceInstance = s3ServiceInstance;
        this.accessPointServiceInstance = accessPointServiceInstance;
        this.requestState = requestState;
        this.currentVertxRequest = null;
    }

    /**
     * Builds the service-host suffix set from the DNS source of truth rather than
     * re-hardcoding it: {@code {"localhost"}} plus the {@link EmbeddedDnsServer} builtins
     * plus the configured hostname and any extra suffixes. The three configured inputs
     * mirror what {@code EmbeddedDnsServer} makes resolvable, so a host that reaches Floci
     * by wildcard DNS is routed by the same rules it resolved under. Package-private so
     * tests reuse the same derivation instead of duplicating the builtin list.
     */
    static Set<String> buildServiceHostSuffixes(Optional<String> hostname, Optional<List<String>> extraSuffixes) {
        Set<String> suffixes = new HashSet<>();
        suffixes.add("localhost");
        EmbeddedDnsServer.BUILTIN_SUFFIXES.forEach(s -> suffixes.add(s.toLowerCase()));
        hostname.ifPresent(h -> suffixes.add(h.toLowerCase()));
        extraSuffixes.ifPresent(list -> list.forEach(s -> suffixes.add(s.toLowerCase())));
        return Set.copyOf(suffixes);
    }

    @Override
    public void filter(ContainerRequestContext requestContext) {
        // HTTP/2 (RFC 9113) has no "Host" header — the authority travels in the
        // ":authority" pseudo-header, surfaced here as the request URI authority.
        // Falling back to it keeps virtual-hosted-style routing working when a
        // browser negotiates HTTP/2 over HTTPS (where the Host header is absent).
        // Reverse proxies (e.g. Traefik, Nginx) preserve the client's original host
        // in X-Forwarded-Host when Host is rewritten to the internal upstream.
        String hostHeader = requestContext.getHeaderString("Host");
        // Every request of every service passes here, so the URI is parsed only when the host or a bucket needs it.
        URI hostUri = hostHeader == null || hostHeader.isBlank() ? requestContext.getUriInfo().getRequestUri() : null;
        String host = resolveHost(hostHeader, requestContext.getHeaderString("X-Forwarded-Host"), hostUri);
        if (host == null) return;

        // Do not hijack requests meant for other AWS services
        String auth = requestContext.getHeaderString("Authorization");
        boolean hasAuthorizationCredential = auth != null && auth.contains("Credential=");
        boolean headerSignedForS3 = hasAuthorizationCredential && auth.contains("/s3/aws4_request");
        if (hasAuthorizationCredential && !headerSignedForS3) {
            return;
        }
        String queryCredential = ResteasyRequests.queryParameters(requestContext)
                .getFirst("X-Amz-Credential");
        boolean signedForS3 = headerSignedForS3
                || queryCredential != null && queryCredential.contains("/s3/aws4_request");

        // Other AWS services use these content types on the shared edge endpoint. An explicit
        // S3 SigV4 scope is authoritative, including empty-body multipart initiation requests.
        String contentType = requestContext.getHeaderString("Content-Type");
        if (!signedForS3 && contentType != null && (
                contentType.startsWith("application/x-www-form-urlencoded") ||
                contentType.startsWith("application/x-amz-json-"))) {
            return;
        }

        if (isEndpointRoot(host)) {
            routePathStyleAccessPoint(requestContext);
            return;
        }

        // Standard S3 Access Point virtual host:
        // <name>-<accountId>.s3-accesspoint[.<dualstack>].<region>.<endpoint>
        // or <alias>.s3-accesspoint[.<dualstack>].<region>.<endpoint>
        AccessPointHost accessPointHost = extractAccessPointHost(host, baseHostname, serviceHostSuffixes);
        if (accessPointHost != null) {
            routeVirtualHostAccessPoint(requestContext, accessPointHost);
            return;
        }

        String bucket = extractBucket(host, baseHostname, serviceHostSuffixes);
        if (bucket == null && signedForS3 && s3ServiceInstance != null && s3ServiceInstance.isResolvable()) {
            bucket = extractBucketFromExisting(host, s3ServiceInstance.get());
        }
        if (bucket == null) {
            routePathStyleAccessPoint(requestContext);
            return;
        }

        URI uri = requestContext.getUriInfo().getRequestUri();
        String path = uri.getRawPath();

        if (isExcludedFromS3Routing(requestContext, path)) {
            return;
        }

        // Access point alias used in bucket-style virtual host:
        // <alias>.s3.<region>.<endpoint> or <alias>.<endpoint>
        S3AccessPoint routedAccessPoint = null;
        if (bucket.endsWith("-s3alias")) {
            S3AccessPointService apService = S3AccessPointLookup.resolveService(accessPointServiceInstance);
            if (apService != null) {
                Optional<S3AccessPoint> ap = apService.findByAlias(bucket);
                if (ap.isEmpty()) {
                    abortNoSuchAccessPoint(requestContext, bucket);
                    return;
                }
                if (!isSupportedAccessPointOperation(requestContext, uri, path)) {
                    abortUnsupportedAccessPointOperation(requestContext, uri);
                    return;
                }
                routedAccessPoint = ap.get();
                bucket = routedAccessPoint.getBucket();
            }
        }

        // Rewrite path from /key to /bucket/key
        String newPath = "/" + bucket + (path.startsWith("/") ? "" : "/") + path;

        URI newUri = UriBuilder.fromUri(uri)
                .replacePath(newPath)
                .build();

        requestContext.setProperty(ORIGINAL_REQUEST_URI_PROPERTY, uri);
        requestState.setS3VirtualHostBucket(bucket);
        if (routedAccessPoint != null) {
            requestState.setS3AccessPointRoute(
                    routedAccessPoint.arn(), routedAccessPoint.getBucket(), routedAccessPoint.getBucketAccountId());
        }
        RequestUriRewrite.apply(requestContext, newUri);
    }

    private boolean isExcludedFromS3Routing(ContainerRequestContext requestContext, String path) {
        // Do not rewrite S3 Control API paths — the account ID appears as a host label
        // in the S3ControlClient but the path belongs to the S3 Control service, not S3.
        if (path.startsWith("/v20180820/")) {
            return true;
        }

        // The Floci control plane is matched before any service routing, so a health probe sent with a
        // bucket-style Host still reaches it. The cost is that a virtual-hosted request cannot address
        // an object key under _floci/ or _localstack/; a path-style request still can.
        if (ControlPlaneNotFoundFilter.isControlPlanePath(path)) {
            return true;
        }

        // A higher-priority Host filter (API Gateway custom domain, CloudFront, Cognito custom
        // domain) may have already routed this request. Use its server-side marker rather than
        // trusting a user-controlled path prefix.
        return Boolean.TRUE.equals(requestContext.getProperty(ApiGatewayCustomDomainFilter.ROUTED_PROPERTY))
                || Boolean.TRUE.equals(requestContext.getProperty(CloudFrontDistributionFilter.ROUTED_PROPERTY))
                || requestContext.getProperty(CognitoCustomDomainFilter.POOL_PROPERTY) != null;
    }

    private void routeVirtualHostAccessPoint(ContainerRequestContext requestContext, AccessPointHost apHost) {
        URI uri = requestContext.getUriInfo().getRequestUri();
        String path = uri.getRawPath();
        if (isExcludedFromS3Routing(requestContext, path)) {
            return;
        }
        S3AccessPointService apService = S3AccessPointLookup.resolveService(accessPointServiceInstance);
        if (apService == null) {
            return;
        }
        Optional<S3AccessPoint> found = apHost.alias() != null
                ? apService.findByAlias(apHost.alias())
                : apService.findByName(apHost.accountId(), apHost.region(), apHost.name());
        if (found.isEmpty()) {
            abortNoSuchAccessPoint(requestContext, apHost.alias() != null ? apHost.alias() : apHost.name());
            return;
        }
        if (!isSupportedAccessPointOperation(requestContext, uri, path)) {
            abortUnsupportedAccessPointOperation(requestContext, uri);
            return;
        }
        S3AccessPoint ap = found.get();
        String newPath = "/" + ap.getBucket() + (path.startsWith("/") ? "" : "/") + path;
        URI newUri = UriBuilder.fromUri(uri).replacePath(newPath).build();
        requestContext.setProperty(ORIGINAL_REQUEST_URI_PROPERTY, uri);
        requestState.setS3VirtualHostBucket(ap.getBucket());
        requestState.setS3AccessPointRoute(ap.arn(), ap.getBucket(), ap.getBucketAccountId());
        RequestUriRewrite.apply(requestContext, newUri);
    }

    private void routePathStyleAccessPoint(ContainerRequestContext requestContext) {
        S3AccessPointService apService = S3AccessPointLookup.resolveService(accessPointServiceInstance);
        if (apService == null) {
            return;
        }
        URI uri = requestContext.getUriInfo().getRequestUri();
        String rawPath = uri.getRawPath();
        if (rawPath == null || rawPath.length() <= 1 || isExcludedFromS3Routing(requestContext, rawPath)) {
            return;
        }
        String withoutLeadingSlash = rawPath.substring(1);
        int firstSlash = withoutLeadingSlash.indexOf('/');
        String firstSegmentRaw = firstSlash < 0 ? withoutLeadingSlash : withoutLeadingSlash.substring(0, firstSlash);
        String afterFirst = firstSlash < 0 ? "" : withoutLeadingSlash.substring(firstSlash);
        String firstSegmentDecoded = urlDecodeSegment(firstSegmentRaw);

        // Path-style ARN (either percent-encoded in segment 1, or unencoded across segments 1 and 2)
        if (AwsArnUtils.looksLikeArn(firstSegmentDecoded)) {
            String candidateArn;
            String remainder;
            if (firstSegmentDecoded.contains("/")) {
                candidateArn = firstSegmentDecoded;
                remainder = afterFirst;
            } else if (afterFirst.length() > 1) {
                String rest = afterFirst.substring(1);
                int secondSlash = rest.indexOf('/');
                String apName = secondSlash < 0 ? rest : rest.substring(0, secondSlash);
                candidateArn = firstSegmentDecoded + "/" + urlDecodeSegment(apName);
                remainder = secondSlash < 0 ? "" : rest.substring(secondSlash);
            } else {
                return;
            }
            if (!AwsArnUtils.isArnFor(candidateArn, "s3", "accesspoint")) {
                return;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(candidateArn);
            Optional<S3AccessPoint> found = apService.findByArn(candidateArn);
            if (found.isEmpty()) {
                abortNoSuchAccessPoint(requestContext, parsed.resourceId());
                return;
            }
            rewritePathStyleAccessPoint(requestContext, uri, found.get(), remainder);
            return;
        }

        // Path-style access point alias: /<alias>[/<key>]
        if (firstSegmentDecoded.endsWith("-s3alias")) {
            Optional<S3AccessPoint> found = apService.findByAlias(firstSegmentDecoded);
            if (found.isEmpty()) {
                abortNoSuchAccessPoint(requestContext, firstSegmentDecoded);
                return;
            }
            rewritePathStyleAccessPoint(requestContext, uri, found.get(), afterFirst);
        }
    }

    private void rewritePathStyleAccessPoint(ContainerRequestContext requestContext, URI uri,
                                             S3AccessPoint ap, String remainder) {
        if (!isSupportedAccessPointOperation(requestContext, uri, remainder)) {
            abortUnsupportedAccessPointOperation(requestContext, uri);
            return;
        }
        String slashOnlyKey = (remainder.isEmpty() || "/".equals(remainder))
                ? slashOnlyPathStyleAccessPointKey() : null;
        String newPath = slashOnlyKey != null
                ? "/" + ap.getBucket() + "/" + "%2F".repeat(slashOnlyKey.length())
                : "/" + ap.getBucket() + (remainder.isEmpty() ? "/" : remainder);
        URI newUri = UriBuilder.fromUri(uri).replacePath(newPath).build();
        requestContext.setProperty(ORIGINAL_REQUEST_URI_PROPERTY, uri);
        requestState.setS3AccessPointRoute(ap.arn(), ap.getBucket(), ap.getBucketAccountId());
        RequestUriRewrite.apply(requestContext, newUri);
    }

    private static final Set<String> UNSUPPORTED_ACCESS_POINT_SUBRESOURCES = Set.of(
            "abac", "accelerate", "analytics", "encryption", "intelligent-tiering",
            "inventory", "legal-hold", "lifecycle", "logging",
            "metadataConfiguration", "metadataTable", "metrics",
            "object-lock", "ownershipControls", "policyStatus",
            "publicAccessBlock", "replication", "requestPayment", "tagging",
            "versioning", "website");

    private boolean isSupportedAccessPointOperation(
            ContainerRequestContext requestContext, URI uri, String remainder) {
        if ((remainder != null && !remainder.isEmpty() && !"/".equals(remainder))
                || hasSlashOnlyObjectKey()) {
            return true;
        }
        String method = requestContext.getMethod();
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)
                || "OPTIONS".equalsIgnoreCase(method)) {
            return !hasQueryParam(requestContext, uri.getRawQuery(), UNSUPPORTED_ACCESS_POINT_SUBRESOURCES);
        }
        if ("POST".equalsIgnoreCase(method)) {
            if (hasQueryParam(requestContext, uri.getRawQuery(), Set.of("delete"))) {
                return true;
            }
            MediaType contentType = requestContext.getMediaType();
            return contentType != null && "multipart".equalsIgnoreCase(contentType.getType())
                    && "form-data".equalsIgnoreCase(contentType.getSubtype());
        }
        return false;
    }

    private boolean hasSlashOnlyObjectKey() {
        String sentPath = currentSentPath();
        return sentPath != null && sentPath.startsWith("/") && sentPath.endsWith("//");
    }

    private String slashOnlyPathStyleAccessPointKey() {
        String sentPath = currentSentPath();
        if (sentPath == null || !sentPath.startsWith("/") || !sentPath.endsWith("//")) {
            return null;
        }
        String rawKey = S3ObjectKeys.extractAccessPointRawKey(sentPath);
        if (rawKey == null || rawKey.isEmpty() || !rawKey.chars().allMatch(c -> c == '/')) {
            return null;
        }
        return rawKey;
    }

    private String currentSentPath() {
        if (currentVertxRequest == null) {
            return null;
        }
        RoutingContext routingContext = currentVertxRequest.getCurrent();
        return routingContext == null || routingContext.request() == null
                ? null : routingContext.request().path();
    }

    private static boolean hasQueryParam(ContainerRequestContext requestContext, String rawQuery, Set<String> names) {
        MultivaluedMap<String, String> params = ResteasyRequests.queryParameters(requestContext);
        if (params != null && !params.isEmpty()) {
            for (String key : params.keySet()) {
                if (names.contains(key)) {
                    return true;
                }
            }
            return false;
        }
        if (rawQuery == null || rawQuery.isEmpty()) {
            return false;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            if (names.contains(urlDecodeQueryName(key))) {
                return true;
            }
        }
        return false;
    }

    private static String urlDecodeQueryName(String name) {
        if (name.indexOf('%') < 0 && name.indexOf('+') < 0) {
            return name;
        }
        try {
            return URLDecoder.decode(name, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ignored) {
            // Malformed percent-encoding in a query name; leave it as-is for downstream handling.
            return name;
        }
    }

    private static void abortUnsupportedAccessPointOperation(ContainerRequestContext requestContext, URI uri) {
        String method = requestContext.getMethod();
        if ("DELETE".equalsIgnoreCase(method) && (uri.getRawQuery() == null || uri.getRawQuery().isEmpty())) {
            String xml = new XmlBuilder()
                    .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .start("Error")
                    .elem("Code", "MethodNotAllowed")
                    .elem("Message", "The specified method is not allowed against this resource.")
                    .elem("Method", method)
                    .elem("RequestId", AwsRequestIds.current())
                    .end("Error")
                    .build();
            requestContext.abortWith(Response.status(405)
                    .type(MediaType.APPLICATION_XML)
                    .entity(xml)
                    .build());
            return;
        }
        String xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("Error")
                .elem("Code", "InvalidRequest")
                .elem("Message", "The specified operation is not supported for access points.")
                .elem("RequestId", AwsRequestIds.current())
                .end("Error")
                .build();
        requestContext.abortWith(Response.status(400)
                .type(MediaType.APPLICATION_XML)
                .entity(xml)
                .build());
    }

    private static void abortNoSuchAccessPoint(ContainerRequestContext requestContext, String accessPointName) {
        String xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("Error")
                .elem("Code", "NoSuchAccessPoint")
                .elem("Message", "The specified accesspoint does not exist")
                .elem("AccessPointName", accessPointName != null ? accessPointName : "")
                .elem("RequestId", AwsRequestIds.current())
                .end("Error")
                .build();
        requestContext.abortWith(Response.status(404)
                .type(MediaType.APPLICATION_XML)
                .entity(xml)
                .build());
    }

    private static String urlDecodeSegment(String segment) {
        if (segment.indexOf('%') < 0) {
            return segment;
        }
        try {
            return URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ignored) {
            // Malformed percent-encoding in an unrelated request path; leave it as-is for downstream handling.
            return segment;
        }
    }

    record AccessPointHost(String name, String accountId, String region, String alias) {}

    /**
     * Extracts an S3 Access Point target from a virtual-hosted {@code Host} header of the form:
     * {@code <name>-<12-digit-account>.s3-accesspoint[.<dualstack>].<region>.<endpoint>} or
     * {@code <alias>.s3-accesspoint[.<dualstack>].<region>.<endpoint>}.
     */
    static AccessPointHost extractAccessPointHost(String host, String baseHostname, Set<String> serviceHostSuffixes) {
        if (host == null) {
            return null;
        }
        String hostname = stripPort(host);
        if (isEndpointRoot(hostname, baseHostname, serviceHostSuffixes) || isIpv4Address(hostname)) {
            return null;
        }
        String prefix = longestEndpointPrefix(hostname, baseHostname, serviceHostSuffixes);
        if (prefix == null) {
            prefix = AwsPartitions.stripKnownDnsSuffix(hostname)
                    .map(AwsPartitions.DnsSuffixMatch::prefix)
                    .orElse(null);
        }
        if (prefix == null) {
            return null;
        }
        String[] labels = prefix.split("\\.", -1);
        if (labels.length < 3) {
            return null;
        }
        String serviceLabel = DomainNames.asciiLowerCase(labels[1]);
        if (!"s3-accesspoint".equals(serviceLabel) && !"s3-accesspoint-fips".equals(serviceLabel)) {
            return null;
        }
        int regionIdx = 2;
        if (regionIdx < labels.length && DUALSTACK.equals(DomainNames.asciiLowerCase(labels[regionIdx]))) {
            regionIdx++;
        }
        if (regionIdx != labels.length - 1) {
            return null;
        }
        String region = DomainNames.asciiLowerCase(labels[regionIdx]);
        if (!AwsRegions.isRegionId(region)) {
            return null;
        }
        String firstLabel = DomainNames.asciiLowerCase(labels[0]);
        if (firstLabel.endsWith("-s3alias")) {
            return new AccessPointHost(null, null, region, firstLabel);
        }
        int lastDash = firstLabel.lastIndexOf('-');
        if (lastDash <= 0 || lastDash >= firstLabel.length() - 1) {
            return null;
        }
        String accountId = firstLabel.substring(lastDash + 1);
        if (!AccountResolver.isAccountId(accountId)) {
            return null;
        }
        String name = firstLabel.substring(0, lastDash);
        return new AccessPointHost(name, accountId, region, null);
    }

    /**
     * Resolves the effective request authority used for virtual-host detection.
     *
     * <p>HTTP/1.1 carries it in the {@code Host} header. HTTP/2 (RFC 9113) has no
     * {@code Host} header — the authority is in the {@code :authority} pseudo-header,
     * which the container exposes as the request URI authority. When the {@code Host}
     * header is absent we fall back to the URI authority so virtual-hosted-style
     * requests are recognized on both protocol versions.
     *
     * <p>Reverse proxies (e.g. Traefik, Nginx, ALB) often rewrite the {@code Host} header
     * to the internal upstream address (e.g. {@code floci:4566}) and forward the client's
     * original host in {@code X-Forwarded-Host}. When present, that header takes priority
     * so virtual-hosted bucket names survive reverse proxying.
     *
     * @param hostHeader the value of the {@code Host} header, or {@code null}
     * @param xForwardedHost the value of the {@code X-Forwarded-Host} header, or {@code null}
     * @param requestUri the request URI, or {@code null}
     * @return the effective authority ({@code host[:port]}), or {@code null} if neither is available
     */
    static String resolveHost(String hostHeader, String xForwardedHost, URI requestUri) {
        if (xForwardedHost != null && !xForwardedHost.isBlank()) {
            String first = xForwardedHost.split(",", -1)[0].trim();
            if (!first.isEmpty()) {
                return first;
            }
        }
        return RequestHost.of(hostHeader, requestUri);
    }

    static String resolveHost(String hostHeader, URI requestUri) {
        return resolveHost(hostHeader, null, requestUri);
    }

    /**
     * Extracts a bucket name from a virtual-hosted-style Host header.
     *
     * <p>A request is considered virtual-hosted-style when the hostname <em>ends with</em> a
     * known endpoint host — the configured Floci base hostname, plain {@code localhost}, a
     * configured DNS suffix, or a well-known AWS S3 domain (for DNS-redirect setups). The
     * bucket is everything in front of that suffix, minus an optional S3 qualifier
     * ({@code s3}, {@code s3.<region>}, {@code s3-website-<region>}, …).
     *
     * <p><strong>The bucket is not just the first label.</strong> S3 bucket names may contain
     * dots, and naming a website bucket after a domain is the conventional pattern, so
     * {@code www.example.com.localhost} is the bucket {@code www.example.com} — not the bucket
     * {@code www} with an unrecognised remainder. Splitting at the first dot made every dotted
     * bucket fall through to path-style, where {@code HEAD /} answers 200 and the AWS provider
     * reads that as "bucket already exists".
     *
     * Examples with baseHostname="localhost":
     *   my-bucket.localhost:4566       -> "my-bucket"
     *   my-bucket.localhost            -> "my-bucket"
     *   www.example.com.localhost      -> "www.example.com"   (dotted bucket)
     *   my.bucket-logs.localhost:4566  -> "my.bucket-logs"    (dots and hyphens)
     *   my.s3.archive.localhost        -> "my.s3.archive"    (an s3 label followed by a
     *                                                         non-qualifier is bucket text)
     *   data.my-cd-1.localhost         -> "data.my-cd-1"     (region-SHAPED, not a region id)
     *   my-bucket.s3.us-east-1.localhost -> "my-bucket"       (region-qualified)
     *   www.example.com.s3.us-east-1.amazonaws.com -> "www.example.com"
     *   s3.localhost                   -> null  (service endpoint, not a bucket named "s3")
     *   s3.us-east-1.localhost         -> null  (region-qualified service endpoint)
     *   floci.svc.cluster.local        -> null  (no bucket prefix, path-style)
     *   my-svc.floci.svc.cluster.local -> null  (does not end with a known endpoint host)
     *
     * Examples with baseHostname="floci.svc.cluster.local":
     *   my-bucket.floci.svc.cluster.local -> "my-bucket"
     *   floci.svc.cluster.local           -> null  (no bucket prefix, path-style)
     *
     * <p>Inherent ambiguity: a bucket whose <em>own</em> name ends in a complete qualifier
     * ({@code foo.s3}, {@code foo.s3.us-east-1}) is indistinguishable from a qualified reference
     * to {@code foo} and is read as the latter. That is the whole of the ambiguity — a bucket
     * whose name merely <em>contains</em> {@code s3} ({@code my.s3.archive}) is not ambiguous and
     * is not truncated. The service endpoint always wins over the bucket reading, so
     * {@code s3.localhost} stays bucketless.
     *
     * Returns null if the host does not match a virtual-hosted pattern.
     */
    static String extractBucket(String host, String baseHostname, Set<String> serviceHostSuffixes) {
        if (host == null) {
            return null;
        }

        // Strip port if present
        String hostname = stripPort(host);
        if (isEndpointRoot(hostname, baseHostname, serviceHostSuffixes)) {
            return null;
        }

        // Need at least one dot for a subdomain to exist
        int firstDot = hostname.indexOf('.');
        if (firstDot <= 0) {
            return null;
        }

        // Skip IPv4 addresses (e.g., 192.168.1.1)
        if (isIpv4Address(hostname)) {
            return null;
        }

        // The service-endpoint guard runs first and wins over every suffix match below, so a
        // bare s3.<endpoint> host is never mistaken for a bucket literally named "s3".
        String firstLabel = hostname.substring(0, firstDot);
        String remainder  = hostname.substring(firstDot + 1);
        if (isS3ServiceEndpointHost(firstLabel, remainder, baseHostname, serviceHostSuffixes)) {
            return null;
        }

        // Primary: the longest known endpoint host this hostname ends with — the configured
        // base hostname, always-on localhost, or a configured Floci DNS suffix (builtins +
        // floci.dns.extra-suffixes). Longest wins, so bucket.localhost.floci.io yields
        // "bucket" rather than "bucket.localhost" when both suffixes are known.
        String prefix = longestEndpointPrefix(hostname, baseHostname, serviceHostSuffixes);
        if (prefix != null) {
            return bucketFromPrefix(prefix, false);
        }

        // Fallback: well-known AWS S3 domains in any partition, for users who route AWS DNS to
        // Floci. Longest suffix first, so a China host keeps its .cn. An S3 qualifier is required
        // here, so a plain foo.amazonaws.com is not an S3 bucket.
        String awsPrefix = AwsPartitions.stripKnownDnsSuffix(hostname)
                .map(AwsPartitions.DnsSuffixMatch::prefix)
                .orElse(null);
        if (awsPrefix != null) {
            return bucketFromPrefix(awsPrefix, true);
        }

        // Website endpoints keep their historical tail-agnostic handling: any
        // bucket.s3-website-<region>.<anything> is virtual-hosted.
        String websiteBucket = bucketBeforeWebsiteQualifier(hostname);
        if (websiteBucket != null) {
            return websiteBucket;
        }

        return bucketBeforeS3Qualifier(hostname);
    }

    /** Whether the host names a configured endpoint rather than a bucket, including controller fallback paths. */
    boolean isEndpointRoot(String host) {
        return isEndpointRoot(host, baseHostname, serviceHostSuffixes);
    }

    private static boolean isEndpointRoot(String host, String baseHostname, Set<String> serviceHostSuffixes) {
        String withoutPort = stripPort(host);
        String hostname = withoutPort.endsWith(".")
                ? withoutPort.substring(0, withoutPort.length() - 1) : withoutPort;
        return hostname.equalsIgnoreCase(baseHostname)
                || serviceHostSuffixes.stream().anyMatch(hostname::equalsIgnoreCase);
    }

    /**
     * Returns the part of {@code hostname} preceding the longest known endpoint host it ends
     * with, or {@code null} if it ends with none of them. Candidates are the configured base
     * hostname, plain {@code localhost} (which always resolves to 127.0.0.1 regardless of
     * {@code FLOCI_HOSTNAME}), and every configured DNS suffix.
     */
    private static String longestEndpointPrefix(String hostname, String baseHostname,
                                                Set<String> serviceHostSuffixes) {
        String best = baseHostname == null ? null : stripHostSuffix(hostname, baseHostname);
        best = shorter(best, stripHostSuffix(hostname, "localhost"));
        for (String suffix : serviceHostSuffixes) {
            best = shorter(best, stripHostSuffix(hostname, suffix));
        }
        return best;
    }

    /** The shorter of two candidate prefixes is the one that matched the longer suffix. */
    private static String shorter(String a, String b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return b.length() < a.length() ? b : a;
    }

    /**
     * Returns everything before {@code "." + endpointHost} (case-insensitive), or {@code null}
     * when {@code hostname} does not end with that suffix or has nothing in front of it.
     */
    private static String stripHostSuffix(String hostname, String endpointHost) {
        if (endpointHost == null || endpointHost.isEmpty()) {
            return null;
        }
        String suffix = "." + endpointHost;
        if (hostname.length() <= suffix.length()) {
            return null;
        }
        int start = hostname.length() - suffix.length();
        if (!hostname.regionMatches(true, start, suffix, 0, suffix.length())) {
            return null;
        }
        return hostname.substring(0, start);
    }

    /**
     * Reduces the part of the hostname in front of the endpoint host to a bucket name by
     * removing a trailing S3 endpoint qualifier when one is present.
     *
     * <p>Everything before the qualifier is the bucket, so dots inside the bucket name survive.
     * A prefix that <em>is</em> a qualifier ({@code s3}, {@code s3.us-east-1}) is the bucketless
     * service endpoint and yields {@code null}.
     *
     * <p><strong>A qualifier is a tail, not a label.</strong> The split point is the first index
     * from which the remaining labels form a <em>complete</em> qualifier — see
     * {@link #isS3QualifierTail}. Testing labels one at a time truncates dotted buckets whose name
     * happens to contain {@code s3}: for {@code my.s3.archive.localhost} a per-label test finds
     * {@code s3} at index 1 and hands back the bucket {@code my}, so a request for
     * {@code my.s3.archive} silently reads and writes a different bucket. Nothing legal follows
     * {@code s3} except a region, {@code dualstack.<region>}, or the end of the prefix, so
     * {@code s3.archive} is bucket text and the whole prefix is the bucket.
     *
     * @param requireQualifier when true, a prefix with no qualifier is not a bucket at all
     *                         (used for {@code amazonaws.com}, where only s3-qualified hosts count)
     */
    private static String bucketFromPrefix(String prefix, boolean requireQualifier) {
        if (prefix == null || prefix.isEmpty()) {
            return null;
        }
        String[] labels = prefix.split("\\.", -1);

        // Other AWS services virtual-host under the same endpoint host as S3 does
        // (<api-id>.execute-api.<endpoint>, <url-id>.lambda-url.<region>.<endpoint>, …).
        // Suffix matching would otherwise read those as a dotted bucket named
        // "<api-id>.execute-api" and hijack the request away from their own filters.
        // Index 0 is exempt: a host whose *first* label is the service label
        // (emr-serverless.<endpoint>) was already read as a bucket before this change.
        for (int i = 1; i < labels.length; i++) {
            if (NON_S3_SERVICE_LABELS.contains(labels[i].toLowerCase())) {
                return null;
            }
        }

        int qualifier = -1;
        for (int i = 0; i < labels.length; i++) {
            if (isS3QualifierTail(labels, i)) {
                qualifier = i;
                break;
            }
        }
        if (qualifier < 0) {
            if (requireQualifier) {
                return null;
            }
            // No S3 qualifier anywhere, and an AWS region id appears in a non-leading position:
            // this is another service's regional virtual host, not a dotted bucket. See
            // isForeignRegionalHost — this is what keeps <acct>.dkr.ecr.<region>.localhost and
            // <domain>.<region>.es.localhost from being served as buckets.
            if (isForeignRegionalHost(labels)) {
                return null;
            }
            return prefix;
        }
        if (qualifier == 0) {
            // Bare service endpoint: s3.<host>, s3.<region>.<host>, s3-website-<region>.<host>
            return null;
        }
        return String.join(".", Arrays.copyOfRange(labels, 0, qualifier));
    }

    /**
     * True when {@code labels[from..]} is exactly an S3 endpoint qualifier — that is, when the
     * labels from {@code from} onwards account for the <em>whole</em> remainder of the prefix and
     * spell one of the endpoint forms AWS actually publishes:
     *
     * <pre>
     *   s3                                s3-fips.&lt;region&gt;
     *   s3.&lt;region&gt;                       s3-fips.dualstack.&lt;region&gt;
     *   s3.dualstack.&lt;region&gt;             s3-accelerate
     *   s3-&lt;region&gt;            (legacy)   s3-accelerate.dualstack
     *   s3-website                        s3-website.&lt;region&gt;    (newer regions)
     *                                     s3-website-&lt;region&gt;    (older regions)
     * </pre>
     *
     * <p>Forms taken from the Amazon S3 endpoint tables in the AWS General Reference. Note that
     * the website endpoint spells its region with a dot in newer regions and a dash in older ones
     * ({@code s3-website.eu-west-2} vs {@code s3-website-eu-west-1}), so both are accepted.
     *
     * <p>The "whole remainder" requirement is the point of this method. It is what makes an
     * {@code s3} label that is followed by something else — {@code my.s3.archive} — bucket text
     * rather than a qualifier, and it is what stops the bucket being truncated at it.
     *
     * <p>{@code s3-accesspoint} and {@code s3-control} are deliberately absent: those hosts are
     * prefixed by an access point name or an account id, not a bucket, and {@code filter} already
     * routes S3 Control away by path.
     */
    private static boolean isS3QualifierTail(String[] labels, int from) {
        int n = labels.length;
        if (from >= n) {
            return false;
        }
        String head = DomainNames.asciiLowerCase(labels[from]);
        int i = from + 1;

        // Transfer acceleration is global: it names no region, only an optional dualstack.
        if ("s3-accelerate".equals(head)) {
            if (i < n && DUALSTACK.equals(labels[i].toLowerCase())) {
                i++;
            }
            return i == n;
        }

        // Legacy dash forms carry the region inside the head label, so nothing may follow:
        // s3-website-us-east-1, s3-us-west-2.
        if (head.startsWith("s3-website-") && AwsRegions.isRegionId(head.substring("s3-website-".length()))) {
            return i == n;
        }
        if (head.startsWith("s3-") && AwsRegions.isRegionId(head.substring("s3-".length()))) {
            return i == n;
        }

        // Dotted forms: <head>[.dualstack][.<region>]
        if (!"s3".equals(head) && !"s3-fips".equals(head) && !"s3-website".equals(head)) {
            return false;
        }
        boolean dualstack = i < n && DUALSTACK.equals(labels[i].toLowerCase());
        if (dualstack) {
            i++;
        }
        if (i < n && AwsRegions.isRegionId(labels[i])) {
            i++;
        } else if (dualstack) {
            // "dualstack" only appears in front of a region; a bare s3.dualstack is not an
            // endpoint, so treat the whole thing as bucket text rather than truncating.
            return false;
        }
        return i == n;
    }

    /**
     * True when an unqualified prefix carries an AWS region id in a non-leading label — the shape
     * every <em>other</em> regional service virtual-hosts under: {@code <acct>.dkr.ecr.<region>},
     * {@code <domain>.<region>.es}, {@code <id>.iot.<region>}. A real S3 virtual host always
     * carries an {@code s3} qualifier instead, and when it does the region is read from there, so
     * a bucket whose own name contains a region stays addressable as {@code logs.us-east-1.s3.<host>}.
     * One structural rule covers every regional service at once, including services Floci does not
     * model yet, where a label denylist would have to enumerate them and would silently hijack the
     * first one it missed.
     *
     * <p><strong>Region ids, not a region-shaped pattern.</strong> This used to match
     * {@code [a-z]{2}-[a-z-]+-\d+}, which is also the shape of ordinary bucket labels:
     * {@code data.my-cd-1} is a legal bucket, and matching by shape rejected it, dropped it back to
     * path-style, and restored the false "bucket exists" 200 this filter exists to prevent. The
     * finite list in {@link AwsRegions#KNOWN_IDS} is what separates "another service's regional
     * virtual host" from "a bucket whose label happens to look region-shaped".
     *
     * <p>Two residual costs, both accepted deliberately:
     * <ul>
     *   <li>A bucket whose name contains a <em>real</em> region id in a non-leading position
     *       ({@code data.us-east-1}) is still not addressable in the unqualified virtual-hosted
     *       form. It remains addressable qualified ({@code data.us-east-1.s3.<host>}) and
     *       path-style, and it was equally unaddressable before this filter existed.</li>
     *   <li>A regional service host in a region AWS launches after {@link AwsRegions#KNOWN_IDS}
     *       was last updated would be read as a bucket. That is the reason to keep the list
     *       current; the failure is a wrong route rather than data loss, and the
     *       {@code NON_S3_SERVICE_LABELS} entries still cover the services Floci itself routes.</li>
     * </ul>
     */
    private static boolean isForeignRegionalHost(String[] labels) {
        // Index 0 is exempt so a bucket literally named "us-east-1" keeps working.
        for (int i = 1; i < labels.length; i++) {
            if (AwsRegions.isRegionId(labels[i])) {
                return true;
            }
        }
        return false;
    }

    /**
     * Historical tail-agnostic website handling: {@code bucket.s3-website-<region>.<anything>}
     * is virtual-hosted even when the tail is not a configured endpoint host.
     */
    private static String bucketBeforeWebsiteQualifier(String hostname) {
        String[] labels = hostname.split("\\.", -1);
        for (int i = labels.length - 2; i >= 1; i--) {
            if (labels[i].toLowerCase().startsWith("s3-website")) {
                return String.join(".", Arrays.copyOfRange(labels, 0, i));
            }
        }
        return null;
    }

    /**
     * Tail-agnostic S3 qualifier handling: {@code <bucket>.s3.<region>.<domain>} or
     * {@code <bucket>.s3-fips.dualstack.<region>.<domain>} on custom or unconfigured domains.
     * Recognized when an {@code s3} label appears after the bucket candidate and is followed
     * by a valid AWS region id.
     */
    static String bucketBeforeS3Qualifier(String hostname) {
        String[] labels = hostname.split("\\.", -1);
        for (int i = 1; i < labels.length - 1; i++) {
            String head = DomainNames.asciiLowerCase(labels[i]);
            if ("s3".equals(head) || "s3-fips".equals(head)) {
                int next = i + 1;
                if (next < labels.length && DUALSTACK.equalsIgnoreCase(labels[next])) {
                    next++;
                }
                if (next < labels.length && AwsRegions.isRegionId(labels[next])) {
                    String candidate = String.join(".", Arrays.copyOfRange(labels, 0, i));
                    if (isValidCandidateBucket(candidate)) {
                        return candidate;
                    }
                }
            } else if (head.startsWith("s3-") && AwsRegions.isRegionId(head.substring("s3-".length()))) {
                String candidate = String.join(".", Arrays.copyOfRange(labels, 0, i));
                if (isValidCandidateBucket(candidate)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static boolean isValidCandidateBucket(String candidate) {
        if (candidate.isEmpty()) {
            return false;
        }
        String[] labels = candidate.split("\\.", -1);
        for (int i = 1; i < labels.length; i++) {
            if (NON_S3_SERVICE_LABELS.contains(labels[i].toLowerCase())) {
                return false;
            }
        }
        return !isForeignRegionalHost(labels);
    }

    /**
     * Fallback for virtual-hosted requests on custom domains where the hostname does not
     * carry standard S3 qualifiers or DNS suffixes, but the leading subdomain matches a
     * bucket that already exists in Floci.
     */
    static String extractBucketFromExisting(String host, S3Service s3Service) {
        if (host == null || s3Service == null) {
            return null;
        }
        String hostname = stripPort(host);
        String[] labels = hostname.split("\\.", -1);
        if (labels.length < 2) {
            return null;
        }
        for (int i = labels.length - 1; i >= 1; i--) {
            String candidate = String.join(".", Arrays.copyOfRange(labels, 0, i));
            if (s3Service.bucketExists(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    static boolean isS3ServiceEndpointHost(String firstLabel, String remainder, String baseHostname,
                                           Set<String> serviceHostSuffixes) {
        if (!"s3".equalsIgnoreCase(firstLabel)) {
            return false;
        }
        if (baseHostname != null && matchesEndpointHost(remainder, baseHostname)) {
            return true;
        }
        return serviceHostSuffixes.contains(remainder.toLowerCase());
    }

    /**
     * Matches a hostname directly or its region-qualified s3.&lt;region&gt;.&lt;hostname&gt; variant.
     * Example: with hostname="localhost", both "localhost" and "s3.us-east-1.localhost" match.
     */
    private static boolean matchesEndpointHost(String remainder, String hostname) {
        if (remainder.equalsIgnoreCase(hostname)) {
            return true;
        }
        String lowerRem = remainder.toLowerCase();
        String lowerHost = hostname.toLowerCase();
        String suffix = "." + lowerHost;
        if (lowerRem.startsWith("s3.") && lowerRem.endsWith(suffix)
                && lowerRem.length() > "s3.".length() + suffix.length()) {
            return true;
        }
        return false;
    }

    /** The bucket a virtual-hosted {@code host} names, under Floci's own hosts or an AWS S3 one; null if none. */
    String bucketOf(String host) {
        return extractBucket(host, baseHostname, serviceHostSuffixes);
    }

    /**
     * The virtual-hosted authorities under Floci's own endpoint hosts that this filter routes to {@code bucket}:
     * {@code <bucket>.<host>}, {@code <bucket>.s3.<host>} and {@code <bucket>.s3.<region>.<host>} for every endpoint
     * host, each bare and with every port in {@code ports}. These are the hosts a client configured with Floci's
     * endpoint signs a presigned request for.
     */
    Set<String> flociBucketAuthorities(String bucket, String region, Set<Integer> ports) {
        Set<String> endpointHosts = new LinkedHashSet<>(serviceHostSuffixes);
        if (baseHostname != null) {
            endpointHosts.add(baseHostname.toLowerCase(Locale.ROOT));
        }
        List<String> qualifiers = region == null ? List.of("", "s3.") : List.of("", "s3.", "s3." + region + ".");
        Set<String> authorities = new LinkedHashSet<>();
        for (String endpointHost : endpointHosts) {
            for (String qualifier : qualifiers) {
                String host = bucket + "." + qualifier + endpointHost;
                if (!bucket.equals(extractBucket(host, baseHostname, serviceHostSuffixes))) {
                    continue;
                }
                authorities.add(host);
                for (Integer port : ports) {
                    authorities.add(host + ":" + port);
                }
            }
        }
        return authorities;
    }

    /** Extracts the hostname (without scheme or port) from a URL string. */
    static String extractHostnameFromUrl(String url) {
        if (url == null) {
            return null;
        }
        try {
            URI uri = URI.create(url);
            return uri.getHost();
        } catch (Exception e) {
            return null;
        }
    }

    private static String stripPort(String host) {
        int colonIndex = host.lastIndexOf(':');
        if (colonIndex > 0) {
            String maybePart = host.substring(colonIndex + 1);
            if (!maybePart.isEmpty() && maybePart.chars().allMatch(Character::isDigit)) {
                return host.substring(0, colonIndex);
            }
        }
        return host;
    }

    private static boolean isIpv4Address(String hostname) {
        for (int i = 0; i < hostname.length(); i++) {
            char c = hostname.charAt(i);
            if (c != '.' && (c < '0' || c > '9')) {
                return false;
            }
        }
        return true;
    }

}
