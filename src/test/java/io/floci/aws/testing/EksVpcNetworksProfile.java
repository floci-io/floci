package io.floci.aws.testing;

import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTestProfile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;

/**
 * EKS clusters run for real, each a k3s node on its VPC's Docker-backed network, under a resource namespace of their
 * own. Every setting is one its classes rely on: {@code EksPrivateEndpointDockerNightlyIntegrationTest} reaches a
 * private cluster's endpoint from a peered or attached VPC, and {@code ApsScraperDockerNightlyIntegrationTest} scrapes
 * a cluster from a collector in the cluster's VPC, an MSK cluster's real Redpanda broker through a managed Kafka
 * exporter, and OpenSearch domains through a managed OpenSearch exporter, one of them with fine-grained access control,
 * which runs the Security plugin only when opted in. Security group enforcement is off, as neither sets up rules for
 * the traffic it sends.
 *
 * <p>The HTTP port, {@code floci.port} and {@code floci.base-url} are one free port, chosen once when the class loads,
 * as {@link SidecarContainersProfile} sets them: a k3s API server calls its token webhook on {@code floci.port}, and a
 * collector writes to {@code quarkus.http.port}. Under {@code @QuarkusTest} the application listens on the test port
 * instead, so without them the API server refuses every token the collector presents and the collector writes to a
 * port nothing listens on. {@code EksPrivateEndpointDockerNightlyIntegrationTest} only sees a listener on that port
 * instead of another random one.
 */
public final class EksVpcNetworksProfile implements QuarkusTestProfile {

    private static final int TEST_PORT = freePort();

    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.ofEntries(
                Map.entry("floci.services.ec2.mock", "false"),
                Map.entry("floci.services.ec2.vpc-networks.enabled", "true"),
                Map.entry("floci.network.security-group-enforcement.enabled", "false"),
                Map.entry("floci.services.eks.mock", "false"),
                Map.entry("floci.services.msk.mock", "false"),
                Map.entry("floci.services.opensearch.mock", "false"),
                Map.entry("floci.services.opensearch.fine-grained-access-control.enabled", "true"),
                Map.entry("floci.docker.resource-namespace", "eks-private-it"),
                Map.entry("quarkus.http.test-port", String.valueOf(TEST_PORT)),
                Map.entry("quarkus.http.port", String.valueOf(TEST_PORT)),
                Map.entry("floci.port", String.valueOf(TEST_PORT)),
                Map.entry("floci.base-url", "http://localhost:" + TEST_PORT));
    }

    private static int freePort() {
        try {
            return FreePorts.applicationPort();
        } catch (IOException e) {
            throw new UncheckedIOException("No free port for the EKS VPC networks test application", e);
        }
    }
}
