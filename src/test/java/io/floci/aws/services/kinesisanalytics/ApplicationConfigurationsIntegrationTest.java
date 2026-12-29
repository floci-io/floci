package io.floci.aws.services.kinesisanalytics;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.config.JsonPathConfig;
import io.restassured.path.json.config.JsonPathConfig.NumberReturnType;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.core.common.JacksonConfig.jsonMapper;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/** Logging options, VPC configurations, versions and the maintenance window of an application, over HTTP. */
@QuarkusTest
class ApplicationConfigurationsIntegrationTest {

    private static final ObjectMapper MAPPER = jsonMapper();
    private static final String STREAM = "arn:aws:logs:us-east-1:000000000000:log-group:flink:log-stream:one";
    private static final String OTHER_STREAM = "arn:aws:logs:us-east-1:000000000000:log-group:flink:log-stream:two";

    private String name;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void create() {
        name = "conf-" + UUID.randomUUID();
        call("CreateApplication", Map.of("RuntimeEnvironment", "FLINK-1_20",
                "ServiceExecutionRole", "arn:aws:iam::000000000000:role/x")).statusCode(200)
                .body("ApplicationDetail", not(hasKey("CloudWatchLoggingOptionDescriptions")));
    }

    @AfterEach
    void delete() {
        Object created = describe().extract()
                .jsonPath(JsonPathConfig.jsonPathConfig().numberReturnType(NumberReturnType.BIG_DECIMAL))
                .get("ApplicationDetail.CreateTimestamp");
        call("DeleteApplication", Map.of("CreateTimestamp", created)).statusCode(200);
    }

    @Test
    void aLoggingOptionIsAddedMovedAndDeletedWithAVersionEach() {
        String id = call("AddApplicationCloudWatchLoggingOption", Map.of("CurrentApplicationVersionId", 1,
                "CloudWatchLoggingOption", Map.of("LogStreamARN", STREAM))).statusCode(200)
                .body("ApplicationVersionId", equalTo(2))
                .body("CloudWatchLoggingOptionDescriptions.LogStreamARN", contains(STREAM))
                .extract().path("CloudWatchLoggingOptionDescriptions[0].CloudWatchLoggingOptionId");

        call("UpdateApplication", Map.of("CurrentApplicationVersionId", 2, "CloudWatchLoggingOptionUpdates",
                List.of(Map.of("CloudWatchLoggingOptionId", id, "LogStreamARNUpdate", OTHER_STREAM)))).statusCode(200)
                .body("ApplicationDetail.CloudWatchLoggingOptionDescriptions.CloudWatchLoggingOptionId", contains(id))
                .body("ApplicationDetail.CloudWatchLoggingOptionDescriptions.LogStreamARN", contains(OTHER_STREAM));

        version(1).body("ApplicationVersionDetail", not(hasKey("CloudWatchLoggingOptionDescriptions")))
                .body("ApplicationVersionDetail.ApplicationVersionId", equalTo(1));
        version(2).body("ApplicationVersionDetail.CloudWatchLoggingOptionDescriptions.LogStreamARN", contains(STREAM));

        call("DeleteApplicationCloudWatchLoggingOption", Map.of("CurrentApplicationVersionId", 3,
                "CloudWatchLoggingOptionId", id)).statusCode(200)
                .body("ApplicationVersionId", equalTo(4))
                .body("CloudWatchLoggingOptionDescriptions", empty());
        refused("DeleteApplicationCloudWatchLoggingOption", Map.of("CurrentApplicationVersionId", 4,
                "CloudWatchLoggingOptionId", id), "InvalidArgumentException",
                "There are no CloudWatchLoggingOptions associated with the Application that you would like to Delete.");
        describe().body("ApplicationDetail.ApplicationVersionId", equalTo(4));
    }

