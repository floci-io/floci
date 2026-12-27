package io.floci.aws.services.s3vectors;

import io.floci.aws.core.common.Digests;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.SignedRestRequests.denied;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A vector bucket's server access logs, under IAM enforcement: what turning them on needs of the caller and of the
 * target bucket, and the records delivered once the target bucket's policy lets the logging service write them.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class S3VectorsServerAccessLogsIntegrationTest {

    private static final Pattern KEY = Pattern.compile("<Key>([^<]+)</Key>");
    private static final List<String> EXPECTED = List.of(" S3Vectors.CreateIndex 200 ", " S3Vectors.PutVectors 200 ",
            " S3Vectors.QueryVectors 200 ", " S3Vectors.GetIndex 404 NotFoundException ",
            " S3Vectors.ListIndexes 403 AccessDeniedException ");

    private final AwsRequestSigner admin = AwsRequestSigner.signedAs("test", "test", "s3vectors");
    private final AwsRequestSigner s3 = AwsRequestSigner.signedAs("test", "test", "s3");
    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String source = "sv-source-" + suffix;
    private final String target = "sv-target-" + suffix;

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    S3VectorsAccessLogs accessLogs;

    @Test
    void theRequestsOfALoggingBucketAreDeliveredInTheLogFormatOnceItsTargetLetsThem() throws Exception {
        try {
            String arn = createBuckets();
            send(admin, "/PutVectorBucketLogging", logging(target)).then().statusCode(200).body("", anEmptyMap());
            send(admin, "/GetVectorBucketLogging", bucket()).then().statusCode(200)
                    .body("vectorBucketLoggingStatus.loggingEnabled.targetBucket", equalTo(target))
                    .body("vectorBucketLoggingStatus.loggingEnabled.targetPrefix", equalTo("logs/"))
                    .body("vectorBucketLoggingStatus.loggingEnabled.targetObjectKeyFormat.partitionedPrefix"
                            + ".partitionDateSource", equalTo("EventTime"));
            // Without a policy for the logging service, nothing is written.
            accessLogs.deliver();
            assertEquals(List.of(), keys());
            allowDelivery(arn);

            send(admin, "/CreateIndex", index("\"dimension\":2,\"distanceMetric\":\"cosine\",\"dataType\":\"float32\""))
                    .then().statusCode(200);
            send(admin, "/PutVectors", index("\"vectors\":[{\"key\":\"a\",\"data\":{\"float32\":[1,0]}}]"))
                    .then().statusCode(200);
            send(admin, "/QueryVectors", index("\"queryVector\":{\"float32\":[1,0]},\"topK\":1,"
                    + "\"filter\":{\"k\":\"v\"}")).then().statusCode(200);
            send(admin, "/GetIndex", "{\"indexArn\":\"" + arn + "/index/none\"}").then().statusCode(404);
            // Neither a request that fails validation nor one that lists the vector buckets is logged.
            send(admin, "/CreateIndex", index("\"dimension\":0,\"distanceMetric\":\"cosine\",\"dataType\":\"float32\""))
                    .then().statusCode(400);
            send(admin, "/ListVectorBuckets", "{}").then().statusCode(200);
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "sv-logs-")) {
                denied(send(user.signer("s3vectors"), "/ListIndexes", bucket()), "s3vectors:ListIndexes");

                List<String> lines = awaitLines();
                String denied = matching(lines, " S3Vectors.ListIndexes ");
                assertTrue(denied.contains(":user/" + user.name() + " "), denied);
                assertTrue(denied.contains(" S3Vectors.ListIndexes 403 AccessDeniedException "), denied);
                assertTrue(denied.startsWith(arn + " " + source + " - - ["), denied);
            }
            List<String> lines = lines();
            String query = matching(lines, " S3Vectors.QueryVectors ");
            assertTrue(query.matches(Pattern.quote(arn + " " + source + " " + arn + "/index/idx idx ")
                    + "\\[\\d{2}/\\w{3}/\\d{4}:\\d{2}:\\d{2}:\\d{2} \\+0000] \\S+ arn:aws:iam::\\d{12}:root \\S+ "
                    + "S3Vectors.QueryVectors 200 - \\d+ \\d+ \\d+ \"[^\"]*\" \"[^\"]*\" SigV4 - AuthHeader \\S+ - "
                    + "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z Yes - - Yes - -"), query);
            EXPECTED.forEach(part -> matching(lines, part));
            assertTrue(lines.stream().noneMatch(line -> line.contains("ValidationException")
                    || line.contains(" S3Vectors.ListVectorBuckets ")), lines.toString());
            keys().forEach(key -> assertTrue(key.matches("logs/\\d{12}/us-east-1/" + source
                    + "/\\d{4}/\\d{2}/\\d{2}/\\d{4}-\\d{2}-\\d{2}-00-00-00-[0-9A-F]{16}"), key));

            send(admin, "/PutVectorBucketLogging", "{\"vectorBucketName\":\"" + source
                    + "\",\"vectorBucketLoggingStatus\":{}}").then().statusCode(200);
            send(admin, "/GetVectorBucketLogging", bucket()).then().statusCode(200)
                    .body("vectorBucketLoggingStatus", is(Map.of()));
        } finally {
            deleteBuckets();
        }
    }

    @Test
    void turningLoggingOnNeedsTheCallersAccessToATargetThatMeetsTheRequirements() throws Exception {
        try {
            String arn = createBuckets();
            String own = "\"s3vectors:PutVectorBucketLogging\"";
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "sv-logs-", "access",
                    allow(own, arn))) {
                AwsRequestSigner signer = user.signer("s3vectors");
                denied(send(signer, "/PutVectorBucketLogging", logging(target)), "s3:ListBucket");
                SignedIamUsers.iam(endpoint, "PutUserPolicy", Map.of("UserName", user.name(), "PolicyName", "access",
                        "PolicyDocument", allow("[" + own + ",\"s3:ListBucket\",\"s3:GetBucketLocation\","
                                + "\"s3:GetEncryptionConfiguration\"]", arn, "arn:aws:s3:::" + target)))
                        .then().statusCode(200);
                denied(send(signer, "/PutVectorBucketLogging", logging(target)),
                        "s3:GetBucketObjectLockConfiguration");
                SignedIamUsers.iam(endpoint, "PutUserPolicy", Map.of("UserName", user.name(), "PolicyName", "access",
                        "PolicyDocument", allow("[" + own + ",\"s3:ListBucket\",\"s3:GetBucketLocation\","
                                        + "\"s3:GetEncryptionConfiguration\",\"s3:GetBucketObjectLockConfiguration\"]",
                                arn, "arn:aws:s3:::" + target))).then().statusCode(200);
                send(signer, "/PutVectorBucketLogging", logging(target)).then().statusCode(200);
            }
            send(admin, "/PutVectorBucketLogging", logging("none-" + suffix)).then().statusCode(400)
                    .body("__type", equalTo("ValidationException")).body("message", containsString("target bucket"));
            send(admin, "/PutVectorBucketLogging", bucket()).then().statusCode(400)
                    .body("__type", equalTo("ValidationException"));
        } finally {
            deleteBuckets();
        }
    }

    private String createBuckets() throws Exception {
        s3("PUT", "/" + target, null).then().statusCode(200);
        return send(admin, "/CreateVectorBucket", bucket()).then().statusCode(200).extract().path("vectorBucketArn");
    }

    private void deleteBuckets() throws Exception {
        send(admin, "/DeleteIndex", index(null));
        send(admin, "/DeleteVectorBucket", bucket());
        accessLogs.deliver();
        for (String key : keys()) {
            s3("DELETE", "/" + target + "/" + key, null);
        }
        s3("DELETE", "/" + target, null);
    }

    private void allowDelivery(String sourceArn) throws Exception {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":"
                + "\"logging.s3.amazonaws.com\"},\"Action\":\"s3:PutObject\",\"Resource\":\"arn:aws:s3:::" + target
                + "/*\",\"Condition\":{\"ArnLike\":{\"aws:SourceArn\":\"" + sourceArn + "\"}}}]}";
        s3("PUT", "/" + target + "?policy", policy).then().statusCode(200);
    }

    private List<String> awaitLines() {
        return await().atMost(Duration.ofSeconds(8)).until(() -> {
            accessLogs.deliver();
            return lines();
        }, found -> EXPECTED.stream().allMatch(part -> found.stream().anyMatch(line -> line.contains(part))));
    }

    private List<String> lines() throws Exception {
        StringBuilder log = new StringBuilder();
        for (String key : keys()) {
            log.append(s3("GET", "/" + target + "/" + key, null)
                    .then().statusCode(200).extract().asString());
        }
        return log.toString().lines().toList();
    }

    private List<String> keys() throws Exception {
        Matcher keys = KEY.matcher(s3("GET", "/" + target, null)
                .then().statusCode(200).extract().asString());
        return keys.results().map(key -> key.group(1)).toList();
    }

    private static String matching(List<String> lines, String part) {
        List<String> matching = lines.stream().filter(line -> line.contains(part)).toList();
        assertEquals(1, matching.size(), lines.toString());
        return matching.get(0);
    }

    private String bucket() {
        return "{\"vectorBucketName\":\"" + source + "\"}";
    }

    private String index(String members) {
        return "{\"vectorBucketName\":\"" + source + "\",\"indexName\":\"idx\"" + (members == null ? "" : "," + members)
                + "}";
    }

    private String logging(String to) {
        return "{\"vectorBucketName\":\"" + source + "\",\"vectorBucketLoggingStatus\":{\"loggingEnabled\":{"
                + "\"targetBucket\":\"" + to + "\",\"targetPrefix\":\"logs/\",\"targetObjectKeyFormat\":{"
                + "\"partitionedPrefix\":{\"partitionDateSource\":\"EventTime\"}}}}}";
    }

    private Response send(AwsRequestSigner signer, String path, String body) throws Exception {
        return SignedRestRequests.send(endpoint, signer, "POST", path, body, "application/json");
    }

    private Response s3(String method, String path, String body) throws Exception {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        return SignedRestRequests.send(endpoint, s3, method, path, body, "application/json",
                Map.of("x-amz-content-sha256", Digests.sha256Hex(bytes)));
    }
}
