package io.floci.aws.core.common.auth;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.SigV4HeaderSignatureFilter;
import io.floci.aws.services.iam.IamService;
import org.jboss.logging.Logger;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Verifies AWS SigV4 presigned-URL auth tokens: a GET request against the target's own
 * hostname, signed with SigV4 query-parameter signing and an empty body, per AWS's
 * presigned-URL scheme. This is the IAM-auth mechanism shared by the ElastiCache and RDS
 * (and, via {@code RdsSigV4Validator}, Redshift) TCP proxies.
 *
 * <p>Extracted from {@code SigV4Validator} (ElastiCache) and {@code RdsSigV4Validator}
 * (RDS), whose only real differences are the identity query parameter name
 * ({@code User} vs {@code DBUser}), whether that parameter must be present at all, and
 * the exact string each signs as the canonical {@code host} header. Callers resolve the
 * token's host/authority themselves (ElastiCache signs only the cluster hostname, RDS
 * signs {@code host:port}) and pass the result in here.
 *
 * <p>{@link #verifyFromAnyAccount} verifies a token whose signer signed another method and whose key any account may
 * hold, as an Amazon Bedrock short-term API key is.
 */
public final class SigV4RequestValidator {

    private static final Logger LOG = Logger.getLogger(SigV4RequestValidator.class);
    private static final Pattern UNSAFE_IN_A_LOG_LINE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");
    private static final DateTimeFormatter DATETIME_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    /**
     * Well-known local-dev credential pair used pervasively by default AWS SDK clients
     * (AwsBasicCredentials.create("test", "test")) against this emulator. Every site that honors it
     * reads it from here. Deliberately not a fallback for any other unregistered access key, only
     * this exact, already-public pair is honored.
     */
    public static final String LEGACY_ACCESS_KEY_ID = "test";
    public static final String LEGACY_SECRET_KEY = "test";
    /** The SHA-256 of an empty payload, which a presigned token's request, carrying no body, signs. */
    private static final String EMPTY_PAYLOAD_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private final IamService iamService;

    public SigV4RequestValidator(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * Verifies a SigV4 presigned-URL token's required parameters, expiry, identity, and
     * signature.
     *
     * @param rawQuery the token's raw (still URL-encoded) query string
     * @param canonicalHostHeaderValue the exact string the caller signed as the canonical
     *                                 {@code host} header, e.g. the cluster ID for
     *                                 ElastiCache or {@code host:port} for RDS
     * @param identityParamName the query parameter carrying the caller's identity, e.g.
     *                          {@code User} or {@code DBUser}
     * @param identityRequired whether the token must include {@code identityParamName},
     *                         independent of whether an expected value was supplied
     * @param expectedIdentityValue the identity value to require a match against, or null
     *                              to skip the identity check entirely
     * @param logLabel short label prefixed to this validator's debug log lines, e.g.
     *                {@code "IAM token"} or {@code "RDS IAM token"}
     * @return true if the token is well-formed, not expired, identity matches (when
     *         checked), and the signature is valid
     */
    public boolean validate(String rawQuery, String canonicalHostHeaderValue, String identityParamName,
                             boolean identityRequired, String expectedIdentityValue, String logLabel) {
        return validate(rawQuery, canonicalHostHeaderValue, identityParamName, identityRequired,
                expectedIdentityValue, logLabel, null);
    }

    /**
     * As above, for a caller that knows which account owns the target: a long-term access key is
     * accepted only when that account holds it. A proxy checks tokens on its own thread, outside
     * any request, where the plain lookup sees the default account rather than the owner's.
     *
     * @param ownerAccountId the account that owns the target, or null to look the key up in the
     *                       calling request's account
     */
    public boolean validate(String rawQuery, String canonicalHostHeaderValue, String identityParamName,
                             boolean identityRequired, String expectedIdentityValue, String logLabel,
                             String ownerAccountId) {
        return validate(rawQuery, canonicalHostHeaderValue, "connect", identityParamName, identityRequired,
                expectedIdentityValue, logLabel, ownerAccountId, Duration.ZERO);
    }

    /**
     * As above, for a token whose {@code Action} is not {@code connect} and whose service accepts
     * it for a while after it expires: Aurora DSQL signs {@code DbConnect} and
     * {@code DbConnectAdmin}, and takes a token up to 5 seconds past its expiry.
     *
     * @param expectedAction the {@code Action} the token must carry
     * @param expiryGrace how long after its expiry the token is still accepted
     */
    public boolean validate(String rawQuery, String canonicalHostHeaderValue, String expectedAction,
                             String identityParamName, boolean identityRequired, String expectedIdentityValue,
                             String logLabel, String ownerAccountId, Duration expiryGrace) {
        try {
            List<QueryParameter> parameters = decodeQuery(rawQuery);
            String action = findParam(parameters, "Action");
            String identity = findParam(parameters, identityParamName);
            String dateTime = findParam(parameters, "X-Amz-Date");
            String expires = findParam(parameters, "X-Amz-Expires");
            String credential = findParam(parameters, "X-Amz-Credential");
            String signedHeaders = findParam(parameters, "X-Amz-SignedHeaders");
            String signature = findParam(parameters, "X-Amz-Signature");

            if (!expectedAction.equals(action) || (identityRequired && identity == null) || dateTime == null
                    || expires == null || credential == null || signedHeaders == null || signature == null) {
                LOG.debugv("{0} missing required SigV4 parameters", logLabel);
                return false;
            }

            if (expectedIdentityValue != null && !expectedIdentityValue.equals(identity)) {
                LOG.debugv("{0} {1} mismatch: expected={2}, got={3}",
                        logLabel, identityParamName, sanitizeForLog(expectedIdentityValue), sanitizeForLog(identity));
                return false;
            }

            Optional<Instant> expiry = expiry(dateTime, expires);
            if (expiry.isEmpty()) {
                LOG.debugv("{0} has a date or expiry that does not parse", logLabel);
                return false;
            }
            if (Instant.now().minus(expiryGrace).isAfter(expiry.get())) {
                LOG.debugv("{0} expired", logLabel);
                return false;
            }
            if (notYetCurrent(expiry.get(), expires)) {
                LOG.debugv("{0} is signed for a time not yet current", logLabel);
                return false;
            }

            String[] credParts = credential.split("/");
            if (credParts.length < 5) {
                return false;
            }
            String accessKeyId = credParts[0];
            String date = credParts[1];
            String region = credParts[2];
            String service = credParts[3];

            String secretKey;
            if (LEGACY_ACCESS_KEY_ID.equals(accessKeyId)) {
                secretKey = LEGACY_SECRET_KEY;
            } else {
                Optional<String> registeredSecretKey = registeredSecretKey(
                        accessKeyId, findParam(parameters, "X-Amz-Security-Token"), ownerAccountId);
                if (registeredSecretKey.isEmpty()) {
                    LOG.debugv("{0} references unregistered access key={1}", logLabel, sanitizeForLog(accessKeyId));
                    return false;
                }
                secretKey = registeredSecretKey.get();
            }

            boolean valid = signatureMatches(parameters, "GET", canonicalHostHeaderValue, secretKey, dateTime, date,
                    region, service, signature);
            if (!valid) {
                LOG.debugv("{0} signature mismatch for accessKey={1}", logLabel, sanitizeForLog(accessKeyId));
            }
            return valid;

        } catch (Exception e) {
            LOG.debugv("{0} validation error: {1}", logLabel, sanitizeForLog(e.getMessage()));
            return false;
        }
    }

    /**
     * What a presigned token's signer signed besides its query string, a request to {@code /} with no body: its method
     * and the value of its {@code host} header, the only header signed; the {@code Action} the token has to carry, the
     * service its credential scope has to name, and the longest it may be presigned for.
     */
    public record PresignedRequest(String method, String host, String action, String service, Duration maxExpiry) {
    }

    /**
     * The key a presigned token was signed with, as its query names it: its access key id, the session token it
     * carried, null for a long-term key, its credential scope's Region and the whole {@code X-Amz-Credential}, and the
     * account holding it, null for a temporary key, whose session records its own, and for the legacy key.
     */
    public record SignedToken(String accessKeyId, String sessionToken, String region, String credential,
                              String keyAccountId) {
    }

    /**
     * Verifies a presigned token signed as {@code request} with any account's key, as a bearer token that names no
     * account is: its {@code Action}, its algorithm, its credential scope's service and date, that only {@code host}
     * is signed, that it is presigned for no longer than the request allows, is signed for no time later than the
     * clock skew allows and has not expired, and its signature, with the secret of the active long-term key or the
     * live session it names, whichever account holds it. A parameter the token carries outside its signature is the
     * caller's to take off {@code rawQuery} first.
     *
     * @return the key it was signed with, or empty when any of that does not hold
     */
    public Optional<SignedToken> verifyFromAnyAccount(String rawQuery, PresignedRequest request, String logLabel) {
        try {
            List<QueryParameter> parameters = decodeQuery(rawQuery);
            String dateTime = findParam(parameters, "X-Amz-Date");
            String expires = findParam(parameters, "X-Amz-Expires");
            String credential = findParam(parameters, "X-Amz-Credential");
            String signature = findParam(parameters, "X-Amz-Signature");
            if (!request.action().equals(findParam(parameters, "Action"))
                    || !"AWS4-HMAC-SHA256".equals(findParam(parameters, "X-Amz-Algorithm"))
                    || !"host".equals(findParam(parameters, "X-Amz-SignedHeaders"))
                    || dateTime == null || expires == null || credential == null || signature == null) {
                LOG.debugv("{0} missing required SigV4 parameters", logLabel);
                return Optional.empty();
            }
            String[] scope = credential.split("/", -1);
            if (scope.length != 5 || scope[0].isEmpty() || !dateTime.startsWith(scope[1]) || scope[2].isEmpty()
                    || !request.service().equals(scope[3]) || !"aws4_request".equals(scope[4])) {
                LOG.debugv("{0} has a credential scope that is not one of {1}", logLabel, request.service());
                return Optional.empty();
            }
            Optional<Instant> expiry = expiry(dateTime, expires);
            if (expiry.isEmpty() || Integer.parseInt(expires) < 1
                    || Integer.parseInt(expires) > request.maxExpiry().toSeconds()) {
                LOG.debugv("{0} has a date or expiry that does not parse or is out of range", logLabel);
                return Optional.empty();
            }
            if (Instant.now().isAfter(expiry.get())) {
                LOG.debugv("{0} expired", logLabel);
                return Optional.empty();
            }
            if (notYetCurrent(expiry.get(), expires)) {
                LOG.debugv("{0} is signed for a time not yet current", logLabel);
                return Optional.empty();
            }
            String sessionToken = findParam(parameters, "X-Amz-Security-Token");
            Optional<IamService.OwnedSecretKey> key = LEGACY_ACCESS_KEY_ID.equals(scope[0])
                    ? Optional.of(new IamService.OwnedSecretKey(LEGACY_SECRET_KEY, null))
                    : iamService.findSecretKeyInAnyAccount(scope[0], sessionToken);
            if (key.isEmpty()) {
                LOG.debugv("{0} references unregistered access key={1}", logLabel, sanitizeForLog(scope[0]));
                return Optional.empty();
            }
            if (!signatureMatches(parameters, request.method(), request.host(), key.get().secretAccessKey(), dateTime,
                    scope[1], scope[2], scope[3], signature)) {
                LOG.debugv("{0} signature mismatch for accessKey={1}", logLabel, sanitizeForLog(scope[0]));
                return Optional.empty();
            }
            return Optional.of(new SignedToken(scope[0], sessionToken, scope[2], credential, key.get().accountId()));
        } catch (IllegalArgumentException | DateTimeException e) {
            // A parameter that does not decode or parse makes the token unusable; anything else, such as a failed
            // key lookup, is the server's and propagates rather than being answered as a bad key.
            LOG.debugv("{0} validation error: {1}", logLabel, sanitizeForLog(e.getMessage()));
            return Optional.empty();
        }
    }

    /**
     * Whether {@code signature} is the one SigV4 gives a presigned request of {@code method} to {@code /} with no body,
     * signing only its {@code host} header, signed with {@code secretKey} for the credential scope of {@code date},
     * {@code region} and {@code service}; compared in constant time.
     */
    private static boolean signatureMatches(List<QueryParameter> parameters, String method, String host,
                                            String secretKey, String dateTime, String date, String region,
                                            String service, String signature) {
        String canonicalRequest = method + "\n/\n"
                + canonicalQueryString(parameters) + "\n"
                + "host:" + host + "\n\n"
                + "host\n"
                + EMPTY_PAYLOAD_SHA256;
        String stringToSign = "AWS4-HMAC-SHA256\n"
                + dateTime + "\n"
                + date + "/" + region + "/" + service + "/aws4_request\n"
                + Digests.sha256Hex(canonicalRequest);
        String expectedSignature;
        try {
            expectedSignature = hexEncode(hmacSha256(deriveSigningKey(secretKey, date, region, service),
                    stringToSign));
        } catch (Exception e) {
            // HMAC-SHA256 is a JDK default, so failing to compute one is the server's fault, never the token's.
            throw new IllegalStateException("Could not compute a SigV4 signature", e);
        }
        return MessageDigest.isEqual(expectedSignature.getBytes(StandardCharsets.UTF_8),
                signature.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * A temporary key's owner is null: its session is found whichever account issued it, as
     * {@link IamService#findSecretKey(String, String)} finds it.
     */
    private Optional<String> registeredSecretKey(String accessKeyId, String sessionToken, String ownerAccountId) {
        if (ownerAccountId == null) {
            return iamService.findSecretKey(accessKeyId, sessionToken);
        }
        return iamService.findSecretKeyInAnyAccount(accessKeyId, sessionToken)
                .filter(key -> key.accountId() == null || ownerAccountId.equals(key.accountId()))
                .map(IamService.OwnedSecretKey::secretAccessKey);
    }

    private record QueryParameter(String name, String value) {}

    /**
     * When a token stops being valid, before any grace its service allows: its {@code X-Amz-Date}
     * plus {@code X-Amz-Expires} seconds, or empty when either is missing or does not parse, the
     * seconds as an {@code int}. A caller that reports the expiry, as Aurora DSQL's hint does, reads
     * it here, so it reports the one {@link #validate} judged.
     */
    public static Optional<Instant> expiry(String rawQuery) {
        List<QueryParameter> parameters = decodeQuery(rawQuery);
        return expiry(findParam(parameters, "X-Amz-Date"), findParam(parameters, "X-Amz-Expires"));
    }

    /**
     * Whether a token expiring at {@code expiry}, {@code expires} seconds after it was signed, was signed for a time
     * later than Floci's clock allows, which AWS refuses as "Signature not yet current" (IAM User Guide, "Troubleshoot
     * SigV4"): one signed for a future date would otherwise be usable from now until that date's expiry.
     */
    private static boolean notYetCurrent(Instant expiry, String expires) {
        Instant signedAt = expiry.minusSeconds(Integer.parseInt(expires));
        return signedAt.isAfter(Instant.now().plus(SigV4HeaderSignatureFilter.MAX_CLOCK_SKEW));
    }

    private static Optional<Instant> expiry(String dateTime, String expires) {
        if (dateTime == null || expires == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(Instant.from(DATETIME_FMT.parse(dateTime)).plusSeconds(Integer.parseInt(expires)));
        } catch (DateTimeException | NumberFormatException ignored) {
            // A date or an expiry that does not parse sets no expiry, so the token it came with is
            // refused: one of more seconds than an int holds included, as validate always refused it.
            return Optional.empty();
        }
    }

    /**
     * The value of {@code name} in a token's query string, read as {@link #validate} reads it: the
     * first parameter whose percent-decoded name matches, its value decoded once. A caller that acts
     * on a parameter after validating the token reads it here, so it acts on what was verified: a
     * name spelled with a percent-encoded character, or a parameter given twice, cannot make it read
     * a different credential than the one the signature was checked with.
     */
    public static String queryParameter(String rawQuery, String name) {
        return findParam(decodeQuery(rawQuery), name);
    }

    /**
     * Every parameter of the token's query string, its name and value percent-decoded exactly once.
     * A session token is drawn from an alphabet that includes {@code +}, {@code /} and {@code =}, and
     * the presigner writes it percent-encoded once; decoding it again would turn every {@code +}
     * into a space, and a literal {@code %2B} into a {@code +}.
     */
    private static List<QueryParameter> decodeQuery(String rawQuery) {
        List<QueryParameter> parameters = new ArrayList<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            parameters.add(new QueryParameter(
                    decodeQueryComponent(eq >= 0 ? pair.substring(0, eq) : pair),
                    decodeQueryComponent(eq >= 0 ? pair.substring(eq + 1) : "")));
        }
        return parameters;
    }

    private static String findParam(List<QueryParameter> parameters, String name) {
        for (QueryParameter parameter : parameters) {
            if (parameter.name().equals(name)) {
                return parameter.value();
            }
        }
        return null;
    }

    /**
     * SigV4's canonical query string: every parameter but {@code X-Amz-Signature}, its name and
     * value each URI-encoded, sorted by encoded name and then by encoded value. Built from the
     * decoded parameters rather than the bytes on the wire, so it is the string the signer hashed
     * whichever valid percent-encoding the token travelled in.
     */
    private static String canonicalQueryString(List<QueryParameter> parameters) {
        return parameters.stream()
                .filter(parameter -> !"X-Amz-Signature".equals(parameter.name()))
                .map(parameter -> new QueryParameter(SigV4Canonicalization.uriEncode(parameter.name()),
                        SigV4Canonicalization.uriEncode(parameter.value())))
                .sorted(Comparator.comparing(QueryParameter::name).thenComparing(QueryParameter::value))
                .map(parameter -> parameter.name() + "=" + parameter.value())
                .collect(Collectors.joining("&"));
    }

    /**
     * Percent-decodes a query-string component without {@code URLDecoder}'s form-encoding rule that
     * a literal {@code +} means a space: SigV4 signers escape a space as {@code %20}, so a raw
     * {@code +} on the wire is a plus sign.
     */
    private static String decodeQueryComponent(String value) {
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    /**
     * Strips control characters (CR, LF, etc.) from an attacker-controlled value before it is
     * interpolated into a log line, preventing log injection / forged multi-line log entries.
     * Unicode's own line and paragraph separators go for the same reason, and format characters
     * such as a bidi override because they change how the rest of the line reads.
     */
    public static String sanitizeForLog(String value) {
        return value == null ? null : UNSAFE_IN_A_LOG_LINE.matcher(value).replaceAll("");
    }

    /** SigV4 canonical header value normalization: trim, then collapse whitespace runs to one space. */
    public static String normalizeHeaderValue(String value) {
        return value == null ? "" : value.trim().replaceAll("\\s+", " ");
    }

    /** Whether {@code name} appears among the semicolon-separated headers of {@code SignedHeaders}. */
    public static boolean containsHeader(String signedHeaders, String name) {
        for (String header : signedHeaders.split(";")) {
            if (name.equals(header)) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code value} looks like a SHA-256 hex digest: 64 hex characters. */
    public static boolean isSha256Hex(String value) {
        if (value.length() != 64) {
            return false;
        }
        for (int index = 0; index < value.length(); index++) {
            if (Character.digit(value.charAt(index), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Public so other SigV4 verifiers with a different canonical-request shape (e.g. S3's real
     * REST request signing in {@code PreSignedUrlFilter}) can reuse the crypto primitives below
     * without their own copy, even where they can't reuse {@link #validate}'s query-token flow.
     */
    public static byte[] deriveSigningKey(String secretKey, String date, String region,
                                          String service) throws Exception {
        byte[] kSecret = ("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8);
        byte[] kDate = hmacSha256(kSecret, date);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, service);
        return hmacSha256(kService, "aws4_request");
    }

    public static byte[] hmacSha256(byte[] key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    public static String hexEncode(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}
