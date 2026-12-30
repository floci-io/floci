package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class Ec2NetworkInterfaceAttachmentFilterIntegrationTest {

    @Test
    void attachmentStatusMatchesOnlyInterfacesWithAMatchingAttachment() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "100000002113", Region.US_EAST_1)) {
            Instance instance = ec2.runInstances(request -> request.imageId("ami-amazonlinux2023")
                    .instanceType("t2.micro").minCount(1).maxCount(1)).instances().getFirst();
            try {
                String attached = instance.networkInterfaces().getFirst().networkInterfaceId();
                String available = ec2.createNetworkInterface(request -> request.subnetId(instance.subnetId()))
                        .networkInterface().networkInterfaceId();
                try {
                    Filter ids = Filter.builder().name("network-interface-id").values(attached, available).build();
                    assertEquals(List.of(attached), matchingIds(ec2, ids, "attached"));
                    assertEquals(List.of(), matchingIds(ec2, ids, "detaching"));
                    assertEquals(List.of(attached), matchingIds(ec2, ids, "attaching", "attached"));
                } finally {
                    ec2.deleteNetworkInterface(request -> request.networkInterfaceId(available));
                }
            } finally {
                ec2.terminateInstances(request -> request.instanceIds(instance.instanceId()));
            }
        }
    }

    private static List<String> matchingIds(Ec2Client ec2, Filter ids, String... statuses) {
        Filter status = Filter.builder().name("attachment.status").values(statuses).build();
        return ec2.describeNetworkInterfaces(request -> request.filters(ids, status)).networkInterfaces()
                .stream().map(NetworkInterface::networkInterfaceId).toList();
    }
}
