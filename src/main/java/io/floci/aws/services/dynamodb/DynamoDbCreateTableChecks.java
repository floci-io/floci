package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.services.dynamodb.DynamoDbService.invalidParameter;

/** What DynamoDB refuses in the keys and indexes of a CreateTable request, in its order. */
final class DynamoDbCreateTableChecks {

    private static final int MAX_LOCAL_INDEXES = 5;
    private static final int MAX_PROJECTED_ATTRIBUTES = 100;
    private static final String LOCAL_INDEXES = "LocalSecondaryIndexes";
    private static final String GLOBAL_INDEXES = "GlobalSecondaryIndexes";
    private static final String VECTOR_INDEXES = "VectorIndexes";

    private DynamoDbCreateTableChecks() {
    }

    static void requireOnDemandThroughputToFitBilling(JsonNode request) {
        String limit = DynamoDbUpdateTableChecks.onDemandLimit(request);
        if ("PROVISIONED".equals(billingMode(request)) && limit != null) {
            throw invalidParameter(limit
                    + " for OnDemandThroughput cannot be specified when table BillingMode is PROVISIONED.");
        }
    }

    static void requireValidKeysAndIndexes(JsonNode request) {
        List<AttributeDefinition> definitions = definitions(request.path("AttributeDefinitions"));
        List<KeySchemaElement> tableKeys = keySchema(request);
        DynamoDbKeySchemaChecks.requireAtMostTwoKeys(tableKeys);
        DynamoDbKeySchemaChecks.requireHashAndRange(tableKeys, definitions);

        JsonNode localIndexes = request.path(LOCAL_INDEXES);
        JsonNode globalIndexes = request.path(GLOBAL_INDEXES);
        requireNotEmpty(localIndexes, LOCAL_INDEXES);
        if (MAX_LOCAL_INDEXES < localIndexes.size()) {
            throw invalidParameter("Number of LocalSecondaryIndexes exceeds per-table limit of " + MAX_LOCAL_INDEXES);
        }

        Set<String> names = new HashSet<>();
        int projectedAttributes = 0;
        for (JsonNode index : localIndexes) {
            DynamoDbKeySchemaChecks.requireRangeKeyForLocalIndex(tableKeys);
            requireIndex(index, LOCAL_INDEXES);
            String name = JsonNodes.asText(index.path("IndexName"));
            DynamoDbKeySchemaChecks.requireLocalIndexKeys(name, keySchema(index), tableKeys, definitions);
            DynamoDbKeySchemaChecks.requireNewName(names, name);
            projectedAttributes += requireValidProjection(index.path("Projection")).size();
        }
        requireNotEmpty(globalIndexes, GLOBAL_INDEXES);
        for (JsonNode index : globalIndexes) {
            requireIndex(index, GLOBAL_INDEXES);
            String name = JsonNodes.asText(index.path("IndexName"));
            DynamoDbUpdateTableChecks.requireToFitBilling(billingMode(request), index,
                    "ProvisionedThroughput is not specified for index: " + name,
                    " for OnDemandThroughput for index: " + name
                            + " cannot be specified when table BillingMode is PROVISIONED.",
                    "ProvisionedThroughput should not be specified for index: " + name
                            + " when BillingMode is PAY_PER_REQUEST");
            DynamoDbKeySchemaChecks.requireGlobalIndexKeys(keySchema(index), definitions);
            DynamoDbKeySchemaChecks.requireNewName(names, name);
            projectedAttributes += requireValidProjection(index.path("Projection")).size();
        }
        JsonNode vectorIndexes = request.path(VECTOR_INDEXES);
        requireNotEmpty(vectorIndexes, VECTOR_INDEXES);
        Map<String, Long> dimensions = new HashMap<>();
        for (JsonNode index : vectorIndexes) {
            requireIndex(index, VECTOR_INDEXES);
            DynamoDbVectorIndexChecks.requireSupportedDimensions(DynamoDbVectorIndexChecks.dimensions(index));
            DynamoDbVectorIndexChecks.requireValidSearchSchema(index, definitions);
            DynamoDbKeySchemaChecks.requireNewName(names, JsonNodes.asText(index.path("IndexName")));
            DynamoDbVectorIndexChecks.requireSameDimensions(dimensions,
                    DynamoDbVectorIndexChecks.vectorAttribute(index), DynamoDbVectorIndexChecks.dimensions(index));
            projectedAttributes += DynamoDbVectorIndexChecks.requireValidProjection(index);
        }
        DynamoDbVectorIndexChecks.requireUndefined(dimensions.keySet(), definitions);
        requireProjectedAttributesWithin(MAX_PROJECTED_ATTRIBUTES, "in all indexes", projectedAttributes);
    }

    static void requireProjectedAttributesWithin(int limit, String scope, int attributes) {
        if (limit < attributes) {
            throw invalidParameter("Number of projected attributes " + scope + " exceeds limit of " + limit
                    + ", number of projected attributes:" + attributes);
        }
    }

    private static String billingMode(JsonNode request) {
        return JsonNodes.asText(request.path("BillingMode"), "PROVISIONED");
    }

    private static List<AttributeDefinition> definitions(JsonNode definitions) {
        List<AttributeDefinition> parsed = new ArrayList<>();
        for (JsonNode definition : definitions) {
            if (definition.isNull()) {
                // DynamoDB writes "Attriute" here.
                throw invalidParameter("One element in AttriuteDefinitions is null");
            }
            parsed.add(new AttributeDefinition(JsonNodes.asText(definition.path("AttributeName")),
                    JsonNodes.asText(definition.path("AttributeType"))));
        }
        return parsed;
    }

    private static List<KeySchemaElement> keySchema(JsonNode tableOrIndex) {
        List<KeySchemaElement> keys = new ArrayList<>();
        for (JsonNode key : tableOrIndex.path("KeySchema")) {
            keys.add(key.isNull() ? null : new KeySchemaElement(JsonNodes.asText(key.path("AttributeName")),
                    JsonNodes.asText(key.path("KeyType"))));
        }
        return keys;
    }

    private static void requireNotEmpty(JsonNode indexes, String member) {
        if (indexes.isArray() && indexes.isEmpty()) {
            throw invalidParameter("List of " + member + " is empty");
        }
    }

    private static void requireIndex(JsonNode index, String member) {
        if (index.isNull()) {
            throw invalidParameter("One of the supplied " + member + " is null");
        }
    }

    /** The names in NonKeyAttributes. */
    static List<String> requireValidProjection(JsonNode projection) {
        String type = JsonNodes.asText(projection.path("ProjectionType"), null);
        if (type == null) {
            throw invalidParameter("Unknown ProjectionType: null");
        }
        List<String> attributes = NativeDynamoDbJsonHandler.readNonKeyAttributes(projection.path("NonKeyAttributes"));
        NativeDynamoDbJsonHandler.validateProjectionSpec(type, attributes);
        return attributes;
    }
}
