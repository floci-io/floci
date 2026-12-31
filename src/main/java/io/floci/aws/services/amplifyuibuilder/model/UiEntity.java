package io.floci.aws.services.amplifyuibuilder.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/**
 * A component, form or theme of an app's environment.
 *
 * @param kind       the segment its paths and its ARN name it by, such as {@code components}
 * @param order      counts up with each create, the order of the lists
 * @param content    the members its last create or update sent, but for the tags
 * @param createdAt  a date-time text, as is {@code modifiedAt}
 */
@RegisterForReflection
public record UiEntity(String region, String appId, String environmentName, String kind, String id, long order,
                       JsonNode content, Map<String, String> tags, String createdAt, String modifiedAt) {

    public UiEntity withContent(JsonNode changed, String now) {
        return new UiEntity(region, appId, environmentName, kind, id, order, changed, tags, createdAt, now);
    }

    public UiEntity withTags(Map<String, String> changed) {
        return new UiEntity(region, appId, environmentName, kind, id, order, content, changed, createdAt, modifiedAt);
    }
}
