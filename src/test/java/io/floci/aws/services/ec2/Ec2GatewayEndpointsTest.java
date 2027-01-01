package io.floci.aws.services.ec2;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestEndpoint;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An EC2 instance's request through a gateway endpoint is made from its private address in the VPC, and carries the
 * endpoint's identifier, its VPC and that VPC's ARN, and the endpoint's policy.
 */
class Ec2GatewayEndpointsTest {

    private static final String ACCOUNT = "111111111111";
    private static final String CONTAINER = "172.17.0.5";
    private static final String S3_GATEWAY = "com.amazonaws.cn-north-1.s3";
    private static final ClientVpc VPC = new ClientVpc(ACCOUNT, "cn-north-1", "vpc-0a1b2c3d");

    @Test
    void theInstanceSendsItsRequestsFromItsAddressInTheVpcThroughTheEndpointsOfItsSubnet() {
        Ec2Service ec2 = mock(Ec2Service.class);
        Instance instance = new Instance();
        instance.setSubnetId("subnet-1");
        instance.setPrivateIpAddress("10.0.1.15");
        when(ec2.instanceAt(ACCOUNT, "cn-north-1", "vpc-0a1b2c3d", CONTAINER)).thenReturn(Optional.of(instance));
        VpcEndpoint endpoint = new VpcEndpoint();
        endpoint.setVpcEndpointId("vpce-1");
        endpoint.setVpcId("vpc-0a1b2c3d");
        endpoint.setPolicyDocument("{\"Statement\":[]}");
        when(ec2.gatewayEndpointsRouting(ACCOUNT, "cn-north-1", "vpc-0a1b2c3d", "subnet-1", S3_GATEWAY))
                .thenReturn(List.of(endpoint));
        // The policy as EC2 decides it, by the unique id it keeps each role or user it names by.
        when(ec2.endpointPolicyAsKept(endpoint)).thenReturn(endpoint.getPolicyDocument());

        List<RequestEndpoint> found = new Ec2GatewayEndpoints(ec2, new RegionResolver("us-east-1", ACCOUNT))
                .gatewayEndpoints(VPC, CONTAINER, S3_GATEWAY);

        assertEquals(List.of(new RequestEndpoint("vpce-1", "vpc-0a1b2c3d",
                "arn:aws-cn:ec2:cn-north-1:111111111111:vpc/vpc-0a1b2c3d", "10.0.1.15", ACCOUNT, null, null,
                "{\"Statement\":[]}")), found);
    }

    @Test
    void aClientNoInstanceOfTheVpcIsAtGoesThroughNoEndpoint() {
        Ec2Service ec2 = mock(Ec2Service.class);
        when(ec2.instanceAt(ACCOUNT, "cn-north-1", "vpc-0a1b2c3d", CONTAINER)).thenReturn(Optional.empty());

        assertTrue(new Ec2GatewayEndpoints(ec2, new RegionResolver("us-east-1", ACCOUNT))
                .gatewayEndpoints(VPC, CONTAINER, S3_GATEWAY).isEmpty());
    }
}
