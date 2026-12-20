package io.floci.aws.core.common.auth;

import io.floci.aws.core.common.Digests;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Signs an outbound request with SigV4 in the {@code Authorization} header, for a call Floci makes with credentials it
 * holds: {@link LocalAwsSigningSession}'s temporary ones, and the credential a KMS external key store gives its proxy.
 */
public final class SigV4Signer {

    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private SigV4Signer() {
    }

    /**
     * {@code inputHeaders} with {@code host}, {@code x-amz-date}, {@code x-amz-security-token} when
     * {@code sessionToken} is not null, and {@code authorization} set, every header signed. Input header names are
     * already lowercase and validated by the caller.
     */
    public static Map<String, List<String>> sign(String method, URI uri, byte[] payload, String region, String service,
                                                 String accessKeyId, String secretAccessKey, String sessionToken,
                                                 Map<String, List<String>> inputHeaders, Instant now) throws Exception {
        TreeMap<String, List<String>> headers = new TreeMap<>(inputHeaders);
        headers.remove("authorization");
        String stamp = AMZ_DATE.format(now);
        headers.put("host", List.of(uri.getRawAuthority()));
        headers.put("x-amz-date", List.of(stamp));
        if (sessionToken != null) {
            headers.put("x-amz-security-token", List.of(sessionToken));
        }
        String signedHeaders = String.join(";", headers.keySet());
        CredentialScope scope = new CredentialScope(accessKeyId, stamp.substring(0, 8), region, service);
        String canonical = method + "\n" + uri.getRawPath() + "\n"
                + SigV4Canonicalization.canonicalQueryString(uri.getRawQuery(), false) + "\n"
                + SigV4Canonicalization.canonicalHeaders(signedHeaders, name -> headers.get(name).stream()
                        .map(SigV4RequestValidator::normalizeHeaderValue).collect(Collectors.joining(","))) + "\n"
                + signedHeaders + "\n" + Digests.sha256Hex(payload);
        String toSign = "AWS4-HMAC-SHA256\n" + stamp + "\n" + scope.credentialScope() + "\n"
                + Digests.sha256Hex(canonical);
        String signature = SigV4RequestValidator.hexEncode(SigV4RequestValidator.hmacSha256(
                SigV4RequestValidator.deriveSigningKey(secretAccessKey, scope.date(), region, service), toSign));
        headers.put("authorization", List.of("AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/"
                + scope.credentialScope() + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature));
        return headers;
    }
}
