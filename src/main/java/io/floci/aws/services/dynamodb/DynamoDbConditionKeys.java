package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Extracts the DynamoDB IAM condition keys - {@code dynamodb:LeadingKeys},
 * {@code dynamodb:Attributes} and {@code dynamodb:Select}, and those the generated table reads from one member of the
 * request - from a request body.
 *
 * <p>Public and static, following the precedent of {@link DynamoDbPartiQLParser}, which the
 * IAM package already calls across the package boundary.
 *
 * <p>Everything is best effort. Whatever cannot be determined is simply absent from the
 * result: an unresolvable leading key produces an empty list, the condition key is then
 * omitted from the request context. A {@code ForAllValues} policy must include a
 * {@code Null:false} guard to require a resolved leading key.
 * For {@code dynamodb:Attributes} evaluated under {@code ForAllValues}, under-reporting is the
 * unsafe direction because omitting a referenced attribute could allow an unauthorized
 * operation to pass.
 */
public final class DynamoDbConditionKeys {

    private DynamoDbConditionKeys() {}

    /**
     * @param action the IAM action, e.g. {@code dynamodb:GetItem}
     * @param body   the parsed request body; may be {@code null}
     * @param table  the target table's definition, used only for the HASH key name; may be
     *               {@code null}, in which case no leading keys are produced
     */
    public static Result extract(String action, JsonNode body, TableDefinition table) {
        return extract(action, DynamoDbConditionKeyMembers.attributes(action), body, table);
    }

    private static Result extract(String action, JsonNode attributeRule, JsonNode body, TableDefinition table) {
        if (body == null || !body.isObject()) {
            return new Result(List.of(), List.of(), null, Map.of());
        }
        body = DynamoDbLoneSurrogates.replace(body);
        Map<String, String> values = new LinkedHashMap<>(DynamoDbConditionKeyMembers.requestValues(
                action == null ? "" : action.substring(action.indexOf(':') + 1), body));
        String scan = fullTableScan(action, body, table);
        if (scan != null) {
            values.put(DynamoDbConditionKeyMembers.fullTableScanKey(), scan);
        }
        return result(action, addressedPartitions(action, body, table), namedAttributes(attributeRule, body),
                effectiveSelect(action, body), values);
    }

    /**
     * The keys of a request of the separately routed 2011-12-05 JSON API: none. botocore models the 2012-08-10 API
     * alone, and no source reads the older one's members for IAM, so no generated table reads them.
     */
    public static Result legacy() {
        return new Result(List.of(), List.of(), null, Map.of());
    }

    private static Result result(String action, List<String> leadingKeys, Set<String> attributes, String select,
                                 Map<String, String> requestValues) {
        return new Result(DynamoDbConditionKeyMembers.supports(action, DynamoDbConditionKeyMembers.leadingKeysKey())
                ? List.copyOf(leadingKeys) : List.of(),
                DynamoDbConditionKeyMembers.supports(action, DynamoDbConditionKeyMembers.attributesKey())
                        ? List.copyOf(attributes) : List.of(), select, Map.copyOf(requestValues));
    }

    /** The key the partitions a request addresses are given as, as the generated table records it. */
    public static String leadingKeysKey() {
        return DynamoDbConditionKeyMembers.leadingKeysKey();
    }

    /** The key the attributes a request names are given as, as the generated table records it. */
    public static String attributesKey() {
        return DynamoDbConditionKeyMembers.attributesKey();
    }

    /** The key the selection a read asks for is given as, as the generated table records it. */
    public static String selectKey() {
        return DynamoDbConditionKeyMembers.selectKey();
    }

    /**
     * The table a request for {@code action} acts on: the one its statement names, where the generated table reads the
     * partitions it addresses from a statement, whatever else the request carries, as DynamoDB executes the statement;
     * otherwise the one named by the member the request-resources table fills each of its resources from. Null for
     * none.
     */
    public static String requestTable(String action, JsonNode body) {
        if (body == null || !body.isObject()) {
            return null;
        }
        JsonNode rule = DynamoDbConditionKeyMembers.addressing(action);
        if (rule.has("statement")) {
            String statement = textOrNull(body.get(JsonNodes.asText(rule.path("statement"))));
            return statement == null ? null : DynamoDbPartiQLParser.extractTable(statement);
        }
        return named(body, RequestResources.namingMember(action).orElse(null));
    }

