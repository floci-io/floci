package io.floci.aws.testing;

import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTestProfile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;

/**
 * Real EKS clusters and EC2 volumes backed by real storage and attached as block devices, with Floci reached from containers at the port it listens on, for
 * {@code EksAutoModeBlockStorageDockerNightlyIntegrationTest}: the Auto Mode EBS CSI controller it runs in the node
 * creates and attaches EC2 volumes through Floci's EC2 API at {@code floci.port}, and takes the cluster role's
 * credentials through the Pod Identity forward, which targets that port too.
 *
 * <p>No shared profile has all three: {@link RdsMockProfile} runs real clusters but leaves {@code floci.port} at its
 * default, {@link SidecarContainersProfile} sets the port but runs EC2 as a mock, and every profile keeps EC2's
 * {@code volume-block-devices} off, as the test configuration sets it, so an attached volume has no device in the
 * node. Turning these on in a shared profile would reach the requests of the classes already there.
 *
 * <p>{@code quarkus.http.test-port}, {@code quarkus.http.port} and {@code floci.port} are one free port, chosen once
 * when the class loads, with {@code floci.base-url} on it.
 */
public class EksAutoModeBlockStorageProfile implements QuarkusTestProfile {

    private static final int TEST_PORT = freePort();

    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.of(
                "floci.services.eks.mock", "false",
                "floci.services.ec2.mock", "false",
                "floci.services.ec2.volume-block-devices", "true",
                "quarkus.http.test-port", String.valueOf(TEST_PORT),
                "quarkus.http.port", String.valueOf(TEST_PORT),
                "floci.port", String.valueOf(TEST_PORT),
                "floci.base-url", "http://localhost:" + TEST_PORT);
    }

    private static int freePort() {
        try {
            return FreePorts.anyInterfacePort();
        } catch (IOException e) {
            throw new UncheckedIOException("No free port for the EKS Auto Mode block storage test application", e);
        }
    }
}
