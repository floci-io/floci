package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DescribeNetworkInterfaceAttributeResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Ec2InstanceConnectEndpoint;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.NatGateway;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.ec2.model.VpcEndpoint;

import java.util.UUID;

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
                    .networkInterfaces(n -> n.deviceIndex(0).subnetId(subnet)
                            .description("primary interface").associatePublicIpAddress(true)))
                    .instances().getFirst();
            try {
                String id = instance.networkInterfaces().getFirst().networkInterfaceId();
                assertEquals("primary interface", attribute(client, id, "description").description().value());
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
    void readDescriptionFromTheSelectedLaunchTemplateInterface() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            String subnet = defaultSubnet(client);
            String template = client.createLaunchTemplate(r -> r.launchTemplateName("eni-" + UUID.randomUUID())
                    .launchTemplateData(data -> data.imageId("ami-0abcdef1234567890").instanceType("t3.micro")
                            .networkInterfaces(n -> n.deviceIndex(0).subnetId(subnet).description("from template"))))
                    .launchTemplate().launchTemplateId();
            try {
                Instance instance = client.runInstances(r -> r.launchTemplate(t -> t.launchTemplateId(template))
                        .minCount(1).maxCount(1)).instances().getFirst();
                try {
                    String id = instance.networkInterfaces().getFirst().networkInterfaceId();
                    assertEquals("from template", attribute(client, id, "description").description().value());
                } finally {
                    client.terminateInstances(r -> r.instanceIds(instance.instanceId()));
                }
            } finally {
                client.deleteLaunchTemplate(r -> r.launchTemplateId(template));
            }
        }
    }

    @Test
    void readTheDescriptionOfAnInterfaceSuppliedAtLaunch() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            String subnet = defaultSubnet(client);
            String id = client.createNetworkInterface(r -> r.subnetId(subnet).description("existing interface"))
                    .networkInterface().networkInterfaceId();
            try {
                Instance instance = client.runInstances(r -> r.imageId("ami-0abcdef1234567890").instanceType("t3.micro")
                        .minCount(1).maxCount(1).networkInterfaces(n -> n.deviceIndex(0).networkInterfaceId(id)))
                        .instances().getFirst();
                try {
                    assertEquals("existing interface", attribute(client, id, "description").description().value());
                } finally {
                    client.terminateInstances(r -> r.instanceIds(instance.instanceId()));
                }
            } finally {
                client.deleteNetworkInterface(r -> r.networkInterfaceId(id));
            }
        }
    }

    @Test
    void readDescriptionsUsingTheIdsPublishedByRequesterManagedInterfaces() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Subnet subnet = client.describeSubnets(r -> r.filters(f -> f.name("default-for-az").values("true")))
                    .subnets().getFirst();
            VpcEndpoint endpoint = client.createVpcEndpoint(r -> r.vpcId(subnet.vpcId()).vpcEndpointType("Interface")
                    .serviceName("com.amazonaws.us-east-1.ec2").subnetIds(subnet.subnetId())).vpcEndpoint();
            try {
                assertEquals("VPC Endpoint Interface " + endpoint.vpcEndpointId(),
                        attribute(client, endpoint.networkInterfaceIds().getFirst(), "description").description().value());
            } finally {
                client.deleteVpcEndpoints(r -> r.vpcEndpointIds(endpoint.vpcEndpointId()));
            }

            NatGateway gateway = client.createNatGateway(r -> r.subnetId(subnet.subnetId()).connectivityType("private"))
                    .natGateway();
            try {
                String id = gateway.natGatewayAddresses().getFirst().networkInterfaceId();
                assertEquals("Interface for NAT Gateway " + gateway.natGatewayId(),
                        attribute(client, id, "description").description().value());
            } finally {
                client.deleteNatGateway(r -> r.natGatewayId(gateway.natGatewayId()));
            }

            Ec2InstanceConnectEndpoint connect = client.createInstanceConnectEndpoint(r -> r.subnetId(subnet.subnetId()))
                    .instanceConnectEndpoint();
            try {
                assertEquals("EC2 Instance Connect Endpoint " + connect.instanceConnectEndpointId(),
                        attribute(client, connect.networkInterfaceIds().getFirst(), "description").description().value());
            } finally {
                client.deleteInstanceConnectEndpoint(r -> r.instanceConnectEndpointId(connect.instanceConnectEndpointId()));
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
            Ec2Exception malformed = assertThrows(Ec2Exception.class, () -> attribute(client, "bad", "description"));
            assertEquals("InvalidNetworkInterfaceID.Malformed", malformed.awsErrorDetails().errorCode());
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
