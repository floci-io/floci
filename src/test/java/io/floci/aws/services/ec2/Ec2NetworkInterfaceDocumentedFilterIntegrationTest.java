package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class Ec2NetworkInterfaceDocumentedFilterIntegrationTest {

    @Test
    void documentedFiltersNarrowTheResult() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "100000002950", Region.US_EAST_1)) {
            String vpcId = ec2.createVpc(request -> request.cidrBlock("10.50.0.0/16")).vpc().vpcId();
            String subnetId = ec2.createSubnet(request -> request.vpcId(vpcId).cidrBlock("10.50.1.0/24")
                    .availabilityZone("us-east-1a")).subnet().subnetId();
            String groupId = ec2.createSecurityGroup(request -> request.vpcId(vpcId).groupName("eni-filters")
                    .description("eni filters")).groupId();
            NetworkInterface associated = ec2.createNetworkInterface(request -> request.subnetId(subnetId)
                    .groups(groupId)).networkInterface();
            String plain = ec2.createNetworkInterface(request -> request.subnetId(subnetId))
                    .networkInterface().networkInterfaceId();
            String eni = associated.networkInterfaceId();
            String allocationId = ec2.allocateAddress().allocationId();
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
            assertEquals(List.of(eni), matchingIds(ec2, both, "group-name", "eni-filters"));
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

    private static List<String> matchingIds(Ec2Client ec2, Filter ids, String name, String value) {
        Filter attribute = Filter.builder().name(name).values(value).build();
        return ec2.describeNetworkInterfaces(request -> request.filters(ids, attribute)).networkInterfaces()
                .stream().map(NetworkInterface::networkInterfaceId).sorted().toList();
    }
}
