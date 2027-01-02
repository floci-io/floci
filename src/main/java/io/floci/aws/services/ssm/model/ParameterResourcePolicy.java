package io.floci.aws.services.ssm.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * The resource-based policy PutResourcePolicy attaches to a parameter. A later update or delete
 * must present the current {@code policyHash}. {@code principalIds} is the unique id the policy keeps each role or user
 * it names by, by the ARN it names it with, as IAM reads them when the policy is saved, left out when empty.
 */
@RegisterForReflection
public record ParameterResourcePolicy(@JsonProperty("PolicyId") String policyId,
                                      @JsonProperty("PolicyHash") String policyHash,
                                      @JsonProperty("Policy") String policy,
                                      @JsonProperty("PrincipalIds") @JsonInclude(JsonInclude.Include.NON_EMPTY)
                                      Map<String, String> principalIds) {

    public ParameterResourcePolicy(String policyId, String policyHash, String policy) {
        this(policyId, policyHash, policy, null);
    }
}