    /** The name {@code member} of {@code body} holds, trimmed; null for none or a blank one. */
    private static String named(JsonNode body, String member) {
        String name = member == null ? null : textOrNull(body.get(member));
        return name == null || name.isBlank() ? null : name.trim();
    }

    /**
     * The partitions a request for {@code action}, or the part of one authorized for it, addresses, by the generated
     * table's rule for the action: the partition attribute of each map it names; the partition equality of its key
     * condition, on the partition key of the index it names, if any; or the partition attribute of the item a statement
     * stores, or the partition its filter's top-level conjunction pins. None for an action addressing none of its own,
     * a table not found, or a request one of whose values has no text, which leaves the partitions unknown.
     */
    private static List<String> addressedPartitions(String action, JsonNode body, TableDefinition table) {
        JsonNode rule = DynamoDbConditionKeyMembers.addressing(action);
        List<JsonNode> values = new ArrayList<>();
        if (rule.has("maps")) {
            String partition = partitionKeyName(table);
            if (partition == null) {
                return List.of();
            }
            DynamoDbConditionKeyMembers.addressedMaps(rule, body).forEach(map -> values.add(map.get(partition)));
        } else if (rule.has("keyCondition")) {
            JsonNode value = keyConditionPartition(rule.path("keyCondition"), body, table);
            if (value != null) {
                values.add(value);
            }
        } else if (rule.has("statement")) {
            statementPartitions(rule, body, table, values);
        }
        List<String> partitions = new ArrayList<>();
        for (JsonNode value : values) {
            String text = DynamoDbConditionKeyMembers.partitionText(value);
            if (text == null) {
                return List.of();
            }
            partitions.add(text);
        }
        return partitions;
    }

    /** The value a key condition compares its partition key equal to: its expression's, else its legacy map's. */
    private static JsonNode keyConditionPartition(JsonNode condition, JsonNode body, TableDefinition table) {
        String partition = partitionKeyName(table, textOrNull(body.get(JsonNodes.asText(condition.path("index")))));
        String expression = textOrNull(body.get(JsonNodes.asText(condition.path("expression"))));
        if (expression != null) {
            JsonNode arguments = condition.path("arguments");
            return DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(expression,
                    body.get(JsonNodes.asText(arguments.path(0))), body.get(JsonNodes.asText(arguments.path(1))),
                    partition);
        }
        return legacyKeyConditionEquality(body.get(JsonNodes.asText(condition.path("legacy"))), partition,
                condition.path("comparison"));
    }

    /**
     * The value of the item a statement stores, or the first its filter's top-level conjunction compares the partition
     * key equal to, as a filter's equalities on one attribute pin the first; none for a filter pinning none.
     */
    private static void statementPartitions(JsonNode rule, JsonNode body, TableDefinition table,
                                            List<JsonNode> values) {
        DynamoDbPartiQLParser.Stmt statement = parsedStatement(body,
                JsonNodes.asText(rule.path("statement")), JsonNodes.asText(rule.path("parameters")));
        if (statement == null) {
            return;
        }
        JsonNode kind = rule.path("statements").path(statement.getClass().getSimpleName());
        if (kind.has("map") && statement instanceof DynamoDbPartiQLParser.Stmt.Insert insert) {
            String partition = partitionKeyName(table);
            if (partition != null) {
                values.add(attributeValue(insert.item().get(partition)));
            }
        } else if (kind.has("filter")) {
            String partition = partitionKeyName(table, statementIndex(statement));
            DynamoDbPartiQLParser.PVal pinned = partition == null ? null : pinnedValue(statement, partition);
            if (pinned != null) {
                values.add(attributeValue(pinned));
            }
        }
    }

    /** The value the leftmost equality of a statement's filter's top-level conjunction pins {@code partition} to. */
    private static DynamoDbPartiQLParser.PVal pinnedValue(DynamoDbPartiQLParser.Stmt statement, String partition) {
        return conjunction(statement.where()).stream()
                .filter(cond -> cond instanceof DynamoDbPartiQLParser.Cond.Eq eq && eq.val().isLiteral()
                        && eq.bareAttribute().filter(partition::equals).isPresent())
                .map(cond -> ((DynamoDbPartiQLParser.Cond.Eq) cond).val())
                .findFirst().orElse(null);
    }

