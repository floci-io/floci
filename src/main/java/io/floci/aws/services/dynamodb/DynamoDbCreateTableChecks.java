package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.floci.aws.services.dynamodb.DynamoDbService.invalidParameter;

/** What DynamoDB refuses in the keys and secondary indexes of a CreateTable request, in its order. */
final class DynamoDbCreateTableChecks {

    private static final int MAX_LOCAL_INDEXES = 5;
    private static final int MAX_PROJECTED_ATTRIBUTES = 100;
    private static final String LOCAL_INDEXES = "LocalSecondaryIndexes";
    private static final String GLOBAL_INDEXES = "GlobalSecondaryIndexes";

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
            projectedAttributes += requireValidProjection(index.path("Projection"));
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
            projectedAttributes += requireValidProjection(index.path("Projection"));
        }
        requireNotEmpty(request.path("VectorIndexes"), "VectorIndexes");
        if (MAX_PROJECTED_ATTRIBUTES < projectedAttributes) {
            throw invalidParameter("Number of projected attributes in all indexes exceeds limit of "
                    + MAX_PROJECTED_ATTRIBUTES + ", number of projected attributes:" + projectedAttributes);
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

    private static int requireValidProjection(JsonNode projection) {
        String type = JsonNodes.asText(projection.path("ProjectionType"), null);
        boolean attributesGiven = projection.hasNonNull("NonKeyAttributes");
        if (type == null) {
            throw invalidParameter("Unknown ProjectionType: null");
        }
        if ("INCLUDE".equals(type) != attributesGiven) {
            throw invalidParameter("ProjectionType is " + type + ", but NonKeyAttributes is "
                    + (attributesGiven ? "" : "not ") + "specified");
        }
        Set<String> names = new HashSet<>();
        for (JsonNode attribute : projection.path("NonKeyAttributes")) {
            if (attribute.isNull()) {
                throw invalidParameter("One element in NonKeyAttributes is null");
            }
            if (!names.add(JsonNodes.asText(attribute))) {
                throw invalidParameter("Duplicate element in NonKeyAttributes: " + JsonNodes.asText(attribute));
            }
        }
        return names.size();
    }
}
