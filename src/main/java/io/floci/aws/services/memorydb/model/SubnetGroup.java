package io.floci.aws.services.memorydb.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record SubnetGroup(String name, String description, String vpcId, List<Member> subnets, String arn,
                          Map<String, String> tags) {

    /** A subnet of the group, with its Availability Zone when the group took it. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Member(String identifier, String availabilityZone) {
    }

    public SubnetGroup {
        subnets = subnets == null ? List.of() : List.copyOf(subnets);
        tags = tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags);
    }

    public SubnetGroup withTags(Map<String, String> changed) {
        return new SubnetGroup(name, description, vpcId, subnets, arn, changed);
    }
}