    /**
     * Whether a statement request for {@code action}, or the statement part of one, reads its whole source, as the
     * generated table decides it for the statement's kind: never, or unless its filter's top-level conjunction pins
     * the partition key of the source it reads, the index's own where the kind's rule reads the index it names. Null
     * for an action the key is not given for, a statement that does not parse, or a table not found.
     */
    private static String fullTableScan(String action, JsonNode body, TableDefinition table) {
        JsonNode kinds = DynamoDbConditionKeyMembers.fullTableScan(action);
        JsonNode rule = DynamoDbConditionKeyMembers.addressing(action);
        if (kinds.isEmpty() || table == null || !rule.has("statement")) {
            return null;
        }
        DynamoDbPartiQLParser.Stmt statement = parsedStatement(body,
                JsonNodes.asText(rule.path("statement")), JsonNodes.asText(rule.path("parameters")));
        JsonNode kind = statement == null ? null : kinds.get(statement.getClass().getSimpleName());
        if (kind == null) {
            return null;
        }
        if (!DynamoDbConditionKeyMembers.scansUnpinned(kind)) {
            return DynamoDbConditionKeyMembers.fullTableScanText(kind.path("scans").booleanValue());
        }
        String partition = partitionKeyName(table, kind.has("index") ? statementIndex(statement) : null);
        return DynamoDbConditionKeyMembers.fullTableScanText(partition == null
                || pinnedValue(statement, partition) == null);
    }

    private static DynamoDbPartiQLParser.Stmt parsedStatement(JsonNode body, String statementMember,
                                                              String parametersMember) {
        String statement = textOrNull(body.get(statementMember));
        if (statement == null) {
            return null;
        }
        try {
            List<JsonNode> parameters = new ArrayList<>();
            body.path(parametersMember).forEach(parameter ->
                    parameters.add(DynamoDbAttributeValueValidator.dropUnknownMembers(parameter.deepCopy())));
            // A transaction's EXISTS is read too; DynamoDB refuses one outside a transaction whatever its keys.
            return DynamoDbPartiQLParser.parse(statement, parameters, true);
        } catch (RuntimeException ignored) {
            // Execution reports an invalid statement; do not invent condition values.
            return null;
        }
    }

    private static String statementIndex(DynamoDbPartiQLParser.Stmt statement) {
        return switch (statement) {
            case DynamoDbPartiQLParser.Stmt.Select select -> select.index();
            case DynamoDbPartiQLParser.Stmt.Exists exists -> exists.select().index();
            case DynamoDbPartiQLParser.Stmt.Update update -> update.index();
            case DynamoDbPartiQLParser.Stmt.Delete delete -> delete.index();
            case DynamoDbPartiQLParser.Stmt.Insert ignored -> null;
        };
    }

    /** The terms of a filter's top-level conjunction, a nested conjunction's included. */
    private static List<DynamoDbPartiQLParser.Cond> conjunction(List<DynamoDbPartiQLParser.Cond> where) {
        List<DynamoDbPartiQLParser.Cond> terms = new ArrayList<>();
        for (DynamoDbPartiQLParser.Cond cond : where) {
            if (cond instanceof DynamoDbPartiQLParser.Cond.And and) {
                terms.addAll(conjunction(and.operands()));
            } else {
                terms.add(cond);
            }
        }
        return terms;
    }

    /** A statement's value as the attribute value the PartiQL handler converts it to; null for one it refuses. */
    private static JsonNode attributeValue(DynamoDbPartiQLParser.PVal value) {
        if (value == null) {
            return null;
        }
        try {
            return DynamoDbPartiQLHandler.toTypedNode(value);
        } catch (AwsException | IllegalStateException ignored) {
            // The handler refuses a value it cannot convert, so the partition it would address stays unknown.
            return null;
        }
    }

    private static String effectiveSelect(String action, JsonNode body) {
        return DynamoDbConditionKeyMembers.select(action == null ? "" : action.substring(action.indexOf(':') + 1),
                body);
    }

