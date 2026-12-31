package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** LaunchInstances on a group with one zone and on one with two. */
@QuarkusTest
class AutoScalingLaunchInstancesIntegrationTest {

    private static final String RESULT = "LaunchInstancesResponse.LaunchInstancesResult";
    private static final String GROUP = "DescribeAutoScalingGroupsResponse.DescribeAutoScalingGroupsResult"
            + ".AutoScalingGroups.member";

    private String name;

    @BeforeEach
    void createGroup() {
        name = "launch-" + UUID.randomUUID().toString().substring(0, 8);
        ec2("CreateLaunchTemplate").formParam("LaunchTemplateName", name)
                .formParam("LaunchTemplateData.ImageId", "ami-amazonlinux2023")
                .formParam("LaunchTemplateData.InstanceType", "t3.micro").post("/").then().statusCode(200);
        autoScaling("CreateAutoScalingGroup").formParam("LaunchTemplate.LaunchTemplateName", name)
                .formParam("LaunchTemplate.Version", "1").formParam("MinSize", 0).formParam("MaxSize", 3)
                .formParam("DesiredCapacity", 0).formParam("AvailabilityZones.member.1", "us-east-1a")
                .post("/").then().statusCode(200);
    }

    @AfterEach
    void deleteGroup() {
        try {
            autoScaling("DeleteAutoScalingGroup").formParam("ForceDelete", true).post("/").then().statusCode(200);
        } finally {
            ec2("DeleteLaunchTemplate").formParam("LaunchTemplateName", name).post("/").then().statusCode(200);
        }
    }

    @Test
    void theInstancesAreReturnedAndJoinTheGroup() {
        XmlPath answer = launch("token-1", 2).statusCode(200)
                .body(RESULT + ".AutoScalingGroupName", equalTo(name))
                .body(RESULT + ".ClientToken", equalTo(name + "-token-1"))
                .body(RESULT + ".Instances.member.size()", equalTo(1))
                .body(RESULT + ".Instances.member.InstanceType", equalTo("t3.micro"))
                .body(RESULT + ".Instances.member.MarketType", equalTo("on-demand"))
                .body(RESULT + ".Instances.member.AvailabilityZone", equalTo("us-east-1a"))
                .body(RESULT + ".Instances.member.AvailabilityZoneId", equalTo("use1-az1"))
                .body(RESULT + ".Instances.member.SubnetId", containsString("subnet-"))
                .body(RESULT + ".Instances.member.InstanceIds.member.size()", equalTo(2))
                .body(RESULT + ".Errors.member.size()", equalTo(0))
                .extract().xmlPath();

        group().body(GROUP + ".DesiredCapacity", equalTo("2"))
                .body(GROUP + ".Instances.member.InstanceId.list()",
                        equalTo(answer.getList(RESULT + ".Instances.member.InstanceIds.member")));
    }

    @Test
    void aRepeatedTokenLaunchesNothingMore() {
        String instanceId = launch("token-2", 1).statusCode(200).extract().xmlPath()
                .getString(RESULT + ".Instances.member.InstanceIds.member");

        launch("token-2", 1).statusCode(200)
                .body(RESULT + ".Instances.member.InstanceIds.member", equalTo(instanceId));
        launch("token-2", 2).statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("IdempotentParameterMismatch"))
                .body("ErrorResponse.Error.Message", equalTo("Different request parameters found in the last request "
                        + "used with the provided token name"));

        group().body(GROUP + ".DesiredCapacity", equalTo("1"))
                .body(GROUP + ".Instances.member.size()", equalTo(1));
    }

    @Test
    void theRequestNamesOneOfTheGroupsZones() {
        autoScaling("UpdateAutoScalingGroup").formParam("AvailabilityZones.member.1", "us-east-1a")
                .formParam("AvailabilityZones.member.2", "us-east-1b").post("/").then().statusCode(200);

        assertRefused(launch("token-3", 1),
                "You must specify 1 of either AvailabilityZones, AvailabilityZoneIds, or Subnets");
        assertRefused(launchRequest("token-3", 1).formParam("AvailabilityZones.member.1", "us-east-1c").post("/")
                .then(), "Unrecognized Availability Zone: us-east-1c. The zones on the Auto Scaling Group are: "
                + "us-east-1a, us-east-1b");
        assertRefused(launchRequest("token-3", 1).formParam("SubnetIds.member.1", "subnet-0123").post("/").then(),
                "Unrecognized Subnet: subnet-0123. The subnets on the Auto Scaling Group are: ");
        assertRefused(launchRequest("token-3", 1).formParam("AvailabilityZones.member.2", "us-east-1c").post("/")
                .then(), "Unrecognized Availability Zone: us-east-1c. The zones on the Auto Scaling Group are: "
                + "us-east-1a, us-east-1b");
        launchRequest("token-3", 1).formParam("AvailabilityZoneIds.member.1", "use1-az2").post("/").then()
                .statusCode(200).body(RESULT + ".Instances.member.AvailabilityZone", equalTo("us-east-1b"));
    }

    @Test
    void theRequestIsRefusedBeforeAnythingIsLaunched() {
        assertRefused(launch("token-4", 4), "AutoScalingGroup " + name + " has min-size=0, max-size=3, and "
                + "desired-size=0. To launch 4 instances, please update the AutoScalingGroup sizes appropriately.");
        assertRefused(autoScaling("LaunchInstances").formParam("RequestedCapacity", "2147483648")
                .formParam("ClientToken", "token-4").post("/").then(), "RequestedCapacity must be an integer.");
        autoScaling("LaunchInstances").formParam("RequestedCapacity", 1).post("/").then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"));
        given().header("Authorization", EnforcementFixtures.auth("AKID", "autoscaling"))
                .formParam("Action", "LaunchInstances").formParam("AutoScalingGroupName", "no-such-group")
                .formParam("RequestedCapacity", 1).formParam("ClientToken", "token-4").post("/").then()
                .statusCode(400).body("ErrorResponse.Error.Message",
                        equalTo("AutoScalingGroup not found - No such Auto Scaling group: no-such-group"));
        group().body(GROUP + ".DesiredCapacity", equalTo("0")).body(GROUP + ".Instances.member.size()", equalTo(0));
    }

    private static void assertRefused(ValidatableResponse answer, String message) {
        XmlPath error = answer.statusCode(400).extract().xmlPath();
        assertEquals("ValidationError", error.getString("ErrorResponse.Error.Code"));
        assertEquals(message, error.getString("ErrorResponse.Error.Message"));
    }

    private ValidatableResponse launch(String clientToken, int capacity) {
        return launchRequest(clientToken, capacity).post("/").then();
    }

    private RequestSpecification launchRequest(String clientToken, int capacity) {
        return autoScaling("LaunchInstances").formParam("ClientToken", name + "-" + clientToken)
                .formParam("RequestedCapacity", capacity);
    }

    private ValidatableResponse group() {
        return given().header("Authorization", EnforcementFixtures.auth("AKID", "autoscaling"))
                .formParam("Action", "DescribeAutoScalingGroups").formParam("AutoScalingGroupNames.member.1", name)
                .post("/").then().statusCode(200);
    }

    private RequestSpecification autoScaling(String action) {
        return given().header("Authorization", EnforcementFixtures.auth("AKID", "autoscaling"))
                .formParam("Action", action).formParam("AutoScalingGroupName", name);
    }

    private static RequestSpecification ec2(String action) {
        return given().header("Authorization", EnforcementFixtures.auth("AKID", "ec2")).formParam("Action", action);
    }
}
