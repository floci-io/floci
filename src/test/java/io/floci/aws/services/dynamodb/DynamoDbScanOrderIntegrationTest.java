package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.LocalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.Projection;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ReturnConsumedCapacity;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A Scan reads partitions in the order of the hash of their key and charges the physical partitions it passes.
 * The expected pages were recorded on DynamoDB with the table and items below, each page as its items
 * (partition key/sort key), a plus when it has a LastEvaluatedKey, and its consumed capacity.
 */
@QuarkusTest
class DynamoDbScanOrderIntegrationTest {

    private static final String TABLE = "scan-order-" + UUID.randomUUID();
    private static final String QUERY_TABLE = "query-multi-" + UUID.randomUUID();
    private static final String TIE_TABLE = "tie-order-" + UUID.randomUUID();
    private static final int MAX_PAGES = 45;
    private static final Map<String, List<List<String>>> TIE_INDEXES = new LinkedHashMap<>();

    static {
        TIE_INDEXES.put("none", List.of(List.of("g"), List.of()));
        TIE_INDEXES.put("gSk", List.of(List.of("g"), List.of("sk")));
        TIE_INDEXES.put("gPk", List.of(List.of("g"), List.of("pk")));
        TIE_INDEXES.put("onPk", List.of(List.of("pk"), List.of()));
        TIE_INDEXES.put("pkR", List.of(List.of("pk"), List.of("r")));
        TIE_INDEXES.put("onSk", List.of(List.of("sk"), List.of()));
        TIE_INDEXES.put("skPk", List.of(List.of("sk"), List.of("pk")));
        TIE_INDEXES.put("hashPk", List.of(List.of("g", "pk"), List.of()));
        TIE_INDEXES.put("hashSk", List.of(List.of("g", "sk"), List.of("r")));
        TIE_INDEXES.put("rangeSk", List.of(List.of("g"), List.of("r", "sk")));
        TIE_INDEXES.put("rangePk", List.of(List.of("g"), List.of("r", "pk")));
    }

    private static DynamoDbClient client;

    record Walk(String name, String index, Integer limit, Integer segment, Integer totalSegments,
                Map<String, AttributeValue> start, String pages) {
        @Override
        public String toString() {
            return name;
        }
    }

    record SortKeys(String type, List<String> values, String start, List<String> scan, List<String> scanFrom) {
        @Override
        public String toString() {
            return type;
        }
    }

    record TieWalk(String name, String index, Map<String, AttributeValue> values, String rows) {
        @Override
        public String toString() {
            return name;
        }
    }

