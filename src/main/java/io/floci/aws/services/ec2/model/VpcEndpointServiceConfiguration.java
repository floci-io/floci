package io.floci.aws.services.ec2.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * A PrivateLink endpoint service, the provider side of a VPC endpoint. {@code allowedPrincipals} maps
 * each allowed principal to its service permission id.
 */
@RegisterForReflection
public record VpcEndpointServiceConfiguration(
        String serviceId,
        boolean acceptanceRequired,
        List<String> networkLoadBalancerArns,
        List<String> gatewayLoadBalancerArns,
        List<String> supportedIpAddressTypes,
        List<String> supportedRegions,
        String privateDnsName,
        String privateDnsVerificationName,
        String privateDnsVerificationValue,
        Map<String, String> allowedPrincipals,
        String clientToken,
        Instant creationTime) {
}
