package io.floci.aws.services.lambdaweb;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.StoredPolicyForm;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A resource policy as Lambda writes it back (measured, us-east-1). PutResourcePolicy answers and keeps the
 * document in its own compact form: the elements in a fixed order, a missing Version as {@code 2008-10-17}, a
 * statement object as a list of one, a principal's types in name order, the effect capitalized, a list of one value
 * written as the value, condition values as text with numbers as written, an operator without keys left out, and the
 * operators in the order a {@link HashMap} filled in name order holds them. GetResourcePolicy also names an account id by its root ARN and
 * drops repeated principals. AWS orders the keys of a condition, and in GetResourcePolicy the principals, at random
 * on every call, so the keys stay as written and the principals as PutResourcePolicy writes them.
 */
final class LambdaWebPolicyText {

    private LambdaWebPolicyText() {
    }

    /** The policy as PutResourcePolicy answers and keeps it. {@code policy} has passed the policy checks. */
    static String kept(ObjectMapper mapper, String policy) {
        JsonNode document = parse(StoredPolicyForm.readerKeepingDecimalScale(mapper), policy);
        JsonNode statements = document.get("Statement");
        List<ObjectNode> keptStatements = new ArrayList<>();
        for (JsonNode statement : statements.isArray() ? statements : List.of(statements)) {
            keptStatements.add(statement(mapper, statement));
        }
        return StoredPolicyForm.compact(mapper, StoredPolicyForm.document(mapper, document.get("Version"),
                document.get("Id"), keptStatements));
    }

    /** The kept policy as GetResourcePolicy answers it. */
    static String read(ObjectMapper mapper, String kept, String partition) {
        JsonNode document = parse(mapper.reader(), kept);
        for (JsonNode statement : document.path("Statement")) {
            for (String member : List.of("Principal", "NotPrincipal")) {
                if (!(statement.get(member) instanceof ObjectNode principal)) {
                    continue;
                }
                Iterator<Map.Entry<String, JsonNode>> types = principal.properties().iterator();
                while (types.hasNext()) {
                    Map.Entry<String, JsonNode> type = types.next();
                    LinkedHashSet<String> distinct = new LinkedHashSet<>();
                    for (String value : texts(type.getValue())) {
                        distinct.add("AWS".equals(type.getKey()) ? StoredPolicyForm.accountAsRoot(partition, value) : value);
                    }
                    type.setValue(StoredPolicyForm.oneOrMany(mapper, List.copyOf(distinct)));
                }
            }
        }
        return StoredPolicyForm.compact(mapper, document);
    }

    private static ObjectNode statement(ObjectMapper mapper, JsonNode statement) {
        return StoredPolicyForm.statement(mapper, statement, (key, value) -> switch (key) {
            case "Effect" -> StringNode.valueOf(StoredPolicyForm.effect(value,
                    () -> new IllegalStateException("A checked policy has an Allow or Deny effect")));
            case "Principal", "NotPrincipal" -> principal(mapper, value);
            case "Condition" -> condition(mapper, value);
            default -> values(mapper, value);
        });
    }

    private static JsonNode principal(ObjectMapper mapper, JsonNode principal) {
        if (!principal.isObject()) {
            return principal;
        }
        Map<String, JsonNode> byType = new TreeMap<>();
        principal.properties().forEach(type -> {
            if (StoredPolicyForm.principalTypes().contains(type.getKey())) {
                byType.put(type.getKey(), values(mapper, type.getValue()));
            }
        });
        ObjectNode kept = mapper.createObjectNode();
        byType.forEach(kept::set);
        return kept;
    }

    private static JsonNode condition(ObjectMapper mapper, JsonNode condition) {
        if (!condition.isObject()) {
            return condition;
        }
        Map<String, JsonNode> byName = new TreeMap<>();
        condition.properties().iterator().forEachRemaining(operator -> byName.put(operator.getKey(), operator.getValue()));
        Map<String, ObjectNode> operators = new TreeMap<>();
        byName.forEach((operator, keyValues) -> {
            if (keyValues.isObject() && !keyValues.isEmpty()) {
                ObjectNode keys = mapper.createObjectNode();
                keyValues.properties().iterator().forEachRemaining(key -> keys.set(key.getKey(), values(mapper, key.getValue())));
                operators.put(operator, keys);
            }
        });
        return StoredPolicyForm.inHashMapOrder(mapper, operators);
    }

    /** A value or a list of values, kept as text, the list of one written as its value. */
    private static JsonNode values(ObjectMapper mapper, JsonNode node) {
        return node.isNull() ? node : StoredPolicyForm.oneOrMany(mapper, texts(node));
    }

    private static List<String> texts(JsonNode node) {
        List<String> values = new ArrayList<>();
        for (JsonNode item : node.isArray() ? node : List.of(node)) {
            values.add(JsonNodes.asText(item));
        }
        return values;
    }

    private static JsonNode parse(ObjectReader reader, String policy) {
        try {
            return reader.readTree(policy);
        } catch (JacksonException e) {
            throw new IllegalStateException("A checked policy is JSON", e);
        }
    }
}
