package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.JsonNodes;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** The product code and the pricing dimensions of a catalog product entity. */
final class MarketplaceProducts {
    private static final Logger LOG = Logger.getLogger(MarketplaceProducts.class);
    private static final String DETAILS = "Details";
    private static final String DIMENSIONS = "Dimensions";
    private static final Set<String> DIMENSION_CHANGES =
            Set.of("AddDimensions", "UpdateDimensions", "RestrictDimensions");

    private MarketplaceProducts() {
    }

    static boolean isProduct(JsonNode entity) {
        return JsonNodes.asText(entity.path("EntityType")).contains("Product");
    }

    /** The product code in the product's details, or its entity id when the details give none. */
    static String productCode(JsonNode entity) {
        JsonNode details = entity.path("DetailsDocument");
        for (JsonNode holder : new JsonNode[] {details.path("Description"), details}) {
            if (holder.hasNonNull("ProductCode")) {
                return JsonNodes.asText(holder.path("ProductCode"));
            }
        }
        return JsonNodes.asText(entity.path("EntityId"));
    }

    static Map<String, JsonNode> dimensions(JsonNode entity) {
        Map<String, JsonNode> dimensions = new LinkedHashMap<>();
        for (JsonNode dimension : entity.path("DetailsDocument").path(DIMENSIONS)) {
            dimensions.put(JsonNodes.asText(dimension.path("Key")), dimension);
        }
        return dimensions;
    }

    static boolean hasType(JsonNode dimension, String type) {
        for (JsonNode value : dimension.path("Types")) {
            if (type.equals(JsonNodes.asText(value))) {
                return true;
            }
        }
        return false;
    }

    static boolean isDimensionChange(String changeType) {
        return DIMENSION_CHANGES.contains(changeType);
    }

    /** Whether {@code dimensions} is a list of dimensions that each have the key and types every change requires. */
    static boolean areDimensions(JsonNode dimensions) {
        if (!dimensions.isArray() || dimensions.isEmpty()) {
            return false;
        }
        for (JsonNode dimension : dimensions) {
            if (JsonNodes.asText(dimension.path("Key")).isBlank() || !dimension.path("Types").isArray()
                    || dimension.path("Types").isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /** What a dimensions change gives as its details, from its details document or else its details string. */
    static JsonNode changedDimensions(JsonNode change, ObjectMapper mapper) {
        JsonNode details = change.path("DetailsDocument");
        if (!details.isArray() && change.hasNonNull(DETAILS)) {
            try {
                details = mapper.readTree(JsonNodes.asText(change.path(DETAILS)));
            } catch (JacksonException e) {
                LOG.debug("The Details of a Marketplace dimensions change are not JSON.", e);
            }
        }
        return details;
    }

    /**
     * Changes the dimensions in the product's details. Its details string follows its details document, unless it is
     * text that never was JSON.
     */
    static void applyDimensions(ObjectNode entity, JsonNode change, ObjectMapper mapper) {
        String changeType = JsonNodes.asText(change.path("ChangeType"));
        Map<String, JsonNode> dimensions = dimensions(entity);
        for (JsonNode dimension : changedDimensions(change, mapper)) {
            String key = JsonNodes.asText(dimension.path("Key"));
            if ("RestrictDimensions".equals(changeType)) {
                restrict(dimensions, key, dimension);
                continue;
            }
            ObjectNode merged = dimensions.get(key) instanceof ObjectNode existing
                    ? existing.deepCopy() : mapper.createObjectNode();
            dimension.properties().forEach(field -> merged.set(field.getKey(), field.getValue().deepCopy()));
            dimensions.put(key, merged);
        }
        boolean opaque = entity.has(DETAILS) && !entity.path("DetailsDocument").isObject();
        ObjectNode details = entity.path("DetailsDocument") instanceof ObjectNode existing
                ? existing : entity.putObject("DetailsDocument");
        ArrayNode stored = details.putArray(DIMENSIONS);
        dimensions.values().forEach(stored::add);
        if (!opaque && (entity.has(DETAILS) || change.hasNonNull(DETAILS))) {
            entity.put(DETAILS, details.toString());
        }
    }

    /** Keeps the product's dimensions when a change replaces its details with a document that names none. */
    static void keepDimensions(JsonNode previous, ObjectNode entity) {
        JsonNode dimensions = previous.path("DetailsDocument").path(DIMENSIONS);
        if (dimensions.isArray() && entity.path("DetailsDocument") instanceof ObjectNode details
                && !details.has(DIMENSIONS)) {
            details.set(DIMENSIONS, dimensions.deepCopy());
        }
    }

    private static void restrict(Map<String, JsonNode> dimensions, String key, JsonNode restricted) {
        if (!(dimensions.get(key) instanceof ObjectNode existing)) {
            return;
        }
        ObjectNode remaining = existing.deepCopy();
        ArrayNode types = remaining.putArray("Types");
        for (JsonNode type : existing.path("Types")) {
            if (!hasType(restricted, JsonNodes.asText(type))) {
                types.add(type);
            }
        }
        if (types.isEmpty()) {
            dimensions.remove(key);
        } else {
            dimensions.put(key, remaining);
        }
    }
}
