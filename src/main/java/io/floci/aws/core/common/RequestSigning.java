package io.floci.aws.core.common;

import io.floci.aws.core.common.auth.SigV4SignedRequest;
import io.floci.aws.core.common.auth.SigV4aSignature;
import io.floci.aws.services.s3.S3ControlTagConditionKeys;
import io.vertx.core.http.HttpServerRequest;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * How a request was signed, as the S3 keys AWS's pages say hold a property of its signing read it
 * ({@link S3ControlTagConditionKeys#signingKeys}): {@code method}, the way it was signed, named as
 * {@code tools/aws/fetch_s3_signing_condition_keys.py}'s {@code METHODS} name it; {@code algorithm}, the signing
 * algorithm it names ({@code AWS4-HMAC-SHA256}); {@code signatureAge}, the time from the date its signature signs to
 * its arrival, null where it signs none Floci reads; and {@code headers}, the value of each header a signing key is
 * read from, for each the request sent.
 */
public record RequestSigning(String method, String algorithm, Duration signatureAge, Map<String, String> headers) {

    /** A request signed in its {@code Authorization} header: "header-based authentication". */
    public static final String AUTHORIZATION_HEADER = "authorizationHeader";
    /** A request signed in its query string, a presigned URL: "query string authentication". */
    public static final String QUERY_STRING = "queryString";
    /** A browser POST signed in its form, a presigned POST: "POST authentication". */
    public static final String POST_FORM = "postForm";
    /** The ways of signing a request Floci tells apart. */
    public static final Set<String> METHODS = Set.of(AUTHORIZATION_HEADER, QUERY_STRING, POST_FORM);

    private static final String AUTHORIZATION = "Authorization";
    private static final String ALGORITHM_PARAMETER = "X-Amz-Algorithm";
    private static final String CREDENTIAL_PARAMETER = "X-Amz-Credential";
    private static final String DATE_PARAMETER = "X-Amz-Date";
    /** The algorithms Floci reads a credential of, SigV4's and SigV4A's: a request naming another is not signed. */
    private static final Set<String> READ_ALGORITHMS = Set.of(AccountResolver.SIGV4_SCHEME, SigV4aSignature.ALGORITHM);

    public RequestSigning {
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    /**
     * How {@code request} was signed at {@code now}: in its {@code Authorization} header, the algorithm the header
     * opens with and the date of its {@code X-Amz-Date} header, or in its query string, the algorithm and the date of
     * its {@code X-Amz-Algorithm} and {@code X-Amz-Date} parameters. Signed only with SigV4 or SigV4A and a credential
     * whose scope names its key and service, as S3 reads a request as signed; null for any other, which S3 reads as
     * anonymous, and for a browser POST, whose signing is in its form ({@link #postForm}).
     */
    public static RequestSigning of(HttpServerRequest request, Instant now) {
        String authorization = request.getHeader(AUTHORIZATION);
        if (authorization != null && !authorization.isBlank()) {
            String algorithm = authorization.trim().split("\\s+", 2)[0];
            return signed(algorithm, authorization.trim()) ? new RequestSigning(AUTHORIZATION_HEADER, algorithm,
                    age(request.getHeader(DATE_PARAMETER), now), signingHeaders(request)) : null;
        }
        String algorithm = request.getParam(ALGORITHM_PARAMETER);
        String credential = request.getParam(CREDENTIAL_PARAMETER);
        if (credential != null && signed(algorithm, algorithm + " " + SigV4CredentialScope.CREDENTIAL + credential)) {
            return new RequestSigning(QUERY_STRING, algorithm, age(request.getParam(DATE_PARAMETER), now),
                    signingHeaders(request));
        }
        return null;
    }

    private static boolean signed(String algorithm, String authorization) {
        return read(algorithm) && SigV4CredentialScope.accessKeyId(authorization).isPresent()
                && SigV4CredentialScope.serviceName(authorization).isPresent();
    }

    /**
     * A browser POST signed in its form with {@code algorithm}, whose signature signs {@code date}, at {@code now};
     * null for an algorithm Floci reads no credential of.
     */
    public static RequestSigning postForm(String algorithm, String date, Instant now) {
        return read(algorithm) ? new RequestSigning(POST_FORM, algorithm, age(date, now), Map.of()) : null;
    }

    private static boolean read(String algorithm) {
        return algorithm != null && READ_ALGORITHMS.contains(algorithm);
    }

    private static Duration age(String date, Instant now) {
        Instant signedAt = SigV4SignedRequest.signedAt(date);
        return signedAt == null || now == null ? null : Duration.between(signedAt, now);
    }

    private static Map<String, String> signingHeaders(HttpServerRequest request) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String header : S3ControlTagConditionKeys.signingHeaders()) {
            String value = request.getHeader(header);
            if (value != null && !value.isBlank()) {
                headers.put(header, value);
            }
        }
        return headers;
    }
}
