package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.core.common.auth.CredentialScope;
import io.floci.aws.core.common.auth.SessionTokenCheck;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.core.common.auth.SigV4SignedRequest;
import io.floci.aws.services.iam.CallerIdentityArn;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.IamUser;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.HostAndPort;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_ACCESS_KEY_ID;
import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_SECRET_KEY;

/**
 * Verifies the SigV4 signature on an execute-api data-plane request, so a route or method whose
 * {@code authorizationType} is {@code AWS_IAM} actually requires a signed caller instead of merely
 * recording that it does.
 *
 * <p>Both signing placements real API Gateway accepts are handled: an {@code Authorization} header
 * and a presigned query string ({@code X-Amz-Algorithm=AWS4-HMAC-SHA256}). The canonical request is
 * rebuilt from the request exactly as it arrived (the raw path the client signed, its raw query
 * string, the headers named in {@code SignedHeaders}, and the SHA-256 of the body), and the derived
 * signature is compared in constant time. A REST or HTTP API's request is read as JAX-RS gives it, and a
 * WebSocket API's connection as its client asks to upgrade it ({@link Request#of(HttpServerRequest)}).
 *
 * <p>A temporary credential must also present the session token it was issued with, and a long-term
 * one must present none. {@link #checkSessionToken} checks this.
 *
 * <h2>Deliberate deviations from real AWS</h2>
 * <ul>
 *   <li><strong>No authorization, only authentication.</strong> A valid signature from any known
 *       access key is accepted here; {@code execute-api:Invoke} is not evaluated against the caller's
 *       IAM policies or a resource policy. Floci's IAM policy evaluation is opt-in and off by
 *       default, so gating the data plane on it would make the common case unusable. With IAM
 *       enforcement on, the verified caller of a REST API method, an HTTP API route or a WebSocket
 *       API's {@code $connect} route is authorized afterwards, in {@link ExecuteApiResourcePolicy}, by
 *       its own policies and the REST API's resource policy, where it has one.</li>
 *   <li><strong>The credential scope's region is not pinned</strong> to the API's region. Floci
 *       resolves a request's region <em>from</em> that scope, so pinning it would be circular.</li>
 *   <li>The well-known local-dev {@code test}/{@code test} credential pair is honoured, mirroring
 *       the identical fallback in {@code S3Service}, {@code PreSignedUrlFilter} and the
 *       ElastiCache/RDS validators. No other unregistered access key is accepted.</li>
 * </ul>
 */
@ApplicationScoped
public class ExecuteApiSigV4Authorizer {

    private static final Logger LOG = Logger.getLogger(ExecuteApiSigV4Authorizer.class);

    private static final String SIGNING_SERVICE = "execute-api";

    /** Where a temporary credential's session token rides: a header, or a presigned query parameter. */
    private static final String SECURITY_TOKEN = "X-Amz-Security-Token";

    private final IamService iamService;
    private final RegionResolver regionResolver;

    @Inject
    public ExecuteApiSigV4Authorizer(IamService iamService, RegionResolver regionResolver) {
        this.iamService = iamService;
        this.regionResolver = regionResolver;
    }

    /** Why a request was rejected. Dispatch maps this onto the wire error its API type uses. */
    public enum Failure {
        /** Nothing on the request even claims to be SigV4-signed. */
        MISSING,
        /** SigV4 credentials are present but unparsable, incomplete, or not scoped to execute-api. */
        MALFORMED,
        /** The credential names an access key this emulator has never issued. */
        UNKNOWN_KEY,
        /** A session token came that was not issued with the access key. */
        INVALID_TOKEN,
        /** The signing timestamp is outside the accepted window, or a presigned URL has expired. */
        EXPIRED,
        /** The signature does not match the one derived from the caller's secret key. */
        MISMATCH
    }

    /**
     * The caller behind a verified signature, as API Gateway surfaces it on the proxy event
     * ({@code requestContext.identity} on REST, {@code requestContext.authorizer.iam} on HTTP).
     */
    public record CallerIdentity(String accessKey, String accountId, String userArn, String userId) {}

