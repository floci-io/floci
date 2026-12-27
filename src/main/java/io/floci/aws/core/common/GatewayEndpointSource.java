package io.floci.aws.core.common;

import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;

import java.util.List;

/**
 * Tells {@link RequestEndpoints} which gateway endpoints a client's requests to a service go through. A client a
 * service launched in a subnet of a VPC sends them through each available gateway endpoint of that service whose
 * route tables include its subnet's: "All instances in the subnets associated with a route table associated with a
 * gateway endpoint automatically use the gateway endpoint to access the service" (AWS PrivateLink guide, "Gateway
 * endpoints"). Implemented by the services that launch such clients and discovered through CDI.
 */
public interface GatewayEndpointSource {

    /**
     * The available gateway endpoints for the endpoint service {@code serviceName} in {@code client}'s VPC and Region
     * whose route tables include the table of the subnet of the resource this source launched at {@code address},
     * each of no organization; empty when this source launched nothing there. Empty is not an error: a request no one
     * routes goes through no endpoint.
     */
    List<RequestEndpoint> gatewayEndpoints(ClientVpc client, String address, String serviceName);
}
