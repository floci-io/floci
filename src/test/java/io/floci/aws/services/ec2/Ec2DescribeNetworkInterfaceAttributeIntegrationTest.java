package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DescribeNetworkInterfaceAttributeResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2DescribeNetworkInterfaceAttributeIntegrationTest {

    @Test
    void readOneAttributeFromAnUnattachedInterface() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            String subnet = defaultSubnet(client);
            NetworkInterface networkInterface = client.createNetworkInterface(r -> r.subnetId(subnet)
                    .description("attribute test")).networkInterface();
            String id = networkInterface.networkInterfaceId();
            try {
                DescribeNetworkInterfaceAttributeResponse description = attribute(client, id, "description");
                assertEquals(id, description.networkInterfaceId());
                assertEquals("attribute test", description.description().value());
                assertNull(description.sourceDestCheck());
                assertFalse(description.hasGroups());
                assertFalse(networkInterface.groups().isEmpty());
                assertEquals(networkInterface.groups(), attribute(client, id, "groupSet").groups());
                assertNull(attribute(client, id, "attachment").attachment());
                assertFalse(attribute(client, id, "associatePublicIpAddress").associatePublicIpAddress());

                client.modifyNetworkInterfaceAttribute(r -> r.networkInterfaceId(id).sourceDestCheck(v -> v.value(false)));
                assertFalse(attribute(client, id, "sourceDestCheck").sourceDestCheck().value());
                Ec2Exception invalid = assertThrows(Ec2Exception.class, () -> attribute(client, id, "status"));
                assertEquals("InvalidParameterValue", invalid.awsErrorDetails().errorCode());
            } finally {
                client.deleteNetworkInterface(r -> r.networkInterfaceId(id));
            }
        }
    }

    @Test
    void readThePrimaryInterfaceAttachmentAndLaunchPublicIpSetting() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            String subnet = defaultSubnet(client);
            Instance instance = client.runInstances(r -> r.imageId("ami-0abcdef1234567890")
                    .instanceType("t3.micro").minCount(1).maxCount(1)
                    .networkInterfaces(n -> n.deviceIndex(0).subnetId(subnet).associatePublicIpAddress(true)))
                    .instances().getFirst();
            try {
                String id = instance.networkInterfaces().getFirst().networkInterfaceId();
                DescribeNetworkInterfaceAttributeResponse response = attribute(client, id, "attachment");
                assertEquals(instance.instanceId(), response.attachment().instanceId());
                assertEquals(0, response.attachment().deviceIndex());
                assertEquals("attached", response.attachment().statusAsString());
                assertTrue(attribute(client, id, "associatePublicIpAddress").associatePublicIpAddress());
            } finally {
                client.terminateInstances(r -> r.instanceIds(instance.instanceId()));
            }
        }
    }

    @Test
    void checkRequiredInputsAndDryRunBeforeLookingUpTheInterface() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            String unknown = "eni-0abcdef1234567890";
            Ec2Exception missing = assertThrows(Ec2Exception.class, () ->
                    client.describeNetworkInterfaceAttribute(r -> r.networkInterfaceId(unknown)));
            assertEquals("MissingParameter", missing.awsErrorDetails().errorCode());
            Ec2Exception dryRun = assertThrows(Ec2Exception.class, () -> client.describeNetworkInterfaceAttribute(
                    r -> r.networkInterfaceId(unknown).attribute("description").dryRun(true)));
            assertEquals("DryRunOperation", dryRun.awsErrorDetails().errorCode());
            Ec2Exception absent = assertThrows(Ec2Exception.class, () -> attribute(client, unknown, "description"));
            assertEquals("InvalidNetworkInterfaceID.NotFound", absent.awsErrorDetails().errorCode());
        }
    }

    private static String defaultSubnet(Ec2Client client) {
        return client.describeSubnets(r -> r.filters(f -> f.name("default-for-az").values("true")))
                .subnets().getFirst().subnetId();
    }

    private static DescribeNetworkInterfaceAttributeResponse attribute(Ec2Client client, String id, String name) {
        return client.describeNetworkInterfaceAttribute(r -> r.networkInterfaceId(id).attribute(name));
    }
}