    /**
     * A {@code null} failure means authorized, mirroring the authorizer results in dispatch. {@code credential} is
     * the credential whose signature verified ({@code accessKeyId/date/region/service/aws4_request}), read from
     * the header or from the presigned query, whichever carried the signature; null on a rejection. A later check
     * of this caller takes it from here: a presigned request may carry an {@code Authorization} header nothing
     * verified.
     */
    public record Result(Failure failure, String detail, CallerIdentity identity, String credential) {

        public boolean authorized() {
            return failure == null;
        }

        static Result rejected(Failure failure, String detail) {
            return new Result(failure, detail, null, null);
        }
    }

    /**
     * What the check reads of a request: a header by name, its values joined by commas when it came more than once,
     * and a query parameter's first value by name, decoded, each null when the request carries none; the query
     * string and the path as the client sent them; and the {@code host} the client signed.
     */
    public record Request(Function<String, String> header, Function<String, String> queryParameter, String rawQuery,
                          String rawPath, String host) {

        /**
         * A REST or HTTP API's request as JAX-RS gives it, its path the one the client signed
         * ({@code signedRequestPath}) where that differs from the one it reached Floci under.
         */
        static Request of(HttpHeaders headers, UriInfo uriInfo, String signedRequestPath) {
            MultivaluedMap<String, String> queryParameters = ResteasyRequests.queryParameters(uriInfo);
            URI requestUri = uriInfo.getRequestUri();
            return new Request(name -> headers == null ? null : headers.getHeaderString(name),
                    queryParameters::getFirst, requestUri.getRawQuery(),
                    signedRequestPath != null ? signedRequestPath : requestUri.getRawPath(),
                    hostHeader(headers == null ? null : headers.getHeaderString("Host"), requestUri));
        }

        /**
         * The request a WebSocket API's client asks to upgrade its connection with, copied as it stands, so the
         * check can run off the event loop: its headers, its query parameters, decoded as the signature's canonical
         * query decodes them (a literal {@code +} stays a plus), its query string and path, and the host it names,
         * from its {@code :authority} where an HTTP/2 request gives no {@code Host}.
         */
        public static Request of(HttpServerRequest request) {
            Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            request.headers().names()
                    .forEach(name -> headers.put(name, String.join(",", request.headers().getAll(name))));
            Map<String, String> queryParameters = SigV4Canonicalization.queryParameters(request.query());
            HostAndPort authority = request.authority();
            String host = headers.get("Host");
            if (isBlank(host) && authority != null) {
                host = authority.port() > 0 ? authority.host() + ":" + authority.port() : authority.host();
            }
            return new Request(headers::get, queryParameters::get, request.query(), request.path(), host);
        }
    }

    public Result authorize(String httpMethod, HttpHeaders headers, UriInfo uriInfo, byte[] body,
                            String signedRequestPath) {
        return authorize(httpMethod, () -> Request.of(headers, uriInfo, signedRequestPath), body);
    }

    /** As {@link #authorize(String, HttpHeaders, UriInfo, byte[], String)}, for a request read as {@code request}. */
    public Result authorize(String httpMethod, Request request, byte[] body) {
        return authorize(httpMethod, () -> request, body);
    }

    private Result authorize(String httpMethod, Supplier<Request> request, byte[] body) {
        try {
            return verify(httpMethod, request.get(), body);
        } catch (Exception e) {
            // A malformed credential, an unparsable date, an unsupported charset: every one of
            // these is a request we could not verify, and an unverifiable request is not
            // authorized. Logged rather than swallowed so an operational fault is diagnosable.
            LOG.debugv(e, "execute-api SigV4 verification failed to complete: {0}", e.getMessage());
            return Result.rejected(Failure.MALFORMED, "signature could not be verified");
        }
    }

