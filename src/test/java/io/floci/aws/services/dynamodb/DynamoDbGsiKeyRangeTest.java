package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every sort key condition on a global secondary index selects its own rows, in both directions and at every page size.
 * The order of the values is the documented one of ScanIndexForward: numeric, by UTF-8 bytes and by unsigned bytes.
 */
@ParameterizedClass
@EnumSource(DynamoDbNativeEngine.class)
class DynamoDbGsiKeyRangeTest {

    private final DynamoDbNativeEngine engine;

    private static final String REGION = "us-east-1";
    private static final String TABLE = "Ranges";
    private static final String INDEX = "ByGroup";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final DynamoDbService service;

    DynamoDbGsiKeyRangeTest(DynamoDbNativeEngine engine) {
        this.engine = engine;
        this.service = new DynamoDbService(engine, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), null);
    }

    record Range(String type, List<String> ordered, String operator, int bound) {
        @Override
        public String toString() {
            return type + " " + operator + " " + ordered.get(bound);
        }

        List<Integer> selected() {
            return IntStream.range(0, ordered.size()).filter(i -> switch (operator) {
                case "EQ" -> i == bound;
                case "LT" -> i < bound;
                case "LE" -> i <= bound;
                case "GT" -> bound < i;
                case "GE" -> bound <= i;
                case "BETWEEN" -> bound <= i && i <= bound + 2;
                default -> ordered.get(i).startsWith(ordered.get(bound));
            }).boxed().toList();
        }
    }

    static Stream<Range> ranges() {
        return Stream.of(
                ranges("N", List.of("-100", "-10", "-9.5", "-1", "0", "0.5", "1", "9", "10", "100", "1E+3")),
                ranges("S", List.of("A", "Z", "a", "a0", "a00", "a1", "b", "\u00e9", "\uffee", "\ud800\udc00")),
                ranges("B", List.of("00", "0000", "01", "7f", "7f00", "80", "8001", "fe", "ff", "ffff"))
        ).flatMap(range -> range);
    }

    private static Stream<Range> ranges(String type, List<String> ordered) {
        return Stream.of("EQ", "LT", "LE", "GT", "GE", "BETWEEN", "BEGINS_WITH")
                .filter(operator -> !("N".equals(type) && "BEGINS_WITH".equals(operator)))
                .flatMap(operator -> IntStream.range(0, ordered.size() - ("BETWEEN".equals(operator) ? 2 : 0))
                        .mapToObj(bound -> new Range(type, ordered, operator, bound)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("ranges")
    void aConditionSelectsItsRowsInOrder(Range range) {
        createTable(range.type());
        // Every third value is only a bound, so a range also starts and ends between rows. The others have tied rows.
        List<Integer> stored = IntStream.range(0, range.ordered().size()).filter(i -> i % 3 != 1).boxed().toList();
        for (String group : List.of("before", "g", "later")) {
            for (int i : stored) {
                put(group, "x" + i, value(range.type(), range.ordered().get(i)));
                put(group, "y" + i, value(range.type(), range.ordered().get(i)));
            }
        }
        List<Integer> expected = new ArrayList<>();
        range.selected().stream().filter(stored::contains).forEach(i -> expected.addAll(List.of(i, i)));

        for (boolean legacy : List.of(false, true)) {
            for (Integer limit : Arrays.asList(null, 1, 2, 3)) {
                assertEquals(expected, walk(range, legacy, true, limit), "legacy " + legacy + " limit " + limit);
                assertEquals(expected.reversed(), walk(range, legacy, false, limit),
                        "backward legacy " + legacy + " limit " + limit);
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "a = :two                           | 2a 2b 2c",
            "a > :two                           | 3a 3b 3c",
            "a <= :two                          | 1a 1b 1c 2a 2b 2c",
            "a BETWEEN :two AND :three          | 2a 2b 2c 3a 3b 3c",
            "a = :two AND b = :b                | 2b",
            "a = :two AND b > :b                | 2c",
            "a = :two AND b < :b                | 2a",
            "a = :two AND b BETWEEN :a AND :b   | 2a 2b",
            "a = :two AND begins_with(b, :b)    | 2b",
            ":two = a AND :b <= b               | 2b 2c"})
    void aMultiAttributeSortKeyIsConditionedFromLeftToRight(String condition, String expected) {
        createMultiAttributeKeyTable();
        ObjectNode values = mapper.createObjectNode();
        values.putObject(":g").put("S", "g");
        values.putObject(":h").put("N", "1.0");
        if (condition.contains(":two")) {
            values.putObject(":two").put("N", "2");
        }
        if (condition.contains(":three")) {
            values.putObject(":three").put("N", "3");
        }
        if (condition.contains(":a")) {
            values.putObject(":a").put("S", "a");
        }
        if (condition.contains(":b")) {
            values.putObject(":b").put("S", "b");
        }
        List<String> rows = Arrays.stream(expected.split(" ")).map(row -> "1-" + row).toList();
        for (Integer limit : Arrays.asList(null, 1, 2)) {
            for (boolean forward : List.of(true, false)) {
                List<String> read = pages(null, values, "h = :h AND g = :g AND " + condition, forward, limit).stream()
                        .map(item -> item.path("id").path("S").asString()).toList();
                assertEquals(forward ? rows : rows.reversed(), read, "forward " + forward + " limit " + limit);
            }
        }
    }

    @Test
    void legacyKeyConditionsApplyToEveryAttributeOfASortKey() {
        createMultiAttributeKeyTable();
        JsonNode conditions = mapper.readTree("""
                {"g": {"ComparisonOperator": "EQ", "AttributeValueList": [{"S": "g"}]},
                 "h": {"ComparisonOperator": "EQ", "AttributeValueList": [{"N": "1"}]},
                 "a": {"ComparisonOperator": "EQ", "AttributeValueList": [{"N": "2"}]},
                 "b": {"ComparisonOperator": "GE", "AttributeValueList": [{"S": "b"}]}}
                """);
        for (Integer limit : Arrays.asList(null, 1, 2)) {
            assertEquals(List.of("1-2b", "1-2c"), pages(conditions, null, null, true, limit).stream()
                    .map(item -> item.path("id").path("S").asString()).toList());
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(nullValues = "-", value = {
            "r = :v, 1500, 1500", "r > :v, 1501, -", "r >= :v, 1500, -", "r < :v, -, 1499", "r <= :v, -, 1500",
            ":v < r, 1501, -", "r BETWEEN :v AND :w, 1500, 1510", "r = :gap, -, -", "r BETWEEN :gap AND :gap, -, -",
            "r BETWEEN :w AND :v, -, -"})
    void aPageEvaluatesOnlyItsOwnRowsOfALargePartition(String condition, String forward, String backward) {
        TableDefinition table = createTable("N");
        DynamoDbTableItems items = engine.newItems();
        items.updateIndexes(table);
        for (int i = 0; i < 2000; i++) {
            items.put("k" + i, item("g", "id" + i, value("N", String.valueOf(i))));
        }
        JsonNode values = mapper.readTree("""
                {":v": {"N": "1500"}, ":w": {"N": "1510"}, ":gap": {"N": "1500.5"}}""");
        ObjectNode partitionKey = mapper.createObjectNode().set("g", value("S", "g")).asObject();
        ExpressionEvaluator.Expr parsed = ExpressionEvaluator.parse(condition);
        for (boolean direction : List.of(true, false)) {
            DynamoDbAccessPathValidator.KeyBound bound = DynamoDbAccessPathValidator.keyConditionStart(
                    condition, null, values, "r", direction);
            ObjectNode start = partitionKey.deepCopy();
            if (bound != null) {
                start.set("r", bound.value());
            }
            AtomicInteger evaluated = new AtomicInteger();
            DynamoDbPage page = items.read(table, new DynamoDbRange(DynamoDbAccessPath.resolve(table, INDEX),
                    new DynamoDbRange.KeyEdge(start, bound == null ? direction : bound.inclusive() == direction),
                    new DynamoDbRange.KeyEdge(partitionKey, !direction), direction),
                    item -> {
                        evaluated.incrementAndGet();
                        return ExpressionEvaluator.evaluate(parsed, item, null, values);
                    }, item -> 1, 10, Integer.MAX_VALUE);

            String expected = direction ? forward : backward;
            if (bound != null) {
                assertEquals(expected, page.rows().isEmpty() ? null
                        : page.rows().getFirst().item().path("r").path("N").asString());
            }
            assertTrue(evaluated.get() <= page.rows().size() + 1, evaluated + " rows evaluated");
        }
    }

    @Test
    void aBinaryPrefixIsComparedByItsBytes() {
        createTable("B");
        for (String hex : List.of("80", "8001", "80ff", "81")) {
            put("g", hex, value("B", hex));
        }
        ObjectNode conditions = mapper.createObjectNode();
        conditions.putObject("g").put("ComparisonOperator", "EQ").putArray("AttributeValueList")
                .addObject().put("S", "g");
        conditions.putObject("r").put("ComparisonOperator", "BEGINS_WITH").putArray("AttributeValueList")
                .add(value("B", "80"));
        for (boolean forward : List.of(true, false)) {
            List<String> expected = List.of("g-80", "g-8001", "g-80ff");
            assertEquals(forward ? expected : expected.reversed(), pages(conditions, null, null, forward, 1).stream()
                    .map(item -> item.path("id").path("S").asString()).toList());
        }
    }

    @Test
    void legacyBeginsWithRefusesANumber() {
        createTable("N");
        ObjectNode conditions = mapper.createObjectNode();
        conditions.putObject("g").put("ComparisonOperator", "EQ").putArray("AttributeValueList")
                .add(value("S", "g"));
        conditions.putObject("r").put("ComparisonOperator", "BEGINS_WITH").putArray("AttributeValueList")
                .add(value("N", "1"));
        AwsException error = assertThrows(AwsException.class, () -> pages(conditions, null, null, true, null));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("One or more parameter values were invalid: "
                + "ComparisonOperator BEGINS_WITH is not valid for N AttributeValue type", error.getMessage());
    }

    private List<Integer> walk(Range range, boolean legacy, boolean forward, Integer limit) {
        JsonNode low = value(range.type(), range.ordered().get(range.bound()));
        JsonNode high = "BETWEEN".equals(range.operator())
                ? value(range.type(), range.ordered().get(range.bound() + 2)) : null;
        List<JsonNode> items;
        if (legacy) {
            ObjectNode conditions = mapper.createObjectNode();
            conditions.putObject("g").put("ComparisonOperator", "EQ").putArray("AttributeValueList")
                    .addObject().put("S", "g");
            ArrayNode bounds = conditions.putObject("r").put("ComparisonOperator", range.operator())
                    .putArray("AttributeValueList").add(low);
            if (high != null) {
                bounds.add(high);
            }
            items = pages(conditions, null, null, forward, limit);
        } else {
            ObjectNode values = mapper.createObjectNode();
            values.putObject(":g").put("S", "g");
            values.set(":low", low);
            if (high != null) {
                values.set(":high", high);
            }
            String condition = switch (range.operator()) {
                case "EQ" -> "r = :low";
                case "LT" -> "r < :low";
                case "LE" -> "r <= :low";
                case "GT" -> "r > :low";
                case "GE" -> "r >= :low";
                case "BETWEEN" -> "r BETWEEN :low AND :high";
                default -> "begins_with(r, :low)";
            };
            items = pages(null, values, "g = :g AND " + condition, forward, limit);
        }
        assertEquals(items.size(), items.stream().map(item -> item.path("id")).distinct().count());
        return items.stream().map(item -> Integer.valueOf(item.path("id").path("S").asString().split("[xy]")[1])).toList();
    }

    private List<JsonNode> pages(JsonNode keyConditions, JsonNode values, String condition, boolean forward,
                                 Integer limit) {
        List<JsonNode> items = new ArrayList<>();
        JsonNode cursor = null;
        do {
            DynamoDbService.QueryResult page = service.query(TABLE, keyConditions, values, condition, null, limit,
                    forward, INDEX, cursor, null, REGION);
            items.addAll(page.items());
            cursor = page.lastEvaluatedKey();
        } while (cursor != null);
        return items;
    }

    /** The group g and h 0 to 2, each with the sort keys 1a to 3c. */
    private void createMultiAttributeKeyTable() {
        service.createTable(TABLE, List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S"), new AttributeDefinition("g", "S"),
                        new AttributeDefinition("h", "N"), new AttributeDefinition("a", "N"),
                        new AttributeDefinition("b", "S")), 5L, 5L,
                List.of(new GlobalSecondaryIndex(INDEX, List.of(
                        new KeySchemaElement("g", "HASH"), new KeySchemaElement("h", "HASH"),
                        new KeySchemaElement("a", "RANGE"), new KeySchemaElement("b", "RANGE")),
                        null, "ALL", List.of())), REGION);
        for (int h = 0; h < 3; h++) {
            for (int a = 1; a <= 3; a++) {
                for (String b : List.of("a", "b", "c")) {
                    ObjectNode item = mapper.createObjectNode();
                    item.putObject("id").put("S", h + "-" + a + b);
                    item.putObject("g").put("S", "g");
                    item.putObject("h").put("N", String.valueOf(h));
                    item.putObject("a").put("N", String.valueOf(a));
                    item.putObject("b").put("S", b);
                    service.putItem(TABLE, item, REGION);
                }
            }
        }
    }

    private TableDefinition createTable(String sortKeyType) {
        return service.createTable(TABLE, List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S"), new AttributeDefinition("g", "S"),
                        new AttributeDefinition("r", sortKeyType)), 5L, 5L,
                List.of(new GlobalSecondaryIndex(INDEX,
                        List.of(new KeySchemaElement("g", "HASH"), new KeySchemaElement("r", "RANGE")),
                        null, "ALL", List.of())), REGION);
    }

    private void put(String group, String id, JsonNode sortKey) {
        service.putItem(TABLE, item(group, group + "-" + id, sortKey), REGION);
    }

    private ObjectNode item(String group, String id, JsonNode sortKey) {
        ObjectNode item = mapper.createObjectNode();
        item.putObject("id").put("S", id);
        item.putObject("g").put("S", group);
        item.set("r", sortKey);
        return item;
    }

    private ObjectNode value(String type, String text) {
        return mapper.createObjectNode().put(type, "B".equals(type)
                ? Base64.getEncoder().encodeToString(HexFormat.of().parseHex(text)) : text);
    }
}
