package io.floci.aws.services.lambda;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.IamService.OwnedSecretKey;
import jakarta.ws.rs.core.HttpHeaders;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LambdaUrlIamAuthTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "100000000012";
    private static final String HOST = "abc.lambda-url.us-east-1.localhost";
    private static final String SIGNED_HEADERS = "host;x-amz-date";
    private static final byte[] BODY = "{}".getBytes(StandardCharsets.UTF_8);
    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private final IamService iamService = mock(IamService.class);
    private final LambdaUrlIamAuth auth = new LambdaUrlIamAuth(iamService);

    /** Signs a request the way an SDK does for the service {@code service}. */
    private HttpHeaders signed(String accessKey, String secret, String service, String region, Instant at,
                               String query) throws Exception {
        String amzDate = AMZ_DATE.format(at);
        String date = amzDate.substring(0, 8);
        String scope = date + "/" + region + "/" + service + "/aws4_request";
        String canonicalRequest = "POST\n/hello\n" + query + "\nhost:" + HOST + "\nx-amz-date:" + amzDate
                + "\n\n" + SIGNED_HEADERS + "\n" + Digests.sha256Hex(BODY);
        String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n"
                + Digests.sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
        String signature = SigV4RequestValidator.hexEncode(SigV4RequestValidator.hmacSha256(
                SigV4RequestValidator.deriveSigningKey(secret, date, region, service), stringToSign));
        HttpHeaders headers = mock(HttpHeaders.class);
        when(headers.getHeaderString("Authorization")).thenReturn("AWS4-HMAC-SHA256 Credential=" + accessKey
                + "/" + scope + ", SignedHeaders=" + SIGNED_HEADERS + ", Signature=" + signature);
        when(headers.getHeaderString("X-Amz-Date")).thenReturn(amzDate);
        when(headers.getRequestHeader("host")).thenReturn(List.of(HOST));
        when(headers.getRequestHeader("x-amz-date")).thenReturn(List.of(amzDate));
        return headers;
    }

    private Optional<LambdaUrlIamAuth.Identity> authenticate(HttpHeaders headers) {
        return auth.authenticate("POST", "/hello", "a=1", headers, BODY, REGION, ACCOUNT);
    }

    @Test
    void unsignedRequestIsRejected() {
        HttpHeaders headers = mock(HttpHeaders.class);
        assertTrue(authenticate(headers).isEmpty());
    }

    @Test
    void legacyTestKeyIsTheAccountRoot() throws Exception {
        HttpHeaders headers = signed("test", "test", "lambda", REGION, Instant.now(), "a=1");
        LambdaUrlIamAuth.Identity identity = authenticate(headers).orElseThrow();
        assertEquals("test", identity.accessKey());
        assertEquals(ACCOUNT, identity.accountId());
        assertEquals("arn:aws:iam::" + ACCOUNT + ":root", identity.userArn());
    }

    @Test
    void issuedKeyIsTheIamUser() throws Exception {
        String key = "AKIAEXAMPLEKEY000001";
        String userArn = "arn:aws:iam::" + ACCOUNT + ":user/alice";
        when(iamService.findSecretKeyInAnyAccount(key, null))
                .thenReturn(Optional.of(new OwnedSecretKey("secret", ACCOUNT)));
        when(iamService.resolveAccountId(key)).thenReturn(Optional.of(ACCOUNT));
        when(iamService.resolveCallerArns(key)).thenReturn(Optional.of(new CallerArns(
                userArn, userArn, "user", "AIDAALICE", "alice", false, Map.of(), null, null, null, null)));
        HttpHeaders headers = signed(key, "secret", "lambda", REGION, Instant.now(), "a=1");
        LambdaUrlIamAuth.Identity identity = authenticate(headers).orElseThrow();
        assertEquals(userArn, identity.userArn());
        assertEquals("AIDAALICE", identity.userId());
    }

    @Test
    void unknownKeyIsRejected() throws Exception {
        when(iamService.findSecretKeyInAnyAccount("AKIAUNKNOWN", null)).thenReturn(Optional.empty());
        HttpHeaders headers = signed("AKIAUNKNOWN", "secret", "lambda", REGION, Instant.now(), "a=1");
        assertTrue(authenticate(headers).isEmpty());
    }

    @Test
    void wrongSecretIsRejected() throws Exception {
        HttpHeaders headers = signed("test", "not-test", "lambda", REGION, Instant.now(), "a=1");
        assertTrue(authenticate(headers).isEmpty());
    }

    @Test
    void wrongServiceIsRejected() throws Exception {
        HttpHeaders headers = signed("test", "test", "s3", REGION, Instant.now(), "a=1");
        assertTrue(authenticate(headers).isEmpty());
    }

    @Test
    void wrongRegionIsRejected() throws Exception {
        HttpHeaders headers = signed("test", "test", "lambda", "eu-west-1", Instant.now(), "a=1");
        assertTrue(authenticate(headers).isEmpty());
    }

    @Test
    void staleSignatureIsRejected() throws Exception {
        HttpHeaders headers = signed("test", "test", "lambda", REGION, Instant.now().minusSeconds(3600), "a=1");
        assertTrue(authenticate(headers).isEmpty());
    }

    @Test
    void tamperedQueryIsRejected() throws Exception {
        HttpHeaders headers = signed("test", "test", "lambda", REGION, Instant.now(), "a=2");
        assertTrue(authenticate(headers).isEmpty());
    }

    @Test
    void govCloudFunctionGetsGovCloudRootArn() throws Exception {
        HttpHeaders headers = signed("test", "test", "lambda", "us-gov-west-1", Instant.now(), "a=1");
        LambdaUrlIamAuth.Identity identity = auth.authenticate(
                "POST", "/hello", "a=1", headers, BODY, "us-gov-west-1", ACCOUNT).orElseThrow();
        assertEquals("arn:aws-us-gov:iam::" + ACCOUNT + ":root", identity.userArn());
    }
}