    private Result verify(String httpMethod, Request request, byte[] body) throws Exception {
        Function<String, String> header = request.header();
        Function<String, String> queryParameter = request.queryParameter();
        String authorization = header.apply(HttpHeaders.AUTHORIZATION);
        boolean presigned = SigV4SignedRequest.ALGORITHM.equals(queryParameter.apply("X-Amz-Algorithm"));

        if (!presigned && (authorization == null || authorization.isBlank())) {
            return Result.rejected(Failure.MISSING, "request is not SigV4-signed");
        }

        SigV4SignedRequest signed = presigned
                ? SigV4SignedRequest.fromQuery(queryParameter::apply)
                : SigV4SignedRequest.fromHeader(authorization, amzDate(header));
        if (signed == null) {
            return Result.rejected(Failure.MALFORMED, "SigV4 credentials are incomplete");
        }

        CredentialScope scope = CredentialScope.parse(signed.credential());
        if (scope == null) {
            return Result.rejected(Failure.MALFORMED, "credential scope is malformed");
        }
        if (!SIGNING_SERVICE.equals(scope.service())) {
            return Result.rejected(Failure.MALFORMED,
                    "credential is scoped to service " + scope.service() + ", not " + SIGNING_SERVICE);
        }
        if (!signed.amzDate().startsWith(scope.date())) {
            return Result.rejected(Failure.MALFORMED, "credential scope date does not match X-Amz-Date");
        }

        // SigV4 requires host to be signed, and here it is what binds a signature to one API.
        // A virtual-host request carries its apiId only in the Host header: the path the client
        // signed is /{stage}/{route}, identical across every API on this emulator. Without host in
        // the canonical request, a signature minted for one API replays against any other API that
        // happens to expose the same stage and route.
        if (!SigV4RequestValidator.containsHeader(signed.signedHeaders(), "host")) {
            return Result.rejected(Failure.MALFORMED, "SignedHeaders does not cover host");
        }

        Result expiry = checkExpiry(signed);
        if (expiry != null) {
            return expiry;
        }

        String secretKey = resolveSecretKey(scope.accessKeyId());
        if (secretKey == null) {
            LOG.debugv("execute-api request references unregistered access key={0}",
                    SigV4RequestValidator.sanitizeForLog(scope.accessKeyId()));
            return Result.rejected(Failure.UNKNOWN_KEY, "access key is not registered");
        }

        Result sessionToken = checkSessionToken(scope.accessKeyId(), presigned
                ? queryParameter.apply(SECURITY_TOKEN)
                : header.apply(SECURITY_TOKEN));
        if (sessionToken != null) {
            return sessionToken;
        }

        String payloadHash = SigV4Canonicalization.payloadHash(header.apply("x-amz-content-sha256"),
                signed.signedHeaders(), body, presigned);
        String canonicalHeaders = SigV4Canonicalization.canonicalHeaders(signed.signedHeaders(),
                name -> "host".equals(name) ? request.host() : headerValue(header, name));
        String canonicalQueryString = SigV4Canonicalization.canonicalQueryString(request.rawQuery(), presigned);

        if (SigV4Canonicalization.signatureMatches(httpMethod, request.rawPath(), canonicalQueryString,
                canonicalHeaders,
                signed.signedHeaders(), payloadHash, signed.amzDate(), scope, secretKey, signed.signature())) {
            return new Result(null, null, resolveIdentity(scope.accessKeyId()), signed.credential());
        }

        LOG.debugv("execute-api SigV4 signature mismatch for accessKey={0}",
                SigV4RequestValidator.sanitizeForLog(scope.accessKeyId()));
        return Result.rejected(Failure.MISMATCH, "signature does not match");
    }

    /**
     * Real API Gateway rejects a header-signed request whose {@code X-Amz-Date} is more than five
     * minutes from the service's clock. Emulating it keeps a captured request from being replayed
     * indefinitely against a route the caller is testing authorization on.
     */
    private static Result checkExpiry(SigV4SignedRequest signed) {
        return switch (signed.freshness(Instant.now())) {
            case FRESH -> null;
            case MALFORMED_DATE -> Result.rejected(Failure.MALFORMED, "signature could not be verified");
            case BAD_EXPIRES -> Result.rejected(Failure.MALFORMED, "X-Amz-Expires is missing or out of range");
            case EXPIRED -> Result.rejected(Failure.EXPIRED, signed.presigned() ? "presigned request expired"
                    : "signature date " + signed.amzDate() + " is outside the accepted window");
            // A presigned URL signed in the future is still a forgery attempt, not a slow clock.
            case NOT_YET_VALID -> Result.rejected(Failure.EXPIRED, signed.presigned()
                    ? "presigned request is not yet valid"
                    : "signature date " + signed.amzDate() + " is outside the accepted window");
        };
    }

