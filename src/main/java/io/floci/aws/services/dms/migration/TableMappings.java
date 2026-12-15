package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The selection rules of a replication task's {@code TableMappings}, as the DMS User Guide defines them: a table is
 * migrated when an {@code include} or {@code explicit} rule names it and no {@code exclude} rule does. Names compare
 * case-sensitively. In {@code include} and {@code exclude} rules {@code %} matches any run of characters and
 * {@code _} any single character; an {@code explicit} rule names exactly one table, without wildcards.
 *
 * <p>Rules of other types ({@code transformation}, {@code table-settings} and the rest) are kept as sent for the
 * workers that apply them.
 */
public final class TableMappings {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final Set<String> SELECTION_ACTIONS = Set.of("include", "exclude", "explicit");
    private static final Set<String> TABLE_TYPES = Set.of("table", "view", "all");

    /** One selection rule. {@code loadOrder} is 0 when the rule gives none. */
    public record SelectionRule(String ruleName, String action, String schemaName, String tableName,
                                String tableType, int loadOrder, JsonNode filters, Pattern schemaPattern,
                                Pattern tablePattern) {

        SelectionRule(String ruleName, String action, String schemaName, String tableName, String tableType,
                      int loadOrder, JsonNode filters) {
            this(ruleName, action, schemaName, tableName, tableType, loadOrder, filters,
                    wildcard(schemaName), wildcard(tableName));
        }

        boolean matches(String schema, String table, boolean view) {
            boolean typeMatches = switch (tableType) {
                case "all" -> true;
                case "view" -> view;
                default -> !view;
            };
            if (!typeMatches) {
                return false;
            }
            if ("explicit".equals(action)) {
                return schemaName.equals(schema) && tableName.equals(table);
            }
            return schemaPattern.matcher(schema).matches() && tablePattern.matcher(table).matches();
        }
    }

    private final List<SelectionRule> selectionRules;
    private final List<JsonNode> otherRules;

    private TableMappings(List<SelectionRule> selectionRules, List<JsonNode> otherRules) {
        this.selectionRules = List.copyOf(selectionRules);
        this.otherRules = List.copyOf(otherRules);
    }

    /**
     * Reads a {@code TableMappings} document.
     *
     * @throws IllegalArgumentException naming what is wrong, for a document a task cannot run with
     */
    public static TableMappings parse(String document) {
        JsonNode root;
        try {
            root = JSON.readTree(document == null ? "" : document);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Table mappings are not valid JSON.", e);
        }
        JsonNode rules = root == null ? null : root.get("rules");
        if (rules == null || !rules.isArray()) {
            throw new IllegalArgumentException("Table mappings must have a \"rules\" array.");
        }
        List<SelectionRule> selections = new ArrayList<>();
        List<JsonNode> others = new ArrayList<>();
        for (JsonNode rule : rules) {
            if (!rule.isObject()) {
                throw new IllegalArgumentException("Each table mapping rule must be an object.");
            }
            String ruleType = requiredText(rule, "rule-type", ruleLabel(rule));
            if ("selection".equals(ruleType)) {
                selections.add(selectionRule(rule));
            } else {
                others.add(rule.deepCopy());
            }
        }
        if (selections.isEmpty()) {
            throw new IllegalArgumentException("Table mappings must define at least one selection rule.");
        }
        return new TableMappings(selections, others);
    }

    /** Whether the task migrates {@code schema.table}; {@code view} says whether the source object is a view. */
    public boolean selects(String schema, String table, boolean view) {
        boolean included = false;
        for (SelectionRule rule : selectionRules) {
            if (!rule.matches(schema, table, view)) {
                continue;
            }
            if ("exclude".equals(rule.action())) {
                return false;
            }
            included = true;
        }
        return included;
    }

    /**
     * The load order of a selected table: the highest {@code load-order} among the rules that include it, so tables
     * with higher values load first.
     */
    public int loadOrder(String schema, String table, boolean view) {
        OptionalInt order = selectionRules.stream()
                .filter(rule -> !"exclude".equals(rule.action()) && rule.matches(schema, table, view))
                .mapToInt(SelectionRule::loadOrder)
                .max();
        return order.orElse(0);
    }

