package io.floci.aws.services.ec2;

import io.floci.aws.core.common.GatewayEndpointSource;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.IamGlobalConditionKeys.EndpointValue;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestEndpoint;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * The gateway endpoints the route of a container-backed EC2 instance sends its requests to a service through: the
 * available ones of its VPC for the service whose route tables include its subnet's ({@link
 * Ec2Service#gatewayEndpointsRouting}), each giving the instance's private address as the one the request was made
 * from, as the service sees it through the endpoint, and its VPC's ARN in the format of the resource type the table
 * gives that ARN ({@link IamGlobalConditionKeys#endpointArnType}).
 */
@ApplicationScoped
public class Ec2GatewayEndpoints implements GatewayEndpointSource {

    private final Ec2Service ec2;
    private final RegionResolver regionResolver;

    @Inject
    public Ec2GatewayEndpoints(Ec2Service ec2, RegionResolver regionResolver) {
        this.ec2 = ec2;
        this.regionResolver = regionResolver;
    }

    @Override
    public List<RequestEndpoint> gatewayEndpoints(ClientVpc client, String address, String serviceName) {
        Optional<Instance> instance = ec2.instanceAt(client.accountId(), client.region(), client.vpcId(), address);
        if (instance.isEmpty() || instance.get().getSubnetId() == null) {
            return List.of();
        }
        List<VpcEndpoint> endpoints = ec2.gatewayEndpointsRouting(client.accountId(), client.region(), client.vpcId(),
                instance.get().getSubnetId(), serviceName);
        if (endpoints.isEmpty()) {
            return List.of();
        }
        String vpcArn = IamGlobalConditionKeys.endpointArnType(EndpointValue.VPC_ARN)
                .map(type -> RequestResources.idArn(type.namespace(), type.type(), client.vpcId(),
                        regionResolver.partitionForRegion(client.region()), client.region(), client.accountId()))
                .orElse(null);
        return endpoints.stream()
                .map(endpoint -> new RequestEndpoint(endpoint.getVpcEndpointId(), endpoint.getVpcId(), vpcArn,
                        instance.get().getPrivateIpAddress(), client.accountId(), null, null,
                        ec2.endpointPolicyAsKept(endpoint)))
                .toList();
    }
}