    /**
     * Resolves the secret backing an access key, or {@code null} when the credential is one this
     * emulator will not authenticate. Failing closed here is the point: an earlier revision of the
     * ElastiCache and RDS validators fell back to the access key id as its own secret, which let
     * any caller self-sign a request.
     *
     * <p>{@code findSecretKey} screens out an expired session and an inactive access key on its
     * own. {@code resolveAccountId} is required on top of it because a verified caller has to be
     * attributed to an account to reach the integration at all: a credential this emulator cannot
     * place in one is not something to authenticate. It rejects the same expired AssumeRole
     * credential and deactivated long-term key a second time, which is why those cases stay
     * covered whichever of the two gates moves.
     *
     * <p>The session token a temporary credential carries is checked separately, by
     * {@link #checkSessionToken}.
     */
    private String resolveSecretKey(String accessKeyId) {
        if (LEGACY_ACCESS_KEY_ID.equals(accessKeyId)) {
            return LEGACY_SECRET_KEY;
        }
        String callerAccount = iamService.resolveAccountId(accessKeyId).orElse(null);
        if (callerAccount == null) {
            LOG.debugv("execute-api request uses an expired or inactive credential: accessKey={0}",
                    SigV4RequestValidator.sanitizeForLog(accessKeyId));
            return null;
        }
        // Dispatch reads integrations in the API owner's account. Credentials remain owned by
        // the caller, who may belong to another account; only this lookup adopts that account.
        return RequestScopes.callAs(callerAccount,
                () -> iamService.findSecretKey(accessKeyId).orElse(null));
    }

    /**
     * Rejects a session token that does not fit the access key, returning {@code null} when there
     * is nothing to object to. AWS reads the token from where the signature is, the header or the
     * presigned query, and ignores it in the other place.
     */
    private Result checkSessionToken(String accessKeyId, String presented) {
        if (LEGACY_ACCESS_KEY_ID.equals(accessKeyId)) {
            return null;
        }
        return switch (SessionTokenCheck.of(iamService, accessKeyId, presented)) {
            case VALID -> null;
            case MISSING -> Result.rejected(Failure.UNKNOWN_KEY, "session token is missing or empty");
            case INVALID -> Result.rejected(Failure.INVALID_TOKEN, "session token was not issued with the access key");
        };
    }

    /**
     * Builds the caller for a signature that already verified. The {@code orElseGet} fallbacks are
     * reachable only for the legacy {@code test} credential: {@link #resolveSecretKey} has proved
     * every other accepted key resolves to a live account.
     */
    private CallerIdentity resolveIdentity(String accessKeyId) {
        String accountId = iamService.resolveAccountId(accessKeyId)
                .orElseGet(regionResolver::getAccountId);
        return RequestScopes.callAs(accountId, () -> {
            String userArn = CallerIdentityArn.of(iamService, regionResolver, accessKeyId, accountId);
            String userId = iamService.findAccessKey(accessKeyId)
                    .map(AccessKey::getUserName)
                    .flatMap(iamService::findUser)
                    .map(IamUser::getUserId)
                    .orElse(accessKeyId);
            return new CallerIdentity(accessKeyId, accountId, userArn, userId);
        });
    }

    /** The signing time of a header signature: {@code X-Amz-Date}, or {@code Date} when it is absent. */
    private static String amzDate(Function<String, String> header) {
        String amzDate = header.apply("X-Amz-Date");
        return isBlank(amzDate) ? header.apply("Date") : amzDate;
    }

    // ──────────────────────────── Canonical request ────────────────────────────

    private static String headerValue(Function<String, String> header, String name) {
        String value = header.apply(name);
        return value == null ? "" : value;
    }

    /**
     * The {@code host} value the client signed. Taken from the {@code Host} header the request
     * carried rather than from the resolved URI, because that is what the signer hashed; the URI
     * is only a fallback for callers (notably unit tests) that build a request without one.
     */
    private static String hostHeader(String host, URI requestUri) {
        if (host != null && !host.isBlank()) {
            return host;
        }
        int port = requestUri.getPort();
        return port > 0 && port != 80 && port != 443
                ? requestUri.getHost() + ":" + port
                : String.valueOf(requestUri.getHost());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
