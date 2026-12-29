package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Action coverage and resource types from AWS Service Reference, with the keys the developer guide's example policies
 * give an action, the attributes a request names, read from the members pinned botocore types as attribute names and
 * the expressions AWS's emulator of DynamoDB checks the request's tokens against, and the member of a request the
 * emulator gives a key from, with how it addresses the partitions of a call, the keys of a part of a request and
 * whether a statement reads its whole source.
 */
final class DynamoDbConditionKeyMembers {

    // How a member holds attribute names: as itself (one name), the keys of a map, the members of a list or the values
    // of a map.
    static final String NAME = "name";
    static final String KEYS = "keys";
    static final String MEMBERS = "members";
    static final String VALUES = "values";

    // The grammars an expression the emulator checks a request's tokens against is parsed in.
    static final String CONDITION = "condition";
    static final String KEY_CONDITION = "keyCondition";
    static final String PROJECTION = "projection";
    static final String UPDATE = "update";

    private static final Set<String> FORMS = Set.of(NAME, KEYS, MEMBERS, VALUES);
    private static final Set<String> GRAMMARS = Set.of(CONDITION, KEY_CONDITION, PROJECTION, UPDATE);

    // How a kind of statement reads its whole source unless its filter pins the partition key of that source.
    private static final String UNPINNED = "unpinned";

    // The functions of AWS's emulator of DynamoDB giving a partition key's value its text, which partitionText reads.
    private static final Set<String> TEXTS = Set.of("clone", "canonical_number_text",
            "aws_smithy_types::base64::encode");

    private static final JsonNode TABLE = VendoredResources.read("aws/dynamodb-condition-keys.json",
            "DynamoDB IAM condition keys", input -> {
                JsonNode document = JacksonConfig.jsonMapper().readTree(input);
                if (!document.path("actions").isObject() || document.path("actions").isEmpty()
                        || !document.path("resourceTypes").isObject() || document.path("resourceTypes").isEmpty()
                        || !readAttributes(document.path("attributes"))
                        || !document.path("requestValues").isObject() || document.path("requestValues").isEmpty()
                        || !document.path("select").path("key").isString()
                        || !document.path("select").path("operations").isObject()
                        || document.path("select").path("operations").isEmpty()
                        || !document.path("leadingKeys").path("key").isString()
                        || !document.path("leadingKeys").path("actions").isObject()
                        || document.path("leadingKeys").path("actions").isEmpty()
                        || !readTexts(document.path("leadingKeys").path("texts"))
                        || !document.path("partitionKeyType").isString()
                        || !document.path("exampleKeys").isObject()
                        || !document.path("parts").isObject() || document.path("parts").isEmpty()
                        || !readScans(document.path("fullTableScan"))
                        || JsonNodes.asInt(document.path("attributesToGetMinimum"), 0) < 1) {
                    throw new IllegalStateException("Malformed DynamoDB IAM condition key table");
                }
                return document;
            });

    private DynamoDbConditionKeyMembers() {}

