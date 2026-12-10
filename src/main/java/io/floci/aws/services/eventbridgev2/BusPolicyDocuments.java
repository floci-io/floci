package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.StoredPolicyForm;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

final class BusPolicyDocuments {
    private static final String EMPTY = "PolicyDocument must not be the empty policy \"{}\". "
            + "Use DeleteResourcePolicy to remove the resource policy.";
    private static final String INVALID = "The resource policy is invalid";
    private static final String ALLOW_WITH_NOT_PRINCIPAL = "Allow with NotPrincipal is not allowed.";
    private static final Set<String> TOP_LEVEL = Set.of("Version", "Id", "Statement");
    private static final Set<String> STATEMENT_KEYS = Set.of("Sid", "Effect", "Principal", "NotPrincipal", "Action",
            "NotAction", "Resource", "NotResource", "Condition");
    private static final Map<String, String> NEGATED = Map.of("Principal", "NotPrincipal", "Action", "NotAction",
            "Resource", "NotResource");
    private static final Set<String> VERSIONS = Set.of("2012-10-17", "2008-10-17");

    private BusPolicyDocuments() {
    }

    static String keep(ObjectMapper mapper, String document, String partition) {
        JsonNode root = read(mapper, document);
        if (!root.isObject()) {
            throw invalid();
        }
        if (root.isEmpty()) {
            throw EventBridgeV2Service.invalidInput(EMPTY);
        }
        for (String key : root.propertyNames()) {
            if (!TOP_LEVEL.contains(key)) {
                throw invalid();
            }
        }
        JsonNode version = root.get("Version");
        if (version != null && !(version.isString() && VERSIONS.contains(version.stringValue()))) {
            throw invalid();
        }
        JsonNode statements = root.get("Statement");
        if (statements == null) {
            throw invalid();
        }
        List<ObjectNode> keptStatements = new ArrayList<>();
        if (statements.isObject()) {
            keptStatements.add(statement(mapper, statements, partition));
        } else if (statements.isArray() && !statements.isEmpty()) {
            for (JsonNode statement : statements) {
                keptStatements.add(statement(mapper, statement, partition));
            }
        } else {
            throw invalid();
        }
        for (ObjectNode statement : keptStatements) {
            requireFields(statement);
        }
        return StoredPolicyForm.compact(mapper, StoredPolicyForm.document(mapper, version, root.get("Id"),
                keptStatements));
    }

    private static JsonNode read(ObjectMapper mapper, String document) {
        ObjectReader reader = StoredPolicyForm.readerKeepingDecimalScale(mapper)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
        try {
            return reader.readTree(document);
        } catch (JacksonException e) {
            throw invalid();
        }
    }

    private static ObjectNode statement(ObjectMapper mapper, JsonNode statement, String partition) {
        if (!statement.isObject()) {
            throw invalid();
        }
        for (String key : statement.propertyNames()) {
            if (!STATEMENT_KEYS.contains(key)) {
                throw invalid();
            }
        }
        for (Map.Entry<String, String> pair : NEGATED.entrySet()) {
            if (statement.has(pair.getKey()) && statement.has(pair.getValue())) {
                throw invalid();
            }
        }
        if (!statement.has("Effect") || !statement.has("Principal") && !statement.has("NotPrincipal")) {
            throw invalid();
        }
        return StoredPolicyForm.statement(mapper, statement, (key, value) -> switch (key) {
            case "Sid" -> {
                if (!value.isString()) {
                    throw invalid();
                }
                yield value;
            }
            case "Effect" -> StringNode.valueOf(StoredPolicyForm.effect(value, BusPolicyDocuments::invalid));
            case "Principal", "NotPrincipal" -> principal(mapper, value, partition);
            case "Action", "NotAction", "Resource", "NotResource" -> strings(mapper, value);
            default -> condition(mapper, value);
        });
    }

