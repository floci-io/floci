package io.floci.aws.services.cloudtrail;

import io.floci.aws.testing.CloudTrailLogFiles;
import io.floci.aws.testing.CloudTrailRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;

/**
 * CloudTrail's own API calls reach the trails that log management events, as any service's calls do,
 * and a trail whose logging is stopped receives no event that occurred afterwards.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudTrailApiEventsIntegrationTest {

    private static final String ACCOUNT = "661100000291";

    @TestHTTPResource("/")
    static URI baseUri;

    @Inject
    CloudTrailLogWriter writer;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void trailManagementCallsAreRecordedAsManagementEvents() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String audit = "ct-audit-" + suffix;
        String auditLogs = "ct-audit-logs-" + suffix;
        startTrail(audit, auditLogs);
        String main = "ct-main-" + suffix;
        String mainLogs = "ct-main-logs-" + suffix;
        startTrail(main, mainLogs);
        String doomed = "ct-doomed-" + suffix;
        createBucket("ct-doomed-logs-" + suffix);
        cloudTrail(ACCOUNT, "CreateTrail", "{\"Name\":\"" + doomed + "\",\"S3BucketName\":\"ct-doomed-logs-" + suffix
                + "\"}").statusCode(200);
        // The test deletes it itself; this removes it when an assertion fails first.
        cleanup.register(() -> cloudTrail(ACCOUNT, "DeleteTrail", "{\"Name\":\"" + doomed + "\"}"));

        cloudTrail(ACCOUNT, "UpdateTrail", "{\"Name\":\"" + main + "\",\"EnableLogFileValidation\":true,"
                + "\"RecursiveLogging\":false}").statusCode(200).body("RecursiveLogging", equalTo(false));
        cloudTrail(ACCOUNT, "DescribeTrails", "{\"trailNameList\":[\"" + main + "\"]}").statusCode(200)
                .body("trailList[0].RecursiveLogging", equalTo(false));
        cloudTrail(ACCOUNT, "PutEventSelectors", "{\"TrailName\":\"" + main + "\",\"EventSelectors\":"
                + "[{\"ReadWriteType\":\"All\",\"IncludeManagementEvents\":true}]}").statusCode(200);
        cloudTrail(ACCOUNT, "GetTrailStatus", "{\"Name\":\"" + main + "\"}").statusCode(200);
        cloudTrail(ACCOUNT, "UpdateTrail", "{\"Name\":\"ct-missing-" + suffix + "\",\"IsMultiRegionTrail\":true}")
                .statusCode(400).body("message", equalTo("Unknown trail: arn:aws:cloudtrail:us-east-1:" + ACCOUNT
                        + ":trail/ct-missing-" + suffix + " for the user: " + ACCOUNT));
        cloudTrail(ACCOUNT, "StopLogging", "{\"Name\":\"" + main + "\"}").statusCode(200);
        cloudTrail(ACCOUNT, "DeleteTrail", "{\"Name\":\"" + doomed + "\"}").statusCode(200);
        cloudTrail(ACCOUNT, "GetTrailStatus", "{\"Name\":\"" + main + "\"}").statusCode(200);

        List<JsonNode> records = cloudTrailRecords(auditLogs, suffix);

        JsonNode created = only(records, "CreateTrail", main);
        assertThat(created.path("eventSource").asString(), equalTo("cloudtrail.amazonaws.com"));
        assertThat(created.path("eventCategory").asString(), equalTo("Management"));
        assertThat(created.path("readOnly").asBoolean(), equalTo(false));
        assertThat(created.path("awsRegion").asString(), equalTo("us-east-1"));
        assertThat(created.path("sourceIPAddress").asString(), equalTo("127.0.0.1"));
        assertThat(created.path("userAgent").asString(), not(emptyOrNullString()));
        assertThat(created.path("requestParameters").path("s3BucketName").asString(), equalTo(mainLogs));
        assertThat(created.path("responseElements").path("trailARN").asString(),
                equalTo("arn:aws:cloudtrail:us-east-1:" + ACCOUNT + ":trail/" + main));
        assertThat(created.path("responseElements").path("recursiveLogging").asBoolean(false), equalTo(true));

        JsonNode started = only(records, "StartLogging", main);
        assertThat(started.path("requestParameters").path("name").asString(), equalTo(main));
        assertThat(started.path("responseElements").isNull(), equalTo(true));

        JsonNode updated = records.stream().filter(r -> "UpdateTrail".equals(r.path("eventName").asString())
                && !r.has("errorCode")).findFirst().orElseThrow();
        assertThat(updated.path("requestParameters").path("name").asString(), equalTo(main));
        assertThat(updated.path("requestParameters").path("enableLogFileValidation").isBoolean(), equalTo(true));
        assertThat(updated.path("responseElements").path("logFileValidationEnabled").asBoolean(), equalTo(true));
        assertThat(updated.path("requestParameters").path("recursiveLogging").asBoolean(true), equalTo(false));
        assertThat(updated.path("responseElements").path("recursiveLogging").asBoolean(true), equalTo(false));

        JsonNode selectors = only(records, "PutEventSelectors", main);
        assertThat(selectors.path("requestParameters").path("trailName").asString(), equalTo(main));
        assertThat(selectors.path("requestParameters").path("eventSelectors").get(0).path("readWriteType").asString(),
                equalTo("All"));
        assertThat(selectors.path("responseElements").path("eventSelectors").get(0).path("readWriteType").asString(),
                equalTo("All"));

        List<JsonNode> statuses = byName(records, "GetTrailStatus");
        assertThat(statuses, hasSize(2));
        assertThat(statuses.getFirst().path("readOnly").asBoolean(), equalTo(true));
        assertThat(statuses.getFirst().path("responseElements").isNull(), equalTo(true));

        JsonNode missing = only(records, "UpdateTrail", "ct-missing-" + suffix);
        assertThat(missing.path("errorCode").asString(), equalTo("TrailNotFoundException"));
        assertThat(missing.path("errorMessage").asString(), equalTo("Unknown trail: arn:aws:cloudtrail:us-east-1:"
                + ACCOUNT + ":trail/ct-missing-" + suffix + " for the user: " + ACCOUNT));
        assertThat(missing.path("requestParameters").path("isMultiRegionTrail").asBoolean(), equalTo(true));
        assertThat(missing.path("responseElements").isNull(), equalTo(true));

        JsonNode stopped = only(records, "StopLogging", main);
        assertThat(stopped.path("readOnly").asBoolean(), equalTo(false));
        assertThat(stopped.path("requestParameters").path("name").asString(), equalTo(main));
        assertThat(stopped.path("responseElements").isNull(), equalTo(true));
        JsonNode stoppedTrail = stopped.path("resources").get(0);
        assertThat(stoppedTrail.path("type").asString(), equalTo("AWS::CloudTrail::Trail"));
        assertThat(stoppedTrail.path("ARN").asString(), equalTo("arn:aws:cloudtrail:us-east-1:" + ACCOUNT + ":trail/" + main));
        assertThat(stoppedTrail.path("accountId").asString(), equalTo(ACCOUNT));
        assertThat(created.has("resources"), equalTo(false));

        JsonNode deleted = only(records, "DeleteTrail", doomed);
        assertThat(deleted.path("requestParameters").path("name").asString(), equalTo(doomed));
        assertThat(deleted.path("responseElements").isNull(), equalTo(true));
        assertThat(deleted.path("resources").get(0).path("ARN").asString(),
                equalTo("arn:aws:cloudtrail:us-east-1:" + ACCOUNT + ":trail/" + doomed));
        assertThat(deleted.path("resources").get(0).path("type").asString(), equalTo("AWS::CloudTrail::Trail"));
        assertThat(started.path("resources").get(0).path("ARN").asString(),
                equalTo("arn:aws:cloudtrail:us-east-1:" + ACCOUNT + ":trail/" + main));

        List<JsonNode> ownRecords = cloudTrailRecords(mainLogs, suffix);
        assertThat(byName(ownRecords, "PutEventSelectors"), hasSize(1));
        assertThat("the stopped trail receives its own StopLogging", byName(ownRecords, "StopLogging"), hasSize(1));
        assertThat("a trail does not receive the StartLogging that starts it",
                byName(ownRecords, "StartLogging").stream()
                        .filter(r -> main.equals(r.path("requestParameters").path("name").asString())).toList(),
                empty());
        assertThat("a trail does not receive its own CreateTrail",
                byName(ownRecords, "CreateTrail").stream()
                        .filter(r -> main.equals(r.path("requestParameters").path("name").asString())).toList(),
                empty());
        assertThat("no event after StopLogging reaches the stopped trail",
                byName(ownRecords, "DeleteTrail"), empty());
        assertThat(byName(ownRecords, "GetTrailStatus"), hasSize(1));
    }

    @Test
    void aTrailRecordsFromItsStartLoggingToItsStopLogging() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String trail = "ct-span-" + suffix;
        String logs = "ct-span-logs-" + suffix;
        startTrail(trail, logs);

        cloudTrail(ACCOUNT, "GetTrailStatus", "{\"Name\":\"" + trail + "\"}").statusCode(200);
        cloudTrail(ACCOUNT, "StopLogging", "{\"Name\":\"" + trail + "\"}").statusCode(200);
        cloudTrail(ACCOUNT, "DescribeTrails", "{\"trailNameList\":[\"" + trail + "\"]}").statusCode(200);

        List<JsonNode> records = cloudTrailRecords(logs, suffix);
        assertThat(byName(records, "StartLogging"), empty());
        assertThat("a call right after StartLogging is recorded", byName(records, "GetTrailStatus"), hasSize(1));
        assertThat(byName(records, "StopLogging"), hasSize(1));
        assertThat("a call after StopLogging is not", byName(records, "DescribeTrails"), empty());
    }

    @Test
    void aStopLoggingIamEnforcementRefusesIsRecordedAndLoggingGoesOn() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String trail = "ct-kept-" + suffix;
        String logs = "ct-kept-logs-" + suffix;
        startTrail(trail, logs);
        UserCredentials intruder = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"),
                "ct-intruder-" + suffix);

        cloudTrail(intruder.accessKeyId(), "StopLogging", "{\"Name\":\"" + trail + "\"}").statusCode(400);

        JsonNode refused = only(cloudTrailRecords(logs, suffix), "StopLogging", trail);
        assertThat(refused.path("errorCode").asString(), equalTo("AccessDenied"));
        assertThat(refused.path("userIdentity").path("accessKeyId").asString(), equalTo(intruder.accessKeyId()));
        assertThat(refused.path("requestParameters").isNull(), equalTo(true));
        assertThat(cloudTrail(ACCOUNT, "GetTrailStatus", "{\"Name\":\"" + trail + "\"}").statusCode(200)
                .extract().path("IsLogging"), equalTo(true));
    }

    @Test
    void aCreateTrailRefusedOnItsTagsIsRecordedAsCreateTrail() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String audit = "ct-tags-audit-" + suffix;
        String logs = "ct-tags-audit-logs-" + suffix;
        startTrail(audit, logs);
        String userName = "ct-untagger-" + suffix;
        UserCredentials untagger = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"),
                userName);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), userName, "create-only",
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "cloudtrail:CreateTrail", "*")));
        String refused = "ct-tagged-" + suffix;

        cloudTrail(untagger.accessKeyId(), "CreateTrail", "{\"Name\":\"" + refused + "\",\"S3BucketName\":\"" + logs
                + "\",\"TagsList\":[{\"Key\":\"team\",\"Value\":\"audit\"}]}").statusCode(400);

        List<JsonNode> records = cloudTrailRecords(logs, suffix).stream()
                .filter(record -> untagger.accessKeyId().equals(record.path("userIdentity").path("accessKeyId").asString()))
                .toList();
        assertThat(records, hasSize(1));
        assertThat(records.getFirst().path("eventName").asString(), equalTo("CreateTrail"));
        assertThat(records.getFirst().path("errorCode").asString(), equalTo("AccessDenied"));
    }

    private void createBucket(String bucket) {
        given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "s3"))
                .when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(baseUri.getPort(), auth(ACCOUNT, "s3"), bucket));
    }

    private void startTrail(String trail, String bucket) {
        createBucket(bucket);
        cloudTrail(ACCOUNT, "CreateTrail", "{\"Name\":\"" + trail + "\",\"S3BucketName\":\"" + bucket + "\"}")
                .statusCode(200);
        cleanup.register(() -> cloudTrail(ACCOUNT, "DeleteTrail", "{\"Name\":\"" + trail + "\"}"));
        cloudTrail(ACCOUNT, "StartLogging", "{\"Name\":\"" + trail + "\"}").statusCode(200);
    }

    private ValidatableResponse cloudTrail(String accessKeyId, String action, String body) {
        return CloudTrailRequests.invokeCloudTrail(auth(accessKeyId, "cloudtrail"), action, body).then();
    }

    /** The CloudTrail records about this test's trails that the writer delivers to {@code bucket}. */
    private List<JsonNode> cloudTrailRecords(String bucket, String suffix) throws IOException {
        writer.flushNow();
        return CloudTrailLogFiles.records(bucket, auth(ACCOUNT, "s3")).stream()
                .filter(record -> "cloudtrail.amazonaws.com".equals(record.path("eventSource").asString())
                        && record.toString().contains(suffix))
                .toList();
    }

    private static List<JsonNode> byName(List<JsonNode> records, String eventName) {
        return records.stream().filter(record -> eventName.equals(record.path("eventName").asString())).toList();
    }

    private static JsonNode only(List<JsonNode> records, String eventName, String trail) {
        List<JsonNode> found = byName(records, eventName).stream()
                .filter(record -> trail.equals(record.path("requestParameters").path("name").asString())
                        || trail.equals(record.path("requestParameters").path("trailName").asString())
                        || record.path("errorCode").asString().equals("AccessDenied"))
                .toList();
        assertThat(eventName + " about " + trail + " in " + records, found, hasSize(1));
        return found.getFirst();
    }
}
