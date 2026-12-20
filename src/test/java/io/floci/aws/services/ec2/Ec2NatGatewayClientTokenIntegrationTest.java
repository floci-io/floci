package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateNatGatewayResponse;
import software.amazon.awssdk.services.ec2.model.NatGateway;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** CreateNatGateway's ClientToken through the Java SDK, which sends one on every call and resends it on a retry. */
@QuarkusTest
class Ec2NatGatewayClientTokenIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aRetryReturnsTheFirstGatewayAndAnotherRequestIsAMismatch() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "000000000000", Region.US_EAST_1, endpoint)) {
            String vpc = ec2.createVpc(r -> r.cidrBlock("10.207.0.0/16")).vpc().vpcId();
            String subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.207.1.0/24")).subnet().subnetId();
            String allocation = ec2.allocateAddress(r -> r.domain("vpc")).allocationId();
            String token = UUID.randomUUID().toString();
            try {
                CreateNatGatewayResponse first = ec2.createNatGateway(r -> r.subnetId(subnet)
                        .allocationId(allocation).clientToken(token));
                CreateNatGatewayResponse retry = ec2.createNatGateway(r -> r.subnetId(subnet)
                        .allocationId(allocation).clientToken(token));

                assertEquals(token, first.clientToken());
                assertEquals(token, retry.clientToken());
                assertEquals(first.natGateway().natGatewayId(), retry.natGateway().natGatewayId());
                assertEquals("available", retry.natGateway().stateAsString());
                assertAwsError("IdempotentParameterMismatch", 400, () -> ec2.createNatGateway(r -> r.subnetId(subnet)
                        .connectivityType("private").clientToken(token)));
                assertEquals(List.of(first.natGateway().natGatewayId()), natGatewayIds(ec2, vpc));
            } finally {
                natGatewayIds(ec2, vpc).forEach(id -> ec2.deleteNatGateway(r -> r.natGatewayId(id)));
                ec2.releaseAddress(r -> r.allocationId(allocation));
                ec2.deleteSubnet(r -> r.subnetId(subnet));
                ec2.deleteVpc(r -> r.vpcId(vpc));
            }
        }
    }

    private static List<String> natGatewayIds(Ec2Client ec2, String vpc) {
        return ec2.describeNatGateways().natGateways().stream()
                .filter(n -> vpc.equals(n.vpcId()) && !"deleted".equals(n.stateAsString()))
                .map(NatGateway::natGatewayId)
                .toList();
    }
}