    private static void requireFields(JsonNode statement) {
        if (!statement.has("Action") && !statement.has("NotAction")) {
            throw EventBridgeV2Service.invalidInput("Missing required field Action");
        }
        if (!statement.has("Resource") && !statement.has("NotResource")) {
            throw EventBridgeV2Service.invalidInput("Missing required field Resource");
        }
        if ("Allow".equals(statement.path("Effect").stringValue(null)) && statement.has("NotPrincipal")) {
            throw EventBridgeV2Service.invalidInput(ALLOW_WITH_NOT_PRINCIPAL);
        }
    }

    private static JsonNode principal(ObjectMapper mapper, JsonNode value, String partition) {
        if (value.isString()) {
            if (!"*".equals(value.stringValue())) {
                throw invalid();
            }
            return value;
        }
        if (!value.isObject() || value.isEmpty()) {
            throw invalid();
        }
        Map<String, JsonNode> sorted = new TreeMap<>();
        for (Map.Entry<String, JsonNode> type : value.properties()) {
            sorted.put(type.getKey(), principalValues(mapper, type.getKey(), type.getValue(), partition));
        }
        ObjectNode kept = mapper.createObjectNode();
        sorted.forEach(kept::set);
        return kept;
    }

    private static JsonNode principalValues(ObjectMapper mapper, String type, JsonNode value, String partition) {
        List<String> values = new ArrayList<>();
        if (value.isString()) {
            values.add(value.stringValue());
        } else if (value.isArray() && !value.isEmpty()) {
            for (JsonNode element : value) {
                if (!element.isString()) {
                    throw invalid();
                }
                values.add(element.stringValue());
            }
        } else {
            throw invalid();
        }
        List<String> distinct = values.stream()
                .map(text -> type.equals("AWS") ? StoredPolicyForm.accountAsRoot(partition, text) : text)
                .distinct()
                .sorted()
                .toList();
        return StoredPolicyForm.oneOrMany(mapper, distinct);
    }

    private static JsonNode strings(ObjectMapper mapper, JsonNode value) {
        if (value.isString()) {
            return value;
        }
        if (!value.isArray() || value.isEmpty()) {
            throw invalid();
        }
        List<String> values = new ArrayList<>();
        for (JsonNode element : value) {
            if (!element.isString()) {
                throw invalid();
            }
            values.add(element.stringValue());
        }
        return StoredPolicyForm.oneOrMany(mapper, values);
    }

    private static JsonNode condition(ObjectMapper mapper, JsonNode value) {
        if (!value.isObject()) {
            throw invalid();
        }
        Map<String, JsonNode> operators = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> operator : value.properties()) {
            if (!IamPolicyEvaluator.isKnownConditionOperator(operator.getKey()) || !operator.getValue().isObject()) {
                throw invalid();
            }
            ObjectNode keys = mapper.createObjectNode();
            for (Map.Entry<String, JsonNode> key : operator.getValue().properties()) {
                keys.set(key.getKey(), conditionValues(mapper, key.getValue()));
            }
            operators.put(operator.getKey(), keys);
        }
        return StoredPolicyForm.inHashMapOrder(mapper, operators);
    }

    private static JsonNode conditionValues(ObjectMapper mapper, JsonNode value) {
        if (value.isArray()) {
            if (value.isEmpty()) {
                throw invalid();
            }
            List<String> values = new ArrayList<>();
            for (JsonNode element : value) {
                values.add(scalarText(element));
            }
            return StoredPolicyForm.oneOrMany(mapper, values);
        }
        return JsonNodeFactory.instance.stringNode(scalarText(value));
    }

    private static String scalarText(JsonNode value) {
        if (value.isString()) {
            return value.stringValue();
        }
        if (value.isBoolean()) {
            return String.valueOf(value.booleanValue());
        }
        if (value.isFloatingPointNumber()) {
            return value.decimalValue().toString();
        }
        if (value.isNumber()) {
            return value.numberValue().toString();
        }
        throw invalid();
    }

    private static AwsException invalid() {
        return EventBridgeV2Service.invalidInput(INVALID);
    }
}
