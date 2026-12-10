package io.floci.aws.services.ec2;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.ScopedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Covers the GPU refusal paths of RunInstances, which need no GPU and no container daemon.
 *
 * <p>{@link Ec2GpuResolver} refuses the request before any instance exists, so every case here
 * reaches its verdict with EC2 mocked. The hardware path is the opposite and lives in
 * {@link Ec2GpuDockerIntegrationTest}, which skips without a GPU.
 *
 * <p>What is being pinned is the contract that a request Floci cannot honour fails with an EC2
 * error naming the fix, rather than launching an instance without the GPU it asked for.
 *
 * <p>{@link ScopedServiceSettingsProfile} turns the feature on because {@code application.yml}
 * ships it off, and leaves {@code devices} unset in {@code cdi} mode, which is what makes the
 * second case reachable.
 */
@QuarkusTest
@TestProfile(ScopedServiceSettingsProfile.class)
class Ec2GpuIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(727100000000L);

    @Test
    void gpuTypeMissingFromTheTableIsRefusedNamingTheTable() {
        String owner = Long.toString(ACCOUNTS.incrementAndGet());

        runInstances(owner, "g6f.large", 1).statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("Unsupported"))
                .body("Response.Errors.Error.Message", containsString("g6f.large"))
                .body("Response.Errors.Error.Message", containsString("ec2/instance-type-gpus.yaml"));

        assertEquals(0, instanceCount(owner));
    }

    @Test
    void cdiModeWithNoConfiguredDevicesIsRefusedRatherThanTakingEveryGpu() {
        String owner = Long.toString(ACCOUNTS.incrementAndGet());

        runInstances(owner, "g5.xlarge", 2).statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InsufficientInstanceCapacity"))
                .body("Response.Errors.Error.Message", containsString("floci.services.ec2.gpu.devices"));

        assertEquals(0, instanceCount(owner));
    }

    /** Enabling the feature must not change what a CPU instance type does. */
    @Test
    void cpuInstanceTypeIsNotRefusedWhenGpuSupportIsEnabled() {
        String owner = Long.toString(ACCOUNTS.incrementAndGet());

        String instance = runInstances(owner, "t3.micro", 1).statusCode(200)
                .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        assertEquals(1, instanceCount(owner));

        request("TerminateInstances", owner).formParam("InstanceId.1", instance).post("/").then().statusCode(200);
    }

    private static ValidatableResponse runInstances(String owner, String instanceType, int count) {
        return request("RunInstances", owner).formParam("ImageId", "ami-amazonlinux2023")
                .formParam("InstanceType", instanceType).formParam("MinCount", count)
                .formParam("MaxCount", count).post("/").then();
    }

    private static int instanceCount(String owner) {
        return request("DescribeInstances", owner).post("/").then().statusCode(200)
                .extract().xmlPath().getList("DescribeInstancesResponse.reservationSet.item").size();
    }

    private static RequestSpecification request(String action, String owner) {
        return given().formParam("Action", action).header("Authorization", EnforcementFixtures.auth(owner, "ec2"));
    }
}
