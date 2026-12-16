package io.floci.aws.services.iot;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iot.IotClient;
import software.amazon.awssdk.services.iot.model.ConflictException;
import software.amazon.awssdk.services.iot.model.CreateDynamicThingGroupResponse;
import software.amazon.awssdk.services.iot.model.DescribeJobResponse;
import software.amazon.awssdk.services.iot.model.DescribeJobTemplateResponse;
import software.amazon.awssdk.services.iot.model.DescribeThingGroupResponse;
import software.amazon.awssdk.services.iot.model.DynamicGroupStatus;
import software.amazon.awssdk.services.iot.model.GroupNameAndArn;
import software.amazon.awssdk.services.iot.model.InvalidQueryException;
import software.amazon.awssdk.services.iot.model.InvalidRequestException;
import software.amazon.awssdk.services.iot.model.JobTemplateSummary;
import software.amazon.awssdk.services.iot.model.ResourceNotFoundException;
import software.amazon.awssdk.services.iot.model.ThingIndexingMode;
import software.amazon.awssdk.services.iot.model.VersionConflictException;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Dynamic thing groups and job templates, driven by the AWS SDK. Each test uses its own account. */
@QuarkusTest
class IotDeviceManagementIntegrationTest {

    @Test
    void dynamicGroupMembersFollowItsQuery() {
        try (IotClient iot = client("111100000301")) {
            enableIndexing(iot);
            createThing(iot, "sensor-a", "prod");
            createThing(iot, "sensor-b", "test");

            CreateDynamicThingGroupResponse created = iot.createDynamicThingGroup(r -> r.thingGroupName("production")
                    .queryString("attributes.stage:prod"));
            assertEquals("AWS_Things", created.indexName());
            assertEquals("2017-09-30", created.queryVersion());

            DescribeThingGroupResponse described = iot.describeThingGroup(r -> r.thingGroupName("production"));
            assertEquals("attributes.stage:prod", described.queryString());
            assertEquals(DynamicGroupStatus.ACTIVE, described.status());
            assertEquals(List.of("sensor-a"), members(iot, "production"));

            createThing(iot, "sensor-c", "prod");
            assertEquals(List.of("sensor-a", "sensor-c"), members(iot, "production"));
            assertEquals(List.of("production"), iot.listThingGroupsForThing(r -> r.thingName("sensor-c"))
                    .thingGroups().stream().map(GroupNameAndArn::groupName).toList());

            iot.updateDynamicThingGroup(r -> r.thingGroupName("production").expectedVersion(1L)
                    .thingGroupProperties(p -> p.thingGroupDescription("test devices"))
                    .queryString("attributes.stage:test"));
            assertEquals(List.of("sensor-b"), members(iot, "production"));
            assertThrows(VersionConflictException.class,
                    () -> iot.deleteDynamicThingGroup(r -> r.thingGroupName("production").expectedVersion(1L)));
            iot.deleteDynamicThingGroup(r -> r.thingGroupName("production"));
            assertThrows(ResourceNotFoundException.class,
                    () -> iot.describeThingGroup(r -> r.thingGroupName("production")));
        }
    }

    @Test
    void staticAndDynamicGroupOperationsDoNotMix() {
        try (IotClient iot = client("111100000302")) {
            assertThrows(ResourceNotFoundException.class, () -> iot.createDynamicThingGroup(
                    r -> r.thingGroupName("early").queryString("thingName:*")));
            enableIndexing(iot);
            createThing(iot, "pump", "prod");
            assertThrows(InvalidQueryException.class, () -> iot.createDynamicThingGroup(
                    r -> r.thingGroupName("broken").queryString("(thingName:pump")));
            iot.createDynamicThingGroup(r -> r.thingGroupName("all").queryString("thingName:*"));
            iot.createThingGroup(r -> r.thingGroupName("manual"));

            assertThrows(InvalidRequestException.class,
                    () -> iot.addThingToThingGroup(r -> r.thingGroupName("all").thingName("pump")));
            assertThrows(InvalidRequestException.class, () -> iot.deleteThingGroup(r -> r.thingGroupName("all")));
            assertThrows(InvalidRequestException.class,
                    () -> iot.deleteDynamicThingGroup(r -> r.thingGroupName("manual")));
            assertThrows(InvalidRequestException.class, () -> iot.updateIndexingConfiguration(r -> r
                    .thingIndexingConfiguration(c -> c.thingIndexingMode(ThingIndexingMode.OFF))));

            iot.deleteDynamicThingGroup(r -> r.thingGroupName("all"));
            iot.deleteDynamicThingGroup(r -> r.thingGroupName("all"));
            iot.updateIndexingConfiguration(r -> r
                    .thingIndexingConfiguration(c -> c.thingIndexingMode(ThingIndexingMode.OFF)));
        }
    }

