package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.iam.StoredPolicyForm;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

final class DynamoDbResourcePolicies {

    static final int MAX_POLICY_BYTES = 20480;

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    record Target(String tableName, String streamLabel) {}

    private DynamoDbResourcePolicies() {}

    static void requireConstraints(String expectedRevisionId, String resourceArn) {
        throwIfAny(violations(expectedRevisionId, resourceArn));
    }

    static void requirePutConstraints(String expectedRevisionId, String resourceArn, String policy) {
        List<String> violations = violations(expectedRevisionId, resourceArn);
        if (policy == null) {
            violations.add(SmithyValidationErrors.notNull("policy"));
        }
        throwIfAny(violations);
    }

    private static List<String> violations(String expectedRevisionId, String resourceArn) {
        List<String> violations = new ArrayList<>();
        if (expectedRevisionId != null) {
            addIfPresent(violations,
                    SmithyValidationErrors.lengthOutOfRange("expectedRevisionId", expectedRevisionId, 1, 255));
        }
        if (resourceArn == null) {
            violations.add(SmithyValidationErrors.notNull("resourceArn"));
        } else {
            addIfPresent(violations, SmithyValidationErrors.lengthOutOfRange("resourceArn", resourceArn, 1, 1283));
        }
        return violations;
    }

    private static void throwIfAny(List<String> violations) {
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    private static void addIfPresent(List<String> violations, String violation) {
        if (violation != null) {
            violations.add(violation);
        }
    }

    static Target target(String arn, String region, String callerAccount) {
        requireArnFormat(arn);
        AwsArnUtils.Arn parsed = AwsArnUtils.parseOrThrow(arn, () -> invalidResourceArn(arn));
        String account = parsed.accountId();
        if (!"dynamodb".equals(parsed.service()) || !parsed.partition().equals(AwsRegions.partitionFor(region))
                || !parsed.region().equals(region) || account.isEmpty()) {
            throw invalidResourceArn(arn);
        }
        if (!account.equals(callerAccount)) {
            throw DynamoDbTableNames.notResourceOwner();
        }
        String resource = parsed.resource();
        if (!resource.startsWith("table/")) {
            throw DynamoDbService.invalidParameter("Provided Arn is not a DynamoDB resource arn: " + arn);
        }
        String[] parts = resource.substring("table/".length()).split("/", -1);
        boolean table = parts.length == 1 && !parts[0].isEmpty();
        boolean index = parts.length == 3 && "index".equals(parts[1]) && !parts[2].isEmpty();
        boolean stream = parts.length == 3 && "stream".equals(parts[1]) && !parts[2].isEmpty();
        if (index) {
            throw DynamoDbService.invalidParameter("Invalid resource arn provided, only table or stream is accepted. "
                    + "Provided resource arn: " + arn);
        }
        if (!table && !stream) {
            throw DynamoDbService.invalidParameter("Provided Arn is not a DynamoDB resource arn: " + arn);
        }
        String streamLabel = stream ? parts[2] : null;
        String name = parts[0];
        if (name.length() < 3 || 255 < name.length() || !DynamoDbTableNames.TABLE_NAME_CHARS.matcher(name).matches()) {
            throw invalid("Invalid TableArn: Invalid TableName provided: " + name);
        }
        return new Target(name, streamLabel);
    }

    private static AwsException invalidResourceArn(String arn) {
        return DynamoDbService.invalidParameter("Invalid resource Arn: " + arn);
    }

    /** DynamoDB's own ARN reader names the first separator or segment it misses. */
    private static void requireArnFormat(String arn) {
        if (!AwsArnUtils.looksLikeArn(arn)) {
            throw DynamoDbService.invalidParameter("ARNs must start with 'arn:': " + arn);
        }
        int partitionEnd = arn.indexOf(':', 4);
        if (partitionEnd < 0) {
            throw DynamoDbService.invalidParameter("Second colon partition not found: " + arn);
        }
        if (partitionEnd == 4) {
            throw DynamoDbService.invalidParameter("Partition must be non-empty: " + arn);
        }
        int vendorEnd = arn.indexOf(':', partitionEnd + 1);
        if (vendorEnd < 0) {
            throw DynamoDbService.invalidParameter("Third colon vendor not found: " + arn);
        }
        if (vendorEnd == partitionEnd + 1) {
            throw DynamoDbService.invalidParameter("Vendor must be non-empty: " + arn);
        }
        int regionEnd = arn.indexOf(':', vendorEnd + 1);
        if (regionEnd < 0) {
            throw DynamoDbService.invalidParameter("Fourth colon (region/namespace delimiter) not found: " + arn);
        }
        int accountEnd = arn.indexOf(':', regionEnd + 1);
        if (accountEnd < 0) {
            throw DynamoDbService.invalidParameter("Fifth colon (namespace/relative-id delimiter) not found: " + arn);
        }
        if (accountEnd == arn.length() - 1) {
            throw DynamoDbService.invalidParameter("The Relative Id must be non-empty: " + arn);
        }
    }

    static JsonNode requirePolicyDocument(String policy) {
        if (policy.getBytes(StandardCharsets.UTF_8).length > MAX_POLICY_BYTES) {
            throw DynamoDbService.invalidParameter("Maximum policy size of 20480 bytes exceeded");
        }
        JsonNode tree = parseDocument(policy);
        if (tree == null) {
            throw DynamoDbService.invalidParameter("Invalid policy document: This policy contains invalid Json");
        }
        if (tree.isNull()) {
            throw DynamoDbService.invalidParameter("Invalid policy document: This text appears not to be a policy");
        }
        return tree;
    }

    static JsonNode parseDocument(String policy) {
        try (JsonParser parser = JSON.createParser(policy)) {
            JsonToken first = parser.nextToken();
            if (first == JsonToken.VALUE_NULL) {
                return JSON.nullNode();
            }
            if (first != JsonToken.START_OBJECT) {
                return null;
            }
            return readValue(parser, first);
        } catch (JacksonException e) {
            return null;
        }
    }

    private static JsonNode readValue(JsonParser parser, JsonToken token) {
        return switch (token) {
            case START_OBJECT -> {
                ObjectNode object = JSON.createObjectNode();
                while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                    String name = parser.currentName();
                    object.set(name, readValue(parser, parser.nextToken()));
                }
                yield object;
            }
            case START_ARRAY -> {
                ArrayNode array = JSON.createArrayNode();
                JsonToken next;
                while ((next = parser.nextToken()) != JsonToken.END_ARRAY) {
                    array.add(readValue(parser, next));
                }
                yield array;
            }
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> StringNode.valueOf(parser.getString());
            case VALUE_STRING -> StringNode.valueOf(parser.getString());
            case VALUE_TRUE -> JSON.booleanNode(true);
            case VALUE_FALSE -> JSON.booleanNode(false);
            case VALUE_NULL -> JSON.nullNode();
            default -> throw new IllegalStateException("Unexpected token " + token);
        };
    }

