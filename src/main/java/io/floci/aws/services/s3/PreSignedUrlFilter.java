package io.floci.aws.services.s3;

import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.core.common.auth.SigV4SignedRequest;
import io.floci.aws.core.common.auth.SigV4aSignature;
import io.floci.aws.services.iam.IamService;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_ACCESS_KEY_ID;
import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_SECRET_KEY;

@Provider
@Priority(Priorities.AUTHENTICATION)
public class PreSignedUrlFilter implements ContainerRequestFilter {

    private static final Logger LOG = Logger.getLogger(PreSignedUrlFilter.class);
    private static final Set<String> PRESIGNED_AUTH_SIGNALS = SigV4SignedRequest.PRESIGN_SIGNAL_PARAMETERS;
    private static final Set<String> CHECKSUM_HEADERS_REQUIRING_SIGNATURE =
            Set.of(
                    "x-amz-checksum-algorithm",
                    "x-amz-checksum-crc32",
                    "x-amz-checksum-crc32c",
                    "x-amz-checksum-crc64nvme",
                    "x-amz-checksum-sha1",
                    "x-amz-checksum-sha256",
                    "x-amz-sdk-checksum-algorithm");

    private final PreSignedUrlGenerator presignGenerator;
    private final S3Service s3Service;
    private final IamService iamService;
    private final CurrentVertxRequest currentVertxRequest;
    private final ResourceInfo resourceInfo;
    private final S3PresignRelay presignRelay;
    private final S3VirtualHostFilter virtualHostFilter;

    @Inject
    public PreSignedUrlFilter(PreSignedUrlGenerator presignGenerator,
                              S3Service s3Service,
                              IamService iamService,
                              CurrentVertxRequest currentVertxRequest,
                              @Context ResourceInfo resourceInfo,
                              S3PresignRelay presignRelay,
                              S3VirtualHostFilter virtualHostFilter) {
        this.presignGenerator = presignGenerator;
        this.s3Service = s3Service;
        this.iamService = iamService;
        this.currentVertxRequest = currentVertxRequest;
        this.resourceInfo = resourceInfo;
        this.presignRelay = presignRelay;
        this.virtualHostFilter = virtualHostFilter;
    }

    PreSignedUrlFilter(PreSignedUrlGenerator presignGenerator,
                       S3Service s3Service,
                       IamService iamService,
                       CurrentVertxRequest currentVertxRequest,
                       ResourceInfo resourceInfo) {
        this(presignGenerator, s3Service, iamService, currentVertxRequest, resourceInfo,
                new S3PresignRelay(), new S3VirtualHostFilter());
    }

    PreSignedUrlFilter(PreSignedUrlGenerator presignGenerator,
                       S3Service s3Service,
                       IamService iamService,
                       CurrentVertxRequest currentVertxRequest) {
        this(presignGenerator, s3Service, iamService, currentVertxRequest, null);
    }

