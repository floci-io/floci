package io.floci.aws.services.backup;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the members of a Backup request body as sent: null for one left out or sent as null, and a null element or map
 * value kept for the service to refuse. {@link BackupRequestShapes} has refused a member of the wrong JSON type before.
 */
final class BackupJsonMembers {

    private BackupJsonMembers() {
    }

    static String textOrNull(JsonNode node, String field) {
        JsonNode n = node.path(field);
        return n.isMissingNode() || n.isNull() ? null : JsonNodes.asText(n);
    }

    static List<String> listOrNull(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        List<String> result = new ArrayList<>();
        node.forEach(element -> result.add(element.isNull() ? null : JsonNodes.asText(element)));
        return result;
    }

    static Map<String, String> mapOrNull(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        Map<String, String> result = new LinkedHashMap<>();
        node.properties().forEach(entry -> result.put(entry.getKey(),
                entry.getValue().isNull() ? null : JsonNodes.asText(entry.getValue())));
        return result;
    }
}
