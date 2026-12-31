package io.floci.aws.services.xray.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/** A group of traces: those its filter expression matches, or every trace when it has none. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record XrayGroup(String name, String arn, String filterExpression, boolean insightsEnabled,
                        boolean notificationsEnabled, Map<String, String> tags) {

    public XrayGroup {
        tags = tags == null ? Map.of() : Map.copyOf(tags);
    }

    public XrayGroup withTags(Map<String, String> changed) {
        return new XrayGroup(name, arn, filterExpression, insightsEnabled, notificationsEnabled, changed);
    }
}
