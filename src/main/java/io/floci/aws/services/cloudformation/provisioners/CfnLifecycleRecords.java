package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.function.Consumer;

/** Cleanup records shared by resources whose physical name is only part of their deletion address. */
final class CfnLifecycleRecords {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private CfnLifecycleRecords() {
    }

    static ObjectNode read(StackResource resource, String attribute, String invalid, String wrongShape) {
        String raw = resource.getAttributes().get(attribute);
        if (raw == null) {
            return null;
        }
        try {
            if (MAPPER.readTree(raw) instanceof ObjectNode object) {
                return object;
            }
            throw new IllegalStateException(wrongShape);
        } catch (JacksonException failure) {
            throw new IllegalStateException(invalid, failure);
        }
    }

    static void setCleanup(StackResource resource, String attribute, ObjectNode address, boolean retainable) {
        resource.getAttributes().put(attribute,
                address.put("retainable", retainable).put("attempts", 0).toString());
    }

    static boolean retained(StackResource resource, JsonNode pending) {
        return JsonNodes.asBoolean(pending.path("retainable"), false) && "Retain".equals(resource.getUpdateReplacePolicy());
    }

    static void deletePending(StackResource resource, String attribute, ObjectNode pending,
                              boolean honorRetain, Consumer<ObjectNode> delete) {
        if (pending == null) {
            return;
        }
        if (!honorRetain || !retained(resource, pending)) {
            delete.accept(pending);
        }
        resource.getAttributes().remove(attribute);
    }

    static String cleanupPhysicalId(StackResource resource, ObjectNode pending) {
        return pending == null || retained(resource, pending) ? null : JsonNodes.asText(pending.path("name"));
    }

    static UpdateCleanupResult completePending(StackResource resource, String cleanupAttribute,
                                               String updateAttribute, ObjectNode pending,
                                               boolean honorRetain, Consumer<ObjectNode> delete) {
        if (pending == null) {
            return resource.getAttributes().containsKey(updateAttribute)
                    ? new UpdateCleanupResult(true, true, null, 0, null)
                    : UpdateCleanupResult.notApplicable();
        }
        String name = JsonNodes.asText(pending.path("name"));
        try {
            deletePending(resource, cleanupAttribute, pending, honorRetain, delete);
            return new UpdateCleanupResult(true, true, name, 0, null);
        } catch (RuntimeException failure) {
            int attempts = JsonNodes.asInt(pending.path("attempts"), 0) + 1;
            pending.put("attempts", attempts);
            resource.getAttributes().put(cleanupAttribute, pending.toString());
            return new UpdateCleanupResult(true, false, name, attempts, failure.getMessage());
        }
    }
}
