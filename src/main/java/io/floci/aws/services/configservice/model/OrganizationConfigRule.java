package io.floci.aws.services.configservice.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.util.List;

/** The three rule-metadata blocks are kept as raw JSON and echoed back as given: Floci stores
 *  the rule but deploys nothing to member accounts, so no member of them is interpreted. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record OrganizationConfigRule(
        @JsonProperty("OrganizationConfigRuleName") String organizationConfigRuleName,
        @JsonProperty("OrganizationConfigRuleArn") String organizationConfigRuleArn,
        @JsonProperty("OrganizationManagedRuleMetadata") JsonNode organizationManagedRuleMetadata,
        @JsonProperty("OrganizationCustomRuleMetadata") JsonNode organizationCustomRuleMetadata,
        @JsonProperty("OrganizationCustomPolicyRuleMetadata") JsonNode organizationCustomPolicyRuleMetadata,
        @JsonProperty("ExcludedAccounts") List<String> excludedAccounts,
        @JsonProperty("LastUpdateTime") Long lastUpdateTime,
        // Internal: true once a put has replaced the rule, for the status. Not part of the Describe shape.
        @JsonProperty("Updated") Boolean updated) {

    public OrganizationConfigRule withoutUpdated() {
        return new OrganizationConfigRule(organizationConfigRuleName, organizationConfigRuleArn,
                organizationManagedRuleMetadata, organizationCustomRuleMetadata,
                organizationCustomPolicyRuleMetadata, excludedAccounts, lastUpdateTime, null);
    }
}
