package io.floci.aws.services.dynamodb.backend;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.dynamodb.backend.DynamoDbItemAccess.ScanPage;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Api;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Reply;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.TimeToLive;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The DynamoDB Local engine: identity translation, Floci-held tags, typed operations and lifecycle. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class DynamoDbLocalBackendTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "eu-west-1";
    private static final Scope SCOPE = new Scope(ACCOUNT, REGION);
    private static final String LOCAL = "arn:aws:dynamodb:ddblocal:000000000000:";
    private static final String PUBLIC = "arn:aws:dynamodb:eu-west-1:123456789012:";
    private static final String ORDERS_ARN = PUBLIC + "table/orders";
    private static final String STREAM_RESOURCE = "table/orders/stream/2026-09-27T00:03:07.048";
    private static final String NEXT_STREAM_RESOURCE = "table/orders/stream/2026-09-27T00:05:00.000";
    private static final String REPLICAS_UNSUPPORTED = "Replicas are not supported by the DynamoDB Local backend";

    private final ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
            .findAndAddModules()
            .build();
    private final DynamoDbLocalClient client = mock(DynamoDbLocalClient.class);
    private final KinesisService kinesisService = mock(KinesisService.class);
    private final AccountAwareStorageBackend<Map<String, String>> tags =
            AccountAwareStorageBackend.inMemory("000000000000");
    private DynamoDbLocalBackend backend;

    @BeforeEach
    void setUp() {
        when(client.endpoint()).thenReturn(URI.create("http://local:8000"));
        backend = new DynamoDbLocalBackend(client, tags, kinesisService, mapper,
                new RegionResolver(REGION, ACCOUNT), Duration.ofSeconds(5));
    }

    private JsonNode json(String text) throws IOException {
        return mapper.readTree(text);
    }

    private JsonNode normalized(JsonNode node) throws IOException {
        return mapper.readTree(mapper.writeValueAsBytes(node));
    }

    private void answer(Api api, String action, int status, String body) throws Exception {
        when(client.send(any(), eq(api), eq(action), any()))
                .thenAnswer(invocation -> new Reply(status, json(body), Map.of()));
    }

    private void answer(String action, int status, String body) throws Exception {
        answer(Api.DYNAMODB, action, status, body);
    }

    private List<JsonNode> sentBodies(Api api, String action) throws Exception {
        ArgumentCaptor<JsonNode> body = ArgumentCaptor.forClass(JsonNode.class);
        verify(client, atLeastOnce()).send(any(), eq(api), eq(action), body.capture());
        List<JsonNode> bodies = new ArrayList<>();
        for (JsonNode value : body.getAllValues()) {
            bodies.add(normalized(value));
        }
        return bodies;
    }

    private JsonNode sent(Api api, String action) throws Exception {
        List<JsonNode> bodies = sentBodies(api, action);
        return bodies.get(bodies.size() - 1);
    }

    private JsonNode sent(String action) throws Exception {
        return sent(Api.DYNAMODB, action);
    }

    private void neverSent(String action) throws Exception {
        verify(client, never()).send(any(), any(), eq(action), any());
    }

    private Reply execute(Api api, String action, String body) throws Exception {
        return backend.execute(new Call(SCOPE, api, action, json(body)));
    }

    private Reply execute(String action, String body) throws Exception {
        return execute(Api.DYNAMODB, action, body);
    }

    private void answerOrdersTable() throws Exception {
        answer("DescribeTable", 200, "{\"Table\":{\"TableName\":\"orders\",\"TableArn\":\"" + LOCAL
                + "table/orders\",\"TableStatus\":\"ACTIVE\"}}");
    }

    @Test
    void tableArnTableNameBecomesShortName() throws Exception {
        answer("GetItem", 200, "{}");

        execute("GetItem", "{\"TableName\":\"" + ORDERS_ARN + "\",\"Key\":{\"pk\":{\"S\":\"a\"}}}");

        assertEquals(json("{\"TableName\":\"orders\",\"Key\":{\"pk\":{\"S\":\"a\"}}}"), sent("GetItem"));
    }

    @Test
    void requestItemsArnKeysBecomeShortNames() throws Exception {
        answer("BatchWriteItem", 200, "{\"UnprocessedItems\":{}}");

        execute("BatchWriteItem", "{\"RequestItems\":{\"" + ORDERS_ARN + "\":[{\"PutRequest\":{\"Item\":"
                + "{\"pk\":{\"S\":\"a\"}}}}],\"users\":[{\"DeleteRequest\":{\"Key\":{\"pk\":{\"S\":\"b\"}}}}]}}");

        JsonNode requestItems = sent("BatchWriteItem").path("RequestItems");
        List<String> names = new ArrayList<>();
        requestItems.propertyNames().iterator().forEachRemaining(names::add);
        assertEquals(List.of("orders", "users"), names);
        assertEquals(json("[{\"PutRequest\":{\"Item\":{\"pk\":{\"S\":\"a\"}}}}]"), requestItems.path("orders"));
    }

    @Test
    void transactItemsNestedTableNamesTranslated() throws Exception {
        answer("TransactWriteItems", 200, "{}");

        execute("TransactWriteItems", "{\"TransactItems\":["
                + "{\"Put\":{\"TableName\":\"" + ORDERS_ARN + "\",\"Item\":{\"pk\":{\"S\":\"a\"}}}},"
                + "{\"ConditionCheck\":{\"TableName\":\"" + PUBLIC + "table/users\",\"Key\":{\"pk\":{\"S\":\"b\"}},"
                + "\"ConditionExpression\":\"attribute_exists(pk)\"}},"
                + "{\"Delete\":{\"TableName\":\"audit\",\"Key\":{\"pk\":{\"S\":\"c\"}}}}]}");

        JsonNode items = sent("TransactWriteItems").path("TransactItems");
        assertEquals("orders", items.path(0).path("Put").path("TableName").asString());
        assertEquals("users", items.path(1).path("ConditionCheck").path("TableName").asString());
        assertEquals("audit", items.path(2).path("Delete").path("TableName").asString());
    }

    @Test
    void foreignAccountArnDeniedAndForeignPartitionArnRefused() throws Exception {
        String otherAccount = "arn:aws:dynamodb:eu-west-1:999999999999:table/orders";
        AwsException denied = assertThrows(AwsException.class,
                () -> execute("GetItem", "{\"TableName\":\"" + otherAccount + "\",\"Key\":{}}"));
        assertEquals("AccessDeniedException", denied.getErrorCode());
        assertEquals("The caller is not authorized to access the specified resource.", denied.getMessage());

        String otherPartition = "arn:aws-cn:dynamodb:eu-west-1:123456789012:table/orders";
        AwsException refused = assertThrows(AwsException.class,
                () -> execute("GetItem", "{\"TableName\":\"" + otherPartition + "\",\"Key\":{}}"));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("1 validation error detected: Value '" + otherPartition
                + "' at 'tableName' failed to satisfy constraint: Invalid AWS partition", refused.getMessage());
        neverSent("GetItem");
    }

    @Test
    void requireOneAccountRefusesRequestItemsOfTwoAccounts() throws Exception {
        String other = "arn:aws:dynamodb:eu-west-1:999999999999:table/items";
        AwsException error = assertThrows(AwsException.class, () -> backend.requireOneAccount(SCOPE,
                json("{\"RequestItems\":{\"orders\":[],\"" + other + "\":[]}}")));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("Invalid request! All tables in the request must be from a single account.",
                error.getMessage());
        backend.requireOneAccount(SCOPE,
                json("{\"RequestItems\":{\"orders\":[],\"" + ORDERS_ARN + "\":[]}}"));
    }

    @Test
    void requireOneAccountRefusesTransactItemsOfTwoAccounts() throws Exception {
        String other = "arn:aws:dynamodb:eu-west-1:999999999999:table/items";
        AwsException error = assertThrows(AwsException.class, () -> backend.requireOneAccount(SCOPE,
                json("{\"TransactItems\":[{\"Put\":{\"TableName\":\"orders\"}},"
                        + "{\"Delete\":{\"TableName\":\"" + other + "\"}}]}")));
        assertEquals("Invalid request! All tables in the request must be from a single account.",
                error.getMessage());
    }

    @Test
    void requireOneAccountIgnoresMembersThatAreNotTransactOperations() throws Exception {
        String other = "arn:aws:dynamodb:eu-west-1:999999999999:table/items";
        backend.requireOneAccount(SCOPE, json("{\"TransactItems\":[{\"Put\":"
                + "{\"TableName\":\"orders\"}},{\"Foo\":{\"TableName\":\"" + other + "\"}}]}"));
        backend.requireOneAccount(SCOPE, json("{\"TransactStatements\":[{\"Statement\":"
                + "\"SELECT * FROM orders\"}]}"));
    }

    @Test
    void requireOneAccountReportsAMalformedArnBeforeTheAccountRule() throws Exception {
        AwsException error = assertThrows(AwsException.class, () -> backend.requireOneAccount(SCOPE,
                json("{\"RequestItems\":{\"orders\":[],"
                        + "\"arn:aws:dynamodb:eu-west-1:12345:table/items\":[]}}")));
        assertEquals("ValidationException", error.getErrorCode());
        assertTrue(error.getMessage().startsWith("Table ARN has invalid account id"), error.getMessage());
    }

    @Test
    void requireOneAccountReportsAnUnknownPartitionBeforeTheAccountRule() throws Exception {
        for (String unknown : List.of("arn::dynamodb:eu-west-1:999999999999:table/items",
                "arn:notaws:dynamodb:eu-west-1:999999999999:table/items")) {
            AwsException error = assertThrows(AwsException.class, () -> backend.requireOneAccount(SCOPE,
                    json("{\"RequestItems\":{\"orders\":[],\"" + unknown + "\":[]}}")));
            assertEquals("Invalid table ARN: " + unknown, error.getMessage());
        }
    }

    @Test
    void requireOneAccountListsTheFaultsOfEveryTransactItemBeforeTheAccountRule() throws Exception {
        String otherRegion = "arn:aws:dynamodb:us-east-1:123456789012:table/items";
        String otherType = PUBLIC + "dummy/items";
        AwsException error = assertThrows(AwsException.class, () -> backend.requireOneAccount(SCOPE,
                json("{\"TransactItems\":[{\"Put\":{\"TableName\":\"" + ORDERS_ARN + "\"}},"
                        + "{\"Delete\":{\"TableName\":\"" + otherRegion + "\"}},"
                        + "{\"ConditionCheck\":{\"TableName\":\"" + otherType + "\"}}]}")));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("2 validation errors detected: Value '" + otherRegion
                + "' at 'transactItems.2.member.delete.tableName' failed to satisfy constraint: Invalid AWS region; "
                + "Value '" + otherType + "' at 'transactItems.3.member.conditionCheck.tableName' "
                + "failed to satisfy constraint: Invalid resource type", error.getMessage());
    }

    @Test
    void requireOneAccountIgnoresTransactItemsThatAreNotAList() throws Exception {
        JsonNode body = json("{\"TableName\":\"orders\",\"TransactItems\":{\"unused\":{}}}");
        assertDoesNotThrow(() -> backend.requireOneAccount(SCOPE, body));
    }

    @Test
    void requestItemsNamingOneTableTwiceRejected() throws Exception {
        String put = "[{\"PutRequest\":{\"Item\":{\"pk\":{\"S\":\"a\"}}}}]";
        AwsException error = assertThrows(AwsException.class, () -> execute("BatchWriteItem",
                "{\"RequestItems\":{\"" + ORDERS_ARN + "\":" + put + ",\"orders\":" + put + "}}"));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("Table orders is named more than once in RequestItems", error.getMessage());
        neverSent("BatchWriteItem");
    }

    @Test
    void faultyRequestItemsKeysGetTheMapKeysConstraint() throws Exception {
        String otherRegion = "arn:aws:dynamodb:us-east-1:123456789012:table/orders";
        String get = "{\"" + otherRegion + "\":{\"Keys\":[{\"pk\":{\"S\":\"a\"}}]}}";
        AwsException arn = assertThrows(AwsException.class, () -> execute("BatchGetItem",
                "{\"RequestItems\":" + get + ",\"ReturnConsumedCapacity\":\"BAD\"}"));
        assertEquals("2 validation errors detected: Value '" + get + "' at 'requestItems' failed to satisfy "
                + "constraint: Map keys must satisfy constraint: [Valid resource name or resource arn must be given. "
                + "Valid resource arn format is 'arn:<awsPartition>:<vendor>:<region>:<subscriber>:"
                + "resourceType/resourceName', where Resource name must have length less than or equal to 255, "
                + "Resource name must have length greater than or equal to 3, Resource name must satisfy regular "
                + "expression pattern: [a-zA-Z0-9_.-]+]; Value 'BAD' at 'returnConsumedCapacity' failed to satisfy "
                + "constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]", arn.getMessage());

        String write = "{\"ab\":[{\"PutRequest\":{\"Item\":{\"pk\":{\"S\":\"a\"}}}}]}";
        AwsException name = assertThrows(AwsException.class, () -> execute("BatchWriteItem",
                "{\"RequestItems\":" + write + "}"));
        String writeEcho = "{ab=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=a, n=null, b=null, "
                + "iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, "
                + "dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)]}";
        assertEquals("1 validation error detected: Value '" + writeEcho + "' at 'requestItems' failed to satisfy "
                + "constraint: Map keys must satisfy constraint: [Member must have length less than or equal to 255, "
                + "Member must have length greater than or equal to 3, Member must satisfy regular expression "
                + "pattern: [a-zA-Z0-9_.-]+]", name.getMessage());
        neverSent("BatchGetItem");
        neverSent("BatchWriteItem");
    }

    @Test
    void requestItemsSizesAreCheckedBeforeTheKeys() throws Exception {
        AwsException error = assertThrows(AwsException.class, () -> execute("BatchGetItem",
                "{\"RequestItems\":{\"arn:aws:dynamodb:us-east-1:123456789012:table/orders\":{\"Keys\":[]}}}"));

        assertEquals("1 validation error detected: Value at 'RequestItems.arn:aws:dynamodb:us-east-1:123456789012:"
                + "table/orders.member.Keys' failed to satisfy constraint: Member must have length greater than or "
                + "equal to 1", error.getMessage());
        neverSent("BatchGetItem");
    }

    @Test
    void nullBatchMembersAreRefusedBeforeForwarding() throws Exception {
        AwsException get = assertThrows(AwsException.class,
                () -> execute("BatchGetItem", "{\"RequestItems\":{\"orders\":{}}}"));
        AwsException write = assertThrows(AwsException.class,
                () -> execute("BatchWriteItem", "{\"RequestItems\":{\"orders\":null}}"));
        AwsException missing = assertThrows(AwsException.class, () -> execute("BatchGetItem", "{}"));

        assertEquals("1 validation error detected: Value null at 'requestItems.orders.member.keys' failed to satisfy "
                + "constraint: Member must not be null", get.getMessage());
        assertEquals("The batch write request list for a table cannot be null or empty: orders", write.getMessage());
        assertEquals("The requestItems parameter is required for BatchGetItem", missing.getMessage());
        neverSent("BatchGetItem");
        neverSent("BatchWriteItem");
    }

    @Test
    void streamsCallNamedLikeABatchIsForwardedUnchecked() throws Exception {
        answer(Api.DYNAMODB_STREAMS, "BatchGetItem", 200, "{}");

        execute(Api.DYNAMODB_STREAMS, "BatchGetItem", "{\"RequestItems\":{\"ab\":{\"Keys\":[]}}}");

        assertTrue(sent(Api.DYNAMODB_STREAMS, "BatchGetItem").path("RequestItems").has("ab"));
    }

    @Test
    void foreignRegionArnRejected() throws Exception {
        AwsException error = assertThrows(AwsException.class, () -> execute("GetItem",
                "{\"TableName\":\"arn:aws:dynamodb:us-east-1:123456789012:table/orders\",\"Key\":{}}"));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value 'arn:aws:dynamodb:us-east-1:123456789012:table/orders' "
                + "at 'tableName' failed to satisfy constraint: Invalid AWS region", error.getMessage());
        neverSent("GetItem");
    }

    @Test
    void createTableArnNameLeftForLocal() throws Exception {
        answer("CreateTable", 400, "{\"__type\":\"com.amazonaws.dynamodb.v20120810#ValidationException\","
                + "\"message\":\"Invalid table name\"}");

        Reply reply = execute("CreateTable", "{\"TableName\":\"" + ORDERS_ARN + "\"}");

        assertEquals(ORDERS_ARN, sent("CreateTable").path("TableName").asString());
        assertEquals(400, reply.status());
    }

    @Test
    void streamArnTranslatedToLocalPrefix() throws Exception {
        answer(Api.DYNAMODB_STREAMS, "DescribeStream", 200, "{\"StreamDescription\":{}}");

        execute(Api.DYNAMODB_STREAMS, "DescribeStream", "{\"StreamArn\":\"" + PUBLIC + STREAM_RESOURCE + "\"}");

        assertEquals(LOCAL + STREAM_RESOURCE, sent(Api.DYNAMODB_STREAMS, "DescribeStream").path("StreamArn").asString());
    }

    @Test
    void listStreamsPagesWithPublicStreamArns() throws Exception {
        answer(Api.DYNAMODB_STREAMS, "ListStreams", 200,
                "{\"LastEvaluatedStreamArn\":\"" + LOCAL + STREAM_RESOURCE + "\"}");

        Reply reply = execute(Api.DYNAMODB_STREAMS, "ListStreams",
                "{\"ExclusiveStartStreamArn\":\"" + PUBLIC + STREAM_RESOURCE + "\"}");

        assertEquals(LOCAL + STREAM_RESOURCE,
                sent(Api.DYNAMODB_STREAMS, "ListStreams").path("ExclusiveStartStreamArn").asString());
        assertEquals(PUBLIC + STREAM_RESOURCE, reply.body().path("LastEvaluatedStreamArn").asString());
    }

    @Test
    void foreignStreamArnNotFound() throws Exception {
        for (String foreign : List.of("arn:aws:dynamodb:eu-west-1:999999999999:" + STREAM_RESOURCE,
                "arn:aws:dynamodb:us-east-1:123456789012:" + STREAM_RESOURCE,
                "arn:aws-cn:dynamodb:eu-west-1:123456789012:" + STREAM_RESOURCE)) {
            AwsException error = assertThrows(AwsException.class,
                    () -> execute(Api.DYNAMODB_STREAMS, "DescribeStream", "{\"StreamArn\":\"" + foreign + "\"}"));

            assertEquals("ResourceNotFoundException", error.getErrorCode());
            assertEquals("Requested resource not found: Stream: " + foreign + " not found", error.getMessage());
            assertEquals(400, error.getHttpStatus());
        }
        neverSent("DescribeStream");
    }

    @Test
    void publicArnsInReply() throws Exception {
        answer("DescribeTable", 200, "{\"Table\":{\"TableName\":\"orders\",\"TableArn\":\"" + LOCAL + "table/orders\","
                + "\"GlobalSecondaryIndexes\":[{\"IndexName\":\"g\","
                + "\"IndexArn\":\"" + LOCAL + "table/orders/index/g\"}],"
                + "\"LatestStreamArn\":\"" + LOCAL + STREAM_RESOURCE + "\"}}");

        JsonNode table = execute("DescribeTable", "{\"TableName\":\"orders\"}").body().path("Table");

        assertEquals(ORDERS_ARN, table.path("TableArn").asString());
        assertEquals(ORDERS_ARN + "/index/g", table.path("GlobalSecondaryIndexes").path(0).path("IndexArn").asString());
        assertEquals(PUBLIC + STREAM_RESOURCE, table.path("LatestStreamArn").asString());
    }

    @Test
    void errorMessageArnRewritten() throws Exception {
        answer("DescribeTable", 400, "{\"__type\":\"com.amazonaws.dynamodb.v20120810#ResourceNotFoundException\","
                + "\"message\":\"Requested resource not found: Table: " + LOCAL + "table/orders not found\"}");

        Reply reply = execute("DescribeTable", "{\"TableName\":\"orders\"}");

        assertEquals("Requested resource not found: Table: " + ORDERS_ARN + " not found",
                reply.body().path("message").asString());
    }

    @Test
    void anIteratorIsHandedOutWithTheStreamItWasTakenOnAndSentToLocalAsItsOwn() throws Exception {
        answer(Api.DYNAMODB_STREAMS, "GetShardIterator", 200, "{\"ShardIterator\":\"local-1\"}");
        answer(Api.DYNAMODB_STREAMS, "GetRecords", 200, "{\"Records\":[],\"NextShardIterator\":\"local-2\"}");

        String iterator = execute(Api.DYNAMODB_STREAMS, "GetShardIterator", "{\"StreamArn\":\"" + PUBLIC
                + STREAM_RESOURCE + "\",\"ShardId\":\"shard-1\",\"ShardIteratorType\":\"TRIM_HORIZON\"}")
                .body().path("ShardIterator").asString();
        assertEquals(Optional.of(PUBLIC + STREAM_RESOURCE), DynamoDbLocalIterators.streamArnOf(iterator));

        String next = execute(Api.DYNAMODB_STREAMS, "GetRecords", "{\"ShardIterator\":\"" + iterator + "\"}")
                .body().path("NextShardIterator").asString();
        assertEquals("local-1", sent(Api.DYNAMODB_STREAMS, "GetRecords").path("ShardIterator").asString());
        assertEquals(Optional.of(PUBLIC + STREAM_RESOURCE), DynamoDbLocalIterators.streamArnOf(next));
        assertEquals("local-2", DynamoDbLocalIterators.unwrap(next));
    }

    @Test
    void anIteratorOfLocalsOwnIsSentAndAnsweredAsItIs() throws Exception {
        answer(Api.DYNAMODB_STREAMS, "GetRecords", 200, "{\"Records\":[],\"NextShardIterator\":\"local-2\"}");

        Reply reply = execute(Api.DYNAMODB_STREAMS, "GetRecords", "{\"ShardIterator\":\"local-1\"}");

        assertEquals("local-1", sent(Api.DYNAMODB_STREAMS, "GetRecords").path("ShardIterator").asString());
        assertEquals("local-2", reply.body().path("NextShardIterator").asString());
        assertEquals(Optional.empty(), DynamoDbLocalIterators.streamArnOf("local-1"));
    }

    @Test
    void recordAwsRegionRewritten() throws Exception {
        answer(Api.DYNAMODB_STREAMS, "GetRecords", 200,
                "{\"Records\":[{\"eventName\":\"INSERT\",\"awsRegion\":\"ddblocal\",\"dynamodb\":{}}]}");

        Reply reply = execute(Api.DYNAMODB_STREAMS, "GetRecords", "{\"ShardIterator\":\"it\"}");

        assertEquals(REGION, reply.body().path("Records").path(0).path("awsRegion").asString());
    }

    @Test
    void timeToLiveDeletionReadsAsRemoveByTheDynamoDbService() throws Exception {
        answer(Api.DYNAMODB_STREAMS, "GetRecords", 200, "{\"Records\":[{\"eventName\":\"UNKNOWN_TO_SDK_VERSION\","
                + "\"awsRegion\":\"ddblocal\",\"dynamodb\":{\"Keys\":{\"pk\":{\"S\":\"a\"}},"
                + "\"OldImage\":{\"pk\":{\"S\":\"a\"}}}}]}");

        Reply reply = execute(Api.DYNAMODB_STREAMS, "GetRecords", "{\"ShardIterator\":\"it\"}");

        JsonNode record = reply.body().path("Records").path(0);
        assertEquals("REMOVE", record.path("eventName").asString());
        assertEquals(json("{\"Type\":\"Service\",\"PrincipalId\":\"dynamodb.amazonaws.com\"}"),
                record.path("userIdentity"));
        assertEquals("a", record.path("dynamodb").path("OldImage").path("pk").path("S").asString());
    }

    @Test
    void writeRecordsKeepTheirEventNameAndCarryNoIdentity() throws Exception {
        String records = "[{\"eventName\":\"INSERT\",\"dynamodb\":{}},{\"eventName\":\"MODIFY\",\"dynamodb\":{}},"
                + "{\"eventName\":\"REMOVE\",\"dynamodb\":{}}]";
        answer(Api.DYNAMODB_STREAMS, "GetRecords", 200, "{\"Records\":" + records + "}");

        Reply reply = execute(Api.DYNAMODB_STREAMS, "GetRecords", "{\"ShardIterator\":\"it\"}");

        assertEquals(json(records), reply.body().path("Records"));
    }

    @Test
    void arnLookingItemAttributeUntouched() throws Exception {
        String item = "{\"TableArn\":{\"S\":\"" + LOCAL + "table/x\"},"
                + "\"StreamArn\":{\"S\":\"arn:aws:dynamodb:us-east-1:999999999999:" + STREAM_RESOURCE + "\"},"
                + "\"TableName\":{\"S\":\"" + PUBLIC + "table/other\"},"
                + "\"awsRegion\":{\"S\":\"ddblocal\"}}";
        answer("PutItem", 200, "{}");
        answer("GetItem", 200, "{\"Item\":" + item + "}");

        execute("PutItem", "{\"TableName\":\"orders\",\"Item\":" + item + "}");
        Reply reply = execute("GetItem", "{\"TableName\":\"orders\",\"Key\":{\"pk\":{\"S\":\"a\"}}}");

        assertEquals(json(item), sent("PutItem").path("Item"));
        assertEquals(json(item), reply.body().path("Item"));
    }

    @Test
    void callerBodyNotMutated() throws Exception {
        answer("GetItem", 200, "{}");
        JsonNode body = json("{\"TableName\":\"" + ORDERS_ARN + "\",\"Key\":{\"pk\":{\"S\":\"a\"}}}");
        JsonNode original = body.deepCopy();

        backend.execute(new Call(SCOPE, Api.DYNAMODB, "GetItem", body));

        assertEquals(original, body);
    }

    @Test
    void sendsUnderCallerScope() throws Exception {
        answer("DescribeTable", 200, "{\"Table\":{}}");
        Scope caller = new Scope("210987654321", "ap-south-1");

        backend.execute(new Call(caller, Api.DYNAMODB, "DescribeTable", json("{\"TableName\":\"orders\"}")));

        ArgumentCaptor<Scope> scope = ArgumentCaptor.forClass(Scope.class);
        verify(client).send(scope.capture(), eq(Api.DYNAMODB), eq("DescribeTable"), any());
        assertEquals(caller, scope.getValue());
    }

    @Test
    void ioFailureIsInternalServerError() throws Exception {
        when(client.send(any(), any(), any(), any())).thenThrow(new IOException("boom"));

        AwsException error = assertThrows(AwsException.class,
                () -> execute("DescribeTable", "{\"TableName\":\"orders\"}"));

        assertEquals("InternalServerError", error.getErrorCode());
        assertEquals(500, error.getHttpStatus());
        assertEquals("DynamoDB Local at http://local:8000 did not answer: java.io.IOException: boom",
                error.getMessage());
    }

    @Test
    void untaggedTableListsNoTags() throws Exception {
        answerOrdersTable();

        assertEquals(Map.of(), backend.listTagsOfResource(SCOPE, ORDERS_ARN));
    }

    @Test
    void tagAbsentTableFails() throws Exception {
        answer("DescribeTable", 400, "{\"__type\":\"com.amazonaws.dynamodb.v20120810#ResourceNotFoundException\","
                + "\"message\":\"Requested resource not found\"}");

        AwsException error = assertThrows(AwsException.class,
                () -> backend.tagResource(SCOPE, ORDERS_ARN, Map.of("env", "dev")));

        assertEquals("ResourceNotFoundException", error.getErrorCode());
        assertTrue(tags.keysForAccount(ACCOUNT).isEmpty());
    }

    @Test
    void wireListTagsOfAMissingTableIsAccessDenied() throws Exception {
        answer("DescribeTable", 400, "{\"__type\":\"com.amazonaws.dynamodb.v20120810#ResourceNotFoundException\","
                + "\"message\":\"Requested resource not found\"}");

        AwsException error = assertThrows(AwsException.class,
                () -> execute("ListTagsOfResource", "{\"ResourceArn\":\"" + ORDERS_ARN + "\"}"));

        assertEquals("AccessDeniedException", error.getErrorCode());
        assertEquals("User is not authorized to perform: dynamodb:ListTagsOfResource on resource: " + ORDERS_ARN,
                error.getMessage());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void tagArnOfAnUnknownPartitionIsValidation() throws Exception {
        String arn = "arn:notaws:dynamodb:eu-west-1:123456789012:table/orders";

        AwsException error = assertThrows(AwsException.class,
                () -> execute("TagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":[]}"));

        assertEquals("ValidationException", error.getErrorCode());
        neverSent("DescribeTable");
    }

    @Test
    void tagArnOfAnotherAccountRegionOrPartitionIsNotFound() throws Exception {
        for (String foreign : List.of("arn:aws:dynamodb:eu-west-1:999999999999:table/orders",
                "arn:aws:dynamodb:us-east-1:123456789012:table/orders",
                "arn:aws-cn:dynamodb:cn-north-1:123456789012:table/orders")) {
            AwsException error = assertThrows(AwsException.class,
                    () -> execute("UntagResource", "{\"ResourceArn\":\"" + foreign + "\",\"TagKeys\":[]}"));

            assertEquals("ResourceNotFoundException", error.getErrorCode());
        }
        neverSent("DescribeTable");
    }

    @Test
    void createTableRecordsRequestTags() throws Exception {
        answer("CreateTable", 200, "{\"TableDescription\":{\"TableName\":\"orders\",\"TableArn\":\"" + LOCAL
                + "table/orders\"}}");
        answerOrdersTable();

        execute("CreateTable", "{\"TableName\":\"orders\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"dev\"}]}");

        assertEquals(Map.of("env", "dev"), backend.listTagsOfResource(SCOPE, ORDERS_ARN));
    }

    @Test
    void storedTagsAreTheTagsHeldForTheTableTheArnNamesAndForAnIndexItHolds() throws Exception {
        answer("DescribeTable", 200, "{\"Table\":{\"TableName\":\"orders\",\"TableArn\":\"" + LOCAL
                + "table/orders\",\"TableStatus\":\"ACTIVE\","
                + "\"GlobalSecondaryIndexes\":[{\"IndexName\":\"byCustomer\"}]}}");
        backend.tagResource(SCOPE, ORDERS_ARN, Map.of("team", "data"));

        assertEquals(Map.of("team", "data"), backend.storedTags(ORDERS_ARN));
        assertEquals(Map.of("team", "data"), backend.storedTags(ORDERS_ARN + "/index/byCustomer"));
        assertEquals(Map.of(), backend.storedTags(ORDERS_ARN + "/index/byStatus"));
        assertEquals(Map.of(), backend.storedTags(PUBLIC + STREAM_RESOURCE));
        assertEquals(Map.of(), backend.storedTags(ORDERS_ARN.replace(ACCOUNT, "111122223333")));
        assertEquals(Map.of(), backend.storedTags(ORDERS_ARN.replace(REGION, "us-east-1")));
        assertEquals(Map.of(), backend.storedTags("arn:aws-cn:dynamodb:" + REGION + ":" + ACCOUNT + ":table/orders"));
    }

    @Test
    void storedTagsAreNoneForATableDynamoDbLocalNoLongerHas() throws Exception {
        tags.putForAccount(ACCOUNT, REGION + "/orders", Map.of("team", "data"));
        answer("DescribeTable", 400, "{\"__type\":\"com.amazonaws.dynamodb.v20120810#ResourceNotFoundException\","
                + "\"message\":\"Requested resource not found\"}");

        assertEquals(Map.of(), backend.storedTags(ORDERS_ARN));
    }

    @Test
    void deleteTableDropsTags() throws Exception {
        tags.putForAccount(ACCOUNT, REGION + "/orders", Map.of("env", "dev"));
        answer("DeleteTable", 200, "{\"TableDescription\":{\"TableName\":\"orders\",\"TableStatus\":\"DELETING\"}}");

        execute("DeleteTable", "{\"TableName\":\"" + ORDERS_ARN + "\"}");

        assertTrue(tags.getForAccount(ACCOUNT, REGION + "/orders").isEmpty());
    }

    @Test
    void typedDeleteOfAProtectedTableIsRefusedByLocal() throws Exception {
        answer("DeleteTable", 400, "{\"__type\":\"com.amazon.coral.validate#ValidationException\","
                + "\"message\":\"Resource cannot be deleted as it is currently protected against deletion.\"}");

        AwsException refused = assertThrows(AwsException.class, () -> backend.deleteTable(SCOPE, "orders"));

        assertEquals("ValidationException", refused.getErrorCode());
        neverSent("UpdateTable");
    }

    @Test
    void wireTagRoundTrip() throws Exception {
        answerOrdersTable();

        Reply tagged = execute("TagResource", "{\"ResourceArn\":\"" + ORDERS_ARN + "\",\"Tags\":["
                + "{\"Key\":\"env\",\"Value\":\"dev\"},{\"Key\":\"team\",\"Value\":\"a\"}]}");
        JsonNode listed = execute("ListTagsOfResource", "{\"ResourceArn\":\"" + ORDERS_ARN + "\"}").body();
        Reply untagged = execute("UntagResource", "{\"ResourceArn\":\"" + ORDERS_ARN + "\",\"TagKeys\":[\"env\"]}");
        JsonNode remaining = execute("ListTagsOfResource", "{\"ResourceArn\":\"" + ORDERS_ARN + "\"}").body();

        assertEquals(200, tagged.status());
        assertEquals(json("{}"), tagged.body());
        assertEquals(json("{\"Tags\":[{\"Key\":\"env\",\"Value\":\"dev\"},"
                + "{\"Key\":\"team\",\"Value\":\"a\"}]}"), listed);
        assertEquals(200, untagged.status());
        assertEquals(json("{\"Tags\":[{\"Key\":\"team\",\"Value\":\"a\"}]}"), remaining);
        neverSent("TagResource");
        neverSent("UntagResource");
        neverSent("ListTagsOfResource");
    }

    @Test
    void replicaUpdatesRejected() throws Exception {
        AwsException wire = assertThrows(AwsException.class, () -> execute("UpdateTable",
                "{\"TableName\":\"orders\",\"ReplicaUpdates\":[{\"Create\":{\"RegionName\":\"us-east-1\"}}]}"));
        AwsException typed = assertThrows(AwsException.class,
                () -> backend.applyReplicaUpdates(SCOPE, "orders", List.of("us-east-1"), List.of()));
        AwsException strong = assertThrows(AwsException.class,
                () -> backend.addStrongReplicas(SCOPE, "orders", List.of("us-east-1"), "us-east-2"));
        AwsException regional = assertThrows(AwsException.class,
                () -> backend.removeStrongReplicas(SCOPE, "orders"));
        AwsException protection = assertThrows(AwsException.class,
                () -> backend.setDisassociationProtection(SCOPE, "orders", false));
        AwsException disassociation = assertThrows(AwsException.class,
                () -> backend.disassociateReplica(SCOPE, "orders"));

        for (AwsException error : List.of(wire, typed, strong, regional, protection, disassociation)) {
            assertEquals("ValidationException", error.getErrorCode());
            assertEquals(REPLICAS_UNSUPPORTED, error.getMessage());
            assertEquals(400, error.getHttpStatus());
        }
        neverSent("UpdateTable");
    }

    @Test
    void kinesisDestinationCallsLeaveTheTableAsItIs() throws Exception {
        answerOrdersTable();
        String streamArn = "arn:aws:kinesis:" + REGION + ":" + ACCOUNT + ":stream/orders-events";

        TableDefinition enabled = backend.enableKinesisStreamingDestination(SCOPE, "orders", streamArn, "MILLISECOND");
        TableDefinition updated = backend.updateKinesisStreamingDestination(SCOPE, "orders", streamArn, "MICROSECOND");
        TableDefinition disabled = backend.disableKinesisStreamingDestination(SCOPE, "orders", streamArn);

        for (TableDefinition table : List.of(enabled, updated, disabled)) {
            assertEquals("orders", table.getTableName());
            assertTrue(table.getKinesisStreamingDestinations().isEmpty());
        }
        verify(kinesisService).describeStreamByArn(streamArn, REGION);
        neverSent("EnableKinesisStreamingDestination");
        neverSent("UpdateKinesisStreamingDestination");
        neverSent("DisableKinesisStreamingDestination");
    }

    @Test
    void enablingADestinationWhoseStreamDoesNotExistIsReportedAsNotFound() throws Exception {
        String streamArn = "arn:aws:kinesis:" + REGION + ":" + ACCOUNT + ":stream/missing";
        when(kinesisService.describeStreamByArn(streamArn, REGION))
                .thenThrow(new AwsException("ResourceNotFoundException", "Stream missing not found", 400));

        AwsException e = assertThrows(AwsException.class,
                () -> backend.enableKinesisStreamingDestination(SCOPE, "orders", streamArn, "MILLISECOND"));

        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertEquals("Kinesis stream not found: " + streamArn, e.getMessage());
        neverSent("DescribeTable");
    }

    @Test
    void createTableTypedProvisionedJson() throws Exception {
        answer("CreateTable", 200, "{\"TableDescription\":{\"TableName\":\"orders\",\"TableArn\":\"" + LOCAL
                + "table/orders\"}}");

        TableDefinition table = backend.createTable(SCOPE, "orders",
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", "S"),
                        new AttributeDefinition("g", "S"), new AttributeDefinition("l", "N")),
                3L, 4L,
                List.of(new GlobalSecondaryIndex("gsi1", List.of(new KeySchemaElement("g", "HASH")), null,
                        "INCLUDE", List.of("a"))),
                List.of(new LocalSecondaryIndex("lsi1", List.of(new KeySchemaElement("pk", "HASH"),
                        new KeySchemaElement("l", "RANGE")), null, "KEYS_ONLY")));

        assertEquals(json("""
                {"TableName":"orders",
                 "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"},{"AttributeName":"sk","KeyType":"RANGE"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"},
                   {"AttributeName":"sk","AttributeType":"S"},{"AttributeName":"g","AttributeType":"S"},
                   {"AttributeName":"l","AttributeType":"N"}],
                 "BillingMode":"PROVISIONED",
                 "ProvisionedThroughput":{"ReadCapacityUnits":3,"WriteCapacityUnits":4},
                 "GlobalSecondaryIndexes":[{"IndexName":"gsi1","KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],
                   "Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":["a"]},
                   "ProvisionedThroughput":{"ReadCapacityUnits":3,"WriteCapacityUnits":4}}],
                 "LocalSecondaryIndexes":[{"IndexName":"lsi1","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"},
                   {"AttributeName":"l","KeyType":"RANGE"}],"Projection":{"ProjectionType":"KEYS_ONLY"}}]}
                """), sent("CreateTable"));
        assertEquals(ORDERS_ARN, table.getTableArn());
        assertEquals(List.of(REGION + "/orders"), List.copyOf(tags.keysForAccount(ACCOUNT)));
    }

    @Test
    void createTableTypedOnDemandJson() throws Exception {
        answer("CreateTable", 200, "{\"TableDescription\":{\"TableName\":\"orders\"}}");
        GlobalSecondaryIndex gsi = new GlobalSecondaryIndex();
        gsi.setIndexName("gsi1");
        gsi.setKeySchema(List.of(new KeySchemaElement("g", "HASH")));

        backend.createTable(SCOPE, "orders", List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("g", "S")),
                null, null, List.of(gsi), List.of());

        assertEquals(json("""
                {"TableName":"orders",
                 "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"},
                   {"AttributeName":"g","AttributeType":"S"}],
                 "BillingMode":"PAY_PER_REQUEST",
                 "GlobalSecondaryIndexes":[{"IndexName":"gsi1","KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],
                   "Projection":{"ProjectionType":"ALL"}}]}
                """), sent("CreateTable"));
    }

    @Test
    void describeTableMapsStreamFields() throws Exception {
        answer("DescribeTable", 200, "{\"Table\":{\"TableName\":\"orders\",\"TableArn\":\"" + LOCAL + "table/orders\","
                + "\"CreationDateTime\":1.790463342979E9,"
                + "\"StreamSpecification\":{\"StreamEnabled\":true,\"StreamViewType\":\"KEYS_ONLY\"},"
                + "\"LatestStreamArn\":\"" + LOCAL + STREAM_RESOURCE + "\"}}");

        TableDefinition table = backend.describeTable(SCOPE, "orders");

        assertTrue(table.isStreamEnabled());
        assertEquals("KEYS_ONLY", table.getStreamViewType());
        assertEquals(PUBLIC + STREAM_RESOURCE, table.getStreamArn());
        assertEquals(Instant.ofEpochMilli(1790463342979L), table.getCreationDateTime());
    }

    @Test
    void findTableAbsentIsEmpty() throws Exception {
        answer("DescribeTable", 400, "{\"__type\":\"com.amazonaws.dynamodb.v20120810#ResourceNotFoundException\","
                + "\"message\":\"Requested resource not found\"}");

        assertEquals(Optional.empty(), backend.findTable(SCOPE, "orders"));
    }

    private void answerStreamingOrdersTable(String viewType) throws Exception {
        answer("DescribeTable", 200, "{\"Table\":{\"TableName\":\"orders\","
                + "\"StreamSpecification\":{\"StreamEnabled\":true,\"StreamViewType\":\"" + viewType + "\"},"
                + "\"LatestStreamArn\":\"" + LOCAL + STREAM_RESOURCE + "\"}}");
    }

    private void answerStreamUpdate(String viewType) throws Exception {
        answer("UpdateTable", 200, "{\"TableDescription\":{\"TableName\":\"orders\","
                + "\"StreamSpecification\":{\"StreamEnabled\":true,\"StreamViewType\":\"" + viewType + "\"},"
                + "\"LatestStreamArn\":\"" + LOCAL + NEXT_STREAM_RESOURCE + "\"}}");
    }

    private void assertStreamRestartedAs(String viewType) throws Exception {
        assertEquals(List.of(
                json("{\"TableName\":\"orders\",\"StreamSpecification\":{\"StreamEnabled\":false}}"),
                json("{\"TableName\":\"orders\",\"StreamSpecification\":{\"StreamEnabled\":true,"
                        + "\"StreamViewType\":\"" + viewType + "\"}}")),
                sentBodies(Api.DYNAMODB, "UpdateTable"));
    }

    @Test
    void enableStreamIdempotent() throws Exception {
        answerStreamingOrdersTable("NEW_AND_OLD_IMAGES");

        TableDefinition unspecified = backend.enableStream(SCOPE, "orders", null);
        TableDefinition same = backend.enableStream(SCOPE, "orders", "NEW_AND_OLD_IMAGES");

        assertEquals(PUBLIC + STREAM_RESOURCE, unspecified.getStreamArn());
        assertEquals("NEW_AND_OLD_IMAGES", same.getStreamViewType());
        neverSent("UpdateTable");
    }

    @Test
    void enableStreamWithNewViewTypeRestartsStream() throws Exception {
        answerStreamingOrdersTable("NEW_AND_OLD_IMAGES");
        answerStreamUpdate("KEYS_ONLY");

        TableDefinition table = backend.enableStream(SCOPE, "orders", "KEYS_ONLY");

        assertStreamRestartedAs("KEYS_ONLY");
        assertEquals(PUBLIC + NEXT_STREAM_RESOURCE, table.getStreamArn());
        assertEquals("KEYS_ONLY", table.getStreamViewType());
    }

    @Test
    void restoreStreamStartsAnotherStreamAsLocalCannotTurnOneBackOn() throws Exception {
        answerStreamingOrdersTable("KEYS_ONLY");
        answerStreamUpdate("NEW_IMAGE");

        String earlier = PUBLIC + "table/orders/stream/2026-09-27T00:01:00.000";
        TableDefinition table = backend.restoreStream(SCOPE, "orders", earlier, "NEW_IMAGE");

        assertStreamRestartedAs("NEW_IMAGE");
        assertEquals(PUBLIC + NEXT_STREAM_RESOURCE, table.getStreamArn());
        assertEquals("NEW_IMAGE", table.getStreamViewType());
    }

    @Test
    void disableStreamIdempotent() throws Exception {
        answerOrdersTable();

        TableDefinition table = backend.disableStream(SCOPE, "orders");

        assertFalse(table.isStreamEnabled());
        assertNull(table.getStreamArn());
        neverSent("UpdateTable");
    }

    @Test
    void timeToLiveReadsDescribeTimeToLive() throws Exception {
        answer("DescribeTimeToLive", 200, "{\"TimeToLiveDescription\":"
                + "{\"TimeToLiveStatus\":\"ENABLED\",\"AttributeName\":\"expiresAt\"}}");

        TimeToLive ttl = backend.timeToLive(SCOPE, "orders");

        assertEquals(new TimeToLive(true, "expiresAt"), ttl);
        assertEquals(json("{\"TableName\":\"orders\"}"), sent("DescribeTimeToLive"));
    }

    @Test
    void timeToLiveDisabledIsOff() throws Exception {
        answer("DescribeTimeToLive", 200, "{\"TimeToLiveDescription\":{\"TimeToLiveStatus\":\"DISABLED\"}}");

        assertEquals(new TimeToLive(false, null), backend.timeToLive(SCOPE, "orders"));
    }

    @Test
    void updateTimeToLiveSendsTheSpecification() throws Exception {
        answer("UpdateTimeToLive", 200, "{\"TimeToLiveSpecification\":"
                + "{\"AttributeName\":\"expiresAt\",\"Enabled\":false}}");

        backend.updateTimeToLive(SCOPE, "orders", "expiresAt", false);

        assertEquals(json("{\"TableName\":\"orders\",\"TimeToLiveSpecification\":"
                + "{\"AttributeName\":\"expiresAt\",\"Enabled\":false}}"), sent("UpdateTimeToLive"));
    }

    @Test
    void updateItemReturnsOnlyImages() throws Exception {
        answer("UpdateItem", 200, "{\"Attributes\":{\"pk\":{\"S\":\"a\"},\"n\":{\"N\":\"2\"}}}");
        JsonNode key = json("{\"pk\":{\"S\":\"a\"}}");

        JsonNode updatedOnly = backend.updateItem(SCOPE, "orders", key, null, "SET n = :n", null,
                json("{\":n\":{\"N\":\"2\"}}"), "UPDATED_NEW", null);
        JsonNode allNew = backend.updateItem(SCOPE, "orders", key, null, "SET n = :n", null,
                json("{\":n\":{\"N\":\"2\"}}"), "ALL_NEW", null);

        assertNull(updatedOnly);
        assertEquals(json("{\"pk\":{\"S\":\"a\"},\"n\":{\"N\":\"2\"}}"), allNew);
        assertEquals(json("{\"TableName\":\"orders\",\"Key\":{\"pk\":{\"S\":\"a\"}},"
                + "\"UpdateExpression\":\"SET n = :n\","
                + "\"ExpressionAttributeValues\":{\":n\":{\"N\":\"2\"}},\"ReturnValues\":\"ALL_NEW\"}"),
                sent("UpdateItem"));
    }

    @Test
    void scanPage() throws Exception {
        answer("Scan", 200, "{\"Items\":[{\"pk\":{\"S\":\"a\"}},{\"pk\":{\"S\":\"b\"}}],\"Count\":2,"
                + "\"ScannedCount\":5,\"LastEvaluatedKey\":{\"pk\":{\"S\":\"b\"}}}");

        ScanPage page = backend.scan(SCOPE, "orders", null, null, null, null, 2, json("{\"pk\":{\"S\":\"0\"}}"));

        assertEquals(List.of(json("{\"pk\":{\"S\":\"a\"}}"), json("{\"pk\":{\"S\":\"b\"}}")), page.items());
        assertEquals(5, page.scannedCount());
        assertEquals(json("{\"pk\":{\"S\":\"b\"}}"), page.lastEvaluatedKey());
        assertEquals(json("{\"TableName\":\"orders\",\"Limit\":2,\"ExclusiveStartKey\":{\"pk\":{\"S\":\"0\"}}}"),
                sent("Scan"));
    }

    @Test
    void resourcesListsTablesOfKnownRegions() throws Exception {
        tags.putForAccount(ACCOUNT, REGION + "/orders", Map.of("env", "dev"));
        tags.putForAccount(ACCOUNT, "us-east-1/users", Map.of());
        when(client.send(any(), eq(Api.DYNAMODB), eq("ListTables"), any())).thenAnswer(invocation -> {
            Scope scope = invocation.getArgument(0);
            JsonNode body = invocation.getArgument(3);
            String page;
            if ("us-east-1".equals(scope.region())) {
                page = "{\"TableNames\":[\"users\"]}";
            } else if (body.has("ExclusiveStartTableName")) {
                page = "{\"TableNames\":[\"direct\"]}";
            } else {
                page = "{\"TableNames\":[\"orders\"],\"LastEvaluatedTableName\":\"orders\"}";
            }
            return new Reply(200, json(page), Map.of());
        });

        List<ExplorerResource> resources = backend.resources(ACCOUNT);

        Map<String, ExplorerResource> byArn = resources.stream()
                .collect(Collectors.toMap(ExplorerResource::arn, resource -> resource));
        assertEquals(Set.of(ORDERS_ARN, PUBLIC + "table/direct", "arn:aws:dynamodb:us-east-1:123456789012:table/users"),
                byArn.keySet());
        ExplorerResource orders = byArn.get(ORDERS_ARN);
        assertEquals("dynamodb:table", orders.resourceType());
        assertEquals(REGION, orders.region());
        assertEquals(ACCOUNT, orders.owningAccountId());
        assertEquals(Map.of("env", "dev"), orders.tags());
        assertEquals(Map.of(), byArn.get(PUBLIC + "table/direct").tags());
        assertTrue(sentBodies(Api.DYNAMODB, "ListTables").contains(json("{\"ExclusiveStartTableName\":\"orders\"}")));
    }

    @Test
    void anUnlistedRegionsArnsTakeTheDeploymentPartition() throws Exception {
        Scope scope = new Scope(ACCOUNT, "local-1");
        String tableArn = "arn:aws-cn:dynamodb:local-1:" + ACCOUNT + ":table/orders";
        DynamoDbLocalBackend china = new DynamoDbLocalBackend(client, tags, kinesisService, mapper,
                new RegionResolver("cn-north-1", ACCOUNT, "aws-cn"), Duration.ofSeconds(5));
        answer("GetItem", 200, "{}");

        china.execute(new Call(scope, Api.DYNAMODB, "GetItem",
                json("{\"TableName\":\"" + tableArn + "\",\"Key\":{\"pk\":{\"S\":\"a\"}}}")));
        assertEquals(json("{\"TableName\":\"orders\",\"Key\":{\"pk\":{\"S\":\"a\"}}}"), sent("GetItem"));

        answerOrdersTable();
        JsonNode table = china.execute(new Call(scope, Api.DYNAMODB, "DescribeTable",
                json("{\"TableName\":\"orders\"}"))).body().path("Table");
        assertEquals(tableArn, table.path("TableArn").asString());

        china.tagResource(scope, tableArn, Map.of("team", "data"));
        assertEquals(Map.of("team", "data"), china.storedTags(tableArn));

        answer("ListTables", 200, "{\"TableNames\":[\"orders\"]}");
        List<ExplorerResource> resources = china.resources(ACCOUNT);
        assertEquals(1, resources.size());
        assertEquals(tableArn, resources.get(0).arn());
    }

    @Test
    void resetRefusedWith409() {
        AwsException error = assertThrows(AwsException.class, backend::checkReset);

        assertEquals("UnsupportedOperation", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
    }

    @Test
    void startRetriesConnectionFailuresThenSucceeds() throws Exception {
        Scope probe = new Scope("000000000000", "us-east-1");
        when(client.send(eq(probe), eq(Api.DYNAMODB), eq("ListTables"), any(), any()))
                .thenThrow(new ConnectException("refused"))
                .thenReturn(new Reply(200, json("{\"TableNames\":[]}"), Map.of()));

        backend.start();

        verify(client, times(2)).send(eq(probe), eq(Api.DYNAMODB), eq("ListTables"), eq(json("{\"Limit\":1}")), any());
    }

    @Test
    void startRetriesAConnectionClosedWithoutAnswer() throws Exception {
        Scope probe = new Scope("000000000000", "us-east-1");
        when(client.send(eq(probe), eq(Api.DYNAMODB), eq("ListTables"), any(), any()))
                .thenThrow(new IOException("HTTP/1.1 header parser received no bytes"))
                .thenReturn(new Reply(200, json("{\"TableNames\":[]}"), Map.of()));

        backend.start();

        verify(client, times(2)).send(eq(probe), eq(Api.DYNAMODB), eq("ListTables"), any(), any());
    }

    @Test
    void startCapsEachProbeAtTheRemainingBudget() throws Exception {
        ArgumentCaptor<Duration> budget = ArgumentCaptor.forClass(Duration.class);
        when(client.send(any(), any(), any(), any(), budget.capture()))
                .thenReturn(new Reply(200, json("{\"TableNames\":[]}"), Map.of()));

        backend.start();

        assertTrue(budget.getValue().isPositive());
        assertTrue(budget.getValue().compareTo(Duration.ofSeconds(5)) <= 0);
    }

    @Test
    void startFailsWhenBudgetExpires() throws Exception {
        backend = new DynamoDbLocalBackend(client, tags, kinesisService, mapper,
                new RegionResolver(REGION, ACCOUNT), Duration.ZERO);
        when(client.send(any(), any(), any(), any(), any())).thenThrow(new ConnectException("refused"));

        IllegalStateException error = assertThrows(IllegalStateException.class, backend::start);

        assertEquals("DynamoDB Local at http://local:8000 is not reachable after 0s", error.getMessage());
    }

    @Test
    void startFailsOnNon2xx() throws Exception {
        when(client.send(any(), any(), any(), any(), any())).thenReturn(new Reply(500, json("{\"message\":\"x\"}"), Map.of()));

        IllegalStateException error = assertThrows(IllegalStateException.class, backend::start);

        assertEquals("DynamoDB Local at http://local:8000 answered ListTables with status 500: {\"message\":\"x\"}",
                error.getMessage());
    }

    @Test
    void validatedEndpointMissing() {
        for (Optional<String> missing : List.of(Optional.<String>empty(), Optional.of("  "))) {
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> DynamoDbLocalBackend.validatedEndpoint(missing));

            assertEquals("floci.services.dynamodb.local-endpoint is required when floci.services.dynamodb.backend "
                    + "is local", error.getMessage());
        }
    }

    @Test
    void validatedEndpointFtpScheme() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> DynamoDbLocalBackend.validatedEndpoint(Optional.of("ftp://localhost:8000")));

        assertTrue(error.getMessage().contains("ftp://localhost:8000"), error.getMessage());
    }

    @Test
    void validatedEndpointAwsHost() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> DynamoDbLocalBackend.validatedEndpoint(Optional.of("https://dynamodb.us-east-1.amazonaws.com")));

        assertTrue(error.getMessage().endsWith("must point at DynamoDB Local, not an AWS endpoint"),
                error.getMessage());
    }

    @Test
    void validatedEndpointAwsHostInAnyPartitionOrWithTrailingDot() {
        for (String endpoint : List.of("https://dynamodb.us-east-1.amazonaws.com.",
                "https://dynamodb.cn-north-1.amazonaws.com.cn", "https://dynamodb.eu-isoe-west-1.cloud.adc-e.uk")) {
            assertThrows(IllegalStateException.class,
                    () -> DynamoDbLocalBackend.validatedEndpoint(Optional.of(endpoint)), endpoint);
        }
    }

    @Test
    void validatedEndpointUserInfoRejected() {
        assertThrows(IllegalStateException.class,
                () -> DynamoDbLocalBackend.validatedEndpoint(Optional.of("http://user:secret@localhost:8000")));
    }

    @Test
    void validatedEndpointValid() {
        assertEquals(URI.create("http://localhost:8000"),
                DynamoDbLocalBackend.validatedEndpoint(Optional.of("http://localhost:8000")));
    }
}
