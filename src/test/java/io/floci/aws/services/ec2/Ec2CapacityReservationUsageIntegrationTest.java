package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.GetCapacityReservationUsageResponse;
import software.amazon.awssdk.services.ec2.model.InstanceUsage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class Ec2CapacityReservationUsageIntegrationTest {
    private static final String OWNER = "111111111119";

    @Test
    void sdkReadsOwnerUsageBeforeAndAfterAnInstanceLaunch() {
        try (Ec2Client owner = AwsTestClients.create(Ec2Client.builder(), OWNER, Region.US_EAST_1);
             Ec2Client other = AwsTestClients.create(Ec2Client.builder(), "222222222229", Region.US_EAST_1)) {
            String id = owner.createCapacityReservation(r -> r.instanceType("t3.small")
                    .instancePlatform("Linux/UNIX").availabilityZone("us-east-1a")
                    .instanceMatchCriteria("targeted").instanceCount(2)).capacityReservation().capacityReservationId();
            try {
                assertUsage(owner, id, 2, 0);
                Ec2Exception hidden = assertThrows(Ec2Exception.class,
                        () -> other.getCapacityReservationUsage(r -> r.capacityReservationId(id)));
                assertEquals("InvalidCapacityReservationId.NotFound", hidden.awsErrorDetails().errorCode());

                String subnet = owner.describeSubnets().subnets().stream()
                        .filter(s -> "us-east-1a".equals(s.availabilityZone())).findFirst().orElseThrow().subnetId();
                String instance = owner.runInstances(r -> r.imageId("ami-test").instanceType("t3.small")
                        .minCount(1).maxCount(1).subnetId(subnet).capacityReservationSpecification(
                                spec -> spec.capacityReservationTarget(target -> target.capacityReservationId(id))))
                        .instances().getFirst().instanceId();
                try {
                    assertUsage(owner, id, 1, 1);
                } finally {
                    owner.terminateInstances(r -> r.instanceIds(instance));
                }
                assertUsage(owner, id, 2, 0);
            } finally {
                owner.cancelCapacityReservation(r -> r.capacityReservationId(id));
            }
        }
    }

    private static void assertUsage(Ec2Client client, String id, int available, int used) {
        GetCapacityReservationUsageResponse response = client.getCapacityReservationUsage(
                r -> r.capacityReservationId(id).maxResults(1));
        assertEquals(id, response.capacityReservationId());
        assertEquals("t3.small", response.instanceType());
        assertEquals("active", response.stateAsString());
        assertEquals(2, response.totalInstanceCount());
        assertEquals(available, response.availableInstanceCount());
        assertEquals(1, response.instanceUsages().size());
        InstanceUsage usage = response.instanceUsages().getFirst();
        assertEquals(OWNER, usage.accountId());
        assertEquals(used, usage.usedInstanceCount());
        assertNull(response.nextToken());
    }

    @Test
    void sdkReturnsQueryErrorsForMissingIdAndInvalidPagination() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), OWNER, Region.US_EAST_1)) {
            String id = "cr-00000000000000000";
            Ec2Exception missing = assertThrows(Ec2Exception.class,
                    () -> client.getCapacityReservationUsage(r -> r.maxResults(1)));
            assertEquals("MissingParameter", missing.awsErrorDetails().errorCode());
            for (int size : new int[]{0, 1001}) {
                Ec2Exception invalid = assertThrows(Ec2Exception.class,
                        () -> client.getCapacityReservationUsage(r -> r.capacityReservationId(id).maxResults(size)));
                assertEquals("InvalidParameterValue", invalid.awsErrorDetails().errorCode());
            }
            Ec2Exception token = assertThrows(Ec2Exception.class,
                    () -> client.getCapacityReservationUsage(r -> r.capacityReservationId(id).nextToken("unknown")));
            assertEquals("InvalidParameterValue", token.awsErrorDetails().errorCode());
        }
    }
}
