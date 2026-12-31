package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3RequestAuthorizationParserTest {

    @Test
    void returnsUnsignedAuthorizationWithoutAuthMaterial() {
        S3Service.RequestAuthorization authorization = parse(null, query());

        assertFalse(authorization.signed());
        assertNull(authorization.accessKeyId());
    }

    @Test
    void parsesAuthorizationHeaderAccessKey() {
        S3Service.RequestAuthorization authorization = parse(authorizationHeader("test"), query());

        assertTrue(authorization.signed());
        assertEquals("test", authorization.accessKeyId());
    }

    @Test
    void parsesPresignedQueryAccessKey() {
        S3Service.RequestAuthorization authorization = parse(null, presignedQuery("bad-key"));

        assertTrue(authorization.signed());
        assertEquals("bad-key", authorization.accessKeyId());
        assertNull(authorization.sessionToken());
    }

    @Test
    void parsesPresignedQuerySessionToken() {
        MultivaluedMap<String, String> query = presignedQuery("ASIAEXAMPLE");
        query.add("X-Amz-Security-Token", "issued-session-token");

        S3Service.RequestAuthorization authorization = parse(null, query);

        assertEquals("ASIAEXAMPLE", authorization.accessKeyId());
        assertEquals("issued-session-token", authorization.sessionToken());
    }

    @Test
    void authorizationHeaderTakesPrecedenceOverPresignedQuery() {
        String authorizationHeader = authorizationHeader("header-key");
        MultivaluedMap<String, String> query = presignedQuery("query-key");

        S3Service.RequestAuthorization authorization = parse(authorizationHeader, query);

        assertTrue(authorization.signed());
        assertEquals("header-key", authorization.accessKeyId());
    }

    @Test
    void rejectsMalformedAuthorizationHeader() {
        String authorization = "AWS4-HMAC-SHA256 Credential=test/20260702/us-east-1/s3/aws4_request, SignedHeaders=host";

        AwsException e = assertThrows(AwsException.class, () -> parse(authorization, query()));

        assertEquals("AuthorizationHeaderMalformed", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }

    @Test
    void rejectsMalformedPresignedQuery() {
        MultivaluedMap<String, String> query = query();
        query.add("X-Amz-Algorithm", "AWS4-HMAC-SHA256");
        query.add("X-Amz-Credential", "test/20260702/us-east-1/s3/aws4_request");
        query.add("X-Amz-Date", "20260702T120000Z");
        query.add("X-Amz-Expires", "3600");
        query.add("X-Amz-SignedHeaders", "host");

        AwsException e = assertThrows(AwsException.class, () -> parse(null, query));

        assertEquals("AuthorizationQueryParametersError", e.getErrorCode());
        assertEquals("Query-string authentication version 4 requires the X-Amz-Algorithm, "
                + "X-Amz-Credential, X-Amz-Signature, X-Amz-Date, X-Amz-SignedHeaders, "
                + "and X-Amz-Expires parameters.", e.getMessage());
        assertEquals(400, e.getHttpStatus());
    }

    @Test
    void ignoresNonPresignedQueryParameters() {
        MultivaluedMap<String, String> query = query();
        query.add("versionId", "123");

        S3Service.RequestAuthorization authorization = parse(null, query);

        assertFalse(authorization.signed());
        assertNull(authorization.accessKeyId());
    }

    @Test
    void ignoresStrayXAmzQueryParametersWithoutAlgorithm() {
        MultivaluedMap<String, String> query = query();
        query.add("X-Amz-Meta-Test", "ignored");

        S3Service.RequestAuthorization authorization = parse(null, query);

        assertFalse(authorization.signed());
        assertNull(authorization.accessKeyId());
    }

    @Test
    void disabledEnforcementDoesNotValidateMalformedAuthorizationHeader() {
        String authorization = "not-a-valid-signature";

        S3Service.RequestAuthorization parsed = S3RequestAuthorizationParser.parseIfRequired(
                false, false, authorization, query(), null);

        assertFalse(parsed.signed());
        assertNull(parsed.accessKeyId());
    }

    @Test
    void disabledEnforcementDoesNotValidateMalformedPresignedQuery() {
        MultivaluedMap<String, String> query = query();
        query.add("X-Amz-Algorithm", "AWS4-HMAC-SHA256");

        S3Service.RequestAuthorization parsed = S3RequestAuthorizationParser.parseIfRequired(
                false, false, null, query, null);

        assertFalse(parsed.signed());
        assertNull(parsed.accessKeyId());
    }

    @Test
    void underIamEnforcementAloneASignatureIsTheCallerIamDecidedWhateverItsScope() {
        // IamEnforcementFilter has evaluated this credential, and S3 verifies no signature without enforce-auth.
        S3Service.RequestAuthorization parsed = S3RequestAuthorizationParser.parseIfRequired(false, true,
                "AWS4-HMAC-SHA256 Credential=AKIAOTHER/20260101/us-east-1/ssm/aws4_request, "
                        + "SignedHeaders=host, Signature=abc", query(), "token");

        assertTrue(parsed.signed());
        assertEquals("AKIAOTHER", parsed.accessKeyId());
        assertEquals("token", parsed.sessionToken());
    }

    @Test
    void underIamEnforcementAloneAPresignedCredentialIsTheCaller() {
        MultivaluedMap<String, String> query = query();
        query.add("X-Amz-Credential", "AKIAPRESIGNED/20260101/us-east-1/s3/aws4_request");
        query.add("X-Amz-Security-Token", "query-token");

        S3Service.RequestAuthorization parsed = S3RequestAuthorizationParser.parseIfRequired(
                false, true, null, query, null);

        assertTrue(parsed.signed());
        assertEquals("AKIAPRESIGNED", parsed.accessKeyId());
        assertEquals("query-token", parsed.sessionToken());
    }

    @Test
    void underIamEnforcementAloneAHeaderNamingNoSigV4CredentialIsAnonymous() {
        // The filter passes these to S3 as unsigned, so S3 decides them as the anonymous requests they are.
        for (String authorization : new String[] {"Bearer token", "AWS AKIAEXAMPLE:signature", "  "}) {
            S3Service.RequestAuthorization parsed = S3RequestAuthorizationParser.parseIfRequired(
                    false, true, authorization, query(), null);

            assertFalse(parsed.signed(), authorization);
            assertNull(parsed.accessKeyId(), authorization);
        }
    }

    @Test
    void underIamEnforcementAloneASigV4CredentialNamingNoKeyIsRefusedAsMalformed() {
        // The filter cannot evaluate a credential it cannot read, so S3 refuses it rather than serving it as anonymous.
        AwsException header = assertThrows(AwsException.class, () -> S3RequestAuthorizationParser.parseIfRequired(
                false, true, "AWS4-HMAC-SHA256 Credential=not-a-credential, SignedHeaders=host, Signature=abc",
                query(), null));
        assertEquals("AuthorizationHeaderMalformed", header.getErrorCode());
        assertEquals(400, header.getHttpStatus());

        MultivaluedMap<String, String> query = query();
        query.add("X-Amz-Algorithm", "AWS4-HMAC-SHA256");
        query.add("X-Amz-Credential", "not-a-credential");
        AwsException presigned = assertThrows(AwsException.class,
                () -> S3RequestAuthorizationParser.parseIfRequired(false, true, null, query, null));
        assertEquals("AuthorizationQueryParametersError", presigned.getErrorCode());
        assertEquals(400, presigned.getHttpStatus());
    }

    @Test
    void signedDetectionDoesNotValidateMalformedAuthMaterial() {
        MultivaluedMap<String, String> query = query();
        query.add("X-Amz-Algorithm", "AWS4-HMAC-SHA256");

        assertTrue(S3RequestAuthorizationParser.isSigned("not-a-valid-signature", query()));
        assertTrue(S3RequestAuthorizationParser.isSigned(null, query));
    }

    @Test
    void parsesSigV4aAuthorizationHeaderAccessKeyFromARegionlessScope() {
        S3Service.RequestAuthorization authorization = parse(
                "AWS4-ECDSA-P256-SHA256 Credential=AKIDEXAMPLE/20260702/s3/aws4_request, "
                        + "SignedHeaders=host;x-amz-region-set, Signature=test", query());

        assertTrue(authorization.signed());
        assertEquals("AKIDEXAMPLE", authorization.accessKeyId());
    }

    @Test
    void rejectsASigV4aHeaderWhoseScopeStillCarriesARegion() {
        assertThrows(AwsException.class, () -> parse(
                "AWS4-ECDSA-P256-SHA256 Credential=AKIDEXAMPLE/20260702/us-east-1/s3/aws4_request, "
                        + "SignedHeaders=host, Signature=test", query()));
    }

    @Test
    void parsesSigV4aPresignedQueryAccessKey() {
        MultivaluedMap<String, String> query = sigV4aPresignedQuery();

        assertEquals("AKIDEXAMPLE", parse(null, query).accessKeyId());
    }

    @Test
    void rejectsASigV4aPresignedQueryWithoutARegionSet() {
        MultivaluedMap<String, String> query = sigV4aPresignedQuery();
        query.remove("X-Amz-Region-Set");

        assertThrows(AwsException.class, () -> parse(null, query));
    }

    @Test
    void rejectsAuthorizationHeaderWithDuplicateCredentialComponent() {
        String authorization = "AWS4-HMAC-SHA256 Credential=KEY1/20260702/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=test, "
                + "Credential=KEY2/20260702/us-east-1/s3/aws4_request";

        AwsException e = assertThrows(AwsException.class, () -> parse(authorization, query()));
        assertEquals("AuthorizationHeaderMalformed", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }

    private static MultivaluedMap<String, String> sigV4aPresignedQuery() {
        MultivaluedMap<String, String> query = query();
        query.add("X-Amz-Algorithm", "AWS4-ECDSA-P256-SHA256");
        query.add("X-Amz-Credential", "AKIDEXAMPLE/20260702/s3/aws4_request");
        query.add("X-Amz-Date", "20260702T120000Z");
        query.add("X-Amz-Expires", "3600");
        query.add("X-Amz-Region-Set", "*");
        query.add("X-Amz-SignedHeaders", "host");
        query.add("X-Amz-Signature", "test");
        return query;
    }

    private static S3Service.RequestAuthorization parse(String authorization, MultivaluedMap<String, String> query) {
        return S3RequestAuthorizationParser.parse(authorization, query);
    }

    private static String authorizationHeader(String accessKeyId) {
        return "AWS4-HMAC-SHA256 Credential=" + credential(accessKeyId)
                + ", SignedHeaders=host;x-amz-date, Signature=test";
    }

    private static MultivaluedMap<String, String> presignedQuery(String accessKeyId) {
        MultivaluedMap<String, String> query = query();
        query.add("X-Amz-Algorithm", "AWS4-HMAC-SHA256");
        query.add("X-Amz-Credential", credential(accessKeyId));
        query.add("X-Amz-Date", "20260702T120000Z");
        query.add("X-Amz-Expires", "3600");
        query.add("X-Amz-SignedHeaders", "host");
        query.add("X-Amz-Signature", "test");
        return query;
    }

    private static String credential(String accessKeyId) {
        return accessKeyId + "/20260702/us-east-1/s3/aws4_request";
    }

    private static MultivaluedMap<String, String> query() {
        return new MultivaluedHashMap<>();
    }
}
