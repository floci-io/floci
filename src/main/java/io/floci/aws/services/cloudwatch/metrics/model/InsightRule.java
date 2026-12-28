package io.floci.aws.services.cloudwatch.metrics.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/** A Contributor Insights rule. Its definition is kept as the request wrote it. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record InsightRule(String name, String arn, boolean enabled, String schema, String definition,
                          boolean applyOnTransformedLogs, Map<String, String> tags) {

    public InsightRule withEnabled(boolean nowEnabled) {
        return new InsightRule(name, arn, nowEnabled, schema, definition, applyOnTransformedLogs, tags);
    }

    public InsightRule withTags(Map<String, String> newTags) {
        return new InsightRule(name, arn, enabled, schema, definition, applyOnTransformedLogs, newTags);
    }
}