    @Override
    public void filter(ContainerRequestContext requestContext) {
        if (!S3SignatureFilterScope.routedToS3(resourceInfo)) {
            return;
        }

        // A browser preflight reuses the target request's presigned URL, so its OPTIONS method
        // must not be verified against a signature created for the follow-up PUT/GET request.
        // The dedicated S3 OPTIONS resource performs the bucket CORS evaluation instead.
        if (isCorsPreflight(requestContext)) {
            return;
        }

        MultivaluedMap<String, String> queryParams = ResteasyRequests.queryParameters(requestContext);

        boolean hasPresignedAuthSignal = false;
        for (String param : PRESIGNED_AUTH_SIGNALS) {
            if (queryParams.containsKey(param)) {
                hasPresignedAuthSignal = true;
                break;
            }
        }
        if (!hasPresignedAuthSignal) {
            return;
        }

        // Only process if this is a pre-signed URL request
        String algorithm = queryParams.getFirst("X-Amz-Algorithm");
        if (algorithm == null) {
            if (S3SignatureFilterScope.verifiesSignatures(s3Service, presignGenerator)) {
                requestContext.abortWith(
                    errorResponse(
                        S3RequestAuthorizationParser.AUTHORIZATION_QUERY_PARAMETERS_ERROR_STATUS,
                        S3RequestAuthorizationParser.AUTHORIZATION_QUERY_PARAMETERS_ERROR_CODE,
                        S3RequestAuthorizationParser.AUTHORIZATION_QUERY_PARAMETERS_ERROR_MESSAGE
                    )
                );
            }
            return;
        }

        boolean asymmetric = SigV4aSignature.ALGORITHM.equals(algorithm);
        if (!asymmetric && !"AWS4-HMAC-SHA256".equals(algorithm)) {
            requestContext.abortWith(
                errorResponse(
                    400,
                    "AuthorizationQueryParametersError",
                    "Unsupported X-Amz-Algorithm value: " + algorithm
                )
            );
            return;
        }

        if (S3RequestAuthorizationParser.isMissingRequiredPresignedParameter(queryParams)) {
            requestContext.abortWith(errorResponse(
                    S3RequestAuthorizationParser.AUTHORIZATION_QUERY_PARAMETERS_ERROR_STATUS,
                    S3RequestAuthorizationParser.AUTHORIZATION_QUERY_PARAMETERS_ERROR_CODE,
                    S3RequestAuthorizationParser.AUTHORIZATION_QUERY_PARAMETERS_ERROR_MESSAGE));
            return;
        }

        String amzDate = queryParams.getFirst("X-Amz-Date");
        String expiresStr = queryParams.getFirst("X-Amz-Expires");
        String signature = queryParams.getFirst("X-Amz-Signature");

        int expires;
        try {
            expires = Integer.parseInt(expiresStr);
        } catch (NumberFormatException e) {
            requestContext.abortWith(errorResponse(403, "AccessDenied",
                    "Invalid X-Amz-Expires value."));
            return;
        }

        if (expires < 1 || expires > 604800) {
            requestContext.abortWith(
                errorResponse(
                    400,
                    "AuthorizationQueryParametersError",
                    "X-Amz-Expires must be between 1 and 604800 seconds."
                )
            );
            return;
        }

        // Check expiration
        if (presignGenerator.isExpired(amzDate, expires)) {
            requestContext.abortWith(errorResponse(403, "AccessDenied",
                    "Request has expired."));
            return;
        }

        // Registered IAM credentials always carry standard SigV4. Account-shaped credentials
        // from older Floci-generated URLs retain the custom validation path when enforcement is off.
        boolean authEnforced = s3Service.isAuthEnforced();
        String rawCredential = queryParams.getFirst("X-Amz-Credential");
        String scopedAccessKey = URLDecoder.decode(rawCredential, StandardCharsets.UTF_8).split("/", 2)[0];
        boolean generatedCredential = iamService != null && iamService.presignedScope(scopedAccessKey).isPresent();
        if (authEnforced || presignGenerator.shouldValidateSignatures() || generatedCredential) {
            String credential = queryParams.getFirst("X-Amz-Credential");
            String decodedCredential = URLDecoder.decode(credential, StandardCharsets.UTF_8);
            String[] credParts = decodedCredential.split("/");
            if (credParts.length < (asymmetric ? 4 : 5)) {
                if (authEnforced || generatedCredential) {
                    requestContext.abortWith(errorResponse(403, "InvalidAccessKeyId",
                            "The AWS Access Key Id you provided does not exist in our records."));
                    return;
                }
            } else {
                String accessKeyId = credParts[0];
                String sessionToken = queryParams.getFirst("X-Amz-Security-Token");
                String secretKey = resolveSecretKey(accessKeyId, sessionToken);
                if (secretKey == null && S3PostPolicySigner.isExpiredSession(iamService, accessKeyId, sessionToken)) {
                    requestContext.abortWith(errorResponse(400, "ExpiredToken",
                            S3PostPolicySigner.EXPIRED_TOKEN_MESSAGE));
                    return;
                }
                if (secretKey != null) {
                    if (!verifySigV4Signature(requestContext, signature, secretKey)) {
                        requestContext.abortWith(errorResponse(403, "SignatureDoesNotMatch",
                                "The request signature we calculated does not match the signature you provided."));
                        return;
                    }

                    List<String> unsignedHeaders = unsignedHeadersRequiringSignature(
                            requestContext.getHeaders().keySet(), queryParams.getFirst("X-Amz-SignedHeaders"));
                    if (!unsignedHeaders.isEmpty()) {
                        requestContext.abortWith(headersNotSignedResponse(unsignedHeaders));
                    }
                    return;
                }
            }

            if (authEnforced || generatedCredential || asymmetric) {
                requestContext.abortWith(errorResponse(403, "InvalidAccessKeyId",
                        "The AWS Access Key Id you provided does not exist in our records."));
                return;
            }
        }

        if (presignGenerator.shouldValidateSignatures()) {
            String path = requestContext.getUriInfo().getPath();
            String[] parts = path.split("/", 3);
            if (parts.length < 3) {
                requestContext.abortWith(errorResponse(403, "AccessDenied",
                        "Invalid pre-signed URL path."));
                return;
            }
            String bucket = parts[1];
            String key = parts[2];
            String method = requestContext.getMethod();

            if (!presignGenerator.verifySignature(method, bucket, key, amzDate, expires, signature)) {
                requestContext.abortWith(errorResponse(403, "SignatureDoesNotMatch",
                        "The request signature we calculated does not match the signature you provided."));
            }
        }
    }