    // RestAssured installs the port per test, so the tables are made before the first test and not in a @BeforeAll.
    @BeforeEach
    void createTables() {
        if (client != null) {
            return;
        }
        client = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1);
        Projection all = Projection.builder().projectionType(ProjectionType.ALL).build();
        client.createTable(CreateTableRequest.builder().tableName(TABLE).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(definition("pk", ScalarAttributeType.S), definition("sk", ScalarAttributeType.N),
                        definition("g", ScalarAttributeType.S), definition("h", ScalarAttributeType.N),
                        definition("gs", ScalarAttributeType.N), definition("l", ScalarAttributeType.S))
                .keySchema(element("pk", KeyType.HASH), element("sk", KeyType.RANGE))
                .localSecondaryIndexes(LocalSecondaryIndex.builder().indexName("lsi")
                        .keySchema(element("pk", KeyType.HASH), element("l", KeyType.RANGE)).projection(all).build())
                .globalSecondaryIndexes(
                        GlobalSecondaryIndex.builder().indexName("gsi")
                                .keySchema(element("g", KeyType.HASH), element("gs", KeyType.RANGE))
                                .projection(all).build(),
                        GlobalSecondaryIndex.builder().indexName("gho")
                                .keySchema(element("g", KeyType.HASH)).projection(all).build(),
                        GlobalSecondaryIndex.builder().indexName("gmulti")
                                .keySchema(element("g", KeyType.HASH), element("h", KeyType.HASH),
                                        element("gs", KeyType.RANGE))
                                .projection(all).build())
                .build());
        int i = 0;
        for (String pk : List.of("a", "b", "c", "d", "e", "f", "g", "h")) {
            for (int sk : pk.compareTo("e") < 0 ? new int[] {10, 9, -1} : new int[] {2, 100}) {
                Map<String, AttributeValue> item = new HashMap<>(key("pk", pk, "sk", sk, "x", i));
                if (i % 5 != 4) {
                    item.putAll(key("g", "g" + (i % 4), "h", i % 3, "gs", new int[] {10, 9, 10}[i % 3]));
                }
                if (i % 4 != 3) {
                    item.putAll(key("l", "l" + (i % 2)));
                }
                client.putItem(r -> r.tableName(TABLE).item(item));
                i++;
            }
        }
        createTieTable();
    }

    @AfterAll
    static void deleteTables() {
        try {
            client.deleteTable(r -> r.tableName(TABLE));
        } finally {
            try {
                client.deleteTable(r -> r.tableName(TIE_TABLE));
            } finally {
                client.close();
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource({"orders", "segments", "startKeys", "segmentErrors"})
    void scanWalksTheWayDynamoDbDoes(Walk walk) {
        assertEquals(walk.pages(), walkOf(walk));
    }

    @Test
    void tableScanPagesThroughOnePartitionInSortKeyOrderFromAStartKeyThatNamesNoItem() {
        String table = "one-partition-" + UUID.randomUUID();
        client.createTable(CreateTableRequest.builder().tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(definition("pk", ScalarAttributeType.S), definition("sk", ScalarAttributeType.N))
                .keySchema(element("pk", KeyType.HASH), element("sk", KeyType.RANGE)).build());
        try {
            for (String sk : List.of("100", "-9", "0.5", "10", "-10", "9", "0")) {
                client.putItem(r -> r.tableName(table).item(Map.of("pk", AttributeValue.builder().s("p").build(),
                        "sk", AttributeValue.builder().n(sk).build())));
            }

            assertEquals(List.of("-10", "-9", "0", "0.5", "9", "10", "100"), sortKeysOf(table, null));
            assertEquals(List.of("9", "10", "100"), sortKeysOf(table, key("pk", "p", "sk", 5)));
        } finally {
            client.deleteTable(r -> r.tableName(table));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("sortKeySets")
    void tableScanOrdersSortKeysOfOnePartitionLikeDynamoDb(SortKeys set) {
        String table = "sort-keys-" + UUID.randomUUID();
        client.createTable(CreateTableRequest.builder().tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(definition("pk", ScalarAttributeType.S),
                        definition("sk", ScalarAttributeType.fromValue(set.type())))
                .keySchema(element("pk", KeyType.HASH), element("sk", KeyType.RANGE)).build());
        try {
            for (String value : set.values()) {
                client.putItem(r -> r.tableName(table).item(Map.of("pk", AttributeValue.builder().s("p").build(),
                        "sk", sortKey(set.type(), value))));
            }

            assertEquals(set.scan().stream().map(v -> normalized(set.type(), v)).toList(),
                    sortKeysOf(table, null).stream().map(v -> normalized(set.type(), v)).toList());
            assertEquals(set.scanFrom().stream().map(v -> normalized(set.type(), v)).toList(),
                    sortKeysOf(table, Map.of("pk", AttributeValue.builder().s("p").build(),
                            "sk", sortKey(set.type(), set.start())), false).stream()
                            .map(v -> normalized(set.type(), v)).toList());
        } finally {
            client.deleteTable(r -> r.tableName(table));
        }
    }

    private static AttributeValue sortKey(String type, String value) {
        return switch (type) {
            case "N" -> AttributeValue.builder().n(value).build();
            case "B" -> AttributeValue.builder().b(SdkBytes.fromByteArray(HexFormat.of().parseHex(value))).build();
            default -> AttributeValue.builder().s(value).build();
        };
    }

    private static String normalized(String type, String value) {
        return "N".equals(type) ? new BigDecimal(value).stripTrailingZeros().toPlainString() : value;
    }

    private static List<String> sortKeysOf(String table, Map<String, AttributeValue> start) {
        return sortKeysOf(table, start, true);
    }

    private static List<String> sortKeysOf(String table, Map<String, AttributeValue> start, boolean onePerPage) {
        List<String> sortKeys = new ArrayList<>();
        do {
            Map<String, AttributeValue> from = start;
            ScanResponse response = client.scan(r -> r.tableName(table).limit(onePerPage ? 1 : null)
                    .exclusiveStartKey(from));
            response.items().forEach(item -> sortKeys.add(sortKeyText(item.get("sk"))));
            start = response.hasLastEvaluatedKey() && !response.lastEvaluatedKey().isEmpty()
                    ? response.lastEvaluatedKey() : null;
        } while (start != null && sortKeys.size() < MAX_PAGES);
        return sortKeys;
    }

    private static String sortKeyText(AttributeValue sortKey) {
        if (sortKey.n() != null) {
            return sortKey.n();
        }
        return sortKey.s() != null ? sortKey.s() : HexFormat.of().formatHex(sortKey.b().asByteArray());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("tieWalks")
    void rowsTiedOnAnIndexKeyFollowTheHashOfTheTableKeyTheIndexLeavesOut(TieWalk walk) {
        assertEquals(walk.rows(), tieRows(walk));
    }

    @Test
    void queryOfAnIndexWithSeveralPartitionAndSortKeyAttributesPagesThrough() {
        Projection all = Projection.builder().projectionType(ProjectionType.ALL).build();
        client.createTable(CreateTableRequest.builder().tableName(QUERY_TABLE).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(definition("id", ScalarAttributeType.S), definition("ha", ScalarAttributeType.S),
                        definition("hb", ScalarAttributeType.S), definition("ra", ScalarAttributeType.N),
                        definition("rb", ScalarAttributeType.N))
                .keySchema(element("id", KeyType.HASH))
                .globalSecondaryIndexes(GlobalSecondaryIndex.builder().indexName("multi")
                        .keySchema(element("ha", KeyType.HASH), element("hb", KeyType.HASH),
                                element("ra", KeyType.RANGE), element("rb", KeyType.RANGE))
                        .projection(all).build())
                .build());
        try {
            int id = 0;
            for (int[] sort : new int[][] {{2, 1}, {1, 3}, {1, 1}, {1, 2}}) {
                String itemId = "i" + id++;
                client.putItem(r -> r.tableName(QUERY_TABLE)
                        .item(key("id", itemId, "ha", "x", "hb", "y", "ra", sort[0], "rb", sort[1])));
            }
            client.putItem(r -> r.tableName(QUERY_TABLE)
                    .item(key("id", "other", "ha", "x", "hb", "z", "ra", 0, "rb", 0)));

            List<String> order = new ArrayList<>();
            Map<String, AttributeValue> start = null;
            do {
                Map<String, AttributeValue> from = start;
                QueryResponse response = client.query(r -> r.tableName(QUERY_TABLE).indexName("multi").limit(1)
                        .keyConditionExpression("ha = :a AND hb = :b")
                        .expressionAttributeValues(key(":a", "x", ":b", "y")).exclusiveStartKey(from));
                for (Map<String, AttributeValue> item : response.items()) {
                    order.add(item.get("ra").n() + "/" + item.get("rb").n());
                }
                start = response.hasLastEvaluatedKey() && !response.lastEvaluatedKey().isEmpty()
                        ? response.lastEvaluatedKey() : null;
            } while (start != null && order.size() < MAX_PAGES);
            assertEquals(List.of("1/1", "1/2", "1/3", "2/1"), order);
        } finally {
            client.deleteTable(r -> r.tableName(QUERY_TABLE));
        }
    }

    static Stream<Walk> orders() {
        return Stream.of(
                walk("T. L0", null, null, null, null, null,
                        "[h/2 h/100 f/2 f/100 b/-1 b/9 b/10 c/-1 c/9 c/10 d/-1 d/9 d/10 g/2 g/100 e/2 e/100 a/-1 a/9 a/10] 2"),
                walk("T. L3", null, 3, null, null, null,
                        "[h/2 h/100 f/2]+ 1 ; [f/100 b/-1 b/9]+ 0.5 ; [b/10 c/-1 c/9]+ 1 ; [c/10 d/-1 d/9]+ 0.5 ; [d/10 g/2 g/100]+ 1 ; [e/2 e/100 a/-1]+ 0.5 ; [a/9 a/10] 0.5"),
                walk("T. L5", null, 5, null, null, null,
                        "[h/2 h/100 f/2 f/100 b/-1]+ 1 ; [b/9 b/10 c/-1 c/9 c/10]+ 1 ; [d/-1 d/9 d/10 g/2 g/100]+ 1 ; [e/2 e/100 a/-1 a/9 a/10]+ 0.5 ; [] 0.5"),
                walk("T.lsi L0", "lsi", null, null, null, null,
                        "[h/2 f/2 b/9 b/-1 c/-1 c/10 d/9 d/10 g/2 g/100 e/2 e/100 a/-1 a/10 a/9] 2"),
                walk("T.lsi L3", "lsi", 3, null, null, null,
                        "[h/2 f/2 b/9]+ 1 ; [b/-1 c/-1 c/10]+ 1 ; [d/9 d/10 g/2]+ 1 ; [g/100 e/2 e/100]+ 0.5 ; [a/-1 a/10 a/9]+ 0.5 ; [] 0.5"),
                walk("T.lsi L5", "lsi", 5, null, null, null,
                        "[h/2 f/2 b/9 b/-1 c/-1]+ 1.5 ; [c/10 d/9 d/10 g/2 g/100]+ 1 ; [e/2 e/100 a/-1 a/10 a/9]+ 0.5 ; [] 0.5"),
                walk("T.gsi L0", "gsi", null, null, null, null,
                        "[d/9 c/10 h/2 a/-1 g/2 a/10 c/-1 e/2 e/100 a/9 b/-1 g/100 c/9 b/10 f/100 d/-1] 2"),
                walk("T.gsi L3", "gsi", 3, null, null, null,
                        "[d/9 c/10 h/2]+ 0.5 ; [a/-1 g/2 a/10]+ 1 ; [c/-1 e/2 e/100]+ 1 ; [a/9 b/-1 g/100]+ 0.5 ; [c/9 b/10 f/100]+ 1 ; [d/-1] 0.5"),
                walk("T.gsi L5", "gsi", 5, null, null, null,
                        "[d/9 c/10 h/2 a/-1 g/2]+ 1 ; [a/10 c/-1 e/2 e/100 a/9]+ 1 ; [b/-1 g/100 c/9 b/10 f/100]+ 1 ; [d/-1] 0.5"),
                walk("T.gho L0", "gho", null, null, null, null,
                        "[c/10 h/2 a/-1 d/9 a/10 g/2 c/-1 e/2 b/-1 e/100 g/100 a/9 b/10 f/100 d/-1 c/9] 2"),
                walk("T.gho L3", "gho", 3, null, null, null,
                        "[c/10 h/2 a/-1]+ 0.5 ; [d/9 a/10 g/2]+ 1 ; [c/-1 e/2 b/-1]+ 1 ; [e/100 g/100 a/9]+ 0.5 ; [b/10 f/100 d/-1]+ 1 ; [c/9] 0.5"),
                walk("T.gho L5", "gho", 5, null, null, null,
                        "[c/10 h/2 a/-1 d/9 a/10]+ 1 ; [g/2 c/-1 e/2 b/-1 e/100]+ 1 ; [g/100 a/9 b/10 f/100 d/-1]+ 1 ; [c/9] 0.5"),
                walk("T.gmulti L0", "gmulti", null, null, null, null,
                        "[d/-1 b/-1 g/100 e/100 a/9 a/10 e/2 c/9 a/-1 g/2 d/9 b/10 f/100 c/-1 c/10 h/2] 2"),
                walk("T.gmulti L3", "gmulti", 3, null, null, null,
                        "[d/-1 b/-1 g/100]+ 0.5 ; [e/100 a/9 a/10]+ 0.5 ; [e/2 c/9 a/-1]+ 1.5 ; [g/2 d/9 b/10]+ 1 ; [f/100 c/-1 c/10]+ 0.5 ; [h/2] 0.5"),
                walk("T.gmulti L5", "gmulti", 5, null, null, null,
                        "[d/-1 b/-1 g/100 e/100 a/9]+ 0.5 ; [a/10 e/2 c/9 a/-1 g/2]+ 1.5 ; [d/9 b/10 f/100 c/-1 c/10]+ 1 ; [h/2] 0.5"));
    }

    static Stream<Walk> segments() {
        return Stream.of(
                walk("T. seg 0/2", null, null, 0, 2, null,
                        "[h/2 h/100 f/2 f/100 b/-1 b/9 b/10] 1.5"),
                walk("T. seg 1/2", null, null, 1, 2, null,
                        "[c/-1 c/9 c/10 d/-1 d/9 d/10 g/2 g/100 e/2 e/100 a/-1 a/9 a/10] 1"),
                walk("T. seg 2/5", null, null, 2, 5, null,
                        "[c/-1 c/9 c/10] 1"),
                walk("T. seg 3/7", null, null, 3, 7, null,
                        "[] 1"),
                walk("T. seg 2/8", null, null, 2, 8, null,
                        "[h/2 h/100 f/2 f/100] 1"),
                walk("T. seg 8/16", null, null, 8, 16, null,
                        "[] 1"),
                walk("T. seg 0/3 L1", null, 1, 0, 3, null,
                        "[h/2]+ 1 ; [h/100]+ 0.5 ; [f/2]+ 0.5 ; [f/100] 0.5"),
                walk("T. seg 1/3 L1", null, 1, 1, 3, null,
                        "[b/-1]+ 0.5 ; [b/9]+ 0.5 ; [b/10]+ 0.5 ; [c/-1]+ 1 ; [c/9]+ 0.5 ; [c/10] 0.5"));
    }

    static Stream<Walk> startKeys() {
        return Stream.of(
                walk("T. esk q1(p0) L0", null, null, null, null, key("pk", "q1", "sk", 5),
                        "[h/2 h/100 f/2 f/100 b/-1 b/9 b/10 c/-1 c/9 c/10 d/-1 d/9 d/10 g/2 g/100 e/2 e/100 a/-1 a/9 a/10] 2"),
                walk("T. esk q4(p1) L0", null, null, null, null, key("pk", "q4", "sk", 5),
                        "[f/2 f/100 b/-1 b/9 b/10 c/-1 c/9 c/10 d/-1 d/9 d/10 g/2 g/100 e/2 e/100 a/-1 a/9 a/10] 1.5"),
                walk("T. esk q7(p2) L0", null, null, null, null, key("pk", "q7", "sk", 5),
                        "[d/-1 d/9 d/10 g/2 g/100 e/2 e/100 a/-1 a/9 a/10] 1"),
                walk("T.gsi esk a/5 g0/10", "gsi", null, null, null, key("pk", "a", "sk", 5, "g", "g0", "gs", 10),
                        "[e/2 e/100 a/9 b/-1 g/100 c/9 b/10 f/100 d/-1] 1.5"),
                walk("T.gsi esk zz/5 g0/10", "gsi", null, null, null, key("pk", "zz", "sk", 5, "g", "g0", "gs", 10),
                        "[a/10 c/-1 e/2 e/100 a/9 b/-1 g/100 c/9 b/10 f/100 d/-1] 1.5"));
    }

    static Stream<Walk> segmentErrors() {
        return Stream.of(
                walk("T. esk q0(p3) seg 0/2", null, null, 0, 2, key("pk", "q0", "sk", 5),
                        "ValidationException: The provided starting key is invalid: Invalid ExclusiveStartKey. Please use ExclusiveStartKey with correct Segment. TotalSegments: 2 Segment: 0"),
                walk("T. esk q1(p0) seg 1/2", null, null, 1, 2, key("pk", "q1", "sk", 5),
                        "ValidationException: The provided starting key is invalid: Invalid ExclusiveStartKey. Please use ExclusiveStartKey with correct Segment. TotalSegments: 2 Segment: 1"),
                walk("T.gsi esk q1(p0) seg 1/2", "gsi", null, 1, 2, key("pk", "a", "sk", 5, "g", "q1", "gs", 1),
                        "ValidationException: The provided starting key is invalid: Invalid ExclusiveStartKey. Please use ExclusiveStartKey with correct Segment. TotalSegments: 2 Segment: 1"));
    }

    static Stream<SortKeys> sortKeySets() {
        return Stream.of(
                new SortKeys("S", List.of(
                        "\ud83d\ude00",
                        "a",
                        "\uff21",
                        "a#b",
                        "a\\b",
                        "ab",
                        "A",
                        "\ue000",
                        "\udbff\udfff",
                        "\u00e9",
                        "a "),
                        "a!",
                        List.of(
                        "A",
                        "a",
                        "a ",
                        "a#b",
                        "a\\b",
                        "ab",
                        "\u00e9",
                        "\ue000",
                        "\uff21",
                        "\ud83d\ude00",
                        "\udbff\udfff"),
                        List.of(
                        "a#b",
                        "a\\b",
                        "ab",
                        "\u00e9",
                        "\ue000",
                        "\uff21",
                        "\ud83d\ude00",
                        "\udbff\udfff")),
                new SortKeys("N", List.of(
                        "100",
                        "-9",
                        "0",
                        "10",
                        "9",
                        "-10",
                        "0.5",
                        "1E-130",
                        "-1E-130",
                        "9.9E+125",
                        "-9.9E+125",
                        "12345678901234567890123456789012345678",
                        "-1",
                        "-1.5"),
                        "5",
                        List.of(
                        "-990000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000",
                        "-10",
                        "-9",
                        "-1.5",
                        "-1",
                        "-0.0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000001",
                        "0",
                        "0.0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000001",
                        "0.5",
                        "9",
                        "10",
                        "100",
                        "12345678901234567890123456789012345678",
                        "990000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"),
                        List.of(
                        "9",
                        "10",
                        "100",
                        "12345678901234567890123456789012345678",
                        "990000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000")),
                new SortKeys("B", List.of(
                        "80",
                        "00ff",
                        "ff",
                        "00",
                        "7f",
                        "ff00"),
                        "01",
                        List.of(
                        "00",
                        "00ff",
                        "7f",
                        "80",
                        "ff",
                        "ff00"),
                        List.of(
                        "7f",
                        "80",
                        "ff",
                        "ff00")));
    }

    static Stream<TieWalk> tieWalks() {
        return Stream.of(
                new TieWalk("scan none", "none", null,
                        "e/-3 c/10 a/10 e/10 d/10 b/10 e/7 b/1.5 f/-3 a/0 b/7 a/200 f/10 f/7 b/-3 c/0 a/1.5 c/1.5 c/7 e/1.5 a/-3 c/200 b/0 f/0 c/-3 d/-3 d/7 d/0 f/1.5 d/200 f/200 e/200 e/0 b/200 d/1.5 a/7"),
                new TieWalk("scan gSk", "gSk", null,
                        "f/-3 b/-3 c/-3 d/-3 e/-3 a/-3 f/0 b/0 c/0 d/0 e/0 a/0 f/1.5 b/1.5 c/1.5 d/1.5 e/1.5 a/1.5 f/7 b/7 c/7 d/7 e/7 a/7 f/10 b/10 c/10 d/10 e/10 a/10 f/200 b/200 c/200 d/200 e/200 a/200"),
                new TieWalk("scan gPk", "gPk", null,
                        "a/7 a/200 a/10 a/1.5 a/-3 a/0 b/7 b/200 b/10 b/1.5 b/-3 b/0 c/7 c/200 c/10 c/1.5 c/-3 c/0 d/7 d/200 d/10 d/1.5 d/-3 d/0 e/7 e/200 e/10 e/1.5 e/-3 e/0 f/7 f/200 f/10 f/1.5 f/-3 f/0"),
                new TieWalk("scan onPk", "onPk", null,
                        "f/7 f/200 f/10 f/1.5 f/-3 f/0 b/7 b/200 b/10 b/1.5 b/-3 b/0 c/7 c/200 c/10 c/1.5 c/-3 c/0 d/7 d/200 d/10 d/1.5 d/-3 d/0 e/7 e/200 e/10 e/1.5 e/-3 e/0 a/7 a/200 a/10 a/1.5 a/-3 a/0"),
                new TieWalk("scan pkR", "pkR", null,
                        "f/7 f/200 f/10 f/1.5 f/-3 f/0 b/7 b/200 b/10 b/1.5 b/-3 b/0 c/7 c/200 c/10 c/1.5 c/-3 c/0 d/7 d/200 d/10 d/1.5 d/-3 d/0 e/7 e/200 e/10 e/1.5 e/-3 e/0 a/7 a/200 a/10 a/1.5 a/-3 a/0"),
                new TieWalk("scan onSk", "onSk", null,
                        "f/7 b/7 c/7 d/7 e/7 a/7 f/200 b/200 c/200 d/200 e/200 a/200 f/10 b/10 c/10 d/10 e/10 a/10 f/1.5 b/1.5 c/1.5 d/1.5 e/1.5 a/1.5 f/-3 b/-3 c/-3 d/-3 e/-3 a/-3 f/0 b/0 c/0 d/0 e/0 a/0"),
                new TieWalk("scan skPk", "skPk", null,
                        "a/7 b/7 c/7 d/7 e/7 f/7 a/200 b/200 c/200 d/200 e/200 f/200 a/10 b/10 c/10 d/10 e/10 f/10 a/1.5 b/1.5 c/1.5 d/1.5 e/1.5 f/1.5 a/-3 b/-3 c/-3 d/-3 e/-3 f/-3 a/0 b/0 c/0 d/0 e/0 f/0"),
                new TieWalk("scan hashPk", "hashPk", null,
                        "c/7 c/200 c/10 c/1.5 c/-3 c/0 b/7 b/200 b/10 b/1.5 b/-3 b/0 a/7 a/200 a/10 a/1.5 a/-3 a/0 e/7 e/200 e/10 e/1.5 e/-3 e/0 f/7 f/200 f/10 f/1.5 f/-3 f/0 d/7 d/200 d/10 d/1.5 d/-3 d/0"),
                new TieWalk("scan hashSk", "hashSk", null,
                        "f/7 b/7 c/7 d/7 e/7 a/7 f/200 b/200 c/200 d/200 e/200 a/200 f/10 b/10 c/10 d/10 e/10 a/10 f/1.5 b/1.5 c/1.5 d/1.5 e/1.5 a/1.5 f/0 b/0 c/0 d/0 e/0 a/0 f/-3 b/-3 c/-3 d/-3 e/-3 a/-3"),
                new TieWalk("scan rangeSk", "rangeSk", null,
                        "f/-3 b/-3 c/-3 d/-3 e/-3 a/-3 f/0 b/0 c/0 d/0 e/0 a/0 f/1.5 b/1.5 c/1.5 d/1.5 e/1.5 a/1.5 f/7 b/7 c/7 d/7 e/7 a/7 f/10 b/10 c/10 d/10 e/10 a/10 f/200 b/200 c/200 d/200 e/200 a/200"),
                new TieWalk("scan rangePk", "rangePk", null,
                        "a/7 a/200 a/10 a/1.5 a/-3 a/0 b/7 b/200 b/10 b/1.5 b/-3 b/0 c/7 c/200 c/10 c/1.5 c/-3 c/0 d/7 d/200 d/10 d/1.5 d/-3 d/0 e/7 e/200 e/10 e/1.5 e/-3 e/0 f/7 f/200 f/10 f/1.5 f/-3 f/0"),
                new TieWalk("query none", "none", key("g", "g"),
                        "e/-3 c/10 a/10 e/10 d/10 b/10 e/7 b/1.5 f/-3 a/0 b/7 a/200 f/10 f/7 b/-3 c/0 a/1.5 c/1.5 c/7 e/1.5 a/-3 c/200 b/0 f/0 c/-3 d/-3 d/7 d/0 f/1.5 d/200 f/200 e/200 e/0 b/200 d/1.5 a/7"),
                new TieWalk("query gSk", "gSk", key("g", "g"),
                        "f/-3 b/-3 c/-3 d/-3 e/-3 a/-3 f/0 b/0 c/0 d/0 e/0 a/0 f/1.5 b/1.5 c/1.5 d/1.5 e/1.5 a/1.5 f/7 b/7 c/7 d/7 e/7 a/7 f/10 b/10 c/10 d/10 e/10 a/10 f/200 b/200 c/200 d/200 e/200 a/200"),
                new TieWalk("query gPk", "gPk", key("g", "g"),
                        "a/7 a/200 a/10 a/1.5 a/-3 a/0 b/7 b/200 b/10 b/1.5 b/-3 b/0 c/7 c/200 c/10 c/1.5 c/-3 c/0 d/7 d/200 d/10 d/1.5 d/-3 d/0 e/7 e/200 e/10 e/1.5 e/-3 e/0 f/7 f/200 f/10 f/1.5 f/-3 f/0"),
                new TieWalk("query onPk", "onPk", key("pk", "a"),
                        "a/7 a/200 a/10 a/1.5 a/-3 a/0"),
                new TieWalk("query pkR", "pkR", key("pk", "b"),
                        "b/7 b/200 b/10 b/1.5 b/-3 b/0"),
                new TieWalk("query onSk", "onSk", key("sk", 7),
                        "f/7 b/7 c/7 d/7 e/7 a/7"),
                new TieWalk("query hashPk", "hashPk", key("g", "g", "pk", "c"),
                        "c/7 c/200 c/10 c/1.5 c/-3 c/0"),
                new TieWalk("query hashSk", "hashSk", key("g", "g", "sk", 0),
                        "f/0 b/0 c/0 d/0 e/0 a/0"),
                new TieWalk("query rangeSk", "rangeSk", key("g", "g"),
                        "f/-3 b/-3 c/-3 d/-3 e/-3 a/-3 f/0 b/0 c/0 d/0 e/0 a/0 f/1.5 b/1.5 c/1.5 d/1.5 e/1.5 a/1.5 f/7 b/7 c/7 d/7 e/7 a/7 f/10 b/10 c/10 d/10 e/10 a/10 f/200 b/200 c/200 d/200 e/200 a/200"),
                new TieWalk("query rangePk", "rangePk", key("g", "g"),
                        "a/7 a/200 a/10 a/1.5 a/-3 a/0 b/7 b/200 b/10 b/1.5 b/-3 b/0 c/7 c/200 c/10 c/1.5 c/-3 c/0 d/7 d/200 d/10 d/1.5 d/-3 d/0 e/7 e/200 e/10 e/1.5 e/-3 e/0 f/7 f/200 f/10 f/1.5 f/-3 f/0"));
    }

    private static void createTieTable() {
        Projection all = Projection.builder().projectionType(ProjectionType.ALL).build();
        List<GlobalSecondaryIndex> indexes = new ArrayList<>();
        TIE_INDEXES.forEach((name, keys) -> {
            List<KeySchemaElement> schema = new ArrayList<>();
            keys.get(0).forEach(attribute -> schema.add(element(attribute, KeyType.HASH)));
            keys.get(1).forEach(attribute -> schema.add(element(attribute, KeyType.RANGE)));
            indexes.add(GlobalSecondaryIndex.builder().indexName(name).keySchema(schema).projection(all).build());
        });
        client.createTable(CreateTableRequest.builder().tableName(TIE_TABLE).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(definition("pk", ScalarAttributeType.S), definition("sk", ScalarAttributeType.N),
                        definition("g", ScalarAttributeType.S), definition("r", ScalarAttributeType.S))
                .keySchema(element("pk", KeyType.HASH), element("sk", KeyType.RANGE))
                .globalSecondaryIndexes(indexes).build());
        String[] sortKeys = {"-3", "0", "1.5", "10", "200", "7"};
        for (int i = 0; i < 36; i++) {
            Map<String, AttributeValue> item = key("pk", String.valueOf("abcdef".charAt(i % 6)), "g", "g", "r", "r");
            item.put("sk", AttributeValue.builder().n(sortKeys[i / 6]).build());
            client.putItem(r -> r.tableName(TIE_TABLE).item(item));
        }
    }

    private static String tieRows(TieWalk walk) {
        List<String> labels = new ArrayList<>();
        Map<String, AttributeValue> start = null;
        do {
            Map<String, AttributeValue> from = start;
            List<Map<String, AttributeValue>> items;
            if (walk.values() == null) {
                ScanResponse response = client.scan(r -> r.tableName(TIE_TABLE).indexName(walk.index())
                        .exclusiveStartKey(from));
                items = response.items();
                start = response.hasLastEvaluatedKey() && !response.lastEvaluatedKey().isEmpty()
                        ? response.lastEvaluatedKey() : null;
            } else {
                List<String> names = new ArrayList<>(walk.values().keySet());
                QueryResponse response = client.query(r -> r.tableName(TIE_TABLE).indexName(walk.index()).limit(5)
                        .keyConditionExpression(String.join(" AND ", names.stream().map(n -> "#" + n + " = :" + n).toList()))
                        .expressionAttributeNames(names.stream().collect(Collectors.toMap(n -> "#" + n, n -> n)))
                        .expressionAttributeValues(names.stream().collect(Collectors.toMap(n -> ":" + n, walk.values()::get)))
                        .exclusiveStartKey(from));
                items = response.items();
                start = response.hasLastEvaluatedKey() && !response.lastEvaluatedKey().isEmpty()
                        ? response.lastEvaluatedKey() : null;
            }
            items.forEach(item -> labels.add(item.get("pk").s() + "/" + item.get("sk").n()));
        } while (start != null && labels.size() < MAX_PAGES * 5);
        return String.join(" ", labels);
    }

    private static String walkOf(Walk walk) {
        List<String> pages = new ArrayList<>();
        Map<String, AttributeValue> start = walk.start();
        for (int i = 0; i < MAX_PAGES; i++) {
            Map<String, AttributeValue> from = start;
            ScanResponse response;
            try {
                response = client.scan(r -> r.tableName(TABLE).indexName(walk.index()).limit(walk.limit())
                        .segment(walk.segment()).totalSegments(walk.totalSegments()).exclusiveStartKey(from)
                        .returnConsumedCapacity(ReturnConsumedCapacity.TOTAL));
            } catch (DynamoDbException e) {
                pages.add(e.awsErrorDetails().errorCode() + ": " + e.awsErrorDetails().errorMessage());
                break;
            }
            start = response.hasLastEvaluatedKey() && !response.lastEvaluatedKey().isEmpty()
                    ? response.lastEvaluatedKey() : null;
            List<String> labels = response.items().stream()
                    .map(item -> item.get("pk").s() + "/" + item.get("sk").n()).toList();
            double units = response.consumedCapacity().capacityUnits();
            pages.add("[" + String.join(" ", labels) + "]" + (start == null ? "" : "+") + " "
                    + (units == Math.rint(units) ? String.valueOf((long) units) : String.valueOf(units)));
            if (start == null) {
                break;
            }
        }
        return String.join(" ; ", pages);
    }

    private static Walk walk(String name, String index, Integer limit, Integer segment, Integer totalSegments,
                             Map<String, AttributeValue> start, String pages) {
        return new Walk(name, index, limit, segment, totalSegments, start, pages);
    }

    // A String value becomes an S attribute and a number an N attribute.
    private static Map<String, AttributeValue> key(Object... namesAndValues) {
        Map<String, AttributeValue> attributes = new HashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            Object value = namesAndValues[i + 1];
            attributes.put((String) namesAndValues[i], value instanceof String text
                    ? AttributeValue.builder().s(text).build()
                    : AttributeValue.builder().n(String.valueOf(value)).build());
        }
        return attributes;
    }

    private static AttributeDefinition definition(String name, ScalarAttributeType type) {
        return AttributeDefinition.builder().attributeName(name).attributeType(type).build();
    }

    private static KeySchemaElement element(String name, KeyType type) {
        return KeySchemaElement.builder().attributeName(name).keyType(type).build();
    }
}
