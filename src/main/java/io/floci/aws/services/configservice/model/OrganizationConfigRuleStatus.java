package io.floci.aws.services.configservice.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record OrganizationConfigRuleStatus(
        @JsonProperty("OrganizationConfigRuleName") String organizationConfigRuleName,
        @JsonProperty("OrganizationRuleStatus") String organizationRuleStatus,
        @JsonProperty("LastUpdateTime") Long lastUpdateTime) {
}