    /**
     * Whether the request is a browser's CORS preflight: an {@code OPTIONS} naming its {@code Origin} and the
     * {@code Access-Control-Request-Method} it asks about. It is signed with nothing, even when its URL is a presigned
     * one carrying the {@code X-Amz-Credential} of the request it asks about.
     */
    public static boolean isCorsPreflight(ContainerRequestContext requestContext) {
        return "OPTIONS".equalsIgnoreCase(requestContext.getMethod())
                && hasText(requestContext.getHeaderString("Origin"))
                && hasText(requestContext.getHeaderString("Access-Control-Request-Method"));
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private boolean verifySigV4Signature(ContainerRequestContext requestContext,
                                        String signature, String secretKey) {
        try {
            MultivaluedMap<String, String> queryParams = ResteasyRequests.queryParameters(requestContext);
            String credential = queryParams.getFirst("X-Amz-Credential");
            String amzDate = queryParams.getFirst("X-Amz-Date");
            String signedHeaders = queryParams.getFirst("X-Amz-SignedHeaders");

            String decodedCredential = URLDecoder.decode(credential, StandardCharsets.UTF_8);
            String[] credParts = decodedCredential.split("/");
            boolean asymmetric = SigV4aSignature.ALGORITHM.equals(queryParams.getFirst("X-Amz-Algorithm"));
            if (credParts.length < (asymmetric ? 4 : 5)) {
                return false;
            }
            // A SigV4A scope is <akid>/<date>/<service>/aws4_request, with no region segment.
            String date = credParts[1];
            String region = asymmetric ? null : credParts[2];
            // A SigV4A presign names its region in the region set; one region there is the one in its host.
            String hostRegion = asymmetric ? singleRegion(queryParams.getFirst("X-Amz-Region-Set")) : region;
            String service = asymmetric ? credParts[2] : credParts[3];
            String credentialScope = asymmetric
                    ? date + "/" + service + "/aws4_request"
                    : date + "/" + region + "/" + service + "/aws4_request";

            // Build canonical headers from signed headers
            URI requestUri = requestContext.getProperty(S3VirtualHostFilter.ORIGINAL_REQUEST_URI_PROPERTY) instanceof URI uri
                    ? uri
                    : requestContext.getUriInfo().getRequestUri();
            String authority = S3VirtualHostFilter.resolveHost(requestContext.getHeaderString("Host"),
                    requestContext.getHeaderString("X-Forwarded-Host"), requestUri);

            // Canonical request: the wire path, since a leading-slash key travels (and is
            // signed) as a double slash that JAX-RS would otherwise collapse.
            String path = S3HeaderSignatureFilter.signedPath(currentVertxRequest, requestUri);
            String canonicalQueryString = buildCanonicalQueryString(queryParams);
            String payloadHash = requestContext.getHeaderString("x-amz-content-sha256");
            if (payloadHash == null) {
                payloadHash = queryParams.getFirst("X-Amz-Content-Sha256");
            }
            if (payloadHash == null) {
                payloadHash = "UNSIGNED-PAYLOAD";
            }
            String finalPayloadHash = payloadHash;
            // Derived once: only the host in the canonical request changes from one candidate to the next.
            byte[] signingKey = asymmetric ? null
                    : SigV4RequestValidator.deriveSigningKey(secretKey, date, region, service);
            Predicate<String> sigV4aVerifier = asymmetric
                    ? SigV4aSignature.verifier(secretKey, credParts[0], signature) : null;
            SignedHostCheck signedFor = host -> {
                String canonicalRequest = S3PresignedCanonicalRequest.build(
                        requestContext.getMethod(), path, canonicalQueryString, signedHeaders,
                        header -> "host".equals(header) ? host : requestContext.getHeaderString(header),
                        finalPayloadHash);
                if (asymmetric) {
                    return sigV4aVerifier.test(S3PresignedCanonicalRequest.stringToSign(
                            SigV4aSignature.ALGORITHM, amzDate, credentialScope, canonicalRequest));
                }
                String stringToSign = S3PresignedCanonicalRequest.stringToSign(
                        amzDate, credentialScope, canonicalRequest);
                String expectedSignature = SigV4RequestValidator.hexEncode(
                        SigV4RequestValidator.hmacSha256(signingKey, stringToSign));
                return MessageDigest.isEqual(
                        expectedSignature.getBytes(StandardCharsets.UTF_8),
                        signature.getBytes(StandardCharsets.UTF_8));
            };
            if (signedFor.test(authority)) {
                return true;
            }
            for (String flociAuthority : relayedFlociAuthorities(requestContext, authority, hostRegion)) {
                if (signedFor.test(flociAuthority)) {
                    return true;
                }
            }
            return false;

        } catch (Exception e) {
            LOG.debugv("Presigned SigV4 signature verification failed: {0}", e.getMessage());
            return false;
        }
    }

    /** The region a SigV4A region set names when it names exactly one, or null. */
    private static String singleRegion(String regionSet) {
        if (regionSet == null) {
            return null;
        }
        String decoded = URLDecoder.decode(regionSet, StandardCharsets.UTF_8).trim();
        return decoded.isEmpty() || decoded.contains(",") || decoded.contains("*") ? null : decoded;
    }

    /** Whether the presigned signature was made for a request with this {@code Host}. */
    @FunctionalInterface
    private interface SignedHostCheck {
        boolean test(String host) throws Exception;
    }

    /**
     * For a presigned request a CloudFront distribution relays to its S3 origin, the hosts under Floci's own endpoint
     * for the origin's bucket, which a client configured with Floci's endpoint signs for in place of the AWS host
     * the relay sends. Empty for any other request, and for a relayed one whose host names no bucket.
     */
    private Set<String> relayedFlociAuthorities(ContainerRequestContext requestContext, String authority,
                                                String region) {
        if (!presignRelay.marks(requestContext.getHeaderString(S3PresignRelay.HEADER))) {
            return Set.of();
        }
        String bucket = virtualHostFilter.bucketOf(authority);
        if (bucket == null) {
            return Set.of();
        }
        Set<Integer> ports = new LinkedHashSet<>();
        // The relay always sends this, empty when the viewer named no port.
        String viewerPort = requestContext.getHeaderString(S3PresignRelay.VIEWER_PORT_HEADER);
        if (viewerPort != null && viewerPort.matches("[0-9]{1,5}")) {
            ports.add(Integer.parseInt(viewerPort));
        }
        if (currentVertxRequest != null && currentVertxRequest.getCurrent() != null
                && currentVertxRequest.getCurrent().request().localAddress() != null) {
            ports.add(currentVertxRequest.getCurrent().request().localAddress().port());
        }
        return virtualHostFilter.flociBucketAuthorities(bucket, region, ports);
    }

    private String resolveSecretKey(String accessKeyId) {
        return resolveSecretKey(accessKeyId, null);
    }

    private String resolveSecretKey(String accessKeyId, String sessionToken) {
        if (LEGACY_ACCESS_KEY_ID.equals(accessKeyId)) {
            return LEGACY_SECRET_KEY;
        }
        if (iamService != null) {
            Optional<String> registered = iamService.findSecretKey(accessKeyId, sessionToken);
            if (registered.isPresent()) {
                return registered.get();
            }
            // Deliberately no fallback for a bare 12-digit account ID here: AccountResolver
            // reads a 12-digit access key ID as the request's account directly, so trusting an
            // unregistered numeric key paired with the well-known "test" secret would let any
            // client forge a signed request for an arbitrary account under S3 auth enforcement.
            // A launched container's owning-account placeholder credentials (see
            // LaunchedContainerAwsEnv) are therefore not honored by this enforced path either;
            // they only work where no signature is required (auth enforcement disabled).
            return null;
        }
        return null;
    }

    /**
     * Builds the SigV4 canonical query string from the framework's decoded query parameters:
     * URI-encode each name and value, exclude {@code X-Amz-Signature}, and sort by encoded
     * name and then by encoded value. Package-private for unit testing.
     */
    static String buildCanonicalQueryString(MultivaluedMap<String, String> decodedParams) {
        List<String[]> encodedParams = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : decodedParams.entrySet()) {
            if ("X-Amz-Signature".equals(entry.getKey())) {
                continue;
            }
            String encodedName = SigV4Canonicalization.uriEncode(entry.getKey());
            for (String value : entry.getValue()) {
                encodedParams.add(new String[]{encodedName, SigV4Canonicalization.uriEncode(value)});
            }
        }
        encodedParams.sort(Comparator.comparing((String[] p) -> p[0]).thenComparing(p -> p[1]));
        return encodedParams.stream()
                .map(p -> p[0] + "=" + p[1])
                .collect(Collectors.joining("&"));
    }

