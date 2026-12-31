package io.floci.aws.services.autoscaling;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.QueryRequests.request;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class AutoScalingCreateFromInstanceIntegrationTest {

    private static final String ACCOUNT = "test";
    private static final String GROUPS =
            "DescribeAutoScalingGroupsResponse.DescribeAutoScalingGroupsResult.AutoScalingGroups.member.";
    private static final String LAUNCH_CONFIGURATIONS =
            "DescribeLaunchConfigurationsResponse.DescribeLaunchConfigurationsResult.LaunchConfigurations.member";

    @Test
    void groupCreatedFromAnInstanceTakesALaunchConfigurationNamedAfterTheGroup() {
        String name = "asg-from-" + UUID.randomUUID().toString().substring(0, 8);
        String instance = null;
        boolean groupCreated = false;
        try {
            instance = request(ACCOUNT, "ec2", "RunInstances").formParam("ImageId", "ami-amazonlinux2023")
                    .formParam("InstanceType", "t3.micro").post("/").then().statusCode(200).extract()
                    .path("RunInstancesResponse.instancesSet.item.instanceId");

            createFromInstance(name, instance).post("/").then().statusCode(200);
            groupCreated = true;

            XmlPath group = request(ACCOUNT, "autoscaling", "DescribeAutoScalingGroups")
                    .formParam("AutoScalingGroupNames.member.1", name).post("/").then().statusCode(200)
                    .extract().xmlPath();
            String launchConfiguration = group.getString(GROUPS + "LaunchConfigurationName");
            XmlPath described = request(ACCOUNT, "ec2", "DescribeInstances")
                    .formParam("InstanceId.1", instance).post("/").then().statusCode(200).extract().xmlPath();
            String instancePath = "DescribeInstancesResponse.reservationSet.item.instancesSet.item.";
            XmlPath configuration = request(ACCOUNT, "autoscaling", "DescribeLaunchConfigurations")
                    .formParam("LaunchConfigurationNames.member.1", name).post("/").then().statusCode(200)
                    .extract().xmlPath();
            assertAll(
                    () -> assertEquals(name, launchConfiguration),
                    () -> assertEquals("ami-amazonlinux2023", configuration.getString(LAUNCH_CONFIGURATIONS + ".ImageId")),
                    () -> assertEquals("t3.micro", configuration.getString(LAUNCH_CONFIGURATIONS + ".InstanceType")),
                    () -> assertEquals(List.of(described.getString(instancePath + "placement.availabilityZone")),
                            group.getList(GROUPS + "AvailabilityZones.member")),
                    () -> assertEquals(described.getString(instancePath + "subnetId"),
                            group.getString(GROUPS + "VPCZoneIdentifier")),
                    () -> assertFalse(configuration.getString(LAUNCH_CONFIGURATIONS + ".AssociatePublicIpAddress").isEmpty()));
        } finally {
            try {
                if (groupCreated) {
                    try {
                        request(ACCOUNT, "autoscaling", "DeleteAutoScalingGroup")
                                .formParam("AutoScalingGroupName", name)
                                .formParam("ForceDelete", true).post("/").then().statusCode(200);
                    } finally {
                        request(ACCOUNT, "autoscaling", "DeleteLaunchConfiguration")
                                .formParam("LaunchConfigurationName", name).post("/").then().statusCode(200);
                    }
                }
            } finally {
                if (instance != null) {
                    request(ACCOUNT, "ec2", "TerminateInstances")
                            .formParam("InstanceId.1", instance).post("/").then().statusCode(200);
                }
            }
        }
    }

    @Test
    void groupFromAnUnknownInstanceIsRefusedWithoutLaunchConfiguration() {
        String name = "asg-missing-" + UUID.randomUUID().toString().substring(0, 8);

        String code = createFromInstance(name, "i-0123456789abcdef0").post("/").then().statusCode(400)
                .extract().xmlPath().getString("ErrorResponse.Error.Code");
        List<Object> configurations = request(ACCOUNT, "autoscaling", "DescribeLaunchConfigurations")
                .formParam("LaunchConfigurationNames.member.1", name).post("/").then().statusCode(200)
                .extract().xmlPath().getList(LAUNCH_CONFIGURATIONS);

        assertAll(
                () -> assertEquals("InvalidInstanceID.NotFound", code),
                () -> assertTrue(configurations.isEmpty()));
    }

    @Test
    void instanceIdIsRefusedAlongsideALaunchConfigurationName() {
        String name = "asg-both-" + UUID.randomUUID().toString().substring(0, 8);

        String code = createFromInstance(name, "i-0123456789abcdef0")
                .formParam("LaunchConfigurationName", "lc-named").post("/").then().statusCode(400)
                .extract().xmlPath().getString("ErrorResponse.Error.Code");

        assertEquals("ValidationError", code);
    }

    private static RequestSpecification createFromInstance(String name, String instanceId) {
        return request(ACCOUNT, "autoscaling", "CreateAutoScalingGroup").formParam("AutoScalingGroupName", name)
                .formParam("InstanceId", instanceId).formParam("MinSize", 0).formParam("MaxSize", 1)
                .formParam("DesiredCapacity", 0);
    }
}
