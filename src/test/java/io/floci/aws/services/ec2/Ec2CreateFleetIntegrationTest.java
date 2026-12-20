package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.startsWith;

/**
 * Contract coverage for the instant CreateFleet request used by Karpenter's EC2 provider.
 *
 * <p>The test exercises the EC2 Query wire name botocore gives the list ({@code LaunchTemplateConfigs.N}), and not
 * ModifyFleet's ({@code LaunchTemplateConfig.N}), and the AWS-compatible DryRun exception. No real Docker runtime is
 * required because the test profile runs EC2 in mock mode.</p>
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class Ec2CreateFleetIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request";
    private static final String CONTRACT_IMAGE_ID = "ami-create-fleet-contract";
    private static String launchTemplateId;

    @ParameterizedTest
    @ValueSource(strings = {"none", "targeted"})
    void fleetRetainsCapacityReservationEligibility(String preference) {
        String capacityId = given().header("Authorization", AUTH_HEADER)
                .formParam("Action", "CreateCapacityReservation")
                .formParam("InstanceType", "t3.small").formParam("InstancePlatform", "Linux/UNIX")
                .formParam("AvailabilityZone", "us-east-1a").formParam("InstanceCount", "1")
                .formParam("InstanceMatchCriteria", "targeted".equals(preference) ? "targeted" : "open")
                .post("/").then().statusCode(200).extract()
                .xmlPath().getString("CreateCapacityReservationResponse.capacityReservation.capacityReservationId");
        String templateId = null;
        String instanceId = null;
        try {
            String selector = "none".equals(preference)
                    ? "CapacityReservationPreference" : "CapacityReservationTarget.CapacityReservationId";
            templateId = given().header("Authorization", AUTH_HEADER)
                    .formParam("Action", "CreateLaunchTemplate")
                    .formParam("LaunchTemplateName", "fleet-capacity-" + UUID.randomUUID())
                    .formParam("LaunchTemplateData.ImageId", "ami-test")
                    .formParam("LaunchTemplateData.InstanceType", "t3.small")
                    .formParam("LaunchTemplateData.Placement.AvailabilityZone", "us-east-1a")
                    .formParam("LaunchTemplateData.CapacityReservationSpecification." + selector,
                            "none".equals(preference) ? "none" : capacityId)
                    .post("/").then().statusCode(200).extract()
                    .xmlPath().getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
            instanceId = given().header("Authorization", AUTH_HEADER)
                    .formParam("Action", "CreateFleet").formParam("Type", "instant")
                    .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", templateId)
                    .formParam("TargetCapacitySpecification.TotalTargetCapacity", "1")
                    .formParam("TargetCapacitySpecification.DefaultTargetCapacityType", "on-demand")
                    .post("/").then().statusCode(200).extract()
                    .xmlPath().getString("CreateFleetResponse.fleetInstanceSet.item.instanceIds.item");
            given().header("Authorization", AUTH_HEADER)
                    .formParam("Action", "DescribeCapacityReservations").formParam("CapacityReservationId.1", capacityId)
                    .post("/").then().statusCode(200)
                    .body("DescribeCapacityReservationsResponse.capacityReservationSet.item.availableInstanceCount",
                            equalTo("none".equals(preference) ? "1" : "0"));
            given().header("Authorization", AUTH_HEADER)
                    .formParam("Action", "DescribeInstances").formParam("InstanceId.1", instanceId)
                    .post("/").then().statusCode(200)
                    .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.capacityReservationId.text()",
                            equalTo("none".equals(preference) ? "" : capacityId));
        } finally {
            if (instanceId != null) {
                given().header("Authorization", AUTH_HEADER).formParam("Action", "TerminateInstances")
                        .formParam("InstanceId.1", instanceId).post("/").then().statusCode(200);
            }
            if (templateId != null) {
                given().header("Authorization", AUTH_HEADER).formParam("Action", "DeleteLaunchTemplate")
                        .formParam("LaunchTemplateId", templateId).post("/").then().statusCode(200);
            }
            given().header("Authorization", AUTH_HEADER).formParam("Action", "CancelCapacityReservation")
                    .formParam("CapacityReservationId", capacityId).post("/").then().statusCode(200);
        }
    }

    @Test
    @Order(1)
    void createFleetDryRunReturnsAwsCompatibleExceptionWithoutLaunching() {
        launchTemplateId = createLaunchTemplate();

        given()
                .formParam("Action", "CreateFleet")
                .formParam("Type", "instant")
                .formParam("DryRun", "true")
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", launchTemplateId)
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version", "1")
                .formParam("LaunchTemplateConfigs.1.Overrides.1.InstanceType", "t3.micro")
                .formParam("LaunchTemplateConfigs.1.Overrides.1.ImageId", CONTRACT_IMAGE_ID)
                .formParam("TargetCapacitySpecification.TotalTargetCapacity", "1")
                .formParam("TargetCapacitySpecification.DefaultTargetCapacityType", "on-demand")
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(412)
                .body(containsString("<Code>DryRunOperation</Code>"));

        given()
                .formParam("Action", "DescribeInstances")
                .formParam("Filter.1.Name", "image-id")
                .formParam("Filter.1.Value.1", CONTRACT_IMAGE_ID)
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.size()", equalTo(0));
    }

    @Test
    @Order(2)
    void createFleetRejectsConflictingSubnetAndAvailabilityZone() {
        given()
                .formParam("Action", "CreateFleet")
                .formParam("Type", "instant")
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", launchTemplateId)
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version", "1")
                .formParam("LaunchTemplateConfigs.1.Overrides.1.InstanceType", "t3.micro")
                .formParam("LaunchTemplateConfigs.1.Overrides.1.ImageId", CONTRACT_IMAGE_ID)
                .formParam("LaunchTemplateConfigs.1.Overrides.1.SubnetId", Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"))
                .formParam("LaunchTemplateConfigs.1.Overrides.1.AvailabilityZone", "us-east-1b")
                .formParam("TargetCapacitySpecification.TotalTargetCapacity", "1")
                .formParam("TargetCapacitySpecification.DefaultTargetCapacityType", "on-demand")
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(400)
                .body(containsString("InvalidParameterCombination"));
    }

    @Test
    @Order(3)
    void createFleetSubnetOverrideDerivesAvailabilityZoneInsteadOfInheritingTemplateZone() {
        String placementLaunchTemplateId = createLaunchTemplateWithAvailabilityZone();

        given()
                .formParam("Action", "CreateFleet")
                .formParam("Type", "instant")
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId",
                        placementLaunchTemplateId)
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version", "1")
                .formParam("LaunchTemplateConfigs.1.Overrides.1.InstanceType", "t3.micro")
                .formParam("LaunchTemplateConfigs.1.Overrides.1.ImageId", CONTRACT_IMAGE_ID)
                .formParam("LaunchTemplateConfigs.1.Overrides.1.SubnetId", Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000"))
                .formParam("TargetCapacitySpecification.TotalTargetCapacity", "1")
                .formParam("TargetCapacitySpecification.DefaultTargetCapacityType", "on-demand")
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("CreateFleetResponse.fleetInstanceSet.item.availabilityZone", equalTo("us-east-1b"))
                .body("CreateFleetResponse.fleetInstanceSet.item.subnetId",
                        equalTo(Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")))
                .body("CreateFleetResponse.fleetInstanceSet.item.launchTemplateAndOverrides.overrides.subnetId",
                        equalTo(Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")))
                .body("CreateFleetResponse.fleetInstanceSet.item.launchTemplateAndOverrides.overrides.availabilityZone",
                        equalTo("us-east-1b"));
    }

    @Test
    @Order(4)
    void createFleetRollsBackEarlierLaunchesWhenLaterLaunchFails() {
        given()
                .formParam("Action", "CreateFleet")
                .formParam("Type", "instant")
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", launchTemplateId)
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version", "1")
                .formParam("LaunchTemplateConfigs.1.Overrides.1.InstanceType", "t3.micro")
                .formParam("LaunchTemplateConfigs.1.Overrides.1.ImageId", "ami-rollback-test")
                .formParam("LaunchTemplateConfigs.1.Overrides.2.InstanceType", "t3.micro")
                .formParam("LaunchTemplateConfigs.1.Overrides.2.ImageId", "ami-rollback-test")
                .formParam("LaunchTemplateConfigs.1.Overrides.2.SubnetId", "subnet-does-not-exist")
                .formParam("TargetCapacitySpecification.TotalTargetCapacity", "2")
                .formParam("TargetCapacitySpecification.DefaultTargetCapacityType", "on-demand")
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(400)
                .body(containsString("InvalidSubnetID.NotFound"));

        given()
                .formParam("Action", "DescribeInstances")
                .formParam("Filter.1.Name", "image-id")
                .formParam("Filter.1.Value.1", "ami-rollback-test")
                .formParam("Filter.2.Name", "instance-state-name")
                .formParam("Filter.2.Value.1", "running")
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.size()", equalTo(0));
    }

    @Test
    @Order(5)
    void createFleetLaunchesInstanceAndReturnsFleetShape() {
        if (launchTemplateId == null) {
            launchTemplateId = createLaunchTemplate();
        }

        given()
                .formParam("Action", "CreateFleet")
                .formParam("Type", "instant")
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", launchTemplateId)
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version", "1")
                .formParam("LaunchTemplateConfigs.1.Overrides.1.InstanceType", "t3.micro")
                .formParam("LaunchTemplateConfigs.1.Overrides.1.ImageId", CONTRACT_IMAGE_ID)
                .formParam("LaunchTemplateConfigs.1.Overrides.1.AvailabilityZone", "us-east-1b")
                .formParam("TargetCapacitySpecification.TotalTargetCapacity", "2")
                .formParam("TargetCapacitySpecification.DefaultTargetCapacityType", "on-demand")
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("CreateFleetResponse.fleetId", startsWith("fleet-"))
                .body("CreateFleetResponse.fleetInstanceSet.item.size()", equalTo(1))
                .body("CreateFleetResponse.fleetInstanceSet.item.instanceIds.item.size()", equalTo(2))
                .body("CreateFleetResponse.fleetInstanceSet.item.instanceIds.item", everyItem(startsWith("i-")))
                .body("CreateFleetResponse.fleetInstanceSet.item.instanceType", equalTo("t3.micro"))
                .body("CreateFleetResponse.fleetInstanceSet.item.availabilityZone", equalTo("us-east-1b"))
                .body("CreateFleetResponse.fleetInstanceSet.item.lifecycle", equalTo("on-demand"))
                .body("CreateFleetResponse.fleetInstanceSet.item.launchTemplateAndOverrides.launchTemplateSpecification.launchTemplateId",
                        equalTo(launchTemplateId))
                .body("CreateFleetResponse.fleetInstanceSet.item.launchTemplateAndOverrides.overrides.imageId",
                        equalTo(CONTRACT_IMAGE_ID));
    }

    @Test
    @Order(6)
    void createFleetRootVolumeTakesTheLaunchTemplateRootMappingType() {
        // ami-0abcdef1234567890 is gp2-rooted at /dev/xvda; the template asks for gp3.
        String templateId = given()
                .formParam("Action", "CreateLaunchTemplate")
                .formParam("LaunchTemplateName", "create-fleet-gp3-root")
                .formParam("LaunchTemplateData.ImageId", "ami-0abcdef1234567890")
                .formParam("LaunchTemplateData.InstanceType", "t3.micro")
                .formParam("LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/xvda")
                .formParam("LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeType", "gp3")
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        String instanceId = given()
                .formParam("Action", "CreateFleet")
                .formParam("Type", "instant")
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", templateId)
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version", "1")
                .formParam("TargetCapacitySpecification.TotalTargetCapacity", "1")
                .formParam("TargetCapacitySpecification.DefaultTargetCapacityType", "on-demand")
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("CreateFleetResponse.fleetInstanceSet.item.instanceIds.item");

        given()
                .formParam("Action", "DescribeVolumes")
                .formParam("Filter.1.Name", "attachment.instance-id")
                .formParam("Filter.1.Value.1", instanceId)
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("DescribeVolumesResponse.volumeSet.item.volumeType", equalTo("gp3"));
    }

    @Test
    @Order(7)
    void createFleetOverrideMappingsMergeOverTheLaunchTemplates() {
        // The template asks for a gp3 root; the override adds a 20 GiB data volume and leaves the root as it is.
        String templateId = given()
                .formParam("Action", "CreateLaunchTemplate")
                .formParam("LaunchTemplateName", "create-fleet-override-mappings")
                .formParam("LaunchTemplateData.ImageId", "ami-0abcdef1234567890")
                .formParam("LaunchTemplateData.InstanceType", "t3.micro")
                .formParam("LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/xvda")
                .formParam("LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeType", "gp3")
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        String instanceId = given()
                .formParam("Action", "CreateFleet")
                .formParam("Type", "instant")
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", templateId)
                .formParam("LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version", "1")
                .formParam("LaunchTemplateConfigs.1.Overrides.1.BlockDeviceMapping.1.DeviceName", "/dev/sdf")
                .formParam("LaunchTemplateConfigs.1.Overrides.1.BlockDeviceMapping.1.Ebs.VolumeSize", "20")
                .formParam("TargetCapacitySpecification.TotalTargetCapacity", "1")
                .formParam("TargetCapacitySpecification.DefaultTargetCapacityType", "on-demand")
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("CreateFleetResponse.fleetInstanceSet.item.instanceIds.item");

        given()
                .formParam("Action", "DescribeVolumes")
                .formParam("Filter.1.Name", "attachment.instance-id")
                .formParam("Filter.1.Value.1", instanceId)
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("DescribeVolumesResponse.volumeSet.item.size()", equalTo(2))
                .body("DescribeVolumesResponse.volumeSet.item.find { it.attachmentSet.item.device == '/dev/xvda' }"
                        + ".volumeType", equalTo("gp3"))
                .body("DescribeVolumesResponse.volumeSet.item.find { it.attachmentSet.item.device == '/dev/sdf' }"
                        + ".size", equalTo("20"));
    }

    @Test
    @Order(8)
    void createFleetReadsNoConfigUnderModifyFleetsListName() {
        if (launchTemplateId == null) {
            launchTemplateId = createLaunchTemplate();
        }
        String image = "ami-create-fleet-modify-spelling";

        given()
                .formParam("Action", "CreateFleet")
                .formParam("Type", "instant")
                .formParam("LaunchTemplateConfig.1.LaunchTemplateSpecification.LaunchTemplateId", launchTemplateId)
                .formParam("LaunchTemplateConfig.1.LaunchTemplateSpecification.Version", "1")
                .formParam("LaunchTemplateConfig.1.Overrides.1.InstanceType", "t3.micro")
                .formParam("LaunchTemplateConfig.1.Overrides.1.ImageId", image)
                .formParam("TargetCapacitySpecification.TotalTargetCapacity", "1")
                .formParam("TargetCapacitySpecification.DefaultTargetCapacityType", "on-demand")
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(400)
                .body(containsString("<Code>MissingParameter</Code>"));

        given()
                .formParam("Action", "DescribeInstances")
                .formParam("Filter.1.Name", "image-id")
                .formParam("Filter.1.Value.1", image)
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.size()", equalTo(0));
    }

    private static String createLaunchTemplate() {
        return given()
                .formParam("Action", "CreateLaunchTemplate")
                .formParam("LaunchTemplateName", "create-fleet-contract")
                .formParam("LaunchTemplateData.ImageId", CONTRACT_IMAGE_ID)
                .formParam("LaunchTemplateData.InstanceType", "t3.micro")
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
    }

    private static String createLaunchTemplateWithAvailabilityZone() {
        return given()
                .formParam("Action", "CreateLaunchTemplate")
                .formParam("LaunchTemplateName", "create-fleet-placement-contract")
                .formParam("LaunchTemplateData.ImageId", CONTRACT_IMAGE_ID)
                .formParam("LaunchTemplateData.InstanceType", "t3.micro")
                .formParam("LaunchTemplateData.Placement.AvailabilityZone", "us-east-1a")
                .header("Authorization", AUTH_HEADER)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
    }
}