    /**
     * Canonicalizes a signed header value per SigV4: trim, then collapse sequential spaces to
     * a single space. Package-private for unit testing.
     */
    static String canonicalizeHeaderValue(String value) {
        return value == null ? "" : value.trim().replaceAll(" +", " ");
    }

    static List<String> unsignedHeadersRequiringSignature(Set<String> requestHeaderNames, String signedHeaders) {
        Set<String> normalizedSignedHeaders = List.of(signedHeaders.split(";"))
                .stream()
                .map(name -> name.toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());

        return requestHeaderNames.stream()
                .map(name -> name.toLowerCase(Locale.ROOT))
                .filter(name -> CHECKSUM_HEADERS_REQUIRING_SIGNATURE.contains(name) || name.startsWith("x-amz-meta-")
                        // A signed Range makes S3 require the If-Range that qualifies it to be signed too.
                        || ("if-range".equals(name) && normalizedSignedHeaders.contains("range")))
                .filter(name -> !normalizedSignedHeaders.contains(name))
                .distinct()
                .sorted()
                .toList();
    }

    /** S3's XML error document; also the shape the ingress filter uses to refuse an S3-signed request. */
    public static Response errorResponse(int status, String code, String message) {
        String xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("Error")
                  .elem("Code", code)
                  .elem("Message", message)
                .end("Error")
                .build();
        return Response.status(status).entity(xml).type(MediaType.APPLICATION_XML).build();
    }

    private static Response headersNotSignedResponse(List<String> headerNames) {
        String xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("Error")
                  .elem("Code", "AccessDenied")
                  .elem("Message", "There were headers present in the request which were not signed")
                  .elem("HeadersNotSigned", String.join(",", headerNames))
                .end("Error")
                .build();
        return Response.status(403).entity(xml).type(MediaType.APPLICATION_XML).build();
    }
}
