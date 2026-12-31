package io.floci.aws.services.securityhub.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

/** A custom insight: the findings {@code filters} match, counted by the values of {@code groupByAttribute}. */
@RegisterForReflection
public record SecurityHubInsight(String arn, String name, JsonNode filters, String groupByAttribute) {
}
