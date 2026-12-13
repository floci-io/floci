package io.floci.aws.services.cloudtrail;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CloudTrailLogFiles;
import io.floci.aws.testing.CloudTrailRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudtrail.CloudTrailClient;
import software.amazon.awssdk.services.cloudtrail.model.Event;
import software.amazon.awssdk.services.cloudtrail.model.LookupAttributeKey;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;

/**
 * The request ID a call is answered with is the {@code requestID} of its CloudTrail record, so that a caller can find
 * the record of a call it made, failed calls included: "requestID: The value that identifies the request. The service
 * being called generates this value." The response carries it in its request ID headers, and in the body where the
 * protocol has one (a Query response's {@code RequestId}, an S3 error's {@code RequestId}).
 */
@QuarkusTest
class CloudTrailRequestIdIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String S3_REQUEST_ID = "[0-9ABCDEFGHJKMNPQRSTVWXYZ]{16}";
    private static final String UUID_REQUEST_ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    CloudTrailLogWriter writer;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anS3ManagementCallIsRecordedWithTheRequestIdItAnsweredWith() {
        String account = newAccount();
        String bucket = bucket(account, "ct-rid-mgmt-");

        Response created = s3(account).when().put("/" + bucket);
        created.then().statusCode(200);
        Response refused = s3(account).when().get("/" + bucket + "?policy");
        refused.then().statusCode(404);

        String createdId = created.header("x-amz-request-id");
        assertThat(createdId, matchesPattern(S3_REQUEST_ID));
        assertThat(created.header("x-amzn-RequestId"), equalTo(createdId));
        assertThat(requestId(lookup(account, "CreateBucket")), equalTo(createdId));

        String refusedId = refused.header("x-amz-request-id");
        assertThat(refusedId, matchesPattern(S3_REQUEST_ID));
        assertThat(XmlPath.from(refused.asString()).getString("Error.RequestId"), equalTo(refusedId));
        JsonNode record = record(lookup(account, "GetBucketPolicy"));
        assertThat(record.path("errorCode").asString(), equalTo("NoSuchBucketPolicy"));
        assertThat(record.path("requestID").asString(), equalTo(refusedId));
    }

    @Test
    void anS3DataEventIsRecordedWithTheRequestIdItAnsweredWith() throws IOException {
        String account = newAccount();
        String bucket = bucket(account, "ct-rid-data-");
        String logs = bucket(account, "ct-rid-logs-");
        s3(account).when().put("/" + bucket).then().statusCode(200);
        s3(account).when().put("/" + logs).then().statusCode(200);
        CloudTrailRequests.startS3Trail(cleanup, auth(account, "cloudtrail"), "ct-rid-" + account, logs, bucket);

        Response put = s3(account).body("x").when().put("/" + bucket + "/present.txt");
        put.then().statusCode(200);
        Response missing = s3(account).when().get("/" + bucket + "/missing.txt");
        missing.then().statusCode(404);
        Response refused = s3(account).when().get("/" + bucket + "/present.txt?versionId=not-a-version");
        refused.then().statusCode(400);

        writer.flushNow();
        List<JsonNode> records = CloudTrailLogFiles.records(logs, auth(account, "s3")).stream()
                .filter(record -> "Data".equals(record.path("eventCategory").asString()))
                .filter(record -> bucket.equals(record.path("requestParameters").path("bucketName").asString()))
                .toList();
        assertThat(records, hasSize(3));
        for (int i = 0; i < 3; i++) {
            Response answer = List.of(put, missing, refused).get(i);
            String id = answer.header("x-amz-request-id");
            assertThat(id, matchesPattern(S3_REQUEST_ID));
            assertThat(records.get(i).path("requestID").asString(), equalTo(id));
            if (answer.statusCode() >= 400) {
                assertThat(XmlPath.from(answer.asString()).getString("Error.RequestId"), equalTo(id));
            }
        }
    }

    @Test
    void aSecretsManagerCallIsRecordedWithTheRequestIdItAnsweredWith() {
        String account = newAccount();
        String name = "ct-rid-" + UUID.randomUUID();
        secretsManager(account, "CreateSecret", "{\"Name\":\"" + name + "\",\"SecretString\":\"v0\"}")
                .then().statusCode(200);
        cleanup.register(() -> secretsManager(account, "DeleteSecret",
                "{\"SecretId\":\"" + name + "\",\"ForceDeleteWithoutRecovery\":true}"));

        Response written = secretsManager(account, "PutSecretValue",
                "{\"SecretId\":\"" + name + "\",\"SecretString\":\"v1\"}");
        written.then().statusCode(200);

        String id = written.header("x-amzn-RequestId");
        assertThat(id, matchesPattern(UUID_REQUEST_ID));
        assertThat(written.header("x-amz-request-id"), equalTo(id));
        assertThat(requestId(lookup(account, "PutSecretValue")), equalTo(id));
    }

    @Test
    void anIamCallIsRecordedWithTheRequestIdItAnsweredWith() {
        String account = newAccount();
        String user = "ct-rid-" + UUID.randomUUID().toString().substring(0, 8);

        Response created = iam(account, "CreateUser", user);
        created.then().statusCode(200);
        cleanup.register(() -> iam(account, "DeleteUser", user));
        Response missing = iam(account, "GetUser", user + "-missing");
        missing.then().statusCode(404);

        String createdId = created.header("x-amzn-RequestId");
        assertThat(createdId, matchesPattern(UUID_REQUEST_ID));
        assertThat(XmlPath.from(created.asString()).getString("CreateUserResponse.ResponseMetadata.RequestId"),
                equalTo(createdId));
        assertThat(requestId(lookup(account, "CreateUser")), equalTo(createdId));

        String missingId = missing.header("x-amzn-RequestId");
        assertThat(XmlPath.from(missing.asString()).getString("**.find { it.name() == 'RequestId' }"),
                equalTo(missingId));
        JsonNode record = record(lookup(account, "GetUser"));
        assertThat(record.path("errorCode").asString(), equalTo("NoSuchEntityException"));
        assertThat(record.path("requestID").asString(), equalTo(missingId));
    }

    @Test
    void anStsCallIsRecordedWithTheRequestIdItAnsweredWith() {
        String account = newAccount();

        Response identity = given().header("Authorization", auth(account, "sts"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "GetCallerIdentity")
                .formParam("Version", "2011-06-15")
                .when().post("/");
        identity.then().statusCode(200);

        String id = identity.header("x-amzn-RequestId");
        assertThat(id, matchesPattern(UUID_REQUEST_ID));
        assertThat(XmlPath.from(identity.asString())
                .getString("GetCallerIdentityResponse.ResponseMetadata.RequestId"), equalTo(id));
        assertThat(requestId(lookup(account, "GetCallerIdentity")), equalTo(id));
    }

    private RequestSpecification s3(String account) {
        return given().header("Authorization", auth(account, "s3"));
    }

    private String bucket(String account, String prefix) {
        String name = prefix + account;
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), auth(account, "s3"), name));
        return name;
    }

    private static Response secretsManager(String account, String action, String body) {
        return given().header("Authorization", auth(account, "secretsmanager"))
                .header("X-Amz-Target", "secretsmanager." + action)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/");
    }

    private static Response iam(String account, String action, String user) {
        return given().header("Authorization", auth(account, "iam"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", action)
                .formParam("Version", "2010-05-08")
                .formParam("UserName", user)
                .when().post("/");
    }

    private Event lookup(String account, String eventName) {
        try (CloudTrailClient cloudTrail = AwsTestClients.create(CloudTrailClient.builder(), account,
                Region.US_EAST_1, endpoint)) {
            List<Event> events = cloudTrail.lookupEvents(r -> r.lookupAttributes(
                    a -> a.attributeKey(LookupAttributeKey.EVENT_NAME).attributeValue(eventName))).events();
            assertThat(events, hasSize(1));
            return events.getFirst();
        }
    }

    private static String requestId(Event event) {
        return record(event).path("requestID").asString();
    }

    private static JsonNode record(Event event) {
        return MAPPER.readTree(event.cloudTrailEvent());
    }

    private static String newAccount() {
        return String.valueOf(ThreadLocalRandom.current().nextLong(100_000_000_000L, 1_000_000_000_000L));
    }
}
