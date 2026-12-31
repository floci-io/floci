package io.floci.aws.services.amplifygen3.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * What leads the traffic of environments through a VPC. It is ready as soon as it is there, or has failed.
 *
 * @param failure      why its role let Amplify not create or change it, or null
 * @param interfaceIds the network interfaces it has in its subnets
 * @param createdAt    in seconds since the epoch, as is {@code updatedAt}, which is null until it is changed
 */
@RegisterForReflection
public record Gen3NetworkConnector(String region, String name, String arn, List<String> subnetIds,
                                   List<String> securityGroupIds, String roleArn, List<String> interfaceIds,
                                   double createdAt, Double updatedAt, Map<String, String> tags,
                                   String failure) {

    public static final String ACTIVE = "ACTIVE";
    public static final String CREATE_FAILED = "CREATE_FAILED";
    public static final String UPDATE_FAILED = "UPDATE_FAILED";

    /** One that failed to be created has no network interfaces. One that failed to be changed is as it was before. */
    public String status() {
        if (failure == null) {
            return ACTIVE;
        }
        return interfaceIds.isEmpty() ? CREATE_FAILED : UPDATE_FAILED;
    }

    public Gen3NetworkConnector failed(String reason, double now) {
        return new Gen3NetworkConnector(region, name, arn, subnetIds, securityGroupIds, roleArn, interfaceIds,
                createdAt, now, tags, reason);
    }

    public Gen3NetworkConnector with(List<String> subnets, List<String> groups, String role, List<String> interfaces,
                                     double now) {
        return new Gen3NetworkConnector(region, name, arn, subnets, groups, role, interfaces, createdAt, now, tags,
                null);
    }

    public Gen3NetworkConnector withTags(Map<String, String> changed) {
        return new Gen3NetworkConnector(region, name, arn, subnetIds, securityGroupIds, roleArn, interfaceIds,
                createdAt, updatedAt, changed, failure);
    }
}
