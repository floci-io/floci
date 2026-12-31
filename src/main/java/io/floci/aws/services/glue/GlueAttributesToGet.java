package io.floci.aws.services.glue;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * Reads the AttributesToGet of GetTables and GetDatabases.
 *
 * <p>The API reference has both operations refuse an empty list and a list without {@code NAME}. The code and
 * message of each refusal are recorded on AWS for GetTables only; that GetDatabases answers the same is inferred.
 */
final class GlueAttributesToGet {

    static final String NAME = "NAME";

    private GlueAttributesToGet() {
    }

    /** The attributes a request asks for, each once, or none when it has no AttributesToGet. */
    static Set<String> read(JsonNode attributesToGet, Collection<String> known) {
        if (attributesToGet == null || attributesToGet.isNull()) {
            return Set.of();
        }
        Set<String> attributes = strings(attributesToGet);
        if (attributes.isEmpty()) {
            throw GlueErrors.attributesToGetEmpty();
        }
        if (!known.containsAll(attributes)) {
            throw GlueErrors.attributeToGetNotValid();
        }
        GlueService.requireNameAttribute(attributes);
        return attributes;
    }

    /** Anything but a list of strings is a malformed request; the message is Floci's. */
    private static Set<String> strings(JsonNode list) {
        if (!list.isArray() || !list.valueStream().allMatch(JsonNode::isString)) {
            throw new AwsException("SerializationException", "AttributesToGet must be a list of strings", 400);
        }
        return new HashSet<>(JsonNodes.asTexts(list));
    }
}