    @Test
    void aChangeNeedsTheCurrentVersionOrItsTokenAndChangesNothingWhenRefused() {
        Map<String, Object> option = Map.of("LogStreamARN", STREAM);
        refused("AddApplicationCloudWatchLoggingOption", Map.of("CloudWatchLoggingOption", option),
                "InvalidArgumentException", "CurrentApplicationVersionId or ConditionalToken parameter should be "
                        + "provided for application with RuntimeEnvironment: FLINK-1_20");
        refused("AddApplicationCloudWatchLoggingOption", Map.of("CurrentApplicationVersionId", 7,
                "CloudWatchLoggingOption", option), "ConcurrentModificationException", "The provided application "
                + "version ID does not match the most recent version for the application.");
        refused("AddApplicationCloudWatchLoggingOption", Map.of("CurrentApplicationVersionId", 1,
                "CloudWatchLoggingOption", Map.of("LogStreamARN", "arn:aws:s3:::bucket")),
                "InvalidArgumentException", "LogStreamARN 'arn:aws:s3:::bucket' is not the ARN of a CloudWatch log "
                        + "stream.");
        for (String elsewhere : List.of(STREAM.replace("000000000000", "111111111111"),
                STREAM.replace("us-east-1", "eu-west-1"), STREAM.replace("arn:aws:", "arn:aws-cn:"))) {
            String outside = "LogStreamARN '" + elsewhere + "' is not in the account and Region of the application.";
            refused("AddApplicationCloudWatchLoggingOption", Map.of("CurrentApplicationVersionId", 1,
                    "CloudWatchLoggingOption", Map.of("LogStreamARN", elsewhere)), "InvalidArgumentException", outside);
        }
        refused("AddApplicationCloudWatchLoggingOption", Map.of("CurrentApplicationVersionId", 1),
                "ValidationException", "1 validation error detected: Value null at 'cloudWatchLoggingOption' failed to satisfy constraint: "
                        + "Member must not be null");
        refused("UpdateApplication", Map.of("CurrentApplicationVersionId", 1, "CloudWatchLoggingOptionUpdates",
                List.of(Map.of("CloudWatchLoggingOptionId", "9.9", "LogStreamARNUpdate", STREAM))),
                "InvalidArgumentException", "The CloudWatchLoggingOptionId '9.9' that you would like to update "
                        + "doesn't exist, please choose correct CloudWatchLoggingOptionId to update.");
        String token = describe().body("ApplicationDetail.ApplicationVersionId", equalTo(1))
                .extract().path("ApplicationDetail.ConditionalToken");

        Map<String, Object> byToken = Map.of("ConditionalToken", token, "CloudWatchLoggingOption", option);
        call("AddApplicationCloudWatchLoggingOption", byToken).statusCode(200)
                .body("ApplicationVersionId", equalTo(2));
        call("AddApplicationCloudWatchLoggingOption", byToken).statusCode(400)
                .body("__type", containsString("ConcurrentModificationException"));
    }

    @Test
    void aVpcConfigurationTakesItsVpcFromTheSubnets() {
        String subnet = ec2("DescribeSubnets", "DescribeSubnetsResponse.subnetSet.item[0].subnetId");
        String vpc = ec2("DescribeSubnets", "DescribeSubnetsResponse.subnetSet.item[0].vpcId");
        String group = given().header("Authorization", authorization("ec2"))
                .formParam("Action", "DescribeSecurityGroups").formParam("Filter.1.Name", "vpc-id")
                .formParam("Filter.1.Value.1", vpc).when().post("/").then().statusCode(200)
                .extract().path("DescribeSecurityGroupsResponse.securityGroupInfo.item[0].groupId");

        refused("AddApplicationVpcConfiguration", Map.of("CurrentApplicationVersionId", 1, "VpcConfiguration",
                Map.of("SubnetIds", List.of("subnet-0123456789abcdef0"), "SecurityGroupIds", List.of(group))),
                "InvalidArgumentException", "The subnet ID 'subnet-0123456789abcdef0' does not exist");
        String id = call("AddApplicationVpcConfiguration", Map.of("CurrentApplicationVersionId", 1,
                "VpcConfiguration", Map.of("SubnetIds", List.of(subnet), "SecurityGroupIds", List.of(group))))
                .statusCode(200)
                .body("ApplicationVersionId", equalTo(2))
                .body("VpcConfigurationDescription.VpcId", equalTo(vpc))
                .body("VpcConfigurationDescription.SubnetIds", contains(subnet))
                .body("VpcConfigurationDescription.SecurityGroupIds", contains(group))
                .extract().path("VpcConfigurationDescription.VpcConfigurationId");
        describe().body("ApplicationDetail.ApplicationConfigurationDescription.VpcConfigurationDescriptions"
                + ".VpcConfigurationId", contains(id));

        call("DeleteApplicationVpcConfiguration", Map.of("CurrentApplicationVersionId", 2,
                "VpcConfigurationId", id)).statusCode(200).body("ApplicationVersionId", equalTo(3));
        describe().body("ApplicationDetail", not(hasKey("ApplicationConfigurationDescription")));
    }

