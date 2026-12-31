package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** PutAccountSetting and what it changes, in a Region no other test uses, as the setting is that of all its groups. */
@QuarkusTest
class AutoScalingAccountSettingIntegrationTest {

    private static final String REGION = "eu-north-1";
    private static final String SETTING = "DescribeAccountSettingsResponse.DescribeAccountSettingsResult"
            + ".Settings.member";
    private static final String GROUP = "DescribeAutoScalingGroupsResponse.DescribeAutoScalingGroupsResult"
            + ".AutoScalingGroups.member";
    private static final String INSTANCE_IDS = GROUP + ".Instances.member.InstanceId";

    @Inject
    AutoScalingReconciler reconciler;

    private final String name = "account-setting-" + UUID.randomUUID();

    @BeforeEach
    void createGroup() {
        request("ec2", "CreateLaunchTemplate").formParam("LaunchTemplateName", name)
                .formParam("LaunchTemplateData.ImageId", "ami-amazonlinux2023")
                .formParam("LaunchTemplateData.InstanceType", "t3.micro").post("/").then().statusCode(200);
        autoScaling("CreateAutoScalingGroup").formParam("LaunchTemplate.LaunchTemplateName", name)
                .formParam("LaunchTemplate.Version", "1").formParam("MinSize", 0).formParam("MaxSize", 1)
                .formParam("DesiredCapacity", 1).formParam("AvailabilityZones.member.1", REGION + "a")
                .post("/").then().statusCode(200);
        reconciler.reconcileAll();
        reconciler.reconcileAll();
    }

    @AfterEach
    void deleteGroup() {
        try {
            putSetting("launchBeforeTerminate", "disabled").statusCode(200);
            autoScaling("DeleteAutoScalingGroup").formParam("ForceDelete", true).post("/").then().statusCode(200);
        } finally {
            request("ec2", "DeleteLaunchTemplate").formParam("LaunchTemplateName", name).post("/").then()
                    .statusCode(200);
        }
    }

    @Test
    void theSettingIsKeptAndTheReplacementComesFirst() {
        String original = group().extract().xmlPath().getString(INSTANCE_IDS);
        putSetting("launchBeforeTerminate", "enabled").statusCode(200)
                .body("PutAccountSettingResponse.ResponseMetadata.RequestId.size()", equalTo(1));
        request("autoscaling", "DescribeAccountSettings").post("/").then().statusCode(200)
                .body(SETTING + ".Name", equalTo("launchBeforeTerminate"))
                .body(SETTING + ".Value", equalTo("enabled"))
                .body(SETTING + ".EnforcementType", equalTo("none"));

        // The instance is unhealthy but no new one can be launched, so it stays.
        autoScaling("SuspendProcesses").formParam("ScalingProcesses.member.1", "Launch").post("/").then()
                .statusCode(200);
        autoScaling("SetInstanceHealth").formParam("InstanceId", original).formParam("HealthStatus", "Unhealthy")
                .formParam("ShouldRespectGracePeriod", false).post("/").then().statusCode(200);
        reconciler.reconcileAll();
        group().body(INSTANCE_IDS, equalTo(original));

        autoScaling("ResumeProcesses").post("/").then().statusCode(200);
        for (int pass = 0; pass < 3; pass++) {
            reconciler.reconcileAll();
        }
        List<String> replaced = group().extract().xmlPath().getList(INSTANCE_IDS);
        assertEquals(1, replaced.size());
        assertFalse(replaced.contains(original));
    }

    @Test
    void refusesAnotherSettingOrValue() {
        refused(putSetting("other", "enabled"), "The account setting other does not exist.");
        refused(putSetting("launchBeforeTerminate", "on"),
                "The account setting launchBeforeTerminate must be enabled or disabled.");
        request("autoscaling", "PutAccountSetting").formParam("Name", "launchBeforeTerminate").post("/").then()
                .statusCode(400).body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", containsString("'value' failed to satisfy constraint"));
    }

    @Test
    void aResizeThatHonorsTheCooldownWaitsForIt() {
        ValidatableResponse refused = autoScaling("SetDesiredCapacity").formParam("DesiredCapacity", 0)
                .formParam("HonorCooldown", true).post("/").then().statusCode(400);
        refused.body("ErrorResponse.Error.Code", equalTo("ScalingActivityInProgress"))
                .body("ErrorResponse.Error.Message",
                        equalTo("Scaling activity  is in progress and blocks this action"));
        group().body(GROUP + ".DesiredCapacity", equalTo("1"));

        autoScaling("SetDesiredCapacity").formParam("DesiredCapacity", 0).formParam("HonorCooldown", false)
                .post("/").then().statusCode(200);
        group().body(GROUP + ".DesiredCapacity", equalTo("0"));
    }

    private ValidatableResponse putSetting(String setting, String value) {
        return request("autoscaling", "PutAccountSetting").formParam("Name", setting).formParam("Value", value)
                .post("/").then();
    }

    private static void refused(ValidatableResponse response, String message) {
        response.statusCode(400).body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo(message));
    }

    private ValidatableResponse group() {
        return request("autoscaling", "DescribeAutoScalingGroups").formParam("AutoScalingGroupNames.member.1", name)
                .post("/").then().statusCode(200);
    }

    private RequestSpecification autoScaling(String action) {
        return request("autoscaling", action).formParam("AutoScalingGroupName", name);
    }

    private static RequestSpecification request(String service, String action) {
        return given().header("Authorization", EnforcementFixtures.auth("AKID", REGION, service))
                .formParam("Action", action);
    }
}