    /**
     * The extracted keys. {@code leadingKeys} holds partition-key values in request order
     * (duplicates preserved), {@code attributes} holds attribute names in first-seen order
     * with duplicates removed, {@code select} includes Query/Scan defaults, and is otherwise the raw value or {@code null},
     * and {@code requestValues} the keys the generated table reads from one member of the request, or a part's keys,
     * with whether a statement reads its whole source, by name.
     */
    public record Result(List<String> leadingKeys, List<String> attributes, String select,
                         Map<String, String> requestValues) {

        /**
         * The condition keys resolved: {@code dynamodb:LeadingKeys}, {@code dynamodb:Attributes},
         * {@code dynamodb:Select} and the request values.
         */
        public Map<String, List<String>> conditionKeys() {
            Map<String, List<String>> conditions = new LinkedHashMap<>();
            if (!leadingKeys.isEmpty()) {
                conditions.put(DynamoDbConditionKeyMembers.leadingKeysKey(), leadingKeys);
            }
            if (!attributes.isEmpty()) {
                conditions.put(DynamoDbConditionKeyMembers.attributesKey(), attributes);
            }
            if (select != null) {
                conditions.put(DynamoDbConditionKeyMembers.selectKey(), List.of(select));
            }
            requestValues.forEach((key, value) -> conditions.put(key, List.of(value)));
            return conditions;
        }
    }

    /**
     * The entries of a batch request for {@code action}, by the table reference each is under as written: the map the
     * request-resources table names its tables by the keys of ({@code BatchGetItem}'s {@code RequestItems}). Null for
     * a request with no such map.
     */
    public static JsonNode batchTables(String action, JsonNode body) {
        String member = RequestResources.mapKeyedMember(action).orElse(null);
        JsonNode tables = member == null || body == null || !body.isObject() ? null : body.get(member);
        return tables != null && tables.isObject() ? tables : null;
    }

    /**
     * The request of each table a batch request for {@code action} names ({@link #batchTables}), by its reference as
     * written: the request with that table's entry alone, so each table's keys are read from its own entry. Empty for
     * a request naming none.
     */
    public static Map<String, ObjectNode> batchTableRequests(String action, JsonNode body) {
        Map<String, ObjectNode> requests = new LinkedHashMap<>();
        JsonNode tables = batchTables(action, body);
        if (tables != null) {
            tables.properties().forEach(entry -> requests.put(entry.getKey(),
                    batchTableRequest(action, body, entry.getKey())));
        }
        return requests;
    }

    /**
     * The request of the table a batch request for {@code action} names as {@code reference}: a shallow copy of the
     * batch, sharing its other members, with that table's entry alone in its map of tables. The batch itself is left
     * as it was.
     */
    public static ObjectNode batchTableRequest(String action, JsonNode body, String reference) {
        String member = RequestResources.mapKeyedMember(action).orElseThrow();
        ObjectNode single = ((ObjectNode) body).objectNode();
        single.setAll((ObjectNode) body);
        single.putObject(member).set(reference, body.path(member).get(reference));
        return single;
    }

    /**
     * The condition keys of one part of a request {@code enclosing} names, which AWS authorizes as {@code action} (a
     * transaction's item, a batch's or transaction's PartiQL statement): the partitions and attributes it addresses,
     * whether its statement reads its whole source, and the keys the generated table gives such a part, read from the
     * part or from {@code request}, the whole request. The part is read by the members botocore models it with alone.
     *
     * @param tables the table of a name, for its partition key; null when it has none
     * @param region the Region of the request, which a table's ARN must name
     */
    public static Map<String, List<String>> partConditionKeys(String action, String enclosing, JsonNode part,
                                                              JsonNode request,
                                                              Function<String, TableDefinition> tables,
                                                              String region) {
        JsonNode modeled = DynamoDbConditionKeyMembers.partMembers(enclosing, action, part);
        TableDefinition table = partTable(action, enclosing, modeled, tables, region);
        Result own = extract(action, DynamoDbConditionKeyMembers.partAttributes(enclosing, action), modeled, table);
        Map<String, String> values = new LinkedHashMap<>(DynamoDbConditionKeyMembers.partValues(enclosing, action,
                modeled, request));
        String scan = fullTableScan(action, modeled, table);
        if (scan != null) {
            values.put(DynamoDbConditionKeyMembers.fullTableScanKey(), scan);
        }
        return new Result(own.leadingKeys(), own.attributes(), null, values).conditionKeys();
    }