    static ObjectNode kept(ObjectMapper mapper, JsonNode document, String partition) {
        JsonNode statements = document.get("Statement");
        List<JsonNode> list = new ArrayList<>();
        if (statements != null) {
            if (statements.isArray()) {
                statements.forEach(list::add);
            } else {
                list.add(statements);
            }
        }
        List<JsonNode> keptStatements = new ArrayList<>();
        for (JsonNode statement : list) {
            keptStatements.add(statement.isObject()
                    ? StoredPolicyForm.statement(mapper, statement,
                            (name, value) -> keptElement(mapper, name, value, partition))
                    : statement);
        }
        return StoredPolicyForm.document(mapper, document.get("Version"), document.get("Id"), keptStatements);
    }

    private static JsonNode keptElement(ObjectMapper mapper, String name, JsonNode value, String partition) {
        return switch (name) {
            case "Sid", "Effect" -> value;
            case "Principal", "NotPrincipal" -> keptPrincipal(mapper, value, partition);
            case "Condition" -> keptCondition(mapper, value);
            default -> values(mapper, value);
        };
    }

    private static JsonNode keptPrincipal(ObjectMapper mapper, JsonNode principal, String partition) {
        if (!principal.isObject()) {
            return principal;
        }
        ObjectNode kept = mapper.createObjectNode();
        for (Map.Entry<String, JsonNode> type : principal.properties()) {
            List<String> texts = scalarTexts(type.getValue());
            if (texts == null) {
                kept.set(type.getKey(), type.getValue());
                continue;
            }
            LinkedHashSet<String> unique = new LinkedHashSet<>();
            for (String text : texts) {
                unique.add("AWS".equals(type.getKey()) ? StoredPolicyForm.accountAsRoot(partition, text) : text);
            }
            kept.set(type.getKey(), StoredPolicyForm.oneOrMany(mapper, new ArrayList<>(unique)));
        }
        return kept;
    }

    private static JsonNode keptCondition(ObjectMapper mapper, JsonNode condition) {
        if (!condition.isObject()) {
            return condition;
        }
        Map<String, JsonNode> operators = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> operator : condition.properties()) {
            if (operator.getValue().isObject()) {
                ObjectNode keys = mapper.createObjectNode();
                for (Map.Entry<String, JsonNode> key : operator.getValue().properties()) {
                    keys.set(key.getKey(), values(mapper, key.getValue()));
                }
                operators.put(operator.getKey(), keys);
            } else {
                operators.put(operator.getKey(), operator.getValue());
            }
        }
        return StoredPolicyForm.inHashMapOrder(mapper, operators);
    }

    private static JsonNode values(ObjectMapper mapper, JsonNode node) {
        List<String> texts = scalarTexts(node);
        if (texts == null) {
            return node;
        }
        return node.isArray() ? StoredPolicyForm.oneOrMany(mapper, texts) : StringNode.valueOf(texts.getFirst());
    }

    private static List<String> scalarTexts(JsonNode node) {
        if (node.isArray()) {
            List<String> texts = new ArrayList<>();
            for (JsonNode element : node) {
                if (!isScalar(element)) {
                    return null;
                }
                texts.add(JsonNodes.asText(element));
            }
            return texts;
        }
        return isScalar(node) ? List.of(JsonNodes.asText(node)) : null;
    }

    private static boolean isScalar(JsonNode node) {
        return node.isString() || node.isBoolean() || node.isNumber();
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
