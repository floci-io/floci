package io.floci.aws.testing;

import io.floci.aws.core.common.RequestEndpoint;
import io.floci.aws.core.common.dns.ClientVpcs;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.ec2.Ec2GatewayEndpoints;
import io.quarkus.test.junit.QuarkusMock;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Puts a test's client in a VPC whose gateway endpoint its requests are made through, standing in for
 * {@link ClientVpcs} and {@link Ec2GatewayEndpoints} for the rest of the test that calls
 * {@link #routeThroughTheEndpoint}.
 */
public final class GatewayEndpointFixtures {

    /** The account owning the VPC and its endpoint. */
    public static final String VPC_OWNER = "111111111111";
    public static final String REGION = "us-east-1";
    public static final String VPC = "vpc-0a1b2c3d4e5f60718";
    public static final String ENDPOINT = "vpce-0123456789abcdef0";
    public static final String ADDRESS_IN_VPC = "10.0.1.15";

    private GatewayEndpointFixtures() {
    }

    /**
     * Puts the test's client in {@link #VPC}, in {@link #REGION}, and routes its requests to every gateway endpoint
     * service, S3's and DynamoDB's, through {@link #ENDPOINT}, whose policy is {@code policy}, or the default one for
     * null.
     */
    public static void routeThroughTheEndpoint(String policy) {
        routeThroughTheEndpointIn(REGION, policy);
    }

    /** As {@link #routeThroughTheEndpoint}, with the VPC and its endpoint in {@code region}. */
    public static void routeThroughTheEndpointIn(String region, String policy) {
        ClientVpcs clientVpcs = mock(ClientVpcs.class);
        when(clientVpcs.of(anyString())).thenReturn(Optional.of(new ClientVpc(VPC_OWNER, region, VPC)));
        QuarkusMock.installMockForType(clientVpcs, ClientVpcs.class);
        Ec2GatewayEndpoints gateways = mock(Ec2GatewayEndpoints.class);
        when(gateways.gatewayEndpoints(any(), anyString(), anyString())).thenReturn(List.of(new RequestEndpoint(
                ENDPOINT, VPC, "arn:aws:ec2:" + region + ":" + VPC_OWNER + ":vpc/" + VPC, ADDRESS_IN_VPC, VPC_OWNER,
                null, null, policy)));
        QuarkusMock.installMockForType(gateways, Ec2GatewayEndpoints.class);
    }

    /**
     * Routes the test's requests through no endpoint again, as a client in no VPC, so what the test cleans up after it
     * is not refused by the policy it gave the endpoint.
     */
    public static void routeThroughNoEndpoint() {
        ClientVpcs clientVpcs = mock(ClientVpcs.class);
        when(clientVpcs.of(anyString())).thenReturn(Optional.empty());
        QuarkusMock.installMockForType(clientVpcs, ClientVpcs.class);
    }
}
