package io.floci.aws.core.common;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The signature check and IAM read the credential of a request the same way: a header that is not well formed is
 * refused, outside S3 as in S3.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SignedCredentialIamIntegrationTest {

    private static final byte[] LIST_QUEUES = "{}".getBytes(StandardCharsets.UTF_8);
    private static final String TARGET = "AmazonSQS.ListQueues";
    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Action":["sqs:ListQueues","s3:ListAllMyBuckets"],"Resource":"*"}]}
            """;

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void anSqsRequestWhoseHeaderIsNotWellFormedIsRefused() throws Exception {
        try (SignedIamUsers.User allowed = SignedIamUsers.createUser(endpoint, "one-credential-", "list", POLICY);
             SignedIamUsers.User other = SignedIamUsers.createUser(endpoint, "one-credential-")) {
            assertEquals(200, listQueues(sqsHeaders(allowed)).statusCode());
            HttpResponse<String> own = listQueues(sqsHeaders(other));
            assertEquals(400, own.statusCode(), own.body());
            assertTrue(own.body().contains("AccessDeniedException"), own.body());

            assertIncompleteSignature(listQueues(withAnotherParameter(allowed, "sqs", sqsHeaders(other))));
            assertIncompleteSignature(listQueues(withAnotherParameter(allowed, "sqs", sqsHeaders(allowed))));
        }
    }

    @Test
    void anS3RequestWhoseHeaderIsNotWellFormedIsRefused() throws Exception {
        try (SignedIamUsers.User allowed = SignedIamUsers.createUser(endpoint, "one-credential-", "list", POLICY);
             SignedIamUsers.User other = SignedIamUsers.createUser(endpoint, "one-credential-")) {
            assertEquals(200, listBuckets(s3Headers(allowed)).statusCode());
            HttpResponse<String> own = listBuckets(s3Headers(other));
            assertEquals(403, own.statusCode(), own.body());
            assertTrue(own.body().contains("<Code>AccessDenied</Code>"), own.body());

            assertHeaderMalformed(listBuckets(withAnotherParameter(allowed, "s3", s3Headers(other))));
            assertHeaderMalformed(listBuckets(withAnotherParameter(allowed, "s3", s3Headers(allowed))));
        }
    }

    private static void assertIncompleteSignature(HttpResponse<String> response) {
        assertEquals(400, response.statusCode(), response.body());
        JsonPath error = JsonPath.from(response.body());
        assertEquals("IncompleteSignatureException", error.getString("__type"));
        assertEquals("Authorization header requires 'Credential' (in the form "
                + "<access key>/<date>/<region>/<service>/aws4_request), 'SignedHeaders' and 'Signature' parameters.",
                error.getString("message"));
    }

    private static void assertHeaderMalformed(HttpResponse<String> response) {
        assertEquals(400, response.statusCode(), response.body());
        XmlPath error = XmlPath.from(response.body());
        assertEquals("AuthorizationHeaderMalformed", error.getString("Error.Code"));
        assertEquals("The authorization header is malformed; the authorization header requires three components: "
                + "Credential, SignedHeaders, and Signature.", error.getString("Error.Message"));
    }

    private Map<String, String> sqsHeaders(SignedIamUsers.User user) throws Exception {
        return user.signer("sqs").headersFor("POST", endpoint, Map.of("x-amz-target", TARGET), LIST_QUEUES);
    }

    private Map<String, String> s3Headers(SignedIamUsers.User user) throws Exception {
        return S3RequestSigner.signedAs(user.accessKeyId(), user.secretAccessKey())
                .headersFor("GET", endpoint, new byte[0]);
    }

    /** {@code headers} with one parameter more in the Authorization header, which SigV4 does not have. */
    private static Map<String, String> withAnotherParameter(SignedIamUsers.User user, String service,
                                                  Map<String, String> headers) {
        String scheme = AccountResolver.SIGV4_SCHEME + " ";
        String authorization = headers.get("Authorization");
        assertTrue(authorization.startsWith(scheme), authorization);
        Map<String, String> changed = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        changed.putAll(headers);
        changed.put("Authorization", scheme + "OtherCredential=" + user.accessKeyId() + "/"
                + changed.get("X-Amz-Date").substring(0, 8) + "/us-east-1/" + service + "/aws4_request, "
                + authorization.substring(scheme.length()));
        return changed;
    }

    private HttpResponse<String> listQueues(Map<String, String> headers) throws Exception {
        return send(HttpRequest.newBuilder(endpoint).header("Content-Type", "application/x-amz-json-1.0")
                .header("X-Amz-Target", TARGET).POST(HttpRequest.BodyPublishers.ofByteArray(LIST_QUEUES)), headers);
    }

    private HttpResponse<String> listBuckets(Map<String, String> headers) throws Exception {
        return send(HttpRequest.newBuilder(endpoint).GET(), headers);
    }

    private static HttpResponse<String> send(HttpRequest.Builder request, Map<String, String> headers)
            throws Exception {
        headers.forEach(request::setHeader);
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            return client.send(request.timeout(Duration.ofSeconds(15)).version(HttpClient.Version.HTTP_1_1).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }
}