    /**
     * The table a part of a request for {@code enclosing} acts on: its statement's, or the one named in {@code region}
     * by the member the request-resources table fills each resource the part is checked on from, within the part.
     */
    private static TableDefinition partTable(String action, String enclosing, JsonNode part,
                                             Function<String, TableDefinition> tables, String region) {
        if (DynamoDbConditionKeyMembers.addressing(action).has("statement")) {
            String name = requestTable(action, part);
            return name == null ? null : tables.apply(name);
        }
        String operation = action.substring(0, action.indexOf(':') + 1) + enclosing;
        String name = part == null || !part.isObject() ? null
                : named(part, RequestResources.partNamingMember(operation, action).orElse(null));
        if (name == null) {
            return null;
        }
        try {
            return tables.apply(DynamoDbTableNames.resolveWithRegion(name, region).name());
        } catch (AwsException e) {
            // DynamoDB refuses the item itself; without a table its leading key is left out.
            return null;
        }
    }

    // -- Helpers -----------------------------------------------------------------

    private static String partitionKeyName(TableDefinition table) {
        return partitionKeyName(table, null);
    }

    private static String partitionKeyName(TableDefinition table, String indexName) {
        if (table == null) {
            return null;
        }
        if (indexName != null) {
            if (table.getGlobalSecondaryIndexes() != null) {
                for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
                    if (indexName.equals(gsi.getIndexName())) {
                        return hashKeyName(gsi.getKeySchema());
                    }
                }
            }
            if (table.getLocalSecondaryIndexes() != null) {
                for (LocalSecondaryIndex lsi : table.getLocalSecondaryIndexes()) {
                    if (indexName.equals(lsi.getIndexName())) {
                        return hashKeyName(lsi.getKeySchema());
                    }
                }
            }
        }
        return hashKeyName(table.getKeySchema());
    }

    private static String hashKeyName(List<KeySchemaElement> schema) {
        if (schema == null) {
            return null;
        }
        return schema.stream()
                .filter(key -> DynamoDbConditionKeyMembers.partitionKeyType().equals(key.getKeyType()))
                .map(KeySchemaElement::getAttributeName)
                .findFirst()
                .orElse(null);
    }

    /**
     * The attributes a request names, by the generated rule for its action or part: the names each path holds, as a
     * name itself, the keys of a map, the members of a list or the values of a map; the top-level attributes each
     * expression reads or writes, parsed in its grammar, its tokens resolved by the names beside it; or the attributes
     * its statement names. A malformed expression or statement names none, DynamoDB refusing the request.
     */
    static Set<String> namedAttributes(JsonNode rule, JsonNode body) {
        Set<String> attributes = new LinkedHashSet<>();
        if (rule.has("statement")) {
            statementAttributes(parsedStatement(body, JsonNodes.asText(rule.path("statement")),
                    JsonNodes.asText(rule.path("parameters"))), attributes);
            return attributes;
        }
        for (JsonNode names : rule.path("names")) {
            String form = JsonNodes.asText(names.path("form"));
            for (JsonNode node : DynamoDbConditionKeyMembers.reached(body, JsonNodes.asText(names.path("path")))) {
                if (DynamoDbConditionKeyMembers.NAME.equals(form) && node.isString()) {
                    attributes.add(JsonNodes.asText(node));
                } else if (DynamoDbConditionKeyMembers.KEYS.equals(form) && node.isObject()) {
                    node.propertyNames().forEach(attributes::add);
                } else if (DynamoDbConditionKeyMembers.MEMBERS.equals(form) && node.isArray()
                        || DynamoDbConditionKeyMembers.VALUES.equals(form) && node.isObject()) {
                    node.values().forEach(name -> {
                        if (name.isString()) {
                            attributes.add(JsonNodes.asText(name));
                        }
                    });
                }
            }
        }
        String tokens = DynamoDbConditionKeyMembers.attributeTokens();
        for (Map.Entry<String, JsonNode> grammar : rule.path("expressions").properties()) {
            for (JsonNode path : grammar.getValue()) {
                String text = JsonNodes.asText(path);
                int last = text.lastIndexOf('.');
                String member = text.substring(last + 1);
                for (JsonNode holder : last < 0 ? List.of(body)
                        : DynamoDbConditionKeyMembers.reached(body, text.substring(0, last))) {
                    String expression = textOrNull(holder.get(member));
                    if (expression != null && !expression.isBlank()) {
                        expressionAttributes(grammar.getKey(), expression, holder.get(tokens), attributes);
                    }
                }
            }
        }
        return attributes;
    }

    private static void expressionAttributes(String grammar, String expression, JsonNode names,
                                             Set<String> attributes) {
        try {
            switch (grammar) {
                case DynamoDbConditionKeyMembers.PROJECTION ->
                        attributes.addAll(ProjectionEvaluator.topLevelAttributes(expression, names));
                case DynamoDbConditionKeyMembers.UPDATE -> {
                    for (DynamoDbUpdateExpressionSyntax.Action action : DynamoDbUpdateExpressionSyntax.actions(
                            expression)) {
                        updateOperandAttributes(action.target(), names, attributes);
                        updateOperandAttributes(action.value(), names, attributes);
                    }
                }
                case DynamoDbConditionKeyMembers.CONDITION, DynamoDbConditionKeyMembers.KEY_CONDITION ->
                        collectExpressionPaths(ExpressionEvaluator.parse(expression), attributes, names);
                default -> { }
            }
        } catch (AwsException | IllegalArgumentException ignored) {
            // The parsers' refusals, which the handler gives as a ValidationException: its attributes stay unknown.
        }
    }

    private static void updateOperandAttributes(DynamoDbUpdateExpressionSyntax.Operand operand, JsonNode names,
                                                Set<String> attributes) {
        switch (operand) {
            case DynamoDbUpdateExpressionSyntax.PathOperand path -> {
                String name = resolveAlias(path.names().getFirst().value(), names);
                if (name != null && !name.startsWith("#")) {
                    attributes.add(name);
                }
            }
            case DynamoDbUpdateExpressionSyntax.Call call ->
                    call.arguments().forEach(argument -> updateOperandAttributes(argument, names, attributes));
            case DynamoDbUpdateExpressionSyntax.Sum sum -> {
                updateOperandAttributes(sum.left(), names, attributes);
                updateOperandAttributes(sum.right(), names, attributes);
            }
            case DynamoDbUpdateExpressionSyntax.Equality equality -> {
                updateOperandAttributes(equality.left(), names, attributes);
                updateOperandAttributes(equality.right(), names, attributes);
            }
            case DynamoDbUpdateExpressionSyntax.Group group -> updateOperandAttributes(group.inner(), names,
                    attributes);
            case DynamoDbUpdateExpressionSyntax.ValueOperand ignored -> { }
            case null -> { }
        }
    }

    /**
     * The top-level attributes a statement names: a selection's columns, filter and order; the attributes an INSERT's
     * item holds; an UPDATE's targets, the attributes its values read, and its filter; a DELETE's filter.
     */
    private static void statementAttributes(DynamoDbPartiQLParser.Stmt statement, Set<String> attributes) {
        switch (statement) {
            case DynamoDbPartiQLParser.Stmt.Select select -> {
                select.columns().forEach(path -> attributes.add(path.root()));
                filterAttributes(select.where(), attributes);
                select.orderBy().forEach(order -> attributes.add(order.attribute()));
            }
            case DynamoDbPartiQLParser.Stmt.Exists exists -> statementAttributes(exists.select(), attributes);
            case DynamoDbPartiQLParser.Stmt.Insert insert -> attributes.addAll(insert.item().keySet());
            case DynamoDbPartiQLParser.Stmt.Update update -> {
                for (DynamoDbPartiQLParser.SetClause clause : update.sets()) {
                    attributes.add(clause.path().root());
                    if (clause instanceof DynamoDbPartiQLParser.Assign assign) {
                        statementOperandAttributes(assign.value(), attributes);
                    }
                }
                update.removes().forEach(path -> attributes.add(path.root()));
                filterAttributes(update.where(), attributes);
            }
            case DynamoDbPartiQLParser.Stmt.Delete delete -> filterAttributes(delete.where(), attributes);
            case null -> { }
        }
    }

    private static void filterAttributes(List<DynamoDbPartiQLParser.Cond> where, Set<String> attributes) {
        where.stream().flatMap(DynamoDbPartiQLParser::leaves)
                .flatMap(DynamoDbPartiQLParser.Cond.Leaf::attributes)
                .forEach(attributes::add);
    }

    private static void statementOperandAttributes(DynamoDbPartiQLParser.Operand operand, Set<String> attributes) {
        switch (operand) {
            case DynamoDbPartiQLParser.Operand.Attribute attribute -> attributes.add(attribute.path().root());
            case DynamoDbPartiQLParser.Operand.ListAppend append -> {
                statementOperandAttributes(append.first(), attributes);
                statementOperandAttributes(append.second(), attributes);
            }
            case DynamoDbPartiQLParser.Operand.IfNotExists ifNotExists -> {
                attributes.add(ifNotExists.path().root());
                statementOperandAttributes(ifNotExists.fallback(), attributes);
            }
            case DynamoDbPartiQLParser.Operand.Binary binary -> {
                statementOperandAttributes(binary.left(), attributes);
                statementOperandAttributes(binary.right(), attributes);
            }
            case DynamoDbPartiQLParser.Operand.Value ignored -> { }
        }
    }

    /**
     * The value a legacy key condition map pins the partition key to, read as the generated {@code comparison} reads an
     * entry: the first of the entry's operands where it names the comparison comparing equal; null otherwise.
     */
    private static JsonNode legacyKeyConditionEquality(JsonNode keyConditions, String pkName, JsonNode comparison) {
        if (keyConditions == null || !keyConditions.isObject() || pkName == null) {
            return null;
        }
        JsonNode condition = keyConditions.get(pkName);
        if (condition == null || !JsonNodes.asText(comparison.path("equal"))
                .equals(textOrNull(condition.get(JsonNodes.asText(comparison.path("operator")))))) {
            return null;
        }
        JsonNode list = condition.get(JsonNodes.asText(comparison.path("operands")));
        if (list == null || !list.isArray() || list.isEmpty()) {
            return null;
        }
        return list.get(0);
    }

    private static void collectExpressionPaths(ExpressionEvaluator.Expr expr, Set<String> attributes,
                                               JsonNode exprAttrNames) {
        if (expr == null) {
            return;
        }
        switch (expr) {
            case ExpressionEvaluator.AndExpr and ->
                    and.operands().forEach(o -> collectExpressionPaths(o, attributes, exprAttrNames));
            case ExpressionEvaluator.OrExpr or ->
                    or.operands().forEach(o -> collectExpressionPaths(o, attributes, exprAttrNames));
            case ExpressionEvaluator.NotExpr not ->
                    collectExpressionPaths(not.operand(), attributes, exprAttrNames);
            case ExpressionEvaluator.CompareExpr cmp -> {
                collectOperandPath(cmp.left(), attributes, exprAttrNames);
                collectOperandPath(cmp.right(), attributes, exprAttrNames);
            }
            case ExpressionEvaluator.BetweenExpr between -> {
                collectOperandPath(between.value(), attributes, exprAttrNames);
                collectOperandPath(between.low(), attributes, exprAttrNames);
                collectOperandPath(between.high(), attributes, exprAttrNames);
            }
            case ExpressionEvaluator.InExpr in -> {
                collectOperandPath(in.value(), attributes, exprAttrNames);
                in.candidates().forEach(c -> collectOperandPath(c, attributes, exprAttrNames));
            }
            case ExpressionEvaluator.FunctionCallExpr fn ->
                    fn.args().forEach(a -> collectOperandPath(a, attributes, exprAttrNames));
            default -> { }
        }
    }

    private static void collectOperandPath(ExpressionEvaluator.Operand operand, Set<String> attributes,
                                           JsonNode exprAttrNames) {
        if (operand instanceof ExpressionEvaluator.PathOperand path && !path.segments().isEmpty()) {
            String name = resolveAlias(path.segments().getFirst(), exprAttrNames);
            if (name != null && !name.startsWith(":")) {
                attributes.add(name);
            }
        } else if (operand instanceof ExpressionEvaluator.FunctionOperand fn) {
            fn.args().forEach(a -> collectOperandPath(a, attributes, exprAttrNames));
        }
    }

    private static String resolveAlias(String segment, JsonNode exprAttrNames) {
        if (segment.startsWith("#") && exprAttrNames != null && exprAttrNames.has(segment)) {
            return JsonNodes.asText(exprAttrNames.get(segment));
        }
        return segment;
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || !node.isString()) {
            return null;
        }
        String text = JsonNodes.asText(node);
        return text.isEmpty() ? null : text;
    }
}
