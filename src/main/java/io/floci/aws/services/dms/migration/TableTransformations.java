package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dms.migration.DmsDataType.Name;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * The transformation rules of a replication task's {@code TableMappings}, as the DMS User Guide defines them, and
 * what they make of a source table on the target: its schema, table and column names, which columns it keeps, the
 * columns it adds and the column types it changes.
 *
 * <p>An {@code object-locator} names source objects, case-sensitively, with {@code %} matching any run of
 * characters; the guide gives no other wildcard. When several rules change the same thing, the rule with the higher
 * {@code rule-id} wins, as the guide says for schemas and tables and for columns on engine 3.6.1 and later. A column
 * can still take one rule that renames it and another that changes its type, and {@code remove-column},
 * {@code include-column} and {@code add-column} apply alongside the others.
 *
 * <p>Rules for Oracle tablespaces, {@code define-primary-key}, {@code add-before-image-columns} and the data-masking
 * actions are checked for their shape and kept in {@link #ignoredRules()}: they change nothing a full load into a
 * target without those features writes.
 */
public final class TableTransformations {

    /**
     * A column of a table on the target.
     *
     * @param sourceName         the source column it is read from, or {@code null} for a column a rule adds
     * @param primaryKeyPosition the column's 1-based place in the primary key, or 0 when it is not part of it
     * @param expression         the {@code expression} of an added column, or {@code null}
     */
    public record TargetColumn(String sourceName, String name, DmsDataType type, boolean nullable,
                               int primaryKeyPosition, String expression) {

        /** A source column as it is before any rule. */
        public static TargetColumn of(String name, DmsDataType type, boolean nullable, int primaryKeyPosition) {
            return new TargetColumn(name, name, type, nullable, primaryKeyPosition, null);
        }
    }

    /** A table as the target receives it, its columns in order: the source's kept columns, then added ones. */
    public record TargetTable(String schema, String table, List<TargetColumn> columns) {
    }

    /** One transformation rule. {@code value} and {@code oldValue} are {@code null} when the rule has none. */
    record Rule(long id, String label, String target, String action, String schemaName, String tableName,
                String columnName, String dataTypeName, String value, String oldValue, DmsDataType dataType,
                String expression) {

        boolean matchesSchema(String schema) {
            return wildcardMatches(schemaName, schema);
        }

        boolean matchesTable(String schema, String table) {
            return matchesSchema(schema) && wildcardMatches(tableName, table);
        }

        boolean matchesColumn(String schema, String table, TargetColumn column) {
            if (!matchesTable(schema, table) || !wildcardMatches(columnName, column.sourceName())) {
                return false;
            }
            return dataTypeName == null || dataTypeName.equalsIgnoreCase(column.type().name().name());
        }
    }

    static final Set<String> NAME_ACTIONS = Set.of("rename", "convert-lowercase", "convert-uppercase",
            "add-prefix", "remove-prefix", "replace-prefix", "add-suffix", "remove-suffix", "replace-suffix");
    private static final Set<String> COLUMN_ACTIONS = Set.of("remove-column", "include-column", "add-column",
            "change-data-type");
    private static final Set<String> IGNORED_ACTIONS = Set.of("define-primary-key", "add-before-image-columns",
            "data-masking-digits-mask", "data-masking-digits-randomize", "data-masking-hash-mask");
    private static final Set<String> TARGETS = Set.of("schema", "table", "column", "table-tablespace",
            "index-tablespace");
    private static final Set<String> TABLESPACE_TARGETS = Set.of("table-tablespace", "index-tablespace");
    private static final Set<String> DATA_TYPE_NAMES = Arrays.stream(Name.values())
            .map(Name::name)
            .collect(Collectors.toUnmodifiableSet());
    private static final Comparator<Rule> HIGHEST_ID_FIRST = Comparator.comparingLong(Rule::id).reversed();

    private final List<Rule> rules;
    private final List<JsonNode> ignoredRules;

    private TableTransformations(List<Rule> rules, List<JsonNode> ignoredRules) {
        this.rules = List.copyOf(rules);
        this.ignoredRules = List.copyOf(ignoredRules);
    }

    /** The transformation rules among the mappings' rules that are not selection rules. */
    public static TableTransformations from(TableMappings mappings) {
        return parse(mappings.otherRules());
    }

    /**
     * Reads the transformation rules among {@code rules}; rules of other types are passed over.
     *
     * @throws IllegalArgumentException naming what is wrong, for a rule a task cannot run with
     */
    public static TableTransformations parse(Collection<JsonNode> rules) {
        List<Rule> parsed = new ArrayList<>();
        List<JsonNode> ignored = new ArrayList<>();
        Set<Long> ids = new HashSet<>();
        for (JsonNode node : rules) {
            if (!"transformation".equals(JsonNodes.asText(node.path("rule-type"), null))) {
                continue;
            }
            Rule rule = rule(node);
            if (!ids.add(rule.id())) {
                throw new IllegalArgumentException("Transformation rule " + rule.label() + " has rule-id "
                        + rule.id() + ", which another rule already has.");
            }
            if (IGNORED_ACTIONS.contains(rule.action()) || TABLESPACE_TARGETS.contains(rule.target())) {
                ignored.add(node.deepCopy());
            } else {
                parsed.add(rule);
            }
        }
        parsed.sort(HIGHEST_ID_FIRST);
        return new TableTransformations(parsed, ignored);
    }

    /** The rules that are valid but change nothing a full load writes, as sent. */
    public List<JsonNode> ignoredRules() {
        return ignoredRules;
    }

    public boolean isEmpty() {
        return rules.isEmpty();
    }

    /**
     * What the rules make of the source table {@code schema.table} with {@code columns}, given as
     * {@link TargetColumn#of} builds them.
     *
     * @throws IllegalArgumentException when the rules give two columns of the table one name, or add a column
     *                                  under a name the table already has
     */
    public TargetTable apply(String schema, String table, List<TargetColumn> columns) {
        String targetSchema = rename(schema, "schema", rule -> rule.matchesSchema(schema));
        String targetTable = rename(table, "table", rule -> rule.matchesTable(schema, table));
        boolean includeOnly = rules.stream()
                .anyMatch(rule -> "include-column".equals(rule.action()) && rule.matchesTable(schema, table));

        List<TargetColumn> result = new ArrayList<>();
        Map<String, String> claimants = new HashMap<>();
        for (TargetColumn column : columns) {
            if (removed(schema, table, column, includeOnly)) {
                continue;
            }
            Optional<Rule> renaming = nameRule("column", rule -> rule.matchesColumn(schema, table, column));
            String name = renaming.map(rule -> renamed(column.name(), rule)).orElse(column.name());
            claim(claimants, schema, table, name, renaming
                    .map(rule -> "source column " + column.sourceName() + ", renamed by rule " + rule.label())
                    .orElse("source column " + column.sourceName()));
            DmsDataType type = first("change-data-type", rule -> rule.matchesColumn(schema, table, column))
                    .map(Rule::dataType)
                    .orElse(column.type());
            result.add(new TargetColumn(column.sourceName(), name, type, column.nullable(),
                    column.primaryKeyPosition(), column.expression()));
        }
        List<Rule> additions = rules.stream()
                .filter(rule -> "add-column".equals(rule.action()) && rule.matchesTable(schema, table))
                .sorted(Comparator.comparingLong(Rule::id))
                .toList();
        for (Rule rule : additions) {
            claim(claimants, schema, table, rule.value(), "the column rule " + rule.label() + " adds");
            result.add(new TargetColumn(null, rule.value(), rule.dataType(), true, 0, rule.expression()));
        }
        return new TargetTable(targetSchema, targetTable, List.copyOf(result));
    }

    /**
     * Refuses two source tables that load into one target table, which DMS does not support. Names are compared
     * ignoring case, as column names are, since Redshift folds identifiers to lower case.
     *
     * @throws IllegalArgumentException naming the target table two source tables share
     */
    public static void requireDistinctTargets(Collection<TargetTable> tables) {
        Set<List<String>> seen = new HashSet<>();
        for (TargetTable table : tables) {
            if (!seen.add(List.of(fold(table.schema()), fold(table.table())))) {
                throw new IllegalArgumentException("Two source tables map to the target table " + table.schema()
                        + "." + table.table() + "; DMS does not replicate two source tables into one table.");
            }
        }
    }

    private boolean removed(String schema, String table, TargetColumn column, boolean includeOnly) {
        boolean matchedRemove = rules.stream()
                .anyMatch(rule -> "remove-column".equals(rule.action()) && rule.matchesColumn(schema, table, column));
        if (matchedRemove) {
            return true;
        }
        return includeOnly && rules.stream()
                .noneMatch(rule -> "include-column".equals(rule.action())
                        && rule.matchesColumn(schema, table, column));
    }

    private String rename(String name, String target, Predicate<Rule> matches) {
        return nameRule(target, matches).map(rule -> renamed(name, rule)).orElse(name);
    }

    private Optional<Rule> nameRule(String target, Predicate<Rule> matches) {
        return rules.stream()
                .filter(rule -> target.equals(rule.target()) && NAME_ACTIONS.contains(rule.action())
                        && matches.test(rule))
                .findFirst();
    }

    /**
     * Records that {@code claimant} gives a column of {@code schema.table} the name {@code name}.
     *
     * @throws IllegalArgumentException naming both claimants, when another already has that name
     */
    private static void claim(Map<String, String> claimants, String schema, String table, String name,
                              String claimant) {
        String previous = claimants.putIfAbsent(fold(name), claimant);
        if (previous != null) {
            throw new IllegalArgumentException("Transformation rules give two columns of " + schema + "." + table
                    + " the name " + name + ": " + previous + ", and " + claimant + ".");
        }
    }

    private static String fold(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    private Optional<Rule> first(String action, Predicate<Rule> matches) {
        return rules.stream().filter(rule -> action.equals(rule.action()) && matches.test(rule)).findFirst();
    }

    static String renamed(String name, Rule rule) {
        String value = rule.value();
        return switch (rule.action()) {
            case "rename" -> value;
            case "convert-lowercase" -> name.toLowerCase(Locale.ROOT);
            case "convert-uppercase" -> name.toUpperCase(Locale.ROOT);
            case "add-prefix" -> value + name;
            case "add-suffix" -> name + value;
            case "remove-prefix" -> name.startsWith(value) && name.length() > value.length()
                    ? name.substring(value.length()) : name;
            case "remove-suffix" -> name.endsWith(value) && name.length() > value.length()
                    ? name.substring(0, name.length() - value.length()) : name;
            case "replace-prefix" -> name.startsWith(rule.oldValue())
                    ? value + name.substring(rule.oldValue().length()) : name;
            case "replace-suffix" -> name.endsWith(rule.oldValue())
                    ? name.substring(0, name.length() - rule.oldValue().length()) + value : name;
            default -> name;
        };
    }

    private static Rule rule(JsonNode node) {
        String label = label(node);
        String owner = "Transformation rule " + label;
        long id = ruleId(node, owner);
        String target = required(node, "rule-target", owner);
        if (!TARGETS.contains(target)) {
            throw new IllegalArgumentException(owner + " has rule-target \"" + target
                    + "\"; it must be schema, table, column, table-tablespace or index-tablespace.");
        }
        String action = required(node, "rule-action", owner);
        if (!NAME_ACTIONS.contains(action) && !COLUMN_ACTIONS.contains(action) && !IGNORED_ACTIONS.contains(action)) {
            throw new IllegalArgumentException(owner + " has rule-action \"" + action
                    + "\", which is not a transformation rule action.");
        }
        String actionTarget = actionTarget(action);
        if (actionTarget != null && !actionTarget.equals(target)) {
            throw new IllegalArgumentException(owner + " has rule-action " + action + ", which applies only to a "
                    + actionTarget + " rule-target.");
        }
        JsonNode locator = JsonMembers.optionalObject(node, "object-locator", owner);
        if (locator == null) {
            throw new IllegalArgumentException(owner + " must have an object-locator.");
        }
        String schemaName = required(locator, "schema-name", owner);
        boolean needsTable = !"schema".equals(target) && !TABLESPACE_TARGETS.contains(target);
        String tableName = needsTable ? required(locator, "table-name", owner)
                : JsonMembers.optionalText(locator, "table-name", owner);
        boolean needsColumn = "column".equals(target) && !"add-column".equals(action)
                && !"add-before-image-columns".equals(action);
        String columnName = needsColumn ? required(locator, "column-name", owner)
                : JsonMembers.optionalText(locator, "column-name", owner);
        if (TABLESPACE_TARGETS.contains(target)) {
            required(locator, target + "-name", owner);
        }
        String dataTypeName = JsonMembers.optionalText(locator, "data-type", owner);
        if (dataTypeName != null && !DATA_TYPE_NAMES.contains(dataTypeName.toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException(owner + " has object-locator data-type \"" + dataTypeName
                    + "\", which is not a DMS data type.");
        }
        if ("define-primary-key".equals(action)) {
            requirePrimaryKeyDef(node, owner);
        }
        if ("add-before-image-columns".equals(action)
                && JsonMembers.optionalObject(node, "before-image-def", owner) == null) {
            throw new IllegalArgumentException(owner + " has rule-action add-before-image-columns, which needs a "
                    + "before-image-def.");
        }

        String value = JsonMembers.optionalText(node, "value", owner);
        String oldValue = JsonMembers.optionalText(node, "old-value", owner);
        if (needsValue(action) && (value == null || value.isEmpty())) {
            throw new IllegalArgumentException(owner + " has rule-action " + action + ", which needs a value.");
        }
        if (action.startsWith("replace-") && (oldValue == null || oldValue.isEmpty())) {
            throw new IllegalArgumentException(owner + " has rule-action " + action + ", which needs an old-value.");
        }
        DmsDataType dataType = null;
        if ("change-data-type".equals(action) || "add-column".equals(action)) {
            JsonNode type = JsonMembers.optionalObject(node, "data-type", owner);
            if (type == null) {
                throw new IllegalArgumentException(owner + " has rule-action " + action + ", which needs a data-type.");
            }
            dataType = dataType(type, owner);
        }
        String expression = JsonMembers.optionalText(node, "expression", owner);
        return new Rule(id, label, target, action, schemaName, tableName, columnName, dataTypeName, value, oldValue,
                dataType, expression);
    }

    /** The only rule-target {@code action} applies to, or {@code null} when it applies to several. */
    private static String actionTarget(String action) {
        if (COLUMN_ACTIONS.contains(action) || "add-before-image-columns".equals(action)
                || action.startsWith("data-masking-")) {
            return "column";
        }
        return "define-primary-key".equals(action) ? "table" : null;
    }

    /** A {@code primary-key-def} needs a {@code name} and a non-empty {@code columns} array of column names. */
    private static void requirePrimaryKeyDef(JsonNode node, String owner) {
        JsonNode definition = JsonMembers.optionalObject(node, "primary-key-def", owner);
        if (definition == null) {
            throw new IllegalArgumentException(owner + " has rule-action define-primary-key, which needs a "
                    + "primary-key-def.");
        }
        required(definition, "name", owner + " primary-key-def");
        JsonNode columns = definition.get("columns");
        boolean named = columns != null && columns.isArray() && !columns.isEmpty();
        if (named) {
            for (JsonNode column : columns) {
                named &= column.isString() && !column.stringValue("").isEmpty();
            }
        }
        if (!named) {
            throw new IllegalArgumentException(owner + " primary-key-def must have a columns array of column "
                    + "names.");
        }
    }

    private static boolean needsValue(String action) {
        return switch (action) {
            case "rename", "add-prefix", "remove-prefix", "replace-prefix", "add-suffix", "remove-suffix",
                 "replace-suffix", "add-column" -> true;
            default -> false;
        };
    }

    /**
     * A rule's {@code data-type}: {@code type} names a DMS type in lower case, {@code length} sizes a string or
     * bytes, {@code precision} and {@code scale} size a numeric, and the fractional-second digits of a datetime are
     * its {@code scale}, or its {@code precision} when it gives no scale, as the guide's {@code add-column} example
     * writes them.
     */
    static DmsDataType dataType(JsonNode node, String owner) {
        String type = required(node, "type", owner + " data-type");
        String context = owner + " data-type";
        Name name;
        try {
            name = Name.valueOf(type.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            throw new IllegalArgumentException(owner + " has data-type \"" + type
                    + "\", which is not a DMS data type a relational target holds.");
        }
        return switch (name) {
            case STRING, WSTRING, BYTES -> {
                int length = JsonMembers.boundedInt(node, "length", -1, 1, Integer.MAX_VALUE, context);
                if (length < 0) {
                    throw new IllegalArgumentException(owner + " has data-type " + type + ", which needs a length.");
                }
                yield new DmsDataType(name, length, 0, 0);
            }
            case NUMERIC -> {
                int precision = JsonMembers.boundedInt(node, "precision", -1, 1, 1000, context);
                if (precision < 0) {
                    throw new IllegalArgumentException(owner + " has data-type numeric, which needs a precision.");
                }
                int scale = JsonMembers.boundedInt(node, "scale", 0, 0, 1000, context);
                if (scale > precision) {
                    throw new IllegalArgumentException(owner + " has data-type numeric with scale " + scale
                            + ", which is greater than its precision " + precision + ".");
                }
                yield DmsDataType.numeric(precision, scale);
            }
            case DATETIME -> {
                int precision = JsonMembers.boundedInt(node, "precision", 0, 0, 9, context);
                yield DmsDataType.datetime(JsonMembers.boundedInt(node, "scale", precision, 0, 9, context));
            }
            default -> DmsDataType.of(name);
        };
    }

    private static long ruleId(JsonNode node, String owner) {
        JsonNode id = node.get("rule-id");
        if (id != null && id.isIntegralNumber() && id.canConvertToLong()) {
            return id.longValue();
        }
        if (id != null && id.isString() && id.stringValue("").matches("\\d{1,18}")) {
            return Long.parseLong(id.stringValue(""));
        }
        throw new IllegalArgumentException(owner + " must have a numeric rule-id.");
    }

    private static String required(JsonNode node, String member, String owner) {
        String value = JsonMembers.optionalText(node, member, owner);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException(owner + " must have a " + member + ".");
        }
        return value;
    }

    private static String label(JsonNode rule) {
        String name = JsonNodes.asText(rule.path("rule-name"), null);
        if (name != null && !name.isBlank()) {
            return "\"" + name + "\"";
        }
        String id = JsonNodes.asText(rule.path("rule-id"), null);
        return id == null ? "without a rule-name" : "\"" + id + "\"";
    }

    /** Whether {@code name} matches {@code pattern}, where {@code %} matches any run of characters. */
    static boolean wildcardMatches(String pattern, String name) {
        if (pattern == null) {
            return true;
        }
        int p = 0;
        int n = 0;
        int star = -1;
        int resume = 0;
        while (n < name.length()) {
            if (p < pattern.length() && pattern.charAt(p) != '%' && pattern.charAt(p) == name.charAt(n)) {
                p++;
                n++;
            } else if (p < pattern.length() && pattern.charAt(p) == '%') {
                star = p++;
                resume = n;
            } else if (star >= 0) {
                p = star + 1;
                n = ++resume;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '%') {
            p++;
        }
        return p == pattern.length();
    }
}
