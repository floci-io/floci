package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.LogsAuthorizationFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.condition;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.GzipFixtures.gzip;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A request is decided on the resource and the role its body names, in every form its operation reads a body in. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamRequestBodyEnforcementIntegrationTest {

    private static final String ADMIN = "test";
    private static final String ACCOUNT = "000000000000";
    private static final String JSON_1_1 = "application/x-amz-json-1.1";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    /** More characters than Jackson reads in one string by default. */
    private static final int LONG = 20_000_001;

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** Batch reads its body as JSON whatever type it is sent as. */
    @ParameterizedTest
    @ValueSource(strings = {"application/json", "text/plain", "application/x-www-form-urlencoded", "application/cbor",
            "application/x-amz-cbor-1.1"})
    void aDenyOnOneResourceHoldsWhateverTypeTheBodyIsSentAs(String contentType) throws Exception {
        String guarded = computeEnvironment();
        String other = computeEnvironment();
        String user = allButOneComputeEnvironment(guarded);

        assertDenied(update(user, contentType, null, updateOf(guarded)));
        assertServed(update(user, contentType, null, updateOf(other)));
    }

    /** Batch decompresses no body, so it reads one that is wrongly said to be compressed. */
    @Test
    void aDenyOnOneResourceHoldsForABodyWronglySaidToBeCompressed() throws Exception {
        String guarded = computeEnvironment();

        assertServed(update(ADMIN, "application/json", "gzip", updateOf(guarded)));
        assertDenied(update(allButOneComputeEnvironment(guarded), "application/json", "gzip", updateOf(guarded)));
    }

    @Test
    void aDenyOnOneResourceHoldsForABodyWithALongString() throws Exception {
        String guarded = computeEnvironment();
        String body = padded(updateOf(guarded));

        assertServed(update(ADMIN, "application/json", null, body));
        assertDenied(update(allButOneComputeEnvironment(guarded), "application/json", null, body));
    }

    /** CreateFunction takes a deployment package of up to 50 MB in its body, 67 million characters of base64. */
    @Test
    void theRoleOfAFunctionNeedsPassRoleWhateverTheSizeOfItsPackage() throws Exception {
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                uniqueName("body-role"), IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        String user = user(statement("Allow", "lambda:CreateFunction", "*"));
        String create = "{\"FunctionName\":\"" + uniqueName("body") + "\",\"Role\":\"" + role
                + "\",\"Code\":{\"ZipFile\":\"";

        for (int size : new int[] {4, LONG + 3}) {
            Sent sent = send("POST", user, "lambda", "/2015-03-31/functions",
                    Map.of("Content-Type", "application/json"), utf8(create + "A".repeat(size) + "\"}}"));
            assertDenied(sent);
            assertTrue(sent.toString().contains("iam:PassRole"), sent::toString);
        }
    }

    /** The definition of an HTTP API names the role of an integration, in its document or as the body itself. */
    @Test
    void theRoleOfAnImportedApiNeedsPassRoleHoweverItsBodyCarriesTheDefinition() throws Exception {
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                uniqueName("body-role"), IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        String user = user(statement("Allow", "apigateway:*", "*"));
        String definition = """
                openapi: 3.0.1
                info: {title: body, version: "1"}
                paths:
                  /things:
                    get:
                      x-amazon-apigateway-integration:
                        type: aws_proxy
                        httpMethod: POST
                        payloadFormatVersion: "1.0"
                        credentials: %s
                        uri: arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/x/invocations
                """.formatted(role);
        String document = JsonNodeFactory.instance.objectNode().put("body", definition).toString();

        for (String body : List.of(definition, document, padded(document))) {
            Sent imported = importApi(ADMIN, body);
            assertEquals(201, imported.status(), imported::toString);
            String id = JSON.readTree(imported.body()).path("apiId").asString();
            cleanup.register(() -> send("DELETE", ADMIN, "apigateway", "/v2/apis/" + id, Map.of(), new byte[0]));

            Sent refused = importApi(user, body);
            assertDenied(refused);
            assertTrue(refused.toString().contains("iam:PassRole"), refused::toString);
        }
    }

    @ParameterizedTest
    @CsvSource({"application/cbor,", "application/x-amz-cbor-1.1,", "application/cbor, gzip",
            "application/x-amz-cbor-1.1, gzip"})
    void aDenyOnOneStreamHoldsForACborBody(String contentType, String encoding) throws Exception {
        String guarded = stream();
        String other = stream();
        String user = allButOneStream(guarded);

        assertDenied(describe(user, contentType, encoding, cbor(guarded, encoding)));
        assertServed(describe(user, contentType, encoding, cbor(other, encoding)));
    }

    /** These operations read their body as text, in which a replacement character stands for each invalid sequence. */
    @Test
    void aDenyOnOneComputeEnvironmentHoldsForABodyWithInvalidUtf8() throws Exception {
        String guarded = computeEnvironment();
        byte[] body = withInvalidUtf8(updateOf(guarded));

        assertServed(update(ADMIN, "application/json", null, body));
        assertDenied(update(allButOneComputeEnvironment(guarded), "application/json", null, body));
    }

    @Test
    void aDenyOnOneStreamHoldsForAJsonBodyWithInvalidUtf8() throws Exception {
        String guarded = stream();
        byte[] body = withInvalidUtf8("{\"StreamName\":\"" + guarded + "\"}");

        assertServed(describe(ADMIN, JSON_1_1, null, body));
        assertDenied(describe(allButOneStream(guarded), JSON_1_1, null, body));
    }

    @Test
    void aDenyOnOneQueueHoldsForAJsonBodyWithInvalidUtf8() throws Exception {
        String url = EnforcementFixtures.createQueue(cleanup, baseUri.getPort(), auth(ADMIN, "sqs"),
                uniqueName("body"));
        String user = user(statement("Allow", "sqs:*", "*") + "," + statement("Deny", "sqs:GetQueueAttributes",
                EnforcementFixtures.queueArn("us-east-1", url)));
        byte[] body = withInvalidUtf8("{\"QueueUrl\":\"" + url + "\"}");

        assertServed(getQueueAttributes(ADMIN, body));
        assertDenied(getQueueAttributes(user, body));
    }

    /**
     * An operation reads its body as UTF-8 whatever charset the request names, so that is the text a policy is held
     * against: KMS encrypts under the context that was checked, with a replacement character for the Latin-1 byte.
     */
    @ParameterizedTest
    @CsvSource({"e9, \\ufffd", "c3a9, \\u00e9"})
    void aCharsetTheRequestNamesChangesNeitherWhatIsCheckedNorWhatIsServed(String bytes, String text) {
        Sent created = kms(ADMIN, "CreateKey", JSON_1_1, utf8("{}"));
        assertServed(created);
        String key = JSON.readTree(created.body()).path("KeyMetadata").path("KeyId").asString();
        cleanup.register(() -> kms(ADMIN, "ScheduleKeyDeletion", JSON_1_1,
                utf8("{\"KeyId\":\"" + key + "\",\"PendingWindowInDays\":7}")));
        String user = user(statement("Allow", "kms:*", "*")
                + ",{\"Effect\":\"Deny\",\"Action\":\"kms:Encrypt\",\"Resource\":\"*\",\"Condition\":"
                + condition("StringEquals", "kms:EncryptionContext:Stage", text) + "}");
        String stage = new String(HexFormat.of().parseHex(bytes), StandardCharsets.ISO_8859_1);
        byte[] body = latin1("{\"KeyId\":\"" + key + "\",\"Plaintext\":\"cA==\",\"EncryptionContext\":{\"Stage\":\""
                + stage + "\"}}");
        String latin1Type = JSON_1_1 + "; charset=ISO-8859-1";

        assertDenied(kms(user, "Encrypt", latin1Type, body));
        Sent encrypted = kms(ADMIN, "Encrypt", latin1Type, body);
        assertServed(encrypted);
        String decrypt = "{\"CiphertextBlob\":\"" + JSON.readTree(encrypted.body()).path("CiphertextBlob").asString()
                + "\",\"EncryptionContext\":{\"Stage\":\"%s\"}}";
        assertServed(kms(ADMIN, "Decrypt", JSON_1_1, utf8(decrypt.formatted(text))));
        assertEquals(400, kms(ADMIN, "Decrypt", JSON_1_1, utf8(decrypt.formatted("other"))).status());
    }

    /** The operation itself refuses a body that is no document, or takes it as a payload of the caller's own. */
    @Test
    void aBodyThatIsNoDocumentIsLeftToItsOperation() {
        Sent refused = update(ADMIN, "application/json", null, "no document");
        assertEquals(400, refused.status(), refused::toString);
        assertTrue(refused.toString().contains("ClientException"), refused::toString);
        for (byte[] payload : List.of(utf8("no document"),
                withInvalidUtf8("{\"on\":true}"), new byte[] {(byte) 0xA1, 0x61})) {
            assertServed(send("POST", ADMIN, "iotdata", "/topics/" + uniqueName("body"),
                    Map.of("Content-Type", "application/octet-stream"), payload));
        }
    }

    private static void assertServed(Sent sent) {
        assertEquals(200, sent.status(), sent::toString);
    }

    private static void assertDenied(Sent sent) {
        assertTrue((sent.status() == 403 || sent.status() == 400) && sent.toString().contains("AccessDenied"),
                sent::toString);
    }

    private String allButOneComputeEnvironment(String name) {
        return user(statement("Allow", "batch:*", "*") + "," + statement("Deny", "batch:UpdateComputeEnvironment",
                "arn:aws:batch:us-east-1:" + ACCOUNT + ":compute-environment/" + name));
    }

    private String allButOneStream(String name) {
        return user(statement("Allow", "kinesis:*", "*") + "," + statement("Deny", "kinesis:DescribeStreamSummary",
                "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/" + name));
    }

    private String user(String statements) {
        return LogsAuthorizationFixtures.user(cleanup, baseUri.getPort(), ADMIN, "body-", "body", statements);
    }

    private String computeEnvironment() throws Exception {
        String name = uniqueName("body");
        assertServed(batch(ADMIN, "create", "application/json", null,
                utf8("{\"computeEnvironmentName\":\"" + name + "\",\"type\":\"UNMANAGED\"}")));
        cleanup.register(() -> batch(ADMIN, "delete", "application/json", null,
                utf8("{\"computeEnvironment\":\"" + name + "\"}")));
        return name;
    }

    private static String updateOf(String computeEnvironment) {
        return "{\"computeEnvironment\":\"" + computeEnvironment + "\",\"state\":\"ENABLED\"}";
    }

    private static Sent update(String accessKeyId, String contentType, String encoding, String body) {
        return update(accessKeyId, contentType, encoding, utf8(body));
    }

    private static Sent update(String accessKeyId, String contentType, String encoding, byte[] body) {
        return batch(accessKeyId, "update", contentType, encoding, body);
    }

    private static Sent batch(String accessKeyId, String verb, String contentType, String encoding, byte[] body) {
        return send("POST", accessKeyId, "batch", "/v1/" + verb + "computeenvironment",
                headers(contentType, encoding), body);
    }

    private String stream() throws Exception {
        String name = uniqueName("body");
        assertServed(kinesis(ADMIN, "CreateStream", JSON_1_1, null,
                utf8("{\"StreamName\":\"" + name + "\",\"ShardCount\":1}")));
        cleanup.register(() -> kinesis(ADMIN, "DeleteStream", JSON_1_1, null,
                utf8("{\"StreamName\":\"" + name + "\"}")));
        return name;
    }

    private static Sent describe(String accessKeyId, String contentType, String encoding, byte[] body) {
        return kinesis(accessKeyId, "DescribeStreamSummary", contentType, encoding, body);
    }

    private static Sent kinesis(String accessKeyId, String operation, String contentType, String encoding,
                                byte[] body) {
        Map<String, String> headers = headers(contentType, encoding);
        headers.put("X-Amz-Target", "Kinesis_20131202." + operation);
        return send("POST", accessKeyId, "kinesis", "/", headers, body);
    }

    private static Sent kms(String accessKeyId, String operation, String contentType, byte[] body) {
        return send("POST", accessKeyId, "kms", "/",
                Map.of("Content-Type", contentType, "X-Amz-Target", "TrentService." + operation), body);
    }

    private static Sent getQueueAttributes(String accessKeyId, byte[] body) {
        return send("POST", accessKeyId, "sqs", "/", Map.of("Content-Type", "application/x-amz-json-1.0",
                "X-Amz-Target", "AmazonSQS.GetQueueAttributes"), body);
    }

    private static Sent importApi(String accessKeyId, String body) {
        return send("PUT", accessKeyId, "apigateway", "/v2/apis", Map.of("Content-Type", "application/json"),
                utf8(body));
    }

    private static Map<String, String> headers(String contentType, String encoding) {
        Map<String, String> headers = new HashMap<>(Map.of("Content-Type", contentType));
        if (encoding != null) {
            headers.put("Content-Encoding", encoding);
        }
        return headers;
    }

    /** The JSON object with one more member, longer than Jackson reads a string by default. */
    private static String padded(String object) {
        return "{\"padding\":\"" + "x".repeat(LONG) + "\"," + object.substring(1);
    }

    /** The JSON object with one more member, whose value is a byte no UTF-8 text has. */
    private static byte[] withInvalidUtf8(String object) {
        return latin1("{\"note\":\"\u00ff\"," + object.substring(1));
    }

    private static byte[] cbor(String stream, String encoding) throws IOException {
        byte[] body = CBOR.writeValueAsBytes(Map.of("StreamName", stream));
        return encoding == null ? body : gzip(body);
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] latin1(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private record Sent(int status, byte[] body) {
        @Override
        public String toString() {
            return status + " " + new String(body, StandardCharsets.ISO_8859_1);
        }
    }

    /** Sends exactly these headers, where RestAssured would add a charset to the content type. */
    private static Sent send(String method, String accessKeyId, String service, String path,
                             Map<String, String> headers, byte[] body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(baseUri.resolve(path))
                .header("Authorization", auth(accessKeyId, service))
                .method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach(request::header);
        HttpResponse<byte[]> response =
                HTTP.sendAsync(request.build(), HttpResponse.BodyHandlers.ofByteArray()).join();
        return new Sent(response.statusCode(), response.body());
    }
}
