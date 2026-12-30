package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.Reservation;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2DescribeInstancesAttachmentStatusIntegrationTest {

    @Test
    void filterMatchesTheStatusReportedForTheInstanceInterface() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            String subnetId = client.describeSubnets(r -> r.filters(f -> f.name("default-for-az").values("true")))
                    .subnets().getFirst().subnetId();
            Instance instance = client.runInstances(r -> r.imageId("ami-0abcdef1234567890").instanceType("t3.micro")
                    .subnetId(subnetId).minCount(1).maxCount(1)).instances().getFirst();
            String id = instance.instanceId();
            try {
                List<Reservation> matching = describeByAttachmentStatus(client, id, "attaching", "attached");
                assertEquals(1, matching.size());
                List<Instance> instances = matching.getFirst().instances();
                assertEquals(1, instances.size());
                assertEquals(id, instances.getFirst().instanceId());
                assertEquals("attached", instances.getFirst().networkInterfaces().getFirst().attachment().statusAsString());
                assertTrue(describeByAttachmentStatus(client, id, "detached").isEmpty());
            } finally {
                client.terminateInstances(r -> r.instanceIds(id));
            }
        }
    }

    private static List<Reservation> describeByAttachmentStatus(Ec2Client client, String id, String... values) {
        return client.describeInstances(r -> r.instanceIds(id)
                .filters(f -> f.name("network-interface.attachment.status").values(values))).reservations();
    }
}