    @Test
    void jobsTargetDynamicGroupsAndTakeTheirDocumentFromATemplate() {
        try (IotClient iot = client("111100000303")) {
            enableIndexing(iot);
            createThing(iot, "meter", "prod");
            String groupArn = iot.createDynamicThingGroup(r -> r.thingGroupName("meters")
                    .queryString("attributes.stage:prod")).thingGroupArn();

            String templateArn = iot.createJobTemplate(r -> r.jobTemplateId("configure")
                    .description("push configuration").document("{\"interval\":60}")
                    .timeoutConfig(t -> t.inProgressTimeoutInMinutes(30L))).jobTemplateArn();
            assertEquals("arn:aws:iot:us-east-1:111100000303:jobtemplate/configure", templateArn);
            assertThrows(ConflictException.class, () -> iot.createJobTemplate(
                    r -> r.jobTemplateId("configure").description("again").document("{}")));

            iot.createJob(r -> r.jobId("configure-meters").targets(groupArn).jobTemplateArn(templateArn));
            DescribeJobResponse job = iot.describeJob(r -> r.jobId("configure-meters"));
            assertEquals(templateArn, job.job().jobTemplateArn());
            assertEquals("push configuration", job.job().description());
            // The Jobs data plane's execution carries the job's document; the control plane's does not.
            given().header("Authorization", auth("111100000303", "iot-jobs-data"))
            .when().get("/things/meter/jobs/configure-meters")
            .then().statusCode(200).body("execution.jobDocument", equalTo("{\"interval\":60}"));
            assertEquals(1, iot.listJobExecutionsForThing(r -> r.thingName("meter")).executionSummaries().size());

            iot.createJobTemplate(r -> r.jobTemplateId("copy").description("from a job")
                    .jobArn(job.job().jobArn()));
            DescribeJobTemplateResponse copy = iot.describeJobTemplate(r -> r.jobTemplateId("copy"));
            assertEquals("{\"interval\":60}", copy.document());
            assertEquals(30L, iot.describeJobTemplate(r -> r.jobTemplateId("configure"))
                    .timeoutConfig().inProgressTimeoutInMinutes());
            assertEquals(List.of("configure", "copy"), iot.listJobTemplates(r -> { }).jobTemplates().stream()
                    .map(JobTemplateSummary::jobTemplateId).toList());

            iot.deleteJobTemplate(r -> r.jobTemplateId("copy"));
            assertThrows(ResourceNotFoundException.class, () -> iot.describeJobTemplate(r -> r.jobTemplateId("copy")));
            assertThrows(ResourceNotFoundException.class, () -> iot.createJob(r -> r.jobId("late").targets(groupArn)
                    .jobTemplateArn(templateArn.replace("configure", "copy"))));
        }
    }

    @Test
    void aPageSizeThatIsNotANumberIsAnInvalidRequest() {
        given().header("Authorization", auth("111100000305", "iot"))
        .when().get("/job-templates?maxResults=abc")
        .then().statusCode(400).header("x-amzn-ErrorType", equalTo("InvalidRequestException"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"timeoutConfig\": \"soon\"",
            "\"timeoutConfig\": {\"inProgressTimeoutInMinutes\": \"30\"}",
            "\"abortConfig\": {\"criteriaList\": {}}",
            "\"jobExecutionsRolloutConfig\": {\"exponentialRate\": {\"incrementFactor\": \"2\"}}",
            "\"jobExecutionsRetryConfig\": {\"criteriaList\": [\"FAILED\"]}",
            "\"maintenanceWindows\": [{\"startTime\": 5}]",
            "\"destinationPackageVersions\": [1]",
            "\"presignedUrlConfig\": []"
    })
    void aWronglyShapedTemplateSettingIsRefused(String setting) {
        String iot = auth("111100000306", "iot");
        given().header("Authorization", iot).contentType("application/json")
                .body("{\"description\": \"shaped\", \"document\": \"{}\", " + setting + "}")
        .when().put("/job-templates/misshapen")
        .then().statusCode(400).header("x-amzn-ErrorType", equalTo("SerializationException"));

        given().header("Authorization", iot)
        .when().get("/job-templates/misshapen")
        .then().statusCode(404);
    }

    @Test
    void s3BucketsNamedLikeTheNewPathsAreNotShadowed() {
        String s3 = auth("111100000304", "s3");
        for (String bucket : List.of("job-templates", "dynamic-thing-groups")) {
            given().header("Authorization", s3).when().put("/" + bucket).then().statusCode(200);
            try {
                given().header("Authorization", s3)
                .when().get("/" + bucket)
                .then().statusCode(200).body(containsString("<Name>" + bucket + "</Name>"));
            } finally {
                given().header("Authorization", s3).when().delete("/" + bucket).then().statusCode(204);
            }
        }
    }

    private static void enableIndexing(IotClient iot) {
        iot.updateIndexingConfiguration(r -> r
                .thingIndexingConfiguration(c -> c.thingIndexingMode(ThingIndexingMode.REGISTRY)));
    }

    private static void createThing(IotClient iot, String name, String stage) {
        iot.createThing(r -> r.thingName(name).attributePayload(a -> a.attributes(Map.of("stage", stage))));
    }

    private static List<String> members(IotClient iot, String group) {
        return iot.listThingsInThingGroup(r -> r.thingGroupName(group)).things();
    }

    private static IotClient client(String account) {
        return AwsTestClients.create(IotClient.builder(), account, Region.US_EAST_1, Apache5HttpClient.builder());
    }
}