    private static boolean readTexts(JsonNode texts) {
        if (!texts.isObject() || texts.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, JsonNode> type : texts.properties()) {
            if (!TEXTS.contains(JsonNodes.asText(type.getValue()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether the attribute rules name the key, the member a request's tokens are resolved by, and for each action and
     * each part either a statement and its parameters, or paths each holding names in a form the reader reads, and
     * expressions each in a grammar it parses.
     */
    private static boolean readAttributes(JsonNode attributes) {
        if (!attributes.path("key").isString() || !attributes.path("tokens").isString()
                || !attributes.path("actions").isObject() || attributes.path("actions").isEmpty()
                || !attributes.path("parts").isObject()) {
            return false;
        }
        List<JsonNode> rules = new ArrayList<>();
        attributes.path("actions").forEach(rules::add);
        attributes.path("parts").forEach(part -> part.forEach(rules::add));
        for (JsonNode rule : rules) {
            if (rule.has("statement")) {
                if (!rule.path("statement").isString() || !rule.path("parameters").isString()) {
                    return false;
                }
                continue;
            }
            if (!rule.path("names").isArray() || !rule.path("expressions").isObject()) {
                return false;
            }
            for (JsonNode names : rule.path("names")) {
                if (!names.path("path").isString() || !FORMS.contains(JsonNodes.asText(names.path("form")))) {
                    return false;
                }
            }
            for (Map.Entry<String, JsonNode> grammar : rule.path("expressions").properties()) {
                if (!GRAMMARS.contains(grammar.getKey()) || !grammar.getValue().isArray()) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Whether each kind of statement the full table scan rules name never reads its whole source, or does unpinned. */
    private static boolean readScans(JsonNode scanning) {
        if (!scanning.path("key").isString() || !scanning.path("texts").path("true").isString()
                || !scanning.path("texts").path("false").isString() || !scanning.path("actions").isObject()) {
            return false;
        }
        for (JsonNode kinds : scanning.path("actions")) {
            for (JsonNode kind : kinds) {
                JsonNode scans = kind.path("scans");
                if (!scans.isBoolean() && !UNPINNED.equals(JsonNodes.asText(scans))) {
                    return false;
                }
            }
        }
        return true;
    }

    static int attributesToGetMinimum() {
        return JsonNodes.intValue(TABLE.path("attributesToGetMinimum"));
    }

    /** The key the attributes a request names are given as. */
    static String attributesKey() {
        return JsonNodes.asText(TABLE.path("attributes").path("key"));
    }

    /** The member beside each expression that resolves the expression's tokens to attribute names. */
    static String attributeTokens() {
        return JsonNodes.asText(TABLE.path("attributes").path("tokens"));
    }

    /**
     * How a request for the action names attributes: the paths holding names, each with its form, and the paths of its
     * expressions by grammar, or the members of its statement; missing for an action the key is not given for.
     */
    static JsonNode attributes(String action) {
        return TABLE.path("attributes").path("actions").path(action == null ? "" : action);
    }

    /** As {@link #attributes}, for a part of a request for {@code enclosing}, which AWS authorizes as {@code action}. */
    static JsonNode partAttributes(String enclosing, String action) {
        return TABLE.path("attributes").path("parts").path(enclosing).path(action == null ? "" : action);
    }

    /** What a path of the table, its steps separated by dots and {@code *} each element, reaches in {@code body}. */
    static List<JsonNode> reached(JsonNode body, String path) {
        List<JsonNode> values = new ArrayList<>();
        collectAll(body, List.<String[]>of(path.split("\\.")), 0, values);
        return values;
    }

    /** Whether the Service Reference, or one of the developer guide's example policies, gives the action the key. */
    static boolean supports(String action, String key) {
        for (String list : List.of("actions", "exampleKeys")) {
            for (JsonNode condition : TABLE.path(list).path(action == null ? "" : action)) {
                if (key.equals(JsonNodes.asText(condition))) {
                    return true;
                }
            }
        }
        return false;
    }

    static Set<String> actionsOn(String resourceType) {
        Set<String> actions = new HashSet<>();
        for (Map.Entry<String, JsonNode> action : TABLE.path("resourceTypes").properties()) {
            for (JsonNode type : action.getValue()) {
                if (resourceType.equals(JsonNodes.asText(type))) {
                    actions.add(action.getKey().substring(action.getKey().indexOf(':') + 1));
                }
            }
        }
        return actions;
    }

    /**
     * Each key the table reads from one member of the operation's request, by name: the member's value, or the default
     * the key takes where the request gives none; a key with neither is left out.
     */
    static Map<String, String> requestValues(String operation, JsonNode body) {
        Map<String, String> values = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> key : TABLE.path("requestValues").path(operation).properties()) {
            String value = memberValue(key.getValue(), body == null ? null : body.get(
                    JsonNodes.asText(key.getValue().path("member"))));
            if (value != null) {
                values.put(key.getKey(), value);
            }
        }
        return values;
    }

    /**
     * Each key the table gives a part of a request for {@code enclosing}, which AWS authorizes as {@code action}, by
     * name: the enclosing operation's name; a member's value, of the part or of the whole request, or the default the
     * key takes where it gives none; or the selection the part asks for. A key with none of them is left out.
     */
    static Map<String, String> partValues(String enclosing, String action, JsonNode part, JsonNode request) {
        Map<String, String> values = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> key : TABLE.path("parts").path(enclosing).path(action).path("keys")
                .properties()) {
            JsonNode rule = key.getValue();
            String value;
            if (rule.has("value")) {
                value = JsonNodes.asText(rule.path("value"));
            } else if (rule.has("rules")) {
                value = selected(rule.path("rules"), part);
            } else if (rule.has("member")) {
                value = memberValue(rule, part == null ? null : part.get(JsonNodes.asText(rule.path("member"))));
            } else {
                value = memberValue(rule, request == null ? null
                        : request.get(JsonNodes.asText(rule.path("requestMember"))));
            }
            if (value != null) {
                values.put(key.getKey(), value);
            }
        }
        return values;
    }

    /**
     * A part of a request for {@code enclosing}, which AWS authorizes as {@code action}, with the members botocore
     * models it with alone, as DynamoDB reads it; the part itself, left as it was, is not changed.
     */
    static JsonNode partMembers(String enclosing, String action, JsonNode part) {
        if (part == null || !part.isObject()) {
            return part;
        }
        Set<String> members = new HashSet<>();
        TABLE.path("parts").path(enclosing).path(action).path("members")
                .forEach(member -> members.add(JsonNodes.asText(member)));
        return ((ObjectNode) part.deepCopy()).retain(members);
    }

    private static String memberValue(JsonNode rule, JsonNode given) {
        if (given != null && given.isString()) {
            return JsonNodes.asText(given);
        }
        return rule.hasNonNull("default") ? JsonNodes.asText(rule.path("default")) : null;
    }

    /** The key whether a statement reads its whole source is given as. */
    static String fullTableScanKey() {
        return JsonNodes.asText(TABLE.path("fullTableScan").path("key"));
    }

    /**
     * How each kind of statement a request for the action performs decides whether it reads its whole source, by the
     * kind's name: never ({@code scans} false), or unless its filter pins the partition key of its source, the index's
     * own where it names one ({@code index}); empty for an action the key is not given for.
     */
    static JsonNode fullTableScan(String action) {
        return TABLE.path("fullTableScan").path("actions").path(action == null ? "" : action);
    }

    /** Whether a kind's rule reads its whole source only where its filter leaves the partition key unpinned. */
    static boolean scansUnpinned(JsonNode kind) {
        return UNPINNED.equals(JsonNodes.asText(kind.path("scans")));
    }

    /** The text whether a statement reads its whole source is given as. */
    static String fullTableScanText(boolean scans) {
        return JsonNodes.asText(TABLE.path("fullTableScan").path("texts").path(Boolean.toString(scans)));
    }

    /** The key the selection a read asks for is given as. */
    static String selectKey() {
        return JsonNodes.asText(TABLE.path("select").path("key"));
    }

    /**
     * The selection a request of the operation asks for, by the table's rules in order: the value of the first rule
     * whose members the request gives, a member's own value for a rule naming none, or that of the last rule, which
     * names no members; null for an operation the table chooses no selection of.
     */
    static String select(String operation, JsonNode body) {
        return selected(TABLE.path("select").path("operations").path(operation), body);
    }

    private static String selected(JsonNode rules, JsonNode body) {
        for (JsonNode rule : rules) {
            if (!rule.has("members")) {
                return JsonNodes.asText(rule.path("value"));
            }
            for (JsonNode path : rule.path("members")) {
                List<JsonNode> given = new ArrayList<>();
                collect(body, JsonNodes.asText(path).split("\\."), 0, given);
                for (JsonNode value : given) {
                    if (value.isString() && !JsonNodes.asText(value).isBlank()
                            || (value.isArray() || value.isObject()) && !value.isEmpty()) {
                        return rule.has("value") ? JsonNodes.asText(rule.path("value")) : JsonNodes.asText(value);
                    }
                }
            }
        }
        return null;
    }

    /** The key the partitions a call addresses are given as. */
    static String leadingKeysKey() {
        return JsonNodes.asText(TABLE.path("leadingKeys").path("key"));
    }

    /**
     * How a request for the action, or the part of one authorized for it, addresses the partitions: the paths of the
     * maps whose partition attribute it names ({@code maps}), the members of a key condition ({@code keyCondition}),
     * or the members of a statement with what each kind of statement addresses ({@code statement}); missing for an
     * action addressing none of its own.
     */
    static String partitionKeyType() {
        return JsonNodes.asText(TABLE.path("partitionKeyType"));
    }

    static JsonNode addressing(String action) {
        return TABLE.path("leadingKeys").path("actions").path(action == null ? "" : action);
    }

    /** The maps the paths of an addressing rule reach in {@code body}, in the order the request gives them. */
    static List<JsonNode> addressedMaps(JsonNode rule, JsonNode body) {
        List<String[]> paths = new ArrayList<>();
        rule.path("maps").forEach(path -> paths.add(JsonNodes.asText(path).split("\\.")));
        List<JsonNode> maps = new ArrayList<>();
        collectAll(body, paths, 0, maps);
        return maps;
    }

    /** What {@code paths}, read together from {@code position} on, reach in {@code node}, each element once. */
    private static void collectAll(JsonNode node, List<String[]> paths, int position, List<JsonNode> values) {
        if (node == null || node.isNull()) {
            return;
        }
        Map<String, List<String[]>> byStep = new LinkedHashMap<>();
        for (String[] steps : paths) {
            if (position == steps.length) {
                values.add(node);
            } else {
                byStep.computeIfAbsent(steps[position], ignored -> new ArrayList<>()).add(steps);
            }
        }
        List<String[]> elements = byStep.remove("*");
        if (elements != null) {
            node.forEach(child -> collectAll(child, elements, position + 1, values));
        }
        byStep.forEach((step, rest) -> collectAll(node.get(step), rest, position + 1, values));
    }

    /**
     * The text a partition key's value is given as, by the function the table names for its type: the value itself
     * ({@code clone}), a number in the canonical form the store holds it in (plain decimal, no exponent, no sign on
     * zero), or the standard base64 of a binary's bytes; null for a value of another type, or one no value of its type,
     * as a number outside the precision and range the store can hold.
     */
    static String partitionText(JsonNode value) {
        if (value == null || !value.isObject()) {
            return null;
        }
        for (Map.Entry<String, JsonNode> type : TABLE.path("leadingKeys").path("texts").properties()) {
            JsonNode given = value.get(type.getKey());
            if (given != null && given.isString()) {
                return text(JsonNodes.asText(type.getValue()), JsonNodes.asText(given));
            }
        }
        return null;
    }

    private static String text(String function, String given) {
        try {
            return switch (function) {
                case "clone" -> given;
                case "canonical_number_text" -> DynamoDbNumberUtils.validateAndNormalize(given);
                default -> Base64.getEncoder().encodeToString(Base64.getDecoder().decode(given));
            };
        } catch (IllegalArgumentException | AwsException expected) {
            // No value of its type: DynamoDB refuses the request, and no partition is given for it.
            return null;
        }
    }

    private static void collect(JsonNode node, String[] steps, int position, List<JsonNode> values) {
        if (node == null || node.isNull()) {
            return;
        }
        if (position == steps.length) {
            values.add(node);
        } else if ("*".equals(steps[position])) {
            node.forEach(child -> collect(child, steps, position + 1, values));
        } else {
            collect(node.get(steps[position]), steps, position + 1, values);
        }
    }
}
