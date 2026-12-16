package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.DynamoDbStreamRecord;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbUpdateMissingItemTest {

    private static final String REGION = "us-east-1";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private DynamoDbService service;
    private DynamoDbStreamService streams;
    private NativeDynamoDbJsonHandler handler;
    private String streamArn;

    @BeforeEach
    void setUp() {
        streams = new DynamoDbStreamService(mapper, new InMemoryStorage<>());
        service = new DynamoDbService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), streams, null,
                new DynamoDbService.TableStateWindows(0, 0, 0, 0, 2_000, new ManualWindowTimer()));
        handler = new NativeDynamoDbJsonHandler(service, streams, null, mapper);
        JsonNode created = call("CreateTable", """
                {"TableName": "Tbl",
                 "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                 "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                 "BillingMode": "PAY_PER_REQUEST",
                 "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "NEW_AND_OLD_IMAGES"}}
                """);
        streamArn = created.get("TableDescription").get("LatestStreamArn").asText();
        call("CreateTable", """
                {"TableName": "Idx",
                 "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}, {"AttributeName": "sk", "KeyType": "RANGE"}],
                 "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"},
                   {"AttributeName": "sk", "AttributeType": "S"}, {"AttributeName": "gk", "AttributeType": "S"},
                   {"AttributeName": "lk", "AttributeType": "S"}],
                 "GlobalSecondaryIndexes": [{"IndexName": "by-g",
                   "KeySchema": [{"AttributeName": "gk", "KeyType": "HASH"}],
                   "Projection": {"ProjectionType": "ALL"},
                   "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}}],
                 "LocalSecondaryIndexes": [{"IndexName": "by-l",
                   "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}, {"AttributeName": "lk", "KeyType": "RANGE"}],
                   "Projection": {"ProjectionType": "ALL"}}],
                 "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}}
                """);
    }

    private JsonNode call(String action, String request) {
        try {
            Response response = handler.handle(action, mapper.readTree(request), REGION);
            return mapper.convertValue(response.getEntity(), JsonNode.class);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode update(String key, String body) {
        return call("UpdateItem", "{\"TableName\": \"Tbl\", \"Key\": {\"pk\": {\"S\": \"" + key + "\"}}, " + body + "}");
    }

    private boolean stored(String key) {
        JsonNode got = call("GetItem", "{\"TableName\": \"Tbl\", \"Key\": {\"pk\": {\"S\": \"" + key + "\"}}}");
        return got.has("Item");
    }

    private int streamRecords() {
        String iterator = streams.getShardIterator(streamArn, DynamoDbStreamService.SHARD_ID, "TRIM_HORIZON", null);
        return streams.getRecords(iterator, 100).records().size();
    }

    private String lastEventName() {
        String iterator = streams.getShardIterator(streamArn, DynamoDbStreamService.SHARD_ID, "TRIM_HORIZON", null);
        List<DynamoDbStreamRecord> records = streams.getRecords(iterator, 100).records();
        return records.get(records.size() - 1).getEventName();
    }

    @Test
    void removeOnMissingKeyReturnsNoAttributesForAnyReturnValues() {
        for (String returnValues : new String[]{"NONE", "ALL_OLD", "ALL_NEW", "UPDATED_OLD", "UPDATED_NEW"}) {
            JsonNode response = update("k", "\"UpdateExpression\": \"REMOVE a\", \"ReturnValues\": \""
                    + returnValues + "\"");
            assertFalse(response.has("Attributes"), returnValues);
            assertFalse(stored("k"), returnValues);
        }
        assertEquals(0, streamRecords());
    }

    @Test
    void deleteAndMixedRemoveDeleteOnMissingKeyStoreNothing() {
        update("d", "\"UpdateExpression\": \"DELETE a :s\", \"ExpressionAttributeValues\": {\":s\": {\"SS\": [\"x\"]}},"
                + " \"ReturnValues\": \"ALL_NEW\"");
        update("m", "\"UpdateExpression\": \"REMOVE a, b.c DELETE d :n\", "
                + "\"ExpressionAttributeValues\": {\":n\": {\"NS\": [\"1\"]}}, \"ReturnValues\": \"ALL_NEW\"");
        assertFalse(stored("d"));
        assertFalse(stored("m"));
        assertEquals(0, streamRecords());
    }

    @Test
    void attributeUpdatesDeleteOnMissingKeyStoreNothing() {
        JsonNode plain = update("p", "\"AttributeUpdates\": {\"a\": {\"Action\": \"DELETE\"}}, "
                + "\"ReturnValues\": \"ALL_NEW\"");
        JsonNode withValue = update("v", "\"AttributeUpdates\": {\"a\": {\"Action\": \"DELETE\", "
                + "\"Value\": {\"SS\": [\"x\"]}}}, \"ReturnValues\": \"ALL_NEW\"");
        assertFalse(plain.has("Attributes"));
        assertFalse(withValue.has("Attributes"));
        assertFalse(stored("p"));
        assertFalse(stored("v"));
        assertEquals(0, streamRecords());
    }

    @Test
    void removeOnlyUpdateIsBilledOneUnitOnTheTable() {
        JsonNode response = call("UpdateItem", """
                {"TableName": "Idx", "Key": {"pk": {"S": "a"}, "sk": {"S": "s"}},
                 "UpdateExpression": "REMOVE gk, lk", "ReturnConsumedCapacity": "INDEXES"}
                """);
        JsonNode capacity = response.get("ConsumedCapacity");
        assertThat(capacity.get("CapacityUnits").asDouble(), is(1.0));
        assertThat(capacity.get("Table").get("CapacityUnits").asDouble(), is(1.0));
        assertFalse(capacity.has("GlobalSecondaryIndexes"));
        assertFalse(capacity.has("LocalSecondaryIndexes"));
    }

    @Test
    void updatesWithNothingToRemoveStillInsertAnItem() {
        update("none", "\"ReturnValues\": \"NONE\"");
        assertTrue(stored("none"));
        assertEquals(1, streamRecords());
        assertEquals("INSERT", lastEventName());

        update("empty", "\"AttributeUpdates\": {}");
        assertTrue(stored("empty"));
        assertEquals(2, streamRecords());
    }

    @Test
    void updatesThatStoreAValueInsertAnItem() {
        update("set", "\"UpdateExpression\": \"SET a = :v REMOVE b\", "
                + "\"ExpressionAttributeValues\": {\":v\": {\"S\": \"x\"}}");
        assertTrue(stored("set"));
        assertEquals(1, streamRecords());
        assertEquals("INSERT", lastEventName());

        update("legacy", "\"AttributeUpdates\": {\"a\": {\"Action\": \"DELETE\"}, "
                + "\"n\": {\"Action\": \"ADD\", \"Value\": {\"N\": \"1\"}}}");
        assertTrue(stored("legacy"));
        assertEquals(2, streamRecords());
    }

    @Test
    void transactionUpdateThatOnlyRemovesLeavesTheKeyEmpty() {
        call("TransactWriteItems", """
                {"TransactItems": [
                  {"Put": {"TableName": "Tbl", "Item": {"pk": {"S": "put"}}}},
                  {"Update": {"TableName": "Tbl", "Key": {"pk": {"S": "upd"}}, "UpdateExpression": "REMOVE a"}}]}
                """);
        assertTrue(stored("put"));
        assertFalse(stored("upd"));

        call("TransactWriteItems", """
                {"TransactItems": [
                  {"Update": {"TableName": "Tbl", "Key": {"pk": {"S": "solo"}}, "UpdateExpression": "REMOVE a"}}]}
                """);
        assertFalse(stored("solo"));
    }

    @Test
    void removingAKeyAttributeIsRefusedOnAMissingAndAnExistingItem() {
        call("PutItem", """
                {"TableName": "Idx", "Item": {"pk": {"S": "e"}, "sk": {"S": "s"}, "a": {"S": "x"}}}
                """);
        for (String pk : new String[]{"missing", "e"}) {
            String key = "\"Key\": {\"pk\": {\"S\": \"" + pk + "\"}, \"sk\": {\"S\": \"s\"}}";
            assertKeyRefused("pk", "{\"TableName\": \"Idx\", " + key
                    + ", \"UpdateExpression\": \"REMOVE pk SET b = :v\", \"ExpressionAttributeValues\": {\":v\": {\"S\": \"v\"}}}");
            assertKeyRefused("sk", "{\"TableName\": \"Idx\", " + key + ", \"UpdateExpression\": \"REMOVE c, sk\"}");
            assertKeyRefused("pk", "{\"TableName\": \"Idx\", " + key
                    + ", \"AttributeUpdates\": {\"pk\": {\"Action\": \"DELETE\"}}}");
        }
        JsonNode missing = call("GetItem", """
                {"TableName": "Idx", "Key": {"pk": {"S": "missing"}, "sk": {"S": "s"}}}
                """);
        assertFalse(missing.has("Item"));
        JsonNode existing = call("GetItem", """
                {"TableName": "Idx", "Key": {"pk": {"S": "e"}, "sk": {"S": "s"}}}
                """);
        assertEquals(3, existing.get("Item").size());
    }

    private void assertKeyRefused(String attribute, String request) {
        AwsException e = assertThrows(AwsException.class, () -> call("UpdateItem", request));
        assertThat(e.getErrorCode(), is("ValidationException"));
        assertThat(e.getMessage(), is("One or more parameter values were invalid: Cannot update attribute "
                + attribute + ". This attribute is part of the key"));
    }

    @Test
    void transactionRemovingAKeyAttributeIsRefusedAndStoresNothing() {
        AwsException e = assertThrows(AwsException.class, () -> call("TransactWriteItems", """
                {"TransactItems": [
                  {"Put": {"TableName": "Tbl", "Item": {"pk": {"S": "put"}}}},
                  {"Update": {"TableName": "Tbl", "Key": {"pk": {"S": "upd"}}, "UpdateExpression": "REMOVE pk SET b = :v",
                    "ExpressionAttributeValues": {":v": {"S": "v"}}}}]}
                """));
        assertThat(e.getMessage(),
                is("One or more parameter values were invalid: Cannot update attribute pk. This attribute is part of the key"));
        assertFalse(stored("put"));
        assertFalse(stored("upd"));
    }

    @Test
    void removeOnExistingItemKeepsTheKeyOnlyItem() {
        call("PutItem", "{\"TableName\": \"Tbl\", \"Item\": {\"pk\": {\"S\": \"e\"}, \"a\": {\"S\": \"x\"}}}");
        JsonNode response = update("e", "\"UpdateExpression\": \"REMOVE a\", \"ReturnValues\": \"ALL_NEW\"");
        assertTrue(stored("e"));
        assertNull(response.get("Attributes").get("a"));
        assertEquals("MODIFY", lastEventName());
    }
}
