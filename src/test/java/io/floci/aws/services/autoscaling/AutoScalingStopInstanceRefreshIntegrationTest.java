package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** CancelInstanceRefresh and RollbackInstanceRefresh, on a group whose refresh is suspended so it stays in progress. */
@QuarkusTest
class AutoScalingStopInstanceRefreshIntegrationTest {

    private static final String REFRESH = "DescribeInstanceRefreshesResponse.DescribeInstanceRefreshesResult"
            + ".InstanceRefreshes.member";
    private static final String GROUP = "DescribeAutoScalingGroupsResponse.DescribeAutoScalingGroupsResult"
            + ".AutoScalingGroups.member";

    @Inject
    AutoScalingReconciler reconciler;

    private String name;

    @BeforeEach
    void createGroup() {
        name = "refresh-stop-" + UUID.randomUUID().toString().substring(0, 8);
        ec2("CreateLaunchTemplate").formParam("LaunchTemplateName", name)
                .formParam("LaunchTemplateData.ImageId", "ami-amazonlinux2023")
                .formParam("LaunchTemplateData.InstanceType", "t3.micro").post("/").then().statusCode(200);
        ec2("CreateLaunchTemplateVersion").formParam("LaunchTemplateName", name).formParam("SourceVersion", "1")
                .formParam("LaunchTemplateData.InstanceType", "t3.small").post("/").then().statusCode(200);
        autoScaling("CreateAutoScalingGroup").formParam("LaunchTemplate.LaunchTemplateName", name)
                .formParam("LaunchTemplate.Version", "1").formParam("MinSize", 0).formParam("MaxSize", 1)
                .formParam("DesiredCapacity", 1).formParam("AvailabilityZones.member.1", "us-east-1a")
                .post("/").then().statusCode(200);
        reconciler.reconcileAll();
        reconciler.reconcileAll();
        autoScaling("SuspendProcesses").formParam("ScalingProcesses.member.1", "InstanceRefresh")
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
    void cancelLeavesTheGroupAsItWas() {
        String original = group().extract().xmlPath().getString(GROUP + ".Instances.member.InstanceId");
        String refreshId = startRefreshToSecondVersion();

        String cancelled = autoScaling("CancelInstanceRefresh").post("/").then().statusCode(200).extract().xmlPath()
                .getString("CancelInstanceRefreshResponse.CancelInstanceRefreshResult.InstanceRefreshId");
        assertEquals(refreshId, cancelled);

        autoScaling("DescribeInstanceRefreshes").post("/").then().statusCode(200)
                .body(REFRESH + ".Status", equalTo("Cancelled"))
                .body(REFRESH + ".StatusReason", equalTo("Cancelled due to user request."))
                .body(not(containsString("RollbackDetails")));
        group().body(GROUP + ".LaunchTemplate.Version", equalTo("1"))
                .body(GROUP + ".Instances.member.InstanceId", equalTo(original))
                .body(GROUP + ".Instances.member.LifecycleState", equalTo("InService"));
        autoScaling("CancelInstanceRefresh").formParam("WaitForTransitioningInstances", false).post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ActiveInstanceRefreshNotFound"))
                .body("ErrorResponse.Error.Message", equalTo("No in progress, baking, pending, or cancelling "
                        + "Instance Refresh found for Auto Scaling group " + name + "."));
    }

    @Test
    void rollbackReportsWhatItRolledBackFrom() {
        String refreshId = startRefreshToSecondVersion();

        String rolledBack = autoScaling("RollbackInstanceRefresh").post("/").then().statusCode(200).extract().xmlPath()
                .getString("RollbackInstanceRefreshResponse.RollbackInstanceRefreshResult.InstanceRefreshId");
        assertEquals(refreshId, rolledBack);

        // No instance had been replaced, so there is none to replace back.
        autoScaling("DescribeInstanceRefreshes").post("/").then().statusCode(200)
                .body(REFRESH + ".Status", equalTo("RollbackSuccessful"))
                .body(REFRESH + ".PercentageComplete", equalTo("0"))
                .body(REFRESH + ".InstancesToUpdate", equalTo("1"))
                .body(REFRESH + ".RollbackDetails.RollbackReason", equalTo("Rollback triggered due to user request."))
                .body(REFRESH + ".RollbackDetails.PercentageCompleteOnRollback", equalTo("0"))
                .body(REFRESH + ".RollbackDetails.InstancesToUpdateOnRollback", equalTo("1"));
        group().body(GROUP + ".LaunchTemplate.Version", equalTo("1"));
        autoScaling("RollbackInstanceRefresh").post("/").then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ActiveInstanceRefreshNotFound"))
                .body("ErrorResponse.Error.Message", equalTo("No in progress or baking Instance Refresh found for "
                        + "Auto Scaling group " + name + "."));
    }

    @Test
    void rollbackRefusesAFloatingTemplateVersion() {
        autoScaling("UpdateAutoScalingGroup").formParam("LaunchTemplate.LaunchTemplateName", name)
                .formParam("LaunchTemplate.Version", "$Latest").post("/").then().statusCode(200);

        autoScaling("RollbackInstanceRefresh").post("/").then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("IrreversibleInstanceRefresh"))
                .body("ErrorResponse.Error.Message", equalTo("This Auto Scaling group's launch template version isn't "
                        + "compatible with a rollback. Rollbacks are not supported when the Auto Scaling group uses "
                        + "the launch template's '$Latest' or '$Default' version."));
    }

    @Test
    void bothRefuseAGroupThatDoesNotExist() {
        for (String action : new String[] {"CancelInstanceRefresh", "RollbackInstanceRefresh"}) {
            given().header("Authorization", EnforcementFixtures.auth("AKID", "autoscaling"))
                    .formParam("Action", action)
                    .formParam("AutoScalingGroupName", "no-such-group").post("/").then().statusCode(400)
                    .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                    .body("ErrorResponse.Error.Message", equalTo("AutoScalingGroup name not found - Auto Scaling "
                            + "group with name no-such-group not found"));
            given().header("Authorization", EnforcementFixtures.auth("AKID", "autoscaling"))
                    .formParam("Action", action)
                    .post("/").then().statusCode(400)
                    .body("ErrorResponse.Error.Code", equalTo("ValidationError"));
        }
    }

    private String startRefreshToSecondVersion() {
        return autoScaling("StartInstanceRefresh")
                .formParam("DesiredConfiguration.LaunchTemplate.LaunchTemplateName", name)
                .formParam("DesiredConfiguration.LaunchTemplate.Version", "2")
                .post("/").then().statusCode(200).extract().xmlPath()
                .getString("StartInstanceRefreshResponse.StartInstanceRefreshResult.InstanceRefreshId");
    }

    private ValidatableResponse group() {
        return given().header("Authorization", EnforcementFixtures.auth("AKID", "autoscaling"))
                .formParam("Action", "DescribeAutoScalingGroups")
                .formParam("AutoScalingGroupNames.member.1", name).post("/").then().statusCode(200);
    }

    private RequestSpecification autoScaling(String action) {
        return given().header("Authorization", EnforcementFixtures.auth("AKID", "autoscaling")).formParam("Action", action)
                .formParam("AutoScalingGroupName", name);
    }

    private static RequestSpecification ec2(String action) {
        return given().header("Authorization", EnforcementFixtures.auth("AKID", "ec2")).formParam("Action", action);
    }
}
