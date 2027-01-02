package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static io.floci.aws.testing.DynamoDbRequests.handle;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Answers of DynamoDB in us-east-1. */
class DynamoDbOnDemandLimitsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String KEYS = """
            "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}]""";
    private static final String DEFINITIONS = """
            "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}]""";
    private static final String CAPACITY = """
            "ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}""";
    private static final String ON_DEMAND = """
            "BillingMode":"PAY_PER_REQUEST\"""";

    private final NativeDynamoDbJsonHandler handler = new NativeDynamoDbJsonHandler(
            new DynamoDbService(new InMemoryStorage<>()), null, null, MAPPER);

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"MaxReadRequestUnits":0} | ValidationException | One or more parameter values were invalid: Requested MaxReadRequestUnits for OnDemandThroughput for table is outside of valid range
            {"MaxReadRequestUnits":0,"MaxWriteRequestUnits":0} | ValidationException | One or more parameter values were invalid: Requested MaxReadRequestUnits for OnDemandThroughput for table is outside of valid range
            {"MaxReadRequestUnits":-1,"MaxWriteRequestUnits":0} | ValidationException | One or more parameter values were invalid: Requested MaxWriteRequestUnits for OnDemandThroughput for table is outside of valid range
            {"MaxWriteRequestUnits":-2} | ValidationException | One or more parameter values were invalid: Requested MaxWriteRequestUnits for OnDemandThroughput for table is outside of valid range
            {"MaxReadRequestUnits":40001,"MaxWriteRequestUnits":0} | LimitExceededException | Subscriber limit exceeded: Requested MaxReadRequestUnits for OnDemandThroughput for table exceeds TableMaxReadCapacityUnits of the account in region us-east-1
            {"MaxWriteRequestUnits":4294967297} | LimitExceededException | Subscriber limit exceeded: Requested MaxWriteRequestUnits for OnDemandThroughput for table exceeds TableMaxWriteCapacityUnits of the account in region us-east-1
            {"MaxReadRequestUnits":1000000000001} | ValidationException | Given value 1000000000001 for ReadRequestUnits is out of bounds
            {} | InternalFailure |
            """)
    void updateTableRefusesATableLimitOutOfRange(String limits, String code, String message) {
        create("", ON_DEMAND);

        assertRefused("UpdateTable", tableLimits(limits), code, message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            byPk | {"MaxReadRequestUnits":0} | ValidationException | One or more parameter values were invalid: Requested MaxReadRequestUnits for OnDemandThroughput for index : byPk is outside of valid range
            byPk | {"MaxWriteRequestUnits":40001} | LimitExceededException | Subscriber limit exceeded: Requested MaxWriteRequestUnits for OnDemandThroughput for index : byPk exceeds TableMaxWriteCapacityUnits of the account in region us-east-1
            byPk | {"MaxWriteRequestUnits":1000000000001} | ValidationException | Given value 1000000000001 for WriteRequestUnits is out of bounds for index byPk
            none | {"MaxReadRequestUnits":0} | ValidationException | One or more parameter values were invalid: Requested MaxReadRequestUnits for OnDemandThroughput for index : none is outside of valid range
            """)
    void updateTableRefusesAnIndexLimitOutOfRange(String index, String limits, String code, String message)
            {
        create("", ON_DEMAND);

        assertRefused("UpdateTable", indexLimits(index, limits), code, message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"MaxReadRequestUnits":0} | ValidationException | One or more parameter values were invalid: Requested MaxReadRequestUnits for OnDemandThroughput for index : other is outside of valid range
            {"MaxReadRequestUnits":-1} | ValidationException | One or more parameter values were invalid: Requested MaxReadRequestUnits for OnDemandThroughput for index: other is outside of valid range
            {"MaxReadRequestUnits":4294967297} | LimitExceededException | Subscriber limit exceeded: Requested MaxReadRequestUnits for OnDemandThroughput for index : other exceeds TableMaxReadCapacityUnits of the account in region us-east-1
            """)
    void aNewIndexNeedsALimitInRange(String limits, String code, String message) {
        create("", ON_DEMAND);

        assertRefused("UpdateTable", DEFINITIONS + ",\"GlobalSecondaryIndexUpdates\":[{\"Create\":"
                + index("other", ",\"OnDemandThroughput\":" + limits) + "}]", code, message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"Create":{INDEX,"OnDemandThroughput":{"MaxReadRequestUnits":1000000000001}}} | Given value 1000000000001 for ReadRequestUnits is out of bounds for index other
            {"Create":{INDEX,"OnDemandThroughput":{"MaxReadRequestUnits":1000000000001},"WarmThroughput":{"WriteUnitsPerSecond":1000000000001}}} | Given value 1000000000001 for WriteUnitsPerSecond is out of bounds for index other
            {"Create":{INDEX,"OnDemandThroughput":{"MaxReadRequestUnits":1000000000001},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}} | Requested resource not found: Table: Limits not found
            {"Update":{"IndexName":"byPk","OnDemandThroughput":{"MaxWriteRequestUnits":1000000000001},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}} | Requested resource not found: Table: Limits not found
            {"Create":{INDEX,"OnDemandThroughput":{"MaxReadRequestUnits":1000000000001}}},{"Update":{"IndexName":"byPk","OnDemandThroughput":{"MaxWriteRequestUnits":1000000000001}}} | Given value 1000000000001 for ReadRequestUnits is out of bounds for index other
            """)
    void updateTableChecksTheBoundsOfAnIndexBeforeItLooksUpTheTable(String updates, String message) {
        String index = index("other", "");

        assertEquals(message, DynamoDbRefusals.messageOf("UpdateTable", "{\"TableName\":\"Limits\"," + DEFINITIONS
                + ",\"GlobalSecondaryIndexUpdates\":["
                + updates.replace("INDEX", index.substring(1, index.length() - 1)) + "]}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"MaxReadRequestUnits":-1} | {"MaxReadRequestUnits":-1} | ValidationException | One or more parameter values were invalid: Requested MaxReadRequestUnits for OnDemandThroughput for table is outside of valid range
            {"MaxReadRequestUnits":1000000000001} | {} | LimitExceededException | Subscriber limit exceeded: Requested MaxReadRequestUnits for OnDemandThroughput for table exceeds TableMaxReadCapacityUnits of the account in region us-east-1
            {} | {"MaxWriteRequestUnits":4294967297} | LimitExceededException | Subscriber limit exceeded: Requested MaxWriteRequestUnits for OnDemandThroughput for index : byPk exceeds TableMaxWriteCapacityUnits of the account in region us-east-1
            {} | {"MaxReadRequestUnits":-1,"MaxWriteRequestUnits":0} | ValidationException | One or more parameter values were invalid: Requested MaxReadRequestUnits for OnDemandThroughput for index: byPk is outside of valid range
            {} | {"MaxReadRequestUnits":0,"MaxWriteRequestUnits":-1} | ValidationException | One or more parameter values were invalid: Requested MaxReadRequestUnits for OnDemandThroughput for index : byPk is outside of valid range
            """)
    void createTableRefusesALimitOutOfRange(String table, String index, String code, String message) {
        AwsException refused = assertThrows(AwsException.class,
                () -> create(",\"OnDemandThroughput\":" + index, ON_DEMAND + "," + tableLimits(table)));

        assertEquals(code, refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }

    @Test
    void aProvisionedTableTakesNoOnDemandLimit() {
        create("," + CAPACITY, CAPACITY);
        String refusal = "One or more parameter values were invalid: %s for OnDemandThroughput%s cannot be specified "
                + "when %stable BillingMode is PROVISIONED";

        assertRefused("UpdateTable", tableLimits("{\"MaxReadRequestUnits\":0}"), "ValidationException",
                refusal.formatted("MaxReadRequestUnits", "", "the "));
        assertRefused("UpdateTable", indexLimits("none", "{\"MaxWriteRequestUnits\":5}"), "ValidationException",
                refusal.formatted("MaxWriteRequestUnits", " for index : none", ""));
    }

    @Test
    void anIndexLimitBesideAProvisionedThroughputIsIgnored() {
        String other = ",\"ProvisionedThroughput\":{\"ReadCapacityUnits\":2,\"WriteCapacityUnits\":1}";
        create("," + CAPACITY, CAPACITY);

        call("UpdateTable", DEFINITIONS + ",\"GlobalSecondaryIndexUpdates\":[{\"Create\":" + index("other",
                "," + CAPACITY + ",\"OnDemandThroughput\":{\"MaxReadRequestUnits\":0,\"MaxWriteRequestUnits\":40001}")
                + "}]");
        call("UpdateTable", indexLimits("byPk", "{\"MaxReadRequestUnits\":5}" + other) + other);

        JsonNode table = call("DescribeTable", "").path("Table");
        assertEquals(List.of(), table.findValues("OnDemandThroughput"));
        assertEquals(List.of(2L, 2L, 1L), table.findValues("ReadCapacityUnits").stream().map(JsonNode::asLong).toList());
    }

    @Test
    void aNewIndexLimitIsCheckedBeforeTheBillingSwitchBesideIt() {
        create("," + CAPACITY, CAPACITY);

        assertRefused("UpdateTable", ON_DEMAND + "," + DEFINITIONS + ",\"GlobalSecondaryIndexUpdates\":[{\"Create\":"
                + index("other", ",\"OnDemandThroughput\":{\"MaxReadRequestUnits\":-1}") + "}]", "ValidationException",
                "One or more parameter values were invalid: Requested MaxReadRequestUnits for OnDemandThroughput for "
                        + "index: other is outside of valid range");
    }

    @Test
    void minusOneRemovesALimitAndKeepsTheOther() {
        create(",\"OnDemandThroughput\":{\"MaxReadRequestUnits\":1,\"MaxWriteRequestUnits\":2}",
                ON_DEMAND + "," + tableLimits("{\"MaxReadRequestUnits\":40000,\"MaxWriteRequestUnits\":4}"));

        call("UpdateTable", tableLimits("{\"MaxReadRequestUnits\":-1}"));
        call("UpdateTable", indexLimits("byPk", "{\"MaxWriteRequestUnits\":-1}"));
        assertLimits("{\"MaxWriteRequestUnits\":4}", "{\"MaxReadRequestUnits\":1}");

        call("UpdateTable", tableLimits("{\"MaxWriteRequestUnits\":-1}"));
        call("UpdateTable", indexLimits("byPk", "{\"MaxReadRequestUnits\":-1}"));
        assertLimits("", "");
    }

    @Test
    void aChangeToProvisionedDropsTheLimits() {
        create(",\"OnDemandThroughput\":{\"MaxReadRequestUnits\":1}",
                ON_DEMAND + "," + tableLimits("{\"MaxReadRequestUnits\":3}"));

        call("UpdateTable", "\"BillingMode\":\"PROVISIONED\"," + CAPACITY + ",\"GlobalSecondaryIndexUpdates\":"
                + "[{\"Update\":{\"IndexName\":\"byPk\"," + CAPACITY + "}}]");

        assertLimits("", "");
    }

    private static String tableLimits(String limits) {
        return "\"OnDemandThroughput\":" + limits;
    }

    private static String indexLimits(String name, String limits) {
        return "\"GlobalSecondaryIndexUpdates\":[{\"Update\":{\"IndexName\":\"" + name + "\"," + tableLimits(limits)
                + "}}]";
    }

    private static String index(String name, String more) {
        return "{\"IndexName\":\"" + name + "\"," + KEYS + ",\"Projection\":{\"ProjectionType\":\"ALL\"}" + more + "}";
    }

    private void create(String indexMembers, String tableMembers) {
        call("CreateTable", KEYS + "," + DEFINITIONS + "," + tableMembers + ",\"GlobalSecondaryIndexes\":["
                + index("byPk", indexMembers) + "]");
    }

    private JsonNode call(String action, String members) {
        String table = "{\"TableName\":\"Limits\"" + (members.isEmpty() ? "" : ",") + members + "}";
        return handle(handler, action, MAPPER.readTree(table), REGION);
    }

    private void assertRefused(String action, String members, String code, String message) {
        AwsException refused = assertThrows(AwsException.class, () -> call(action, members));
        assertEquals(code, refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }

    private void assertLimits(String table, String index) {
        JsonNode described = call("DescribeTable", "").path("Table");
        assertEquals(table, described.path("OnDemandThroughput").toString());
        assertEquals(index, described.path("GlobalSecondaryIndexes").path(0).path("OnDemandThroughput").toString());
    }
}
