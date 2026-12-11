package io.floci.aws.services.ec2;

import io.floci.aws.testing.ContainerBackedEc2Profile;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.GpuFixtures;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Covers the GPU refusals of RunInstances and ModifyInstanceAttribute, which need no GPU and no
 * container daemon.
 *
 * <p>{@link Ec2GpuResolver} refuses a launch before any instance exists, so every launch case here
 * reaches its verdict with the container manager mocked, as the other classes on
 * {@link ContainerBackedEc2Profile} mock it. That profile runs EC2 container-backed, which the GPU
 * settings need, since mock instances have no container to give a GPU to, and asks for GPUs in
 * {@code count} mode. The refusals that need {@code cdi} mode's allowlist are pinned by
 * {@link Ec2GpuResolverTest}. The hardware path lives in {@link Ec2GpuDockerIntegrationTest}, which
 * skips without a GPU.
 *
 * <p>What is being pinned is the contract that a request Floci cannot honour fails with an EC2
 * error naming the fix, rather than leaving an instance without the GPU its type asks for.
 */
@QuarkusTest
@TestProfile(ContainerBackedEc2Profile.class)
class Ec2GpuIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(727100000000L);

    private final List<String> owners = new ArrayList<>();

    @InjectMock
    Ec2ContainerManager containerManager;

    @InjectMock
    AmiImageResolver amiImageResolver;

    @BeforeEach
    void resolveEveryAmiToABaseImage() {
        when(amiImageResolver.resolveImage(anyString())).thenReturn(ResolvedAmiImage.minimal("floci/base:latest"));
        // No container outlives an instance here, so a terminated one holds no device. In a
        // hardware run this class shares the one allowed device with Ec2GpuDockerIntegrationTest,
        // which a terminated instance of this class must not keep from it.
        GpuFixtures.terminateFreesGpuDevices(containerManager);
        when(containerManager.releaseGpuDevicesOfLeftover(any())).thenReturn(true);
    }

    /**
     * Runs whether the test passed or not. In a hardware run this class and
     * {@link Ec2GpuDockerIntegrationTest} share one store and one allowed device, so an instance
     * left behind here would hold the device the hardware test needs.
     */
    @AfterEach
    void terminateWhatTheTestLaunched() {
        for (String owner : owners) {
            for (String instance : instanceIds(owner)) {
                request("TerminateInstances", owner).formParam("InstanceId.1", instance).post("/").then()
                        .statusCode(200);
            }
        }
        owners.clear();
    }

    @Test
    void gpuTypeMissingFromTheTableIsRefusedNamingTheTable() {
        String owner = newOwner();
        when(containerManager.isDockerAvailable()).thenReturn(true);

        runInstances(owner, "g6f.large", 1).statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("Unsupported"))
                .body("Response.Errors.Error.Message", containsString("g6f.large"))
                .body("Response.Errors.Error.Message", containsString("ec2/instance-type-gpus.yaml"));

        assertEquals(0, instanceCount(owner));
    }

    @Test
    void gpuTypeIsRefusedRatherThanRunAsMetadataOnlyWhenNoDaemonIsReachable() {
        String owner = newOwner();
        when(containerManager.isDockerAvailable()).thenReturn(false);

        runInstances(owner, "g5.xlarge", 2).statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InsufficientInstanceCapacity"))
                .body("Response.Errors.Error.Message", containsString("no Docker daemon is reachable"));

        assertEquals(0, instanceCount(owner));
    }

    /** Enabling the feature must not change what a CPU instance type does, with a daemon or without one. */
    @Test
    void cpuInstanceTypeIsNotRefusedWhenGpuSupportIsEnabled() {
        String owner = newOwner();
        when(containerManager.isDockerAvailable()).thenReturn(false);

        runInstances(owner, "t3.micro", 1).statusCode(200);

        assertEquals(1, instanceCount(owner));
    }

    @Test
    void typeChangeThatWouldChangeTheGpuCountIsRefusedAndASameCountChangeIsNot() {
        String owner = newOwner();
        when(containerManager.isDockerAvailable()).thenReturn(true);
        String instance = runInstances(owner, "g5.xlarge", 1).statusCode(200)
                .extract().path("RunInstancesResponse.instancesSet.item.instanceId");

        changeType(owner, instance, "t3.micro").statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("UnsupportedOperation"))
                .body("Response.Errors.Error.Message", containsString("Launch a new t3.micro instance"));
        changeType(owner, instance, "g5.12xlarge").statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("UnsupportedOperation"));
        changeType(owner, instance, "g5.2xlarge").statusCode(200);

        assertEquals("g5.2xlarge", request("DescribeInstances", owner).formParam("InstanceId.1", instance)
                .post("/").then().statusCode(200).extract()
                .path("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceType"));
    }

    /**
     * In {@code count} mode the daemon picks the devices, so Floci has none to reserve and cannot
     * refuse a launch because other instances hold them. {@link Ec2GpuReservationTest} pins the
     * reservation itself, which needs {@code cdi} or {@code device-ids} mode.
     */
    @Test
    void countModeReservesNoDeviceSoGpuInstancesAreNotRefusedForEachOther() {
        // The profile switches to cdi mode when a hardware run names a device.
        String cdiDevice = System.getProperty(ContainerBackedEc2Profile.EC2_GPU_CDI_DEVICE_PROPERTY);
        Assumptions.assumeTrue(cdiDevice == null || cdiDevice.isBlank(), "count mode only");
        String owner = newOwner();
        when(containerManager.isDockerAvailable()).thenReturn(true);

        List<String> first = runInstances(owner, "g4dn.xlarge", 2).statusCode(200)
                .extract().xmlPath().getList("RunInstancesResponse.instancesSet.item.instanceId");
        String second = runInstances(owner, "g4dn.xlarge", 1).statusCode(200)
                .extract().path("RunInstancesResponse.instancesSet.item.instanceId");

        assertEquals(2, first.size(), "the first launch came up in full");
        assertNotNull(second, "and the second was not refused for it");
        assertEquals(3, instanceCount(owner));
    }

    private static ValidatableResponse runInstances(String owner, String instanceType, int count) {
        return request("RunInstances", owner).formParam("ImageId", "ami-amazonlinux2023")
                .formParam("InstanceType", instanceType).formParam("MinCount", count)
                .formParam("MaxCount", count).post("/").then();
    }

    private static ValidatableResponse changeType(String owner, String instance, String instanceType) {
        return request("ModifyInstanceAttribute", owner).formParam("InstanceId", instance)
                .formParam("InstanceType.Value", instanceType).post("/").then();
    }

    /** An account of its own for a test, whose instances are terminated when the test ends. */
    private String newOwner() {
        String owner = Long.toString(ACCOUNTS.incrementAndGet());
        owners.add(owner);
        return owner;
    }

    private static List<String> instanceIds(String owner) {
        return request("DescribeInstances", owner).post("/").then().statusCode(200).extract().xmlPath()
                .getList("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceId");
    }

    /** The instances of every reservation, so a launch of several counts as several. */
    private static int instanceCount(String owner) {
        return instanceIds(owner).size();
    }

    private static RequestSpecification request(String action, String owner) {
        return given().formParam("Action", action).header("Authorization", EnforcementFixtures.auth(owner, "ec2"));
    }
}
