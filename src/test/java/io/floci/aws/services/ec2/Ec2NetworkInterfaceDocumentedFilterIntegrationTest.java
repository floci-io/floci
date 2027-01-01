package io.floci.aws.services.ec2;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.model.InstanceOperator;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.services.ec2.Ec2NetworkInterfaceAttachmentFilterIntegrationTest.matchingIds;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class Ec2NetworkInterfaceDocumentedFilterIntegrationTest {

    @Inject
    Ec2Service service;

    @Test
    void documentedFiltersNarrowTheResult() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "100000002950", Region.US_EAST_1)) {
            String groupName = "eni-filters-" + ThreadLocalRandom.current().nextInt(1_000_000);
            String vpcId = ec2.createVpc(request -> request.cidrBlock("10.50.0.0/16")).vpc().vpcId();
            String subnetId = ec2.createSubnet(request -> request.vpcId(vpcId).cidrBlock("10.50.1.0/24")
                    .availabilityZone("us-east-1a")).subnet().subnetId();
            String groupId = ec2.createSecurityGroup(request -> request.vpcId(vpcId).groupName(groupName)
                    .description("eni filters")).groupId();
            NetworkInterface associated = ec2.createNetworkInterface(request -> request.subnetId(subnetId)
                    .groups(groupId)).networkInterface();
            String plain = ec2.createNetworkInterface(request -> request.subnetId(subnetId))
                    .networkInterface().networkInterfaceId();
            String eni = associated.networkInterfaceId();
            String allocationId = ec2.allocateAddress().allocationId();
            try {
                ec2.associateAddress(request -> request.allocationId(allocationId).networkInterfaceId(eni));
                ec2.modifyNetworkInterfaceAttribute(request -> request.networkInterfaceId(eni)
                        .sourceDestCheck(value -> value.value(false)));

                Filter both = Filter.builder().name("network-interface-id").values(eni, plain).build();
                NetworkInterface described = ec2.describeNetworkInterfaces(request -> request.networkInterfaceIds(eni))
                        .networkInterfaces().getFirst();
                String privateIp = described.privateIpAddress();

                assertEquals(List.of(eni, plain).stream().sorted().toList(),
                        matchingIds(ec2, both, "availability-zone", "us-east-1a"));
                assertEquals(List.of(), matchingIds(ec2, both, "availability-zone", "us-east-1z"));
                assertEquals(2, matchingIds(ec2, both, "availability-zone-id", "use1-az1").size());
                assertEquals(List.of(), matchingIds(ec2, both, "availability-zone-id", "use1-az2"));
                assertEquals(List.of(eni), matchingIds(ec2, both, "source-dest-check", "false"));
                assertEquals(List.of(plain), matchingIds(ec2, both, "source-dest-check", "true"));
                assertEquals(List.of(eni), matchingIds(ec2, both, "group-name", groupName));
                assertEquals(List.of(), matchingIds(ec2, both, "requester-id", "amazon-elb"));
                assertEquals(List.of(eni), matchingIds(ec2, both, "association.allocation-id", allocationId));
                assertEquals(List.of(eni), matchingIds(ec2, both, "association.association-id",
                        described.association().associationId()));
                assertEquals(List.of(), matchingIds(ec2, both, "association.public-dns-name", "nowhere.example.com"));
                assertEquals(List.of(eni), matchingIds(ec2, both, "addresses.private-ip-address", privateIp));
                assertEquals(2, matchingIds(ec2, both, "addresses.primary", "true").size());
                assertEquals(List.of(), matchingIds(ec2, both, "addresses.primary", "false"));
                assertEquals(List.of(eni), matchingIds(ec2, both, "addresses.association.public-ip",
                        described.association().publicIp()));
                assertEquals(List.of(eni), matchingIds(ec2, both, "addresses.association.owner-id",
                        described.association().ipOwnerId()));
                assertEquals(2, matchingIds(ec2, both, "operator.managed", "false").size());
                assertEquals(List.of(), matchingIds(ec2, both, "operator.managed", "true"));
                assertEquals(List.of(), matchingIds(ec2, both, "operator.principal", "eks.amazonaws.com"));
            } finally {
                release(ec2, allocationId);
                ec2.deleteNetworkInterface(request -> request.networkInterfaceId(eni));
                ec2.deleteNetworkInterface(request -> request.networkInterfaceId(plain));
                ec2.deleteSecurityGroup(request -> request.groupId(groupId));
                ec2.deleteSubnet(request -> request.subnetId(subnetId));
                ec2.deleteVpc(request -> request.vpcId(vpcId));
            }
        }
    }

    @Test
    void operatorFiltersFollowTheInstanceTheInterfaceIsAttachedTo() {
        String account = "100000002952";
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1)) {
            Instance instance = ec2.runInstances(request -> request.imageId("ami-amazonlinux2023")
                    .instanceType("t2.micro").minCount(1).maxCount(1)).instances().getFirst();
            try {
                RequestScopes.runAs(account, "us-east-1", () -> service.setInstanceOperator("us-east-1",
                        instance.instanceId(), new InstanceOperator(true, "eks.amazonaws.com", true)));
                String eni = instance.networkInterfaces().getFirst().networkInterfaceId();
                Filter id = Filter.builder().name("network-interface-id").values(eni).build();

                assertEquals(List.of(eni), matchingIds(ec2, id, "operator.managed", "true"));
                assertEquals(List.of(), matchingIds(ec2, id, "operator.managed", "false"));
                assertEquals(List.of(eni), matchingIds(ec2, id, "operator.principal", "eks.amazonaws.com"));
            } finally {
                ec2.terminateInstances(request -> request.instanceIds(instance.instanceId()));
            }
        }
    }

    @Test
    void aWildcardDoesNotMatchAnAbsentValue() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "100000002953", Region.US_EAST_1)) {
            String subnetId = ec2.describeSubnets().subnets().getFirst().subnetId();
            String eni = ec2.createNetworkInterface(request -> request.subnetId(subnetId))
                    .networkInterface().networkInterfaceId();
            String allocationId = ec2.allocateAddress().allocationId();
            try {
                ec2.associateAddress(request -> request.allocationId(allocationId).networkInterfaceId(eni));
                Filter id = Filter.builder().name("network-interface-id").values(eni).build();

                assertEquals(List.of(), matchingIds(ec2, id, "requester-id", "*"));
                assertEquals(List.of(), matchingIds(ec2, id, "association.public-dns-name", "*"));
            } finally {
                release(ec2, allocationId);
                ec2.deleteNetworkInterface(request -> request.networkInterfaceId(eni));
            }
        }
    }

    @Test
    void anUnknownFilterNameIsRefused() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "100000002951", Region.US_EAST_1)) {
            Ec2Exception error = assertThrows(Ec2Exception.class, () -> ec2.describeNetworkInterfaces(request ->
                    request.filters(Filter.builder().name("no-such-filter").values("x").build())));
            assertEquals("InvalidParameterValue", error.awsErrorDetails().errorCode());
        }
    }

    private static void release(Ec2Client ec2, String allocationId) {
        String associationId = ec2.describeAddresses(request -> request.allocationIds(allocationId))
                .addresses().getFirst().associationId();
        if (associationId != null) {
            ec2.disassociateAddress(request -> request.associationId(associationId));
        }
        ec2.releaseAddress(request -> request.allocationId(allocationId));
    }
}