    public List<SelectionRule> selectionRules() {
        return selectionRules;
    }

    /** The rules that are not selection rules, as sent. */
    public List<JsonNode> otherRules() {
        return otherRules;
    }

    private static SelectionRule selectionRule(JsonNode rule) {
        String label = ruleLabel(rule);
        String action = requiredText(rule, "rule-action", label);
        if (!SELECTION_ACTIONS.contains(action)) {
            throw new IllegalArgumentException("Selection rule " + label + " has rule-action \"" + action
                    + "\"; it must be include, exclude or explicit.");
        }
        JsonNode locator = rule.get("object-locator");
        if (locator == null || !locator.isObject()) {
            throw new IllegalArgumentException("Selection rule " + label + " must have an object-locator.");
        }
        String schema = requiredText(locator, "schema-name", label);
        String table = requiredText(locator, "table-name", label);
        if ("explicit".equals(action) && (hasWildcard(schema) || hasWildcard(table))) {
            throw new IllegalArgumentException("Selection rule " + label
                    + " is explicit, so its schema-name and table-name cannot contain wildcards.");
        }
        String tableType = optionalText(locator, "table-type", label);
        String type = tableType == null ? "table" : tableType.toLowerCase(Locale.ROOT);
        if (!TABLE_TYPES.contains(type)) {
            throw new IllegalArgumentException("Selection rule " + label + " has table-type \"" + tableType
                    + "\"; it must be table, view or all.");
        }
        return new SelectionRule(label, action, schema, table, type, loadOrder(rule, label), rule.get("filters"));
    }

    private static int loadOrder(JsonNode rule, String label) {
        JsonNode node = rule.get("load-order");
        if (node == null || node.isNull()) {
            return 0;
        }
        long value;
        if (node.isIntegralNumber()) {
            value = node.longValue();
        } else if (node.isString() && node.stringValue("").matches("\\d{1,10}")) {
            value = Long.parseLong(node.stringValue(""));
        } else {
            throw new IllegalArgumentException("Selection rule " + label + " has a load-order that is not a number.");
        }
        if (value < 0 || value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Selection rule " + label
                    + " has a load-order outside 0 to " + Integer.MAX_VALUE + ".");
        }
        return (int) value;
    }

    private static String ruleLabel(JsonNode rule) {
        String name = JsonNodes.asText(rule.path("rule-name"), null);
        if (name != null && !name.isBlank()) {
            return "\"" + name + "\"";
        }
        String id = JsonNodes.asText(rule.path("rule-id"), null);
        return id == null ? "without a rule-name" : "\"" + id + "\"";
    }

    private static String requiredText(JsonNode node, String member, String label) {
        String value = optionalText(node, member, label);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("Rule " + label + " must have a " + member + ".");
        }
        return value;
    }

    private static String optionalText(JsonNode node, String member, String label) {
        JsonNode value = node.get(member);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw new IllegalArgumentException("Rule " + label + " has a " + member + " that is not a string.");
        }
        return value.stringValue(null);
    }

    /**
     * An explicit rule names one table exactly, so {@code _} in it is the character itself, as in
     * {@code order_items}; only {@code %} cannot appear.
     */
    private static boolean hasWildcard(String name) {
        return name.indexOf('%') >= 0;
    }

    private static Pattern wildcard(String pattern) {
        StringBuilder regex = new StringBuilder();
        StringBuilder literal = new StringBuilder();
        for (char c : pattern.toCharArray()) {
            if (c == '%' || c == '_') {
                if (!literal.isEmpty()) {
                    regex.append(Pattern.quote(literal.toString()));
                    literal.setLength(0);
                }
                regex.append(c == '%' ? ".*" : ".");
            } else {
                literal.append(c);
            }
        }
        if (!literal.isEmpty()) {
            regex.append(Pattern.quote(literal.toString()));
        }
        return Pattern.compile(regex.toString(), Pattern.DOTALL);
    }
}
