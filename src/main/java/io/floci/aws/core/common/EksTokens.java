package io.floci.aws.core.common;

import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.core.common.auth.SigV4RequestValidator;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * EKS bearer tokens as {@code aws eks get-token} makes them: a presigned {@code sts:GetCallerIdentity} URL with the
 * cluster's name bound into the signature as the {@code x-k8s-aws-id} header, base64url-encoded and prefixed with
 * {@code k8s-aws-v1.}, the format the {@code aws-iam-authenticator} webhook in front of an EKS cluster expects; see
 * https://github.com/kubernetes-sigs/aws-iam-authenticator's token generator, which this mirrors. The verifier takes a
 * token as good for 15 minutes from its {@code X-Amz-Date}, whatever its {@code X-Amz-Expires} says.
 *
 * <p>Shared by the Lambda executor's kubeconfig {@code exec} handling and by AMP's scraper collectors, which are given
 * a token for their role's session.
 */
public final class EksTokens {

    /** How long a token is good for, from its signing: aws-iam-authenticator's verifier allows 15 minutes. */
    public static final int VALIDITY_SECONDS = 15 * 60;

    private static final String CLUSTER_ID_HEADER = "x-k8s-aws-id";
    private static final String TOKEN_PREFIX = "k8s-aws-v1.";
    /**
     * The {@code X-Amz-Expires} query value, as aws-iam-authenticator's token generator sends it. STS ignores it for
     * {@code GetCallerIdentity}; the verifier enforces {@link #VALIDITY_SECONDS} off {@code X-Amz-Date} instead.
     */
    private static final int PRESIGN_QUERY_EXPIRES_SECONDS = 60;
    private static final String EMPTY_BODY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter AMZ_DATE_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    private EksTokens() {
    }

    /**
     * A token for cluster {@code clusterName}, signed at {@code now} with the given keys for the STS endpoint of
     * {@code region}.
     *
     * @param sessionToken the session's token, or null for a long-term key
     */
    public static String mint(String clusterName, String region, String accessKeyId, String secretAccessKey,
                              String sessionToken, Instant now) {
        String amzDate = AMZ_DATE.format(now);
        String dateStamp = AMZ_DATE_STAMP.format(now);
        String host = AwsEndpoints.host("sts", region);
        String credentialScope = dateStamp + "/" + region + "/sts/aws4_request";
        String signedHeaders = "host;" + CLUSTER_ID_HEADER;

        TreeMap<String, String> queryParams = new TreeMap<>();
        queryParams.put("Action", "GetCallerIdentity");
        queryParams.put("Version", "2011-06-15");
        queryParams.put("X-Amz-Algorithm", "AWS4-HMAC-SHA256");
        queryParams.put("X-Amz-Credential", accessKeyId + "/" + credentialScope);
        queryParams.put("X-Amz-Date", amzDate);
        queryParams.put("X-Amz-Expires", String.valueOf(PRESIGN_QUERY_EXPIRES_SECONDS));
        queryParams.put("X-Amz-SignedHeaders", signedHeaders);
        if (sessionToken != null && !sessionToken.isBlank()) {
            queryParams.put("X-Amz-Security-Token", sessionToken);
        }

        String canonicalQueryString = queryParams.entrySet().stream()
                .map(e -> SigV4Canonicalization.uriEncode(e.getKey()) + "="
                        + SigV4Canonicalization.uriEncode(e.getValue()))
                .collect(Collectors.joining("&"));

        // Sorted by header name ("host" < "x-k8s-aws-id"), matching X-Amz-SignedHeaders above.
        String canonicalHeaders = "host:" + host + "\n" + CLUSTER_ID_HEADER + ":" + clusterName + "\n";
        String canonicalRequest = "GET\n/\n" + canonicalQueryString + "\n"
                + canonicalHeaders + "\n" + signedHeaders + "\n" + EMPTY_BODY_SHA256;

        String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + credentialScope + "\n"
                + Digests.sha256Hex(canonicalRequest);
        String signature;
        try {
            byte[] signingKey = SigV4RequestValidator.deriveSigningKey(secretAccessKey, dateStamp, region, "sts");
            signature = HexFormat.of().formatHex(SigV4RequestValidator.hmacSha256(signingKey, stringToSign));
        } catch (Exception e) {
            throw new IllegalStateException("Could not compute HMAC-SHA256: " + e.getMessage(), e);
        }

        String url = "https://" + host + "/?" + canonicalQueryString + "&X-Amz-Signature=" + signature;
        return TOKEN_PREFIX + Base64Url.encode(url);
    }
}
