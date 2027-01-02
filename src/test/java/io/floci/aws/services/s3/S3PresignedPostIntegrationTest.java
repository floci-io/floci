package io.floci.aws.services.s3;

import io.floci.aws.core.common.Digests;
import io.floci.aws.services.s3.model.S3Object;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class S3PresignedPostIntegrationTest {

    private static final String BUCKET = "presigned-post-bucket";
    private static final String VERSIONED_BUCKET = "presigned-post-versioned-bucket";
    private static final DateTimeFormatter AMZ_DATE_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    @Inject
    S3Service s3Service;

    @Test
    @Order(1)
    void createBucket() {
        given()
        .when()
            .put("/" + BUCKET)
        .then()
            .statusCode(200);
    }

    @Test
    @Order(10)
    void presignedPostUploadsObject() {
        String key = "uploads/test-file.txt";
        String fileContent = "Hello from presigned POST!";
        String contentType = "text/plain";

        String policy = buildPolicy(BUCKET, key, contentType, 0, 10485760);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));

        given()
            .multiPart("key", key)
            .multiPart("Content-Type", contentType)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", "AKIAIOSFODNN7EXAMPLE/20260330/us-east-1/s3/aws4_request")
            .multiPart("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()))
            .multiPart("x-amz-signature", "dummysignature")
            .multiPart("file", "test-file.txt", fileContent.getBytes(StandardCharsets.UTF_8), contentType)
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(204)
            .header("ETag", notNullValue());

        // Verify the object was stored correctly
        given()
        .when()
            .get("/" + BUCKET + "/" + key)
        .then()
            .statusCode(200)
            .header("Content-Type", equalTo(contentType))
            .body(equalTo(fileContent));
    }

    @Test
    @Order(15)
    void presignedPostEmitsPostNotification() {
        String postQueueName = "presigned-post-notification-queue";
        String putQueueName = "presigned-put-notification-queue";
        String wildcardQueueName = "presigned-wildcard-notification-queue";
        String postQueueUrl = createQueue(postQueueName);
        String putQueueUrl = createQueue(putQueueName);
        String wildcardQueueUrl = createQueue(wildcardQueueName);

        try {
            given()
                .contentType("application/xml")
                .queryParam("notification", "")
                .body("""
                    <NotificationConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                        <QueueConfiguration>
                            <Id>post-notification</Id>
                            <Queue>arn:aws:sqs:us-east-1:000000000000:%s</Queue>
                            <Event>s3:ObjectCreated:Post</Event>
                        </QueueConfiguration>
                        <QueueConfiguration>
                            <Id>put-notification</Id>
                            <Queue>arn:aws:sqs:us-east-1:000000000000:%s</Queue>
                            <Event>s3:ObjectCreated:Put</Event>
                        </QueueConfiguration>
                        <QueueConfiguration>
                            <Id>wildcard-notification</Id>
                            <Queue>arn:aws:sqs:us-east-1:000000000000:%s</Queue>
                            <Event>s3:ObjectCreated:*</Event>
                        </QueueConfiguration>
                    </NotificationConfiguration>
                    """.formatted(postQueueName, putQueueName, wildcardQueueName))
            .when()
                .put("/" + BUCKET)
            .then()
                .statusCode(200);

            consumeValidationEvent(postQueueUrl);
            consumeValidationEvent(putQueueUrl);
            consumeValidationEvent(wildcardQueueUrl);

            given()
                .multiPart("key", "uploads/notified.txt")
                .multiPart("file", "notified.txt", "notified".getBytes(StandardCharsets.UTF_8), "text/plain")
            .when()
                .post("/" + BUCKET)
            .then()
                .statusCode(204);

            assertQueueContainsPostNotification(postQueueUrl);
            assertQueueContainsPostNotification(wildcardQueueUrl);

            String putQueueResponse = given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", putQueueUrl)
                .formParam("MaxNumberOfMessages", "1")
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().body().asString();
            assertThat(putQueueResponse, not(containsString("<Message>")));
        } finally {
            given()
                .contentType("application/xml")
                .queryParam("notification", "")
                .body("<NotificationConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"/>")
                .put("/" + BUCKET);

            deleteQueue(postQueueUrl);
            deleteQueue(putQueueUrl);
            deleteQueue(wildcardQueueUrl);
        }
    }

    private String createQueue(String queueName) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", queueName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
    }

    private void assertQueueContainsPostNotification(String queueUrl) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ReceiveMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MaxNumberOfMessages", "1")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ReceiveMessageResponse.ReceiveMessageResult.Message.Body",
                containsString("\"eventName\":\"ObjectCreated:Post\""));
    }

    private void consumeValidationEvent(String queueUrl) {
        String receiptHandle = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ReceiveMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MaxNumberOfMessages", "1")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ReceiveMessageResponse.ReceiveMessageResult.Message.Body",
                containsString("\"Event\":\"s3:TestEvent\""))
            .body("ReceiveMessageResponse.ReceiveMessageResult.Message.Body",
                containsString("\"Bucket\":\"" + BUCKET + "\""))
            .body("ReceiveMessageResponse.ReceiveMessageResult.Message.Body", not(containsString("\"Records\"")))
            .extract().xmlPath().getString("ReceiveMessageResponse.ReceiveMessageResult.Message.ReceiptHandle");

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("ReceiptHandle", receiptHandle)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private void deleteQueue(String queueUrl) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteQueue")
            .formParam("QueueUrl", queueUrl)
            .post("/");
    }

    @Test
    @Order(20)
    void presignedPostWithBinaryData() {
        String key = "uploads/binary-data.bin";
        byte[] binaryData = new byte[256];
        for (int i = 0; i < 256; i++) {
            binaryData[i] = (byte) i;
        }

        String policy = buildPolicy(BUCKET, key, "application/octet-stream", 0, 10485760);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));

        given()
            .multiPart("key", key)
            .multiPart("Content-Type", "application/octet-stream")
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", "AKIAIOSFODNN7EXAMPLE/20260330/us-east-1/s3/aws4_request")
            .multiPart("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()))
            .multiPart("x-amz-signature", "dummysignature")
            .multiPart("file", "binary-data.bin", binaryData, "application/octet-stream")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(204)
            .header("ETag", notNullValue());

        // Verify the binary object was stored correctly
        byte[] retrieved = given()
        .when()
            .get("/" + BUCKET + "/" + key)
        .then()
            .statusCode(200)
            .extract().body().asByteArray();

        Assertions.assertArrayEquals(binaryData, retrieved);
    }

    /**
     * A part ends only where its boundary starts a line, as RFC 2046 delimits it, so an object whose bytes hold the
     * boundary string elsewhere is stored whole rather than cut short at it.
     */
    @Test
    @Order(21)
    void presignedPostStoresAnObjectHoldingItsBoundaryStringWhole() {
        String key = "uploads/holds-boundary.txt";
        String boundary = "floci-post-boundary";
        String fileContent = "before --" + boundary + " middle --" + boundary + "--\r\nafter\r\n";
        String policy = buildPolicy(BUCKET, key, "text/plain", 0, 10485760);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));
        StringBuilder body = new StringBuilder();
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("key", key);
        fields.put("Content-Type", "text/plain");
        fields.put("policy", policyBase64);
        fields.put("x-amz-algorithm", "AWS4-HMAC-SHA256");
        fields.put("x-amz-credential", "AKIAIOSFODNN7EXAMPLE/20260330/us-east-1/s3/aws4_request");
        fields.put("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()));
        fields.put("x-amz-signature", "dummysignature");
        fields.forEach((name, value) -> body.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n\r\n")
                .append(value).append("\r\n"));
        body.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"file\"; filename=\"holds-boundary.txt\"\r\n")
                .append("Content-Type: text/plain\r\n\r\n")
                .append(fileContent).append("\r\n")
                .append("--").append(boundary).append("--\r\n");

        given()
            .contentType("multipart/form-data; boundary=" + boundary)
            .body(body.toString().getBytes(StandardCharsets.UTF_8))
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(204);

        String retrieved = given()
        .when()
            .get("/" + BUCKET + "/" + key)
        .then()
            .statusCode(200)
            .extract().body().asString();

        Assertions.assertEquals(fileContent, retrieved);
    }

    @Test
    @Order(30)
    void presignedPostRejectsExceedingContentLength() {
        String key = "uploads/too-large.txt";
        // Create data that exceeds the max content-length-range of 10 bytes
        String fileContent = "This content is definitely longer than 10 bytes";

        postTextWithPolicy(key, buildPolicy(BUCKET, key, "text/plain", 0, 10), fileContent)
            .statusCode(400)
            .contentType("application/xml")
            .body(hasXPath("/Error/Code", equalTo("EntityTooLarge")))
            .body(hasXPath("/Error/Message", equalTo(
                    "Your proposed upload exceeds the maximum allowed size")))
            .body(hasXPath("/Error/ProposedSize", equalTo(String.valueOf(fileContent.length()))))
            .body(hasXPath("/Error/MaxSizeAllowed", equalTo("10")));
    }

    @Test
    @Order(31)
    void presignedPostRejectsContentBelowMinimumLength() {
        String key = "uploads/too-small.txt";
        // 5 bytes, below the min content-length-range of 10 bytes
        String fileContent = "12345";

        postTextWithPolicy(key, buildPolicy(BUCKET, key, "text/plain", 10, 20), fileContent)
            .statusCode(400)
            .contentType("application/xml")
            .body(hasXPath("/Error/Code", equalTo("EntityTooSmall")))
            .body(hasXPath("/Error/Message", equalTo(
                    "Your proposed upload is smaller than the minimum allowed size")))
            .body(hasXPath("/Error/ProposedSize", equalTo("5")))
            .body(hasXPath("/Error/MinSizeAllowed", equalTo("10")));

        given()
        .when()
            .head("/" + BUCKET + "/" + key)
        .then()
            .statusCode(404);
    }

    @Test
    @Order(32)
    void presignedPostAcceptsContentLengthRangeWrittenAsStrings() {
        String key = "uploads/string-range.txt";

        postTextWithPolicy(key, buildPolicy(BUCKET, key, "text/plain", "\"5\", \"10\""), "1234567890")
            .statusCode(204);
    }

    @Test
    @Order(33)
    void presignedPostRejectsContentLengthRangeThatIsNotANumber() {
        String key = "uploads/not-a-number-range.txt";

        postTextWithPolicy(key, buildPolicy(BUCKET, key, "text/plain", "\"test\", \"10\""), "1234567890")
            .statusCode(403)
            .contentType("application/xml")
            .body(hasXPath("/Error/Code", equalTo("AccessDenied")))
            .body(hasXPath("/Error/Message", equalTo(
                    "Invalid according to Policy: Policy Condition failed: "
                            + "[\"content-length-range\", \"test\", \"10\"]")));

        given()
        .when()
            .head("/" + BUCKET + "/" + key)
        .then()
            .statusCode(404);
    }

    @Test
    @Order(34)
    void presignedPostRejectsContentLengthRangeBoundPastALong() {
        String key = "uploads/past-a-long-range.txt";

        // 2^64 - 1 would wrap to -1 as a long, refusing every upload as too large.
        postTextWithPolicy(key, buildPolicy(BUCKET, key, "text/plain", "0, 18446744073709551615"), "1234567890")
            .statusCode(403)
            .contentType("application/xml")
            .body(hasXPath("/Error/Code", equalTo("AccessDenied")))
            .body(hasXPath("/Error/Message", equalTo(
                    "Invalid according to Policy: Policy Condition failed: "
                            + "[\"content-length-range\", 0, 18446744073709551615]")));

        given()
        .when()
            .head("/" + BUCKET + "/" + key)
        .then()
            .statusCode(404);
    }

    @Test
    @Order(40)
    void presignedPostRequiresKeyField() {
        given()
            .multiPart("Content-Type", "text/plain")
            .multiPart("policy", "dummypolicy")
            .multiPart("file", "test.txt", "content".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(400)
            .contentType("application/xml")
            .body(hasXPath("/Error/Code", equalTo("InvalidArgument")))
            .body(hasXPath("/Error/Message", equalTo(
                    "Bucket POST must contain a field named 'key'.")));
    }

    @Test
    @Order(50)
    void presignedPostRequiresFileField() {
        given()
            .multiPart("key", "uploads/no-file.txt")
            .multiPart("Content-Type", "text/plain")
            .multiPart("policy", "dummypolicy")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(400)
            .contentType("application/xml")
            .body(hasXPath("/Error/Code", equalTo("InvalidArgument")))
            .body(hasXPath("/Error/Message", equalTo(
                    "Bucket POST must contain a file field.")));
    }

    @Test
    @Order(60)
    void presignedPostWithoutPolicySkipsValidation() {
        String key = "uploads/no-policy.txt";
        String fileContent = "Uploaded without policy";

        given()
            .multiPart("key", key)
            .multiPart("Content-Type", "text/plain")
            .multiPart("file", "no-policy.txt", fileContent.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(204)
            .header("ETag", notNullValue());

        // Verify the object was stored
        given()
        .when()
            .get("/" + BUCKET + "/" + key)
        .then()
            .statusCode(200)
            .body(equalTo(fileContent));
    }

    @Test
    @Order(70)
    void presignedPostContentTypeFromFormField() {
        String key = "uploads/typed-file.json";
        String fileContent = "{\"test\": true}";

        String policy = buildPolicy(BUCKET, key, "application/json", 0, 10485760);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));

        given()
            .multiPart("key", key)
            .multiPart("Content-Type", "application/json")
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", "AKIAIOSFODNN7EXAMPLE/20260330/us-east-1/s3/aws4_request")
            .multiPart("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()))
            .multiPart("x-amz-signature", "dummysignature")
            .multiPart("file", "typed-file.json", fileContent.getBytes(StandardCharsets.UTF_8), "application/octet-stream")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(204);

        // Content-Type should come from the form field, not the file part
        given()
        .when()
            .get("/" + BUCKET + "/" + key)
        .then()
            .statusCode(200)
            .header("Content-Type", equalTo("application/json"));
    }

    @Test
    @Order(80)
    void presignedPostToNonExistentBucketFails() {
        given()
            .multiPart("key", "test.txt")
            .multiPart("file", "test.txt", "data".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/nonexistent-presigned-bucket")
        .then()
            .statusCode(404)
            .contentType("application/xml")
            .body(hasXPath("/Error/Code", equalTo("NoSuchBucket")));
    }

    @Test
    @Order(90)
    void presignedPostWithContentLengthWithinRange() {
        String key = "uploads/within-range.txt";
        // Exactly 5 bytes, within range [1, 100]
        String fileContent = "12345";

        String policy = buildPolicy(BUCKET, key, "text/plain", 1, 100);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));

        given()
            .multiPart("key", key)
            .multiPart("Content-Type", "text/plain")
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", "AKIAIOSFODNN7EXAMPLE/20260330/us-east-1/s3/aws4_request")
            .multiPart("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()))
            .multiPart("x-amz-signature", "dummysignature")
            .multiPart("file", "within-range.txt", fileContent.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(204);
    }

    @Test
    @Order(91)
    void presignedPostRejectsContentTypeMismatch() {
        String key = "uploads/ct-mismatch.png";
        String fileContent = "not a real png";

        String policy = buildPolicy(BUCKET, key, "image/png", 0, 10485760);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));

        given()
            .multiPart("key", key)
            .multiPart("Content-Type", "image/gif")
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", "AKIAIOSFODNN7EXAMPLE/20260330/us-east-1/s3/aws4_request")
            .multiPart("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()))
            .multiPart("x-amz-signature", "dummysignature")
            .multiPart("file", "ct-mismatch.png", fileContent.getBytes(StandardCharsets.UTF_8), "image/gif")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .contentType("application/xml")
            .body(hasXPath("/Error/Code", equalTo("AccessDenied")))
            .body(hasXPath("/Error/Message", equalTo(
                    "Invalid according to Policy: Policy Condition failed: "
                            + "[\"eq\", \"$Content-Type\", \"image/png\"]")));
    }

    @Test
    @Order(92)
    void presignedPostRejectsKeyMismatch() {
        String key = "uploads/wrong-key.txt";
        String fileContent = "test content";

        String policy = buildPolicy(BUCKET, "uploads/expected-key.txt", "text/plain", 0, 10485760);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));

        given()
            .multiPart("key", key)
            .multiPart("Content-Type", "text/plain")
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", "AKIAIOSFODNN7EXAMPLE/20260330/us-east-1/s3/aws4_request")
            .multiPart("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()))
            .multiPart("x-amz-signature", "dummysignature")
            .multiPart("file", "wrong-key.txt", fileContent.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .contentType("application/xml")
            .body(hasXPath("/Error/Code", equalTo("AccessDenied")))
            .body(hasXPath("/Error/Message", equalTo(
                    "Invalid according to Policy: Policy Condition failed: "
                            + "[\"eq\", \"$key\", \"uploads/expected-key.txt\"]")));
    }

    @Test
    @Order(93)
    void presignedPostWithStartsWithCondition() {
        String key = "uploads/prefix-test.txt";
        String fileContent = "starts-with test";

        String policy = buildStartsWithPolicy(BUCKET, "uploads/", "text/", 0, 10485760);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));

        given()
            .multiPart("key", key)
            .multiPart("Content-Type", "text/plain")
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", "AKIAIOSFODNN7EXAMPLE/20260330/us-east-1/s3/aws4_request")
            .multiPart("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()))
            .multiPart("x-amz-signature", "dummysignature")
            .multiPart("file", "prefix-test.txt", fileContent.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(204);
    }

    @Test
    @Order(94)
    void presignedPostRejectsStartsWithMismatch() {
        String key = "other/wrong-prefix.txt";
        String fileContent = "starts-with mismatch";

        String policy = buildStartsWithPolicy(BUCKET, "uploads/", "text/", 0, 10485760);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));

        given()
            .multiPart("key", key)
            .multiPart("Content-Type", "text/plain")
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", "AKIAIOSFODNN7EXAMPLE/20260330/us-east-1/s3/aws4_request")
            .multiPart("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()))
            .multiPart("x-amz-signature", "dummysignature")
            .multiPart("file", "wrong-prefix.txt", fileContent.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .contentType("application/xml")
            .body(hasXPath("/Error/Code", equalTo("AccessDenied")))
            .body(hasXPath("/Error/Message", equalTo(
                    "Invalid according to Policy: Policy Condition failed: "
                            + "[\"starts-with\", \"$key\", \"uploads/\"]")));
    }

    @Test
    @Order(94)
    void presignedPostReturnsXmlErrorResponseBody() {
        // Verify the raw XML wire format matches what AWS S3 and LocalStack return.
        // This ensures clients that parse the raw response body (e.g. seadn) see the
        // expected XML structure with &quot;-encoded quotes, not JSON.
        String key = "uploads/xml-error-check.png";
        String fileContent = "not a real png";

        String policy = buildPolicy(BUCKET, key, "image/png", 0, 10485760);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));

        String responseBody =
            given()
                .multiPart("key", key)
                .multiPart("Content-Type", "image/gif")
                .multiPart("policy", policyBase64)
                .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
                .multiPart("x-amz-credential", "AKIAIOSFODNN7EXAMPLE/20260330/us-east-1/s3/aws4_request")
                .multiPart("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()))
                .multiPart("x-amz-signature", "dummysignature")
                .multiPart("file", "xml-error-check.png", fileContent.getBytes(StandardCharsets.UTF_8), "image/gif")
            .when()
                .post("/" + BUCKET)
            .then()
                .statusCode(403)
                .contentType("application/xml")
                .extract().body().asString();

        // Assert the exact XML structure, matching what AWS S3 and LocalStack return.
        // The RequestId is random, so we match it with a regex.
        assertThat(responseBody, matchesRegex(
                "\\Q<?xml version=\"1.0\" encoding=\"UTF-8\"?>\\E"
                        + "\\Q<Error>\\E"
                        + "\\Q<Code>AccessDenied</Code>\\E"
                        + "\\Q<Message>Invalid according to Policy: Policy Condition failed: \\E"
                        + "\\Q[&quot;eq&quot;, &quot;$Content-Type&quot;, &quot;image/png&quot;]</Message>\\E"
                        + "<RequestId>[0-9ABCDEFGHJKMNPQRSTVWXYZ]{16}</RequestId>"
                        + "\\Q</Error>\\E"));
    }

    @Test
    @Order(95)
    void presignedPostEnforcesPolicyWithCapitalPFieldName() {
        // The AWS SDK sends the policy field as "Policy" (capital P).
        // This test verifies that validation works regardless of casing.
        String key = "uploads/capital-p-reject.png";
        String fileContent = "not a real png";

        String policy = buildPolicy(BUCKET, key, "image/png", 0, 10485760);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));

        // Send with capital-P "Policy" and mismatched Content-Type — should be rejected
        given()
            .multiPart("key", key)
            .multiPart("Content-Type", "image/gif")
            .multiPart("Policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", "AKIAIOSFODNN7EXAMPLE/20260330/us-east-1/s3/aws4_request")
            .multiPart("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()))
            .multiPart("x-amz-signature", "dummysignature")
            .multiPart("file", "capital-p-reject.png", fileContent.getBytes(StandardCharsets.UTF_8), "image/gif")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .contentType("application/xml")
            .body(hasXPath("/Error/Code", equalTo("AccessDenied")))
            .body(hasXPath("/Error/Message", equalTo(
                    "Invalid according to Policy: Policy Condition failed: "
                            + "[\"eq\", \"$Content-Type\", \"image/png\"]")));
    }

    @Test
    @Order(96)
    void presignedPostSucceedsWithCapitalPFieldName() {
        // Verify that a valid upload with capital-P "Policy" also succeeds
        String key = "uploads/capital-p-ok.txt";
        String fileContent = "capital P success";

        String policy = buildPolicy(BUCKET, key, "text/plain", 0, 10485760);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));

        given()
            .multiPart("key", key)
            .multiPart("Content-Type", "text/plain")
            .multiPart("Policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", "AKIAIOSFODNN7EXAMPLE/20260330/us-east-1/s3/aws4_request")
            .multiPart("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()))
            .multiPart("x-amz-signature", "dummysignature")
            .multiPart("file", "capital-p-ok.txt", fileContent.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(204)
            .header("ETag", notNullValue());
    }

    @Test
    @Order(97)
    void presignedPostPersistsUserMetadata() {
        String key = "uploads/with-metadata.txt";
        String fileContent = "metadata test";

        String policy = buildPolicy(BUCKET, key, "text/plain", 0, 10485760);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));

        given()
            .multiPart("key", key)
            .multiPart("Content-Type", "text/plain")
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", "AKIAIOSFODNN7EXAMPLE/20260330/us-east-1/s3/aws4_request")
            .multiPart("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()))
            .multiPart("x-amz-signature", "dummysignature")
            .multiPart("x-amz-meta-source", "camera")
            .multiPart("x-amz-meta-owner", "test-user")
            .multiPart("file", "with-metadata.txt", fileContent.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(204);

        given()
        .when()
            .head("/" + BUCKET + "/" + key)
        .then()
            .statusCode(200)
            .header("x-amz-meta-source", equalTo("camera"))
            .header("x-amz-meta-owner", equalTo("test-user"));
    }

    @Test
    @Order(97)
    void presignedPostPersistsContentHeaderFields() {
        String key = "uploads/with-content-headers.bin";

        given()
            .multiPart("key", key)
            .multiPart("Content-Type", "application/octet-stream")
            .multiPart("Content-Encoding", "gzip,aws-chunked")
            .multiPart("Content-Disposition", "attachment; filename=\"report.bin\"")
            .multiPart("Cache-Control", "max-age=60")
            .multiPart("file", "with-content-headers.bin", new byte[] {1, 2, 3}, "application/octet-stream")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(204);

        // HEAD: a GET would have RestAssured inflate a body that is not gzip.
        given()
        .when()
            .head("/" + BUCKET + "/" + key)
        .then()
            .statusCode(200)
            // Stored without the aws-chunked token, as a PutObject's is.
            .header("Content-Encoding", equalTo("gzip"))
            .header("Content-Disposition", equalTo("attachment; filename=\"report.bin\""))
            .header("Cache-Control", equalTo("max-age=60"));
    }

    @ParameterizedTest
    @Order(98)
    @CsvSource(delimiter = '|', value = {
        "success_action_redirect|http://localhost:8000/done|uploads/redirected.txt|http://localhost:8000/done?bucket=<BUCKET>&key=uploads%2Fredirected.txt&etag=%22<ETAG>%22",
        "redirect|http://localhost:8000/legacy|uploads/legacy-redirect.txt|http://localhost:8000/legacy?bucket=<BUCKET>&key=uploads%2Flegacy-redirect.txt&etag=%22<ETAG>%22",
        "success_action_redirect|http://localhost:8000/done?src=form#top|uploads/redirect-query.txt|http://localhost:8000/done?src=form&bucket=<BUCKET>&key=uploads%2Fredirect-query.txt&etag=%22<ETAG>%22#top",
        "success_action_redirect|http://localhost:8000/done|uploads/redirect dir/file one.txt|http://localhost:8000/done?bucket=<BUCKET>&key=uploads%2Fredirect%20dir%2Ffile%20one.txt&etag=%22<ETAG>%22"
    })
    void presignedPostRedirectHonorsFormFields(String field, String redirect, String key, String expectedTemplate) {
        String fileContent = "redirect " + key;
        String fileName = key.substring(key.lastIndexOf('/') + 1);

        String location =
            given()
                .redirects().follow(false)
                .multiPart("key", key)
                .multiPart(field, redirect)
                .multiPart("file", fileName, fileContent.getBytes(StandardCharsets.UTF_8), "text/plain")
            .when()
                .post("/" + BUCKET)
            .then()
                .statusCode(303)
                .header("ETag", equalTo("\"" + Digests.md5Hex(fileContent.getBytes(StandardCharsets.UTF_8)) + "\""))
                .extract().header("Location");

        assertThat(location, equalTo(expectedTemplate
                .replace("<BUCKET>", BUCKET)
                .replace("<ETAG>", Digests.md5Hex(fileContent.getBytes(StandardCharsets.UTF_8)))));

        given()
        .when()
            .get("/" + BUCKET + "/" + key)
        .then()
            .statusCode(200)
            .body(equalTo(fileContent));
    }

    @Test
    @Order(98)
    void presignedPostRedirectTakesPrecedenceOverSuccessActionStatus() {
        // A specified redirect wins over success_action_status, per the POST Object reference:
        // the status only applies when success_action_redirect is not specified.
        given()
            .redirects().follow(false)
            .multiPart("key", "uploads/redirected.txt")
            .multiPart("success_action_redirect", "http://localhost:8000/done")
            .multiPart("success_action_status", "201")
            .multiPart("file", "redirected.txt", "again".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(303)
            .header("Location", startsWith("http://localhost:8000/done?bucket=" + BUCKET + "&"));
    }

    @ParameterizedTest
    @Order(98)
    @CsvSource(delimiter = '|', value = {
        "https://example.com/done&         | https://example.com/done&?",
        "https://example.com/done?next=?   | https://example.com/done?next=?&",
        "https://example.com/done?         | https://example.com/done?",
        "https://example.com/done?from=a&  | https://example.com/done?from=a&",
        "http://my_app:3000/done          | http://my_app:3000/done?",
        "http://localhost:3000/cb?x=a b   | http://localhost:3000/cb?x=a%20b&",
        "http://localhost:3000/cb?q={x}   | http://localhost:3000/cb?q=%7Bx%7D&"
    })
    void presignedPostRedirectBuildsLocationForVariousUrls(String redirect, String expectedPrefix) {
        String key = "uploads/redirect-variants.txt";
        String fileContent = "redirect variant " + redirect;

        given()
            .redirects().follow(false)
            .multiPart("key", key)
            .multiPart("success_action_redirect", redirect)
            .multiPart("file", "redirect-variants.txt", fileContent.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(303)
            .header("Location", equalTo(expectedPrefix + "bucket=" + BUCKET
                    + "&key=uploads%2Fredirect-variants.txt&etag=%22" + Digests.md5Hex(fileContent.getBytes(StandardCharsets.UTF_8)) + "%22"));
    }

    @Test
    @Order(98)
    void presignedPostPolicyCanConstrainTheRedirectField() {
        String key = "uploads/policy-redirect-ok.txt";
        String fileContent = "policy redirect ok";
        String policy = redirectPolicy(key, "http://localhost:8000/");

        given()
            .redirects().follow(false)
            .multiPart("key", key)
            .multiPart("policy", Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8)))
            .multiPart("success_action_redirect", "http://localhost:8000/done")
            .multiPart("file", "policy-redirect-ok.txt", fileContent.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(303)
            .header("Location", startsWith("http://localhost:8000/done?bucket=" + BUCKET + "&"));
    }

    @Test
    @Order(98)
    void presignedPostRejectsRedirectOutsideThePolicy() {
        String key = "uploads/policy-redirect-bad.txt";
        String policy = redirectPolicy(key, "http://localhost:8000/");

        given()
            .redirects().follow(false)
            .multiPart("key", key)
            .multiPart("policy", Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8)))
            .multiPart("success_action_redirect", "https://evil.example.com/done")
            .multiPart("file", "policy-redirect-bad.txt", "blocked".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .contentType("application/xml")
            .body(hasXPath("/Error/Code", equalTo("AccessDenied")))
            .body(hasXPath("/Error/Message", containsString("\"$success_action_redirect\"")));

        given().head("/" + BUCKET + "/" + key).then().statusCode(404);
    }

    private String redirectPolicy(String key, String redirectPrefix) {
        return """
                {"expiration": "%s", "conditions": [
                  {"bucket": "%s"},
                  {"key": "%s"},
                  ["starts-with", "$success_action_redirect", "%s"]
                ]}
                """.formatted(Instant.now().plusSeconds(3600), BUCKET, key, redirectPrefix);
    }

    @Test
    @Order(98)
    void presignedPostUninterpretableRedirectFallsBackToSuccessActionStatus() {
        // A redirect that is not an absolute URL is treated as if the field were not present.
        given()
            .multiPart("key", "uploads/fallback-status.txt")
            .multiPart("success_action_redirect", "/relative/path")
            .multiPart("success_action_status", "201")
            .multiPart("file", "fallback-status.txt", "fallback".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(201)
            .contentType("application/xml")
            .body(hasXPath("/PostResponse/Bucket", equalTo(BUCKET)))
            .body(hasXPath("/PostResponse/Key", equalTo("uploads/fallback-status.txt")));

        // A redirect that cannot be parsed with no status given answers the default 204.
        given()
            .multiPart("key", "uploads/garbage-redirect.txt")
            .multiPart("success_action_redirect", "not a url")
            .multiPart("file", "garbage-redirect.txt", "garbage".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(204);
    }

    @Test
    @Order(98)
    void presignedPostSuccessActionStatus201ReturnsPostResponseXml() {
        String key = "uploads/status-201.txt";
        String fileContent = "created 201";

        Response response = postFor201("/" + BUCKET, null, null, null, key, "status-201.txt", fileContent);
        response.then().contentType("application/xml")
                .header("ETag", equalTo("\"" + Digests.md5Hex(fileContent.getBytes(StandardCharsets.UTF_8)) + "\""));

        assert201Location(response, "https?://[^/]+/" + BUCKET + "/uploads/status-201\\.txt");
        assertThat(response.asString(), allOf(
                containsString("<PostResponse>"),
                containsString("<Bucket>" + BUCKET + "</Bucket>"),
                containsString("<Key>" + key + "</Key>"),
                containsString("<ETag>&quot;" + Digests.md5Hex(fileContent.getBytes(StandardCharsets.UTF_8)) + "&quot;</ETag>")));
    }

    @Test
    @Order(98)
    void presignedPost201LocationEncodesTheKeyPath() {
        String key = "uploads/status 201/a#b?c.txt";
        String fileContent = "encoded location";

        Response response = postFor201("/" + BUCKET, null, null, null, key, "encoded-location.txt", fileContent);
        assert201Location(response, "https?://[^/]+/" + BUCKET + "/uploads/status%20201/a%23b%3Fc\\.txt");

        given()
            .urlEncodingEnabled(false)
        .when()
            .get(response.header("Location"))
        .then()
            .statusCode(200)
            .body(equalTo(fileContent));
    }

    @Test
    @Order(98)
    void presignedPost201LocationForVirtualHostedBucket() {
        String fileContent = "virtual hosted 201";

        Response response = postFor201("/", BUCKET + ".localhost", null, null,
                "uploads/virtual hosted.txt", "virtual-hosted.txt", fileContent);
        assert201Location(response, "https?://" + BUCKET + "\\.localhost(:\\d+)?/uploads/virtual%20hosted\\.txt");
    }

    @Test
    @Order(98)
    void presignedPost201LocationUsesTheForwardedHostAndScheme() {
        String bucket = "presigned-post-forwarded-bucket";
        String key = "uploads/proxied.txt";
        String untrustedKey = "uploads/untrusted-proto.txt";

        given().put("/" + bucket).then().statusCode(200);

        try {
            Response response = postFor201("/", "localhost:4566", bucket + ".localhost", "https",
                    key, "proxied.txt", "proxied 201");
            assert201Location(response, "https://" + bucket + "\\.localhost/uploads/proxied\\.txt");

            // Only http and https are trusted from a proxy; anything else falls back to the backend scheme.
            Response untrusted = postFor201("/", "localhost:4566", bucket + ".localhost", "ws",
                    untrustedKey, "untrusted-proto.txt", "untrusted 201");
            assert201Location(untrusted, "http://" + bucket + "\\.localhost/uploads/untrusted-proto\\.txt");
        } finally {
            given().delete("/" + bucket + "/" + key).then().statusCode(204);
            given().delete("/" + bucket + "/" + untrustedKey).then().statusCode(204);
            given().delete("/" + bucket).then().statusCode(204);
        }
    }

    @Test
    @Order(98)
    void presignedPost201LocationForDottedVirtualHostedBucket() {
        String routedBucket = "presigned-post-dotted";
        String dottedBucket = routedBucket + ".s3";
        String key = "uploads/dotted.txt";

        given().put("/" + routedBucket).then().statusCode(200);
        given().put("/" + dottedBucket).then().statusCode(200);

        try {
            Response response = postFor201("/", dottedBucket + ".localhost", null, null,
                    key, "dotted.txt", "dotted 201");
            assert201Location(response, "https?://" + dottedBucket + "\\.localhost/uploads/dotted\\.txt");
        } finally {
            given().delete("/" + routedBucket + "/" + key).then().statusCode(204);
            given().delete("/" + dottedBucket).then().statusCode(204);
            given().delete("/" + routedBucket).then().statusCode(204);
        }
    }

    private Response postFor201(String path, String host, String forwardedHost, String forwardedProto,
                                String key, String fileName, String fileContent) {
        RequestSpecification request = given()
            .multiPart("key", key)
            .multiPart("success_action_status", "201")
            .multiPart("file", fileName, fileContent.getBytes(StandardCharsets.UTF_8), "text/plain");
        if (host != null) {
            request.header("Host", host);
        }
        if (forwardedHost != null) {
            request.header("X-Forwarded-Host", forwardedHost);
        }
        if (forwardedProto != null) {
            request.header("X-Forwarded-Proto", forwardedProto);
        }
        return request.when().post(path).then().statusCode(201).extract().response();
    }

    private void assert201Location(Response response, String locationRegex) {
        String location = response.header("Location");
        assertThat(location, matchesRegex(locationRegex));
        assertThat(response.xmlPath().getString("PostResponse.Location"), equalTo(location));
    }

    @Test
    @Order(98)
    void presignedPost201LocationForCustomHostRoutedViaExistingBucket() {
        String bucket = "presigned-post-custom-host";
        String key = "uploads/custom-host.txt";

        given().put("/" + bucket).then().statusCode(200);

        try {
            Response response =
                given()
                    .header("Host", bucket + ".example.test")
                    .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260330/us-east-1/s3/aws4_request, "
                            + "SignedHeaders=host, Signature=dummy")
                    .multiPart("key", key)
                    .multiPart("success_action_status", "201")
                    .multiPart("file", "custom-host.txt", "custom 201".getBytes(StandardCharsets.UTF_8), "text/plain")
                .when()
                    .post("/")
                .then()
                    .statusCode(201)
                    .extract().response();

            assert201Location(response, "https?://" + bucket + "\\.example\\.test/uploads/custom-host\\.txt");
        } finally {
            given().delete("/" + bucket + "/" + key).then().statusCode(204);
            given().delete("/" + bucket).then().statusCode(204);
        }
    }

    @Test
    @Order(98)
    void presignedPostSuccessActionStatus200ReturnsEmptyBody() {
        given()
            .multiPart("key", "uploads/status-200.txt")
            .multiPart("success_action_status", "200")
            .multiPart("file", "status-200.txt", "ok 200".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(200)
            .header("ETag", notNullValue())
            .body(equalTo(""));
    }

    @Test
    @Order(98)
    void presignedPostUnknownSuccessActionStatusAnswersTheDefault() {
        // The POST Object reference accepts 200, 201 or 204 only; anything else is treated as absent.
        given()
            .multiPart("key", "uploads/status-unknown.txt")
            .multiPart("success_action_status", "301")
            .multiPart("file", "status-unknown.txt", "unknown".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(204)
            .header("ETag", notNullValue());
    }

    @Test
    @Order(100)
    void cleanupBucket() {
        // Delete all objects
        given().delete("/" + BUCKET + "/uploads/test-file.txt");
        given().delete("/" + BUCKET + "/uploads/notified.txt");
        given().delete("/" + BUCKET + "/uploads/binary-data.bin");
        given().delete("/" + BUCKET + "/uploads/holds-boundary.txt");
        given().delete("/" + BUCKET + "/uploads/no-policy.txt");
        given().delete("/" + BUCKET + "/uploads/typed-file.json");
        given().delete("/" + BUCKET + "/uploads/within-range.txt");
        given().delete("/" + BUCKET + "/uploads/string-range.txt");
        given().delete("/" + BUCKET + "/uploads/prefix-test.txt");
        given().delete("/" + BUCKET + "/uploads/capital-p-ok.txt");
        given().delete("/" + BUCKET + "/uploads/with-metadata.txt");
        given().delete("/" + BUCKET + "/uploads/with-content-headers.bin");
        given().delete("/" + BUCKET + "/uploads/redirected.txt");
        given().delete("/" + BUCKET + "/uploads/legacy-redirect.txt");
        given().delete("/" + BUCKET + "/uploads/redirect-query.txt");
        given().delete("/" + BUCKET + "/uploads/redirect-variants.txt");
        given().delete("/" + BUCKET + "/uploads/redirect dir/file one.txt");
        given().delete("/" + BUCKET + "/uploads/policy-redirect-ok.txt");
        given().delete("/" + BUCKET + "/uploads/fallback-status.txt");
        given().delete("/" + BUCKET + "/uploads/garbage-redirect.txt");
        given().delete("/" + BUCKET + "/uploads/status-201.txt");
        given().urlEncodingEnabled(false).delete("/" + BUCKET + "/uploads/status%20201/a%23b%3Fc.txt");
        given().delete("/" + BUCKET + "/uploads/virtual hosted.txt");
        given().delete("/" + BUCKET + "/uploads/status-200.txt");
        given().delete("/" + BUCKET + "/uploads/status-unknown.txt");

        given()
        .when()
            .delete("/" + BUCKET)
        .then()
            .statusCode(204);
    }

    private ValidatableResponse postTextWithPolicy(String key, String policy, String fileContent) {
        String fileName = key.substring(key.lastIndexOf('/') + 1);
        return given()
            .multiPart("key", key)
            .multiPart("Content-Type", "text/plain")
            .multiPart("policy", Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8)))
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", "AKIAIOSFODNN7EXAMPLE/20260330/us-east-1/s3/aws4_request")
            .multiPart("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()))
            .multiPart("x-amz-signature", "dummysignature")
            .multiPart("file", fileName, fileContent.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then();
    }

    private String buildPolicy(String bucket, String key, String contentType, long minSize, long maxSize) {
        return buildPolicy(bucket, key, contentType, minSize + ", " + maxSize);
    }

    private String buildPolicy(String bucket, String key, String contentType, String contentLengthRange) {
        String expiration = Instant.now().plusSeconds(3600)
                .atZone(ZoneOffset.UTC)
                .format(DateTimeFormatter.ISO_INSTANT);
        return """
                {
                  "expiration": "%s",
                  "conditions": [
                    {"bucket": "%s"},
                    {"key": "%s"},
                    {"Content-Type": "%s"},
                    ["content-length-range", %s]
                  ]
                }
                """.formatted(expiration, bucket, key, contentType, contentLengthRange);
    }

    private String buildStartsWithPolicy(String bucket, String keyPrefix, String contentTypePrefix,
                                         long minSize, long maxSize) {
        String expiration = Instant.now().plusSeconds(3600)
                .atZone(ZoneOffset.UTC)
                .format(DateTimeFormatter.ISO_INSTANT);
        return """
                {
                  "expiration": "%s",
                  "conditions": [
                    {"bucket": "%s"},
                    ["starts-with", "$key", "%s"],
                    ["starts-with", "$Content-Type", "%s"],
                    ["content-length-range", %d, %d]
                  ]
                }
                """.formatted(expiration, bucket, keyPrefix, contentTypePrefix, minSize, maxSize);
    }

    @Test
    @Order(104)
    void presignedPostAcceptsAes256WithoutKmsKey() {
        String bucket = "presigned-post-aes256-bucket";
        String key = "uploads/aes256.txt";
        String content = "valid AES256 form";
        given().put("/" + bucket).then().statusCode(200);

        given()
            .multiPart("key", key)
            .multiPart("x-amz-server-side-encryption", "AES256")
            .multiPart("file", "aes256.txt", content.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket)
        .then()
            .statusCode(204)
            .header("x-amz-server-side-encryption", equalTo("AES256"))
            .header("x-amz-server-side-encryption-aws-kms-key-id", nullValue());

        given()
        .when()
            .head("/" + bucket + "/" + key)
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption", equalTo("AES256"))
            .header("x-amz-server-side-encryption-aws-kms-key-id", nullValue());

        given()
        .when()
            .get("/" + bucket + "/" + key)
        .then()
            .statusCode(200)
            .header("x-amz-server-side-encryption", equalTo("AES256"))
            .header("x-amz-server-side-encryption-aws-kms-key-id", nullValue())
            .body(equalTo(content));
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws:kms", "aws:kms:dsse"})
    @Order(105)
    void presignedPostPreservesKmsEncryptionOnEachVersion(String encryption) {
        String bucket = "presigned-post-kms-bucket-" + encryption.replace(':', '-');
        String key = "uploads/encrypted.txt";
        String[] kmsKeys = {
                "arn:aws:kms:us-east-1:000000000000:key/11111111-1111-1111-1111-111111111111",
                "arn:aws:kms:us-east-1:000000000000:key/22222222-2222-2222-2222-222222222222"
        };
        String[] versionIds = new String[kmsKeys.length];

        given().put("/" + bucket).then().statusCode(200);
        given()
            .body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
        .when()
            .put("/" + bucket + "?versioning")
        .then()
            .statusCode(200);

        for (int index = 0; index < kmsKeys.length; index++) {
            versionIds[index] = given()
                .multiPart("key", key)
                .multiPart("x-amz-server-side-encryption", encryption)
                .multiPart("x-amz-server-side-encryption-aws-kms-key-id", kmsKeys[index])
                .multiPart("file", "encrypted.txt",
                        ("version-" + index).getBytes(StandardCharsets.UTF_8), "text/plain")
            .when()
                .post("/" + bucket)
            .then()
                .statusCode(204)
                .header("x-amz-server-side-encryption", equalTo(encryption))
                .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(kmsKeys[index]))
                .extract().header("x-amz-version-id");
            assertThat(versionIds[index], notNullValue());
        }
        assertThat(versionIds[0], not(equalTo(versionIds[1])));

        for (int index = 0; index < kmsKeys.length; index++) {
            given()
                .queryParam("versionId", versionIds[index])
                .header("x-amz-checksum-mode", "ENABLED")
            .when()
                .head("/" + bucket + "/" + key)
            .then()
                .statusCode(200)
                .header("x-amz-version-id", equalTo(versionIds[index]))
                .header("x-amz-server-side-encryption", equalTo(encryption))
                .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(kmsKeys[index]))
                .header("x-amz-checksum-crc64nvme", notNullValue());

            given()
                .queryParam("versionId", versionIds[index])
            .when()
                .get("/" + bucket + "/" + key)
            .then()
                .statusCode(200)
                .header("x-amz-server-side-encryption", equalTo(encryption))
                .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(kmsKeys[index]))
                .body(equalTo("version-" + index));
        }
    }

    @Test
    @Order(106)
    void presignedPostRejectsSseCustomerEncryptionForNewBucket() throws Exception {
        String bucket = "presigned-post-sse-c-blocked-bucket";
        String key = "blocked.txt";
        byte[] customerKey = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        String encodedKey = Base64.getEncoder().encodeToString(customerKey);
        String keyMd5 = Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(customerKey));
        given().put("/" + bucket).then().statusCode(200);

        given()
            .multiPart("key", key)
            .multiPart("x-amz-server-side-encryption-customer-algorithm", "AES256")
            .multiPart("x-amz-server-side-encryption-customer-key", encodedKey)
            .multiPart("x-amz-server-side-encryption-customer-key-MD5", keyMd5)
            .multiPart("file", "blocked.txt", "blocked".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket)
        .then()
            .statusCode(403)
            .body(containsString("<Code>AccessDenied</Code>"));

        given().get("/" + bucket + "/" + key).then().statusCode(404);
    }

    @Test
    @Order(107)
    void presignedPostKeepsTheBucketKeyAndEncryptionContextOfItsForm() {
        // The S3 user guide: with POST Object "instead of the request headers, you provide the same information in the
        // form fields", x-amz-server-side-encryption-context and x-amz-server-side-encryption-bucket-key-enabled among
        // them; a context that is not Base64 JSON of string pairs is refused, and nothing is stored.
        String bucket = "presigned-post-kms-context-bucket";
        String kmsKey = "arn:aws:kms:us-east-1:000000000000:key/33333333-3333-3333-3333-333333333333";
        String team = Base64.getEncoder().encodeToString("{\"team\":\"a\"}".getBytes(StandardCharsets.UTF_8));
        given().put("/" + bucket).then().statusCode(200);

        given()
            .multiPart("key", "kept.txt")
            .multiPart("x-amz-server-side-encryption", "aws:kms")
            .multiPart("x-amz-server-side-encryption-aws-kms-key-id", kmsKey)
            .multiPart("x-amz-server-side-encryption-context", team)
            .multiPart("x-amz-server-side-encryption-bucket-key-enabled", "true")
            .multiPart("file", "kept.txt", "kept".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket)
        .then()
            .statusCode(204);
        S3Object kept = s3Service.getObject(bucket, "kept.txt");
        Assertions.assertTrue(kept.isBucketKeyEnabled());
        Assertions.assertEquals(Map.of("team", "a"), kept.getSseKmsEncryptionContext());

        given()
            .multiPart("key", "refused.txt")
            .multiPart("x-amz-server-side-encryption", "aws:kms")
            .multiPart("x-amz-server-side-encryption-aws-kms-key-id", kmsKey)
            .multiPart("x-amz-server-side-encryption-context", "not-valid-base64-json!!")
            .multiPart("file", "refused.txt", "refused".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket)
        .then()
            .statusCode(400)
            .body(containsString("<Code>InvalidArgument</Code>"))
            .body(containsString("<ArgumentName>x-amz-server-side-encryption-context</ArgumentName>"));
        given().head("/" + bucket + "/refused.txt").then().statusCode(404);
    }

    @Test
    @Order(108)
    void presignedPostStoresTheTaggingFieldOfItsForm() {
        // POST Object reference: the tagging form field is the object's tag set, as <Tagging><TagSet>...</TagSet></Tagging>.
        String bucket = "presigned-post-tagging-bucket";
        given().put("/" + bucket).then().statusCode(200);

        given()
            .multiPart("key", "tagged.txt")
            .multiPart("tagging",
                    "<Tagging><TagSet><Tag><Key>upload-state</Key><Value>pending</Value></Tag></TagSet></Tagging>")
            .multiPart("file", "tagged.txt", "tagged".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket)
        .then()
            .statusCode(204);

        given().get("/" + bucket + "/tagged.txt?tagging")
        .then()
            .statusCode(200)
            .body(containsString("<Key>upload-state</Key>"))
            .body(containsString("<Value>pending</Value>"));

        given()
            .multiPart("key", "bad-tags.txt")
            .multiPart("tagging", "<Tagging><TagSet><Tag><Key>k</Key></Tag></TagSet></Tagging>")
            .multiPart("file", "bad-tags.txt", "bad".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket)
        .then()
            .statusCode(400)
            .body(containsString("<Code>MalformedXML</Code>"))
            .body(containsString("<Message>The XML you provided was not well-formed or did not validate against "
                    + "our published schema</Message>"));
        given().head("/" + bucket + "/bad-tags.txt").then().statusCode(404);
    }

    @Test
    @Order(110)
    void presignedPostReturnsVersionIdOnAVersionedBucket() {
        given()
        .when()
            .put("/" + VERSIONED_BUCKET)
        .then()
            .statusCode(200);

        given()
            .body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
        .when()
            .put("/" + VERSIONED_BUCKET + "?versioning")
        .then()
            .statusCode(200);

        String key = "uploads/versioned.txt";
        String contentType = "text/plain";
        String policy = buildPolicy(VERSIONED_BUCKET, key, contentType, 0, 10485760);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));

        String versionId =
            given()
                .multiPart("key", key)
                .multiPart("Content-Type", contentType)
                .multiPart("policy", policyBase64)
                .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
                .multiPart("x-amz-date", AMZ_DATE_FORMAT.format(Instant.now()))
                .multiPart("file", "versioned.txt",
                        "Hello from a versioned presigned POST!".getBytes(StandardCharsets.UTF_8), contentType)
            .when()
                .post("/" + VERSIONED_BUCKET)
            .then()
                .statusCode(204)
                .extract()
                .header("x-amz-version-id");

        assertThat(versionId, is(notNullValue()));

        given()
        .when()
            .head("/" + VERSIONED_BUCKET + "/" + key)
        .then()
            .statusCode(200)
            .header("x-amz-version-id", is(versionId));
    }
}