    @Test
    void theVersionsAreListedInPages() {
        for (int version = 1; version <= 2; version++) {
            call("UpdateApplication", Map.of("CurrentApplicationVersionId", version,
                    "ServiceExecutionRoleUpdate", "arn:aws:iam::000000000000:role/r" + version)).statusCode(200);
        }

        String token = call("ListApplicationVersions", Map.of("Limit", 2)).statusCode(200)
                .body("ApplicationVersionSummaries.ApplicationVersionId", contains(1, 2))
                .extract().path("NextToken");
        call("ListApplicationVersions", Map.of("Limit", 2, "NextToken", token)).statusCode(200)
                .body("ApplicationVersionSummaries", hasSize(1))
                .body("ApplicationVersionSummaries[0].ApplicationVersionId", equalTo(3))
                .body("ApplicationVersionSummaries[0].ApplicationStatus", equalTo("READY"))
                .body("NextToken", nullValue());
        refused("ListApplicationVersions", Map.of("NextToken", "forged"), "InvalidArgumentException",
                "Invalid NextToken.");
        version(2).body("ApplicationVersionDetail.ServiceExecutionRole", equalTo("arn:aws:iam::000000000000:role/r1"));
        call("DescribeApplicationVersion", Map.of("ApplicationVersionId", 4)).statusCode(400)
                .body("__type", containsString("ResourceNotFoundException"));
    }

    @Test
    void theMaintenanceWindowStartsAtTheRegionsHourUntilItIsMoved() {
        String window = "ApplicationDetail.ApplicationMaintenanceConfigurationDescription.";
        describe().body(window + "ApplicationMaintenanceWindowStartTime", equalTo("03:00"))
                .body(window + "ApplicationMaintenanceWindowEndTime", equalTo("11:00"));

        call("UpdateApplicationMaintenanceConfiguration", Map.of("ApplicationMaintenanceConfigurationUpdate",
                Map.of("ApplicationMaintenanceWindowStartTimeUpdate", "20:30"))).statusCode(200)
                .body("ApplicationMaintenanceConfigurationDescription.ApplicationMaintenanceWindowEndTime",
                        equalTo("04:30"));
        refused("UpdateApplicationMaintenanceConfiguration", Map.of("ApplicationMaintenanceConfigurationUpdate",
                Map.of("ApplicationMaintenanceWindowStartTimeUpdate", "24:00")), "ValidationException",
                "1 validation error detected: Value '24:00' at 'applicationMaintenanceConfigurationUpdate"
                        + ".applicationMaintenanceWindowStartTimeUpdate' failed to satisfy constraint: Member must "
                        + "satisfy regular expression pattern: ([01][0-9]|2[0-3]):[0-5][0-9]");
        describe().body(window + "ApplicationMaintenanceWindowStartTime", equalTo("20:30"))
                .body("ApplicationDetail.ApplicationVersionId", equalTo(1));
    }

    private ValidatableResponse describe() {
        return call("DescribeApplication", Map.of()).statusCode(200);
    }

    private ValidatableResponse version(int id) {
        return call("DescribeApplicationVersion", Map.of("ApplicationVersionId", id)).statusCode(200);
    }

    private void refused(String action, Map<String, Object> request, String type, String message) {
        call(action, request).statusCode(400).body("__type", containsString(type)).body("message", equalTo(message));
    }

    private ValidatableResponse call(String action, Map<String, Object> request) {
        Map<String, Object> body = new HashMap<>(request);
        body.put("ApplicationName", name);
        return given().header("X-Amz-Target", "KinesisAnalytics_20180523." + action)
                .header("Authorization", authorization("kinesisanalytics"))
                .contentType("application/x-amz-json-1.1").body(MAPPER.writeValueAsString(body))
                .when().post("/").then();
    }

    private static String ec2(String action, String path) {
        return given().header("Authorization", authorization("ec2")).formParam("Action", action)
                .when().post("/").then().statusCode(200).extract().path(path);
    }

    private static String authorization(String service) {
        return "AWS4-HMAC-SHA256 Credential=AKID/20261227/us-east-1/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
