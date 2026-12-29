package io.floci.aws.services.amplifygen3.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * What leads the traffic of environments through a VPC. It is ready as soon as it is there, so the only status stored
 * is {@link #ACTIVE}.
 *
 * @param interfaceIds the network interfaces it has in its subnets
 * @param createdAt    in seconds since the epoch, as is {@code updatedAt}, which is null until it is changed
 */
@RegisterForReflection
public record Gen3NetworkConnector(String region, String name, String arn, List<String> subnetIds,
                                   List<String> securityGroupIds, String roleArn, List<String> interfaceIds,
                                   double createdAt, Double updatedAt, Map<String, String> tags) {

    public static final String ACTIVE = "ACTIVE";

    public Gen3NetworkConnector with(List<String> subnets, List<String> groups, String role, List<String> interfaces,
                                     double now) {
        return new Gen3NetworkConnector(region, name, arn, subnets, groups, role, interfaces, createdAt, now, tags);
    }

    public Gen3NetworkConnector withTags(Map<String, String> changed) {
        return new Gen3NetworkConnector(region, name, arn, subnetIds, securityGroupIds, roleArn, interfaceIds,
                createdAt, updatedAt, changed);
    }
}
