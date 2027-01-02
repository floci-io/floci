package io.floci.aws.services.securityhub.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/** A rule that changes the findings matching its criteria as they are imported. */
@RegisterForReflection
public record SecurityHubAutomationRule(String arn, String name, String status, int order, String description,
                                        boolean terminal, JsonNode criteria, JsonNode actions, String createdAt,
                                        String updatedAt, String createdBy, Map<String, String> tags) {

    public SecurityHubAutomationRule withTags(Map<String, String> newTags) {
        return new SecurityHubAutomationRule(arn, name, status, order, description, terminal, criteria, actions,
                createdAt, updatedAt, createdBy, newTags);
    }
}
