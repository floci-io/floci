package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import tools.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.services.dynamodb.DynamoDbService.invalidParameter;

/** What DynamoDB refuses in the vector indexes of CreateTable and UpdateTable, before and after it looks the table up. */
final class DynamoDbVectorIndexChecks {

    private static final int MAX_DIMENSIONS = 4096;
    private static final int MAX_PROJECTED_ATTRIBUTES = 20;

    private DynamoDbVectorIndexChecks() {
    }

    static void requireOneActionPerUpdate(JsonNode request) {
        JsonNode updates = request.path("VectorIndexUpdates");
        if (!updates.isArray()) {
            return;
        }
        if (updates.isEmpty()) {
            throw invalidParameter("List of VectorIndexUpdates is empty");
        }
        for (JsonNode update : updates) {
            if (!update.hasNonNull("Create") && !update.hasNonNull("Delete")) {
                throw invalidParameter("One of VectorIndexUpdate.Create or VectorIndexUpdate.Delete must not be null");
            }
            if (update.hasNonNull("Create") && update.hasNonNull("Delete")) {
                throw invalidParameter("Only one vector index action is allowed per VectorIndexUpdate object");
            }
        }
        if ("PROVISIONED".equals(JsonNodes.asText(request.path("BillingMode"), null))) {
            throw invalidParameter("Tables with vector indexes must be in PAY_PER_REQUEST mode");
        }
    }

    // The table is not read yet, so an attribute only the table defines is refused too.
    static void requireValidNewIndex(JsonNode index, List<AttributeDefinition> requestDefinitions) {
        requireSupportedDimensions(dimensions(index));
        requireUndefined(Set.of(vectorAttribute(index)), requestDefinitions);
        requireValidSearchSchema(index, requestDefinitions);
        requireValidProjection(index);
    }

    static String vectorAttribute(JsonNode index) {
        return JsonNodes.asText(index.path("VectorAttribute").path("AttributeName"));
    }

    static long dimensions(JsonNode index) {
        return JsonNodes.asLong(index.get("Dimensions"), 0L);
    }

    static void requireValidSearchSchema(JsonNode index, List<AttributeDefinition> definitions) {
        Set<String> defined = namesOf(definitions);
        Set<String> names = new HashSet<>();
        int hashKeys = 0;
        for (JsonNode element : index.path("SearchSchema")) {
            if (element.isNull()) {
                throw invalidParameter("One element in SearchSchema is null");
            }
            String name = JsonNodes.asText(element.path("AttributeName"));
            requireDefinedSearchSchema(Set.of(name), defined);
            if (!names.add(name)) {
                throw invalidParameter("SearchSchema contains a duplicate AttributeName");
            }
            hashKeys += isHash(element) ? 1 : 0;
        }
        if (1 < hashKeys) {
            throw invalidParameter("Value '" + hashKeys + "' at 'SearchSchema' failed to satisfy constraint: "
                    + "Member must have HASH count less than or equal to 1");
        }
    }

    /** The number of projected attributes. NonKeyAttributes add the vector and the inline filters to it. */
    static int requireValidProjection(JsonNode index) {
        Set<String> projected =
                new HashSet<>(DynamoDbCreateTableChecks.requireValidProjection(index.path("Projection")));
        if (projected.isEmpty()) {
            return 0;
        }
        projected.add(vectorAttribute(index));
        for (JsonNode element : index.path("SearchSchema")) {
            if (!isHash(element)) {
                projected.add(JsonNodes.asText(element.path("AttributeName")));
            }
        }
        if (MAX_PROJECTED_ATTRIBUTES < projected.size()) {
            throw invalidParameter("Number of projected attributes for a vector index exceeds limit of "
                    + MAX_PROJECTED_ATTRIBUTES + ", number of projected attributes:" + projected.size());
        }
        return projected.size();
    }

    private static boolean isHash(JsonNode searchSchemaElement) {
        return "HASH".equals(JsonNodes.asText(searchSchemaElement.path("SearchSchemaElementType")));
    }

    static void requireUndefined(Set<String> vectorAttributes, List<AttributeDefinition> definitions) {
        for (AttributeDefinition definition : definitions) {
            if (vectorAttributes.contains(definition.getAttributeName())) {
                throw invalidParameter("Conflicting attribute definition for '" + definition.getAttributeName()
                        + "'. An attribute cannot be defined in AttributeDefinitions when used as a VectorAttribute.");
            }
        }
    }

    /** Adds the dimensions of a vector attribute to those of the indexes before it. */
    static void requireSameDimensions(Map<String, Long> known, String vectorAttribute, long dimensions) {
        Long earlier = known.putIfAbsent(vectorAttribute, dimensions);
        if (earlier != null && earlier != dimensions) {
            throw invalidParameter("Conflicting attribute definition for '" + vectorAttribute + "'. All VectorIndexes "
                    + "on the same vector attribute must use the same dimensions.");
        }
    }

    static void requireSupportedDimensions(long dimensions) {
        if (MAX_DIMENSIONS < dimensions) {
            throw invalidParameter("Number of dimensions must be between 1 and " + MAX_DIMENSIONS + " inclusive.");
        }
    }

    static void requireDefinedSearchSchema(Collection<String> names, Set<String> defined) {
        if (!defined.containsAll(names)) {
            throw invalidParameter("One element in SearchSchema is not defined in attribute definitions");
        }
    }

    static Set<String> namesOf(List<AttributeDefinition> definitions) {
        return definitions.stream().map(AttributeDefinition::getAttributeName).collect(Collectors.toSet());
    }
}
