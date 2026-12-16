package io.floci.aws.core.common.auth;

import io.floci.aws.core.common.StarWildcard;
import io.floci.aws.core.common.auth.SigV4SignedRequest.Freshness;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.OwnedSecretKey;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.vertx.core.MultiMap;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_ACCESS_KEY_ID;
import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_SECRET_KEY;

/**
 * Authenticates an HTTP request by the SigV4 signature it carries, in its {@code Authorization} header or in a
 * presigned query, against the secret of a key Floci issued: the scope names the service and the region that serves
 * the request, the signing time is fresh, the host is signed, and the signature covers the request. A SigV4a signature
 * is taken for a region set that covers the region. Lifted out of {@code LambdaWebIamAuth} (Lambda Web endpoints),
 * which carried it as its own, for any HTTP endpoint Floci serves that takes SigV4.
 */
public final class SigV4HttpRequestAuthenticator {

    private static final Logger LOG = Logger.getLogger(SigV4HttpRequestAuthenticator.class);
    private static final String SECURITY_TOKEN = "X-Amz-Security-Token";
    private static final String REGION_SET = "X-Amz-Region-Set";

    private final IamService iamService;

    public SigV4HttpRequestAuthenticator(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * What the check reads from a request.
     *
     * @param signedPath  the path as the signer signed it, which a service may normalize from the one sent
     * @param rawQuery    the query as sent, still URL-encoded, or null
     * @param payloadHash the hex SHA-256 the signature covers for the payload, as the service takes it
     */
    public record Request(String method, String signedPath, String rawQuery, MultiMap headers, MultiMap params,
                          String payloadHash) {
    }

    /** A signature and the session token and, for SigV4a, the region set that came with it. */
    private record Signed(SigV4SignedRequest request, String sessionToken, boolean asymmetric, String regionSet) {
    }

    /**
     * {@code rawQuery} as sent, without the parameters a presigned signature travels in, SigV4a's region set among
     * them; null when no other parameter is left. For a front that relays a request whose signature it checked to a
     * backend that refuses parameters it doesn't know.
     */
    public static String withoutPresignedSignature(String rawQuery) {
        if (isBlank(rawQuery)) {
            return null;
        }
        String kept = Arrays.stream(rawQuery.split("&"))
                .filter(pair -> !isPresignParameter(parameterName(pair)))
                .collect(Collectors.joining("&"));
        return kept.isEmpty() ? null : kept;
    }

    private static String parameterName(String pair) {
        String name = pair.split("=", 2)[0];
        try {
            return QueryStringDecoder.decodeComponent(name);
        } catch (IllegalArgumentException e) {
            // Not a parameter a signature could have been read from.
            return name;
        }
    }

    // As the check reads them, whatever their case.
    private static boolean isPresignParameter(String name) {
        return REGION_SET.equalsIgnoreCase(name)
                || SigV4SignedRequest.PRESIGN_PARAMETERS.stream().anyMatch(name::equalsIgnoreCase);
    }

    /**
     * The access key that signed the request for {@code service} in {@code region}, or null when no signature holds.
     * A failure inside Floci computing the signature is thrown rather than taken for a refusal.
     */
    public String authenticate(Request request, String service, String region) {
        Signed found = signed(request);
        if (found == null) {
            return null;
        }
        SigV4SignedRequest signed = found.request();
        CredentialScope scope = found.asymmetric()
                ? CredentialScope.parseSigV4a(signed.credential()) : CredentialScope.parse(signed.credential());
        if (scope == null || !service.equals(scope.service())
                || !(found.asymmetric() ? regionSetCovers(found.regionSet(), region) : region.equals(scope.region()))
                || !signed.amzDate().startsWith(scope.date())
                || !SigV4RequestValidator.containsHeader(signed.signedHeaders(), "host")
                || signed.freshness(Instant.now()) != Freshness.FRESH) {
            return null;
        }
        // AWS refuses SigV4a from temporary credentials, which it takes in SigV4.
        if (found.asymmetric() && IamService.isTemporaryAccessKey(scope.accessKeyId())) {
            return null;
        }
        String secretKey = secretKey(scope.accessKeyId(), found.sessionToken());
        if (secretKey == null) {
            LOG.debugv("A signed request for {0} names an unknown access key {1}", service,
                    SigV4RequestValidator.sanitizeForLog(scope.accessKeyId()));
            return null;
        }
        String canonicalHeaders = SigV4Canonicalization.canonicalHeaders(signed.signedHeaders(),
                name -> String.join(",", request.headers().getAll(name)));
        String canonicalQuery;
        try {
            canonicalQuery = SigV4Canonicalization.canonicalQueryString(request.rawQuery(), signed.presigned());
        } catch (IllegalArgumentException e) {
            LOG.debugv("A signed request for {0} has a query that does not decode: {1}", service, e.getMessage());
            return null;
        }
        boolean matches;
        try {
            matches = SigV4Canonicalization.signatureMatches(request.method(), request.signedPath(), canonicalQuery,
                    canonicalHeaders, signed.signedHeaders(), request.payloadHash(), signed.amzDate(), scope,
                    secretKey, signed.signature());
        } catch (Exception e) {
            throw new IllegalStateException("Could not compute a SigV4 signature", e);
        }
        return matches ? scope.accessKeyId() : null;
    }

    /**
     * Whether a SigV4a region set covers {@code region}. AWS splits it on commas without trimming,
     * refuses a set with an empty entry, and matches each entry ignoring case with {@code *} as the
     * only wildcard.
     */
    public static boolean regionSetCovers(String regionSet, String region) {
        if (regionSet == null) {
            return false;
        }
        List<String> entries = Arrays.asList(regionSet.split(",", -1));
        if (entries.contains("")) {
            return false;
        }
        String lowerRegion = region.toLowerCase(Locale.ROOT);
        return entries.stream().anyMatch(entry -> StarWildcard.matches(entry.toLowerCase(Locale.ROOT), lowerRegion));
    }

    /**
     * The header signature, or the presigned query when there is no {@code Authorization} header.
     * The header wins over the query, as on AWS. The session token and the region set are read
     * from where the signature is.
     */
    private static Signed signed(Request request) {
        String authorization = request.headers().get("Authorization");
        if (isBlank(authorization)) {
            MultiMap params = request.params();
            String algorithm = params.get("X-Amz-Algorithm");
            boolean asymmetric = SigV4aSignature.ALGORITHM.equals(algorithm);
            if (!asymmetric && !SigV4SignedRequest.ALGORITHM.equals(algorithm)) {
                return null;
            }
            SigV4SignedRequest presigned = SigV4SignedRequest.fromQuery(params::get);
            return presigned == null ? null
                    : new Signed(presigned, params.get(SECURITY_TOKEN), asymmetric, params.get(REGION_SET));
        }
        String amzDate = request.headers().get("X-Amz-Date");
        SigV4SignedRequest header = SigV4SignedRequest.fromHeader(authorization, amzDate);
        if (header != null) {
            return new Signed(header, request.headers().get(SECURITY_TOKEN), false, null);
        }
        SigV4SignedRequest asymmetric = SigV4SignedRequest.fromHeader(authorization, amzDate,
                SigV4aSignature.ALGORITHM);
        return asymmetric == null ? null : new Signed(asymmetric, request.headers().get(SECURITY_TOKEN), true,
                request.headers().get(REGION_SET));
    }

    /**
     * The secret of a key Floci issued, when the session token fits it. The local {@code test} key
     * signs with {@code test}.
     */
    private String secretKey(String accessKeyId, String sessionToken) {
        if (LEGACY_ACCESS_KEY_ID.equals(accessKeyId)) {
            return LEGACY_SECRET_KEY;
        }
        if (SessionTokenCheck.of(iamService, accessKeyId, sessionToken) != SessionTokenCheck.VALID) {
            return null;
        }
        return iamService.findSecretKeyInAnyAccount(accessKeyId, sessionToken)
                .map(OwnedSecretKey::secretAccessKey)
                .orElse(null);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
