package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import tools.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.services.dynamodb.DynamoDbService.invalidParameter;

/** What DynamoDB refuses in the VectorIndexUpdates of an UpdateTable request before it looks the table up. */
final class DynamoDbVectorIndexChecks {

    private static final int MAX_DIMENSIONS = 4096;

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
    static void requireValidIndex(JsonNode index, List<AttributeDefinition> requestDefinitions) {
        requireSupportedDimensions(JsonNodes.asLong(index.get("Dimensions"), 0L));
        Set<String> defined = requestDefinitions.stream().map(AttributeDefinition::getAttributeName)
                .collect(Collectors.toSet());
        Set<String> names = new HashSet<>();
        int hashKeys = 0;
        for (JsonNode element : index.path("SearchSchema")) {
            names.add(JsonNodes.asText(element.path("AttributeName")));
            hashKeys += "HASH".equals(JsonNodes.asText(element.path("SearchSchemaElementType"))) ? 1 : 0;
        }
        requireDefinedSearchSchema(names, defined);
        if (names.size() < index.path("SearchSchema").size()) {
            throw invalidParameter("SearchSchema contains a duplicate AttributeName");
        }
        if (1 < hashKeys) {
            throw invalidParameter("Value '" + hashKeys + "' at 'SearchSchema' failed to satisfy constraint: "
                    + "Member must have HASH count less than or equal to 1");
        }
        if (!index.path("Projection").hasNonNull("ProjectionType")) {
            throw invalidParameter("Unknown ProjectionType: null");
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
}
