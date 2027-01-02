package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

class NativeDynamoDbJsonHandlerTest {

    private DynamoDbService service;
    private ObjectMapper mapper;
    private NativeDynamoDbJsonHandler handler;

    @BeforeEach
    void setUp() {
        service = newService();
        mapper = JacksonConfig.jsonMapper();
        handler = new NativeDynamoDbJsonHandler(service, null, null, mapper);
    }

    /** The service most tests call. {@link DynamoDbBlockEngineServiceTest} runs them again with the other engine. */
    DynamoDbService newService() {
        return new DynamoDbService(new InMemoryStorage<>());
    }

    private TableDefinition createUsersTable(String region) {
        return service.createTable("Users",
                List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")),
                5L, 5L, region);
    }

    private void createProvisionedTableWithGsi(String tableName, String region) {
        GlobalSecondaryIndex gsi = new GlobalSecondaryIndex(
                "TitleIndex",
                List.of(new KeySchemaElement("title", "HASH")),
                null, "ALL", null);
        gsi.getProvisionedThroughput().setReadCapacityUnits(5);
        gsi.getProvisionedThroughput().setWriteCapacityUnits(5);
        service.createTable(
                tableName,
                List.of(new KeySchemaElement("id", "HASH")),
                List.of(
                        new AttributeDefinition("id", "S"),
                        new AttributeDefinition("title", "S")),
                5L, 5L, List.of(gsi), region);
    }

    private ObjectNode attributeValue(String type, String value) {
        ObjectNode attrValue = mapper.createObjectNode();
        attrValue.put(type, value);
        return attrValue;
    }

    private ObjectNode item(String... kvPairs) {
        ObjectNode node = mapper.createObjectNode();
        for (int i = 0; i < kvPairs.length; i += 2) {
            node.set(kvPairs[i], attributeValue("S", kvPairs[i + 1]));
        }
        return node;
    }

    private JsonNode createRequest(String tableName, JsonNode key, String updateExpression,
    JsonNode exprAttrNames, JsonNode exprAttrValues, String returnValues){
        ObjectNode node = mapper.createObjectNode();
        node.put("TableName", tableName);
        node.set("Key", key);
        node.put("UpdateExpression", updateExpression);
        if (exprAttrNames != null){
            node.set("ExpressionAttributeNames", exprAttrNames);
        }
        if (exprAttrValues != null){
            node.set("ExpressionAttributeValues", exprAttrValues);
        }
        node.put("ReturnValues", returnValues);
        return node;
    }

    @Test
    void updateItemReturnValuesUpdatedNew()  throws Exception {
        createUsersTable("us-east-1");

        service.putItem("Users", item("userId", "u-fallback", "delAttr", "old", "changeAttr", "val1", "sameAttr", "static"), "us-east-1");

        ObjectNode key = item("userId", "u-fallback");

        ObjectNode exprValues = mapper.createObjectNode();
        exprValues.set(":changeVal", attributeValue("S", "val2"));
        exprValues.set(":newVal", attributeValue("S", "newVal"));

        JsonNode request = createRequest("Users", key,
        "SET changeAttr = :changeVal,  newAttr = :newVal REMOVE delAttr",
        null, exprValues, "UPDATED_NEW");

        Response response = null;

        response = handler.handle("UpdateItem", request, "us-east-1");
        assertNotNull(response);

        JsonNode responseData = mapper.convertValue(response.getEntity(), JsonNode.class);

        assertNotNull(responseData);
        assertTrue(responseData.has("Attributes"), "Attributes property must be present");
        JsonNode attr = responseData.get("Attributes");

        assertTrue(attr.has("changeAttr"), "Attributes should have changeAttr");
        assertTrue(attr.get("changeAttr").has("S"), "changeAttr should have S");
        assertEquals("val2", attr.get("changeAttr").get("S").asString());

        assertTrue(attr.has("newAttr"), "Attributes should have newAttr");
        assertTrue(attr.get("newAttr").has("S"), "newAttr should have S");
        assertEquals("newVal", attr.get("newAttr").get("S").asString());

        assertFalse(attr.has("delAttr"), "Attributes should not have delAttr");

        assertFalse(attr.has("sameAttr"), "Attributes should not have sameAttr");
    }

    @Test
    void updateItemReturnValuesUpdatedNewOnNewItem() throws Exception {
        createUsersTable("us-east-1");

        // Item does not exist - UpdateItem creates it
        ObjectNode key = item("userId", "u-new");

        ObjectNode exprValues = mapper.createObjectNode();
        ObjectNode startVal = mapper.createObjectNode();
        startVal.put("N", "60000000");
        ObjectNode incVal = mapper.createObjectNode();
        incVal.put("N", "1");
        exprValues.set(":start", startVal);
        exprValues.set(":inc", incVal);

        ObjectNode exprNames = mapper.createObjectNode();
        exprNames.put("#cnt", "counter");

        JsonNode request = createRequest("Users", key,
                "SET #cnt = if_not_exists(#cnt, :start) + :inc",
                exprNames, exprValues, "UPDATED_NEW");

        Response response = handler.handle("UpdateItem", request, "us-east-1");
        assertNotNull(response);

        JsonNode responseData = mapper.convertValue(response.getEntity(), JsonNode.class);

        assertNotNull(responseData);
        assertTrue(responseData.has("Attributes"), "Attributes must be present when item is newly created");
        JsonNode attr = responseData.get("Attributes");

        assertTrue(attr.has("counter"), "Attributes should have counter");
        assertEquals("60000001", attr.get("counter").get("N").asString());

        assertFalse(attr.has("userId"), "UPDATED_NEW should not include key attributes");
    }

    @Test
    void updateItemReturnValuesUpdatedOld()  throws Exception {
        createUsersTable("us-east-1");

        service.putItem("Users", item("userId", "u-fallback", "delAttr", "old", "changeAttr", "val1", "sameAttr", "static"), "us-east-1");

        ObjectNode key = item("userId", "u-fallback");

        ObjectNode exprValues = mapper.createObjectNode();
        exprValues.set(":changeVal", attributeValue("S", "val2"));
        exprValues.set(":newVal", attributeValue("S", "newVal"));

        JsonNode request = createRequest("Users", key,
        "SET changeAttr = :changeVal,  newAttr = :newVal REMOVE delAttr",
        null, exprValues, "UPDATED_OLD");

        Response response = null;

        response = handler.handle("UpdateItem", request, "us-east-1");
        assertNotNull(response);

        JsonNode responseData = mapper.convertValue(response.getEntity(), JsonNode.class);

        assertNotNull(responseData);
        assertTrue(responseData.has("Attributes"), "Attributes property must be present");
        JsonNode attr = responseData.get("Attributes");

        assertTrue(attr.has("changeAttr"), "Attributes should have changeAttr");
        assertTrue(attr.get("changeAttr").has("S"), "changeAttr should have S");
        assertEquals("val1", attr.get("changeAttr").get("S").asString());

        assertFalse(attr.has("newAttr"), "Attributes should not have newAttr");

        assertTrue(attr.has("delAttr"), "Attributes should have delAttr");
        assertTrue(attr.get("delAttr").has("S"), "delAttr should have S");
        assertEquals("old", attr.get("delAttr").get("S").asString());

        assertFalse(attr.has("sameAttr"), "Attributes should not have sameAttr");
    }

    @Test
    void updateItemReturnValuesAllOld()  throws Exception {
        createUsersTable("us-east-1");

        service.putItem("Users", item("userId", "u-fallback", "delAttr", "old", "changeAttr", "val1", "sameAttr", "static"), "us-east-1");

        ObjectNode key = item("userId", "u-fallback");

        ObjectNode exprValues = mapper.createObjectNode();
        exprValues.set(":changeVal", attributeValue("S", "val2"));
        exprValues.set(":newVal", attributeValue("S", "newVal"));

        JsonNode request = createRequest("Users", key,
        "SET changeAttr = :changeVal,  newAttr = :newVal REMOVE delAttr",
        null, exprValues, "ALL_OLD");

        Response response = null;

        response = handler.handle("UpdateItem", request, "us-east-1");
        assertNotNull(response);

        JsonNode responseData = mapper.convertValue(response.getEntity(), JsonNode.class);

        assertNotNull(responseData);
        assertTrue(responseData.has("Attributes"), "Attributes property must be present");
        JsonNode attr = responseData.get("Attributes");

        assertTrue(attr.has("changeAttr"), "Attributes should have changeAttr");
        assertTrue(attr.get("changeAttr").has("S"), "changeAttr should have S");
        assertEquals("val1", attr.get("changeAttr").get("S").asString());

        assertFalse(attr.has("newAttr"), "Attributes should not have newAttr");

        assertTrue(attr.has("delAttr"), "Attributes should have delAttr");
        assertTrue(attr.get("delAttr").has("S"), "delAttr should have S");
        assertEquals("old", attr.get("delAttr").get("S").asString());

        assertTrue(attr.has("sameAttr"), "Attributes should have sameAttr");
        assertTrue(attr.get("sameAttr").has("S"), "sameAttr should have S");
        assertEquals("static", attr.get("sameAttr").get("S").asString());
    }

    @Test
    void updateItemReturnValuesAllNew()  throws Exception {
        createUsersTable("us-east-1");

        service.putItem("Users", item("userId", "u-fallback", "delAttr", "old", "changeAttr", "val1", "sameAttr", "static"), "us-east-1");

        ObjectNode key = item("userId", "u-fallback");

        ObjectNode exprValues = mapper.createObjectNode();
        exprValues.set(":changeVal", attributeValue("S", "val2"));
        exprValues.set(":newVal", attributeValue("S", "newVal"));

        JsonNode request = createRequest("Users", key,
        "SET changeAttr = :changeVal,  newAttr = :newVal REMOVE delAttr",
        null, exprValues, "ALL_NEW");

        Response response = null;

        response = handler.handle("UpdateItem", request, "us-east-1");
        assertNotNull(response);

        JsonNode responseData = mapper.convertValue(response.getEntity(), JsonNode.class);

        assertNotNull(responseData);
        assertTrue(responseData.has("Attributes"), "Attributes property must be present");
        JsonNode attr = responseData.get("Attributes");

        assertTrue(attr.has("changeAttr"), "Attributes should have changeAttr");
        assertTrue(attr.get("changeAttr").has("S"), "changeAttr should have S");
        assertEquals("val2", attr.get("changeAttr").get("S").asString());

        assertTrue(attr.has("newAttr"), "Attributes should have newAttr");
        assertTrue(attr.get("newAttr").has("S"), "newAttr should have S");
        assertEquals("newVal", attr.get("newAttr").get("S").asString());

        assertFalse(attr.has("delAttr"), "Attributes should not have delAttr");

        assertTrue(attr.has("sameAttr"), "Attributes should have sameAttr");
        assertTrue(attr.get("sameAttr").has("S"), "sameAttr should have S");
        assertEquals("static", attr.get("sameAttr").get("S").asString());
    }

    @Test
    void updateItemReturnValuesNone()  throws Exception {
        createUsersTable("us-east-1");

        service.putItem("Users", item("userId", "u-fallback", "delAttr", "old", "changeAttr", "val1", "sameAttr", "static"), "us-east-1");

        ObjectNode key = item("userId", "u-fallback");

        ObjectNode exprValues = mapper.createObjectNode();
        exprValues.set(":changeVal", attributeValue("S", "val2"));
        exprValues.set(":newVal", attributeValue("S", "newVal"));

        JsonNode request = createRequest("Users", key,
        "SET changeAttr = :changeVal,  newAttr = :newVal REMOVE delAttr",
        null, exprValues, "NONE");

        Response response = null;

        response = handler.handle("UpdateItem", request, "us-east-1");
        assertNotNull(response);

        JsonNode responseData = mapper.convertValue(response.getEntity(), JsonNode.class);

        assertNotNull(responseData);
        assertFalse(responseData.has("Attributes"), "Attributes property must not be present");
    }

    // Reproduces #1604
    @Test
    void transactWriteItemsCancellationReasonMessageIsNullForNonFailedItems() throws Exception {
        createUsersTable("us-east-1");
        service.putItem("Users", item("userId", "A"), "us-east-1");

        ObjectNode condCheckA = mapper.createObjectNode();
        condCheckA.put("TableName", "Users");
        condCheckA.set("Key", item("userId", "A"));
        condCheckA.put("ConditionExpression", "attribute_exists(userId)");

        ObjectNode condCheckB = mapper.createObjectNode();
        condCheckB.put("TableName", "Users");
        condCheckB.set("Key", item("userId", "B"));
        condCheckB.put("ConditionExpression", "attribute_exists(userId)");

        ObjectNode txItemA = mapper.createObjectNode();
        txItemA.set("ConditionCheck", condCheckA);
        ObjectNode txItemB = mapper.createObjectNode();
        txItemB.set("ConditionCheck", condCheckB);

        ObjectNode request = mapper.createObjectNode();
        ArrayNode txItems = request.putArray("TransactItems");
        txItems.add(txItemA);
        txItems.add(txItemB);

        Response response = handler.handle("TransactWriteItems", request, "us-east-1");

        assertEquals(400, response.getStatus());

        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        assertEquals("TransactionCanceledException", body.get("__type").asString());

        ArrayNode reasons = (ArrayNode) body.get("CancellationReasons");
        assertEquals(2, reasons.size());

        assertEquals("None", reasons.get(0).get("Code").asString());
        assertNull(reasons.get(0).get("Message"), "non failed item must not have a Message field");
    }

    @Test
    void sseSettingsSurvivePersistentStorageReload(@TempDir Path tempDir) throws Exception {
        Path tableFile = tempDir.resolve("dynamodb-tables.json");
        TypeReference<Map<String, TableDefinition>> typeReference = new TypeReference<>() {};

        DynamoDbService persistentService = new DynamoDbService(new PersistentStorage<>(tableFile, typeReference));
        NativeDynamoDbJsonHandler persistentHandler = new NativeDynamoDbJsonHandler(persistentService, null, null, mapper);

        ObjectNode createRequest = mapper.createObjectNode();
        createRequest.put("TableName", "PersistedSseTable");
        ObjectNode keySchemaElement = mapper.createObjectNode();
        keySchemaElement.put("AttributeName", "pk");
        keySchemaElement.put("KeyType", "HASH");
        createRequest.putArray("KeySchema").add(keySchemaElement);
        ObjectNode attrDef = mapper.createObjectNode();
        attrDef.put("AttributeName", "pk");
        attrDef.put("AttributeType", "S");
        createRequest.putArray("AttributeDefinitions").add(attrDef);
        createRequest.put("BillingMode", "PAY_PER_REQUEST");

        persistentHandler.handle("CreateTable", createRequest, "us-east-1");

        ObjectNode updateRequest = mapper.createObjectNode();
        updateRequest.put("TableName", "PersistedSseTable");
        ObjectNode sseSpec = updateRequest.putObject("SSESpecification");
        sseSpec.put("Enabled", true);
        sseSpec.put("SSEType", "KMS");
        sseSpec.put("KMSMasterKeyId", "arn:aws:kms:us-east-1:000000000000:key/reload-test-key");

        persistentHandler.handle("UpdateTable", updateRequest, "us-east-1");

        // Simulate a process restart: a brand new storage backend instance reading the same file,
        // independent of the in-memory table object mutated above.
        PersistentStorage<String, TableDefinition> reloadedStorage = new PersistentStorage<>(tableFile, typeReference);
        reloadedStorage.load();
        DynamoDbService reloadedService = new DynamoDbService(reloadedStorage);

        TableDefinition reloadedTable = reloadedService.describeTable("PersistedSseTable", "us-east-1");
        assertTrue(reloadedTable.isSseEnabled(), "SSE must survive a storage reload");
        assertEquals("KMS", reloadedTable.getSseType());
        assertEquals("arn:aws:kms:us-east-1:000000000000:key/reload-test-key",
                reloadedTable.getKmsMasterKeyArn());
    }

    // PutResourcePolicy/GetResourcePolicy/DeleteResourcePolicy previously fell through to the
    // default 400 UnknownOperationException branch, which blocks the Terraform provider's
    // aws_dynamodb_resource_policy resource at apply time.
    @Test
    void putGetDeleteResourcePolicyRoundTrips() throws Exception {
        TableDefinition table = createUsersTable("eu-west-1");
        String tableArn = table.getTableArn();
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"AllowDummyRoleAccess\","
                + "\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::222222222222:role/DummyRole\"},"
                + "\"Action\":\"dynamodb:GetItem\",\"Resource\":\"" + tableArn + "\"}]}";

        ObjectNode putRequest = mapper.createObjectNode();
        putRequest.put("ResourceArn", tableArn);
        putRequest.put("Policy", policy);

        Response putResponse = handler.handle("PutResourcePolicy", putRequest, "eu-west-1");
        assertEquals(200, putResponse.getStatus());
        JsonNode putBody = mapper.convertValue(putResponse.getEntity(), JsonNode.class);
        assertTrue(putBody.has("RevisionId"), "PutResourcePolicy must return a RevisionId");
        String revisionId = putBody.get("RevisionId").asString();
        assertFalse(revisionId.isBlank());

        ObjectNode getRequest = mapper.createObjectNode();
        getRequest.put("ResourceArn", tableArn);

        Response getResponse = handler.handle("GetResourcePolicy", getRequest, "eu-west-1");
        assertEquals(200, getResponse.getStatus());
        JsonNode getBody = mapper.convertValue(getResponse.getEntity(), JsonNode.class);
        assertEquals(policy, getBody.get("Policy").asString());
        assertEquals(revisionId, getBody.get("RevisionId").asString());

        ObjectNode deleteRequest = mapper.createObjectNode();
        deleteRequest.put("ResourceArn", tableArn);

        Response deleteResponse = handler.handle("DeleteResourcePolicy", deleteRequest, "eu-west-1");
        assertEquals(200, deleteResponse.getStatus());
        JsonNode deleteBody = mapper.convertValue(deleteResponse.getEntity(), JsonNode.class);
        assertEquals(revisionId, deleteBody.get("RevisionId").asString());

        // Policy is gone: GetResourcePolicy must fail now
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("GetResourcePolicy", getRequest, "eu-west-1"));
        assertEquals("PolicyNotFoundException", ex.getErrorCode());
    }

    @Test
    void putResourcePolicyRejectsAStaleExpectedRevisionId() throws Exception {
        TableDefinition table = createUsersTable("eu-west-1");
        String tableArn = table.getTableArn();

        ObjectNode putRequest = mapper.createObjectNode();
        putRequest.put("ResourceArn", tableArn);
        putRequest.put("Policy", "{}");
        handler.handle("PutResourcePolicy", putRequest, "eu-west-1");

        putRequest.put("ExpectedRevisionId", "not-the-current-revision");
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("PutResourcePolicy", putRequest, "eu-west-1"));
        assertEquals("PolicyNotFoundException", ex.getErrorCode());
    }

    @Test
    void putResourcePolicyAttachesTheFirstPolicyWhenNoPolicyIsExpected() throws Exception {
        TableDefinition table = createUsersTable("eu-west-1");
        String tableArn = table.getTableArn();

        ObjectNode putRequest = mapper.createObjectNode();
        putRequest.put("ResourceArn", tableArn);
        putRequest.put("Policy", "{}");
        putRequest.put("ExpectedRevisionId", "NO_POLICY");

        Response putResponse = handler.handle("PutResourcePolicy", putRequest, "eu-west-1");
        assertEquals(200, putResponse.getStatus());
        JsonNode putBody = mapper.convertValue(putResponse.getEntity(), JsonNode.class);
        String revisionId = putBody.get("RevisionId").asString();
        assertFalse(revisionId.isBlank());

        ObjectNode getRequest = mapper.createObjectNode();
        getRequest.put("ResourceArn", tableArn);
        JsonNode getBody = mapper.convertValue(
                handler.handle("GetResourcePolicy", getRequest, "eu-west-1").getEntity(), JsonNode.class);
        assertEquals(revisionId, getBody.get("RevisionId").asString());
    }

    @Test
    void putResourcePolicyRejectsNoPolicyWhenAPolicyIsAttached() throws Exception {
        TableDefinition table = createUsersTable("eu-west-1");
        String tableArn = table.getTableArn();

        ObjectNode putRequest = mapper.createObjectNode();
        putRequest.put("ResourceArn", tableArn);
        putRequest.put("Policy", "{}");
        handler.handle("PutResourcePolicy", putRequest, "eu-west-1");

        putRequest.put("ExpectedRevisionId", "NO_POLICY");
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("PutResourcePolicy", putRequest, "eu-west-1"));
        assertEquals("PolicyNotFoundException", ex.getErrorCode());
    }

    @Test
    void putResourcePolicyLetsOneConcurrentNoPolicyAttachSucceed() throws Exception {
        TableDefinition table = createUsersTable("eu-west-1");
        String tableArn = table.getTableArn();
        int callers = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(callers);
        try {
            List<Future<Boolean>> attempts = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                attempts.add(executor.submit(() -> {
                    ObjectNode putRequest = mapper.createObjectNode();
                    putRequest.put("ResourceArn", tableArn);
                    putRequest.put("Policy", "{}");
                    putRequest.put("ExpectedRevisionId", "NO_POLICY");
                    start.await();
                    try {
                        handler.handle("PutResourcePolicy", putRequest, "eu-west-1");
                        return true;
                    } catch (AwsException expected) {
                        // The losing callers find the winner's policy already attached.
                        assertEquals("PolicyNotFoundException", expected.getErrorCode());
                        return false;
                    }
                }));
            }
            start.countDown();
            int attached = 0;
            for (Future<Boolean> attempt : attempts) {
                if (attempt.get()) {
                    attached++;
                }
            }
            assertEquals(1, attached);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void putResourcePolicyRejectsInvalidResourceArn() {
        ObjectNode putRequest = mapper.createObjectNode();
        putRequest.put("ResourceArn", "not-an-arn");
        putRequest.put("Policy", "{}");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("PutResourcePolicy", putRequest, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("One or more parameter values were invalid: ARNs must start with 'arn:': not-an-arn",
                ex.getMessage());
    }

    // A GSI created with an explicit OnDemandThroughput never had the value stored, so
    // DescribeTable could not report it back; the Terraform provider then proposes replacing
    // the GSI on every plan even though nothing drifted.
    @Test
    void createAndUpdateTableWithGsiOnDemandThroughputRoundTripsThroughDescribeTable() throws Exception {
        ObjectNode createRequest = mapper.createObjectNode();
        createRequest.put("TableName", "gsi-odt-table");
        createRequest.put("BillingMode", "PAY_PER_REQUEST");

        ArrayNode attrDefs = mapper.createArrayNode();
        attrDefs.add(mapper.createObjectNode().put("AttributeName", "id").put("AttributeType", "S"));
        attrDefs.add(mapper.createObjectNode().put("AttributeName", "title").put("AttributeType", "S"));
        attrDefs.add(mapper.createObjectNode().put("AttributeName", "age").put("AttributeType", "S"));
        createRequest.set("AttributeDefinitions", attrDefs);

        ArrayNode keySchema = mapper.createArrayNode();
        keySchema.add(mapper.createObjectNode().put("AttributeName", "id").put("KeyType", "HASH"));
        createRequest.set("KeySchema", keySchema);

        ObjectNode gsi = mapper.createObjectNode();
        gsi.put("IndexName", "TitleIndex");
        ArrayNode gsiKeySchema = mapper.createArrayNode();
        gsiKeySchema.add(mapper.createObjectNode().put("AttributeName", "title").put("KeyType", "HASH"));
        gsiKeySchema.add(mapper.createObjectNode().put("AttributeName", "age").put("KeyType", "RANGE"));
        gsi.set("KeySchema", gsiKeySchema);
        ObjectNode projection = mapper.createObjectNode();
        projection.put("ProjectionType", "INCLUDE");
        projection.set("NonKeyAttributes", mapper.createArrayNode().add("id"));
        gsi.set("Projection", projection);
        ObjectNode gsiOnDemand = mapper.createObjectNode();
        gsiOnDemand.put("MaxReadRequestUnits", 1);
        gsiOnDemand.put("MaxWriteRequestUnits", 1);
        gsi.set("OnDemandThroughput", gsiOnDemand);
        createRequest.set("GlobalSecondaryIndexes", mapper.createArrayNode().add(gsi));

        Response createResponse = handler.handle("CreateTable", createRequest, "eu-west-1");
        assertEquals(200, createResponse.getStatus());
        JsonNode createBody = mapper.convertValue(createResponse.getEntity(), JsonNode.class);
        JsonNode createdGsi = createBody.get("TableDescription").get("GlobalSecondaryIndexes").get(0);
        assertTrue(createdGsi.has("OnDemandThroughput"),
                "CreateTable response must echo the GSI's OnDemandThroughput");
        assertEquals(1, createdGsi.get("OnDemandThroughput").get("MaxReadRequestUnits").asInt());
        assertEquals(1, createdGsi.get("OnDemandThroughput").get("MaxWriteRequestUnits").asInt());

        ObjectNode describeRequest = mapper.createObjectNode();
        describeRequest.put("TableName", "gsi-odt-table");

        Response describeResponse = handler.handle("DescribeTable", describeRequest, "eu-west-1");
        assertEquals(200, describeResponse.getStatus());
        JsonNode describeBody = mapper.convertValue(describeResponse.getEntity(), JsonNode.class);
        JsonNode describedGsi = describeBody.get("Table").get("GlobalSecondaryIndexes").get(0);

        assertTrue(describedGsi.has("OnDemandThroughput"),
                "DescribeTable must report the GSI's OnDemandThroughput");
        JsonNode odt = describedGsi.get("OnDemandThroughput");
        assertEquals(1, odt.get("MaxReadRequestUnits").asInt());
        assertEquals(1, odt.get("MaxWriteRequestUnits").asInt());

        ObjectNode updateAction = mapper.createObjectNode();
        updateAction.put("IndexName", "TitleIndex");
        updateAction.set("OnDemandThroughput", mapper.createObjectNode()
                .put("MaxReadRequestUnits", 20)
                .put("MaxWriteRequestUnits", 30));
        ObjectNode updateRequest = mapper.createObjectNode();
        updateRequest.put("TableName", "gsi-odt-table");
        updateRequest.set("GlobalSecondaryIndexUpdates", mapper.createArrayNode().add(
                mapper.createObjectNode().set("Update", updateAction)));

        Response updateResponse = handler.handle("UpdateTable", updateRequest, "eu-west-1");
        assertEquals(200, updateResponse.getStatus());
        JsonNode updateBody = mapper.convertValue(updateResponse.getEntity(), JsonNode.class);
        JsonNode updatedGsi = updateBody.get("TableDescription").get("GlobalSecondaryIndexes").get(0);
        assertEquals(20, updatedGsi.get("OnDemandThroughput").get("MaxReadRequestUnits").asInt());
        assertEquals(30, updatedGsi.get("OnDemandThroughput").get("MaxWriteRequestUnits").asInt());

        describeResponse = handler.handle("DescribeTable", describeRequest, "eu-west-1");
        describeBody = mapper.convertValue(describeResponse.getEntity(), JsonNode.class);
        describedGsi = describeBody.get("Table").get("GlobalSecondaryIndexes").get(0);
        assertEquals(20, describedGsi.get("OnDemandThroughput").get("MaxReadRequestUnits").asInt());
        assertEquals(30, describedGsi.get("OnDemandThroughput").get("MaxWriteRequestUnits").asInt());
    }

    @Test
    void updateTableChangesGsiProvisionedThroughput() throws Exception {
        createProvisionedTableWithGsi("gsi-provisioned-table", "eu-west-1");

        ObjectNode updateAction = mapper.createObjectNode();
        updateAction.put("IndexName", "TitleIndex");
        updateAction.set("ProvisionedThroughput", mapper.createObjectNode()
                .put("ReadCapacityUnits", 20)
                .put("WriteCapacityUnits", 30));
        ObjectNode updateRequest = mapper.createObjectNode();
        updateRequest.put("TableName", "gsi-provisioned-table");
        updateRequest.set("GlobalSecondaryIndexUpdates", mapper.createArrayNode().add(
                mapper.createObjectNode().set("Update", updateAction)));

        Response updateResponse = handler.handle("UpdateTable", updateRequest, "eu-west-1");
        assertEquals(200, updateResponse.getStatus());
        JsonNode updateBody = mapper.convertValue(updateResponse.getEntity(), JsonNode.class);
        JsonNode updatedGsi = updateBody.get("TableDescription").get("GlobalSecondaryIndexes").get(0);
        assertEquals(20, updatedGsi.get("ProvisionedThroughput").get("ReadCapacityUnits").asInt());
        assertEquals(30, updatedGsi.get("ProvisionedThroughput").get("WriteCapacityUnits").asInt());

        ObjectNode describeRequest = mapper.createObjectNode();
        describeRequest.put("TableName", "gsi-provisioned-table");
        Response describeResponse = handler.handle("DescribeTable", describeRequest, "eu-west-1");
        JsonNode describeBody = mapper.convertValue(describeResponse.getEntity(), JsonNode.class);
        JsonNode describedGsi = describeBody.get("Table").get("GlobalSecondaryIndexes").get(0);
        assertEquals(20, describedGsi.get("ProvisionedThroughput").get("ReadCapacityUnits").asInt());
        assertEquals(30, describedGsi.get("ProvisionedThroughput").get("WriteCapacityUnits").asInt());
    }

    @Test
    void describeTableReportsProvisionedGsiCapacityAsWarmThroughput() throws Exception {
        createProvisionedTableWithGsi("gsi-warm-provisioned", "eu-west-1");

        JsonNode warmThroughput = warmThroughputOf(describedGsi("gsi-warm-provisioned", "TitleIndex"));

        assertEquals(5, warmThroughput.get("ReadUnitsPerSecond").asLong());
        assertEquals(5, warmThroughput.get("WriteUnitsPerSecond").asLong());
        assertEquals("ACTIVE", warmThroughput.get("Status").asString());
    }

    @Test
    void describeTableReportsProvisionedTableCapacityAsWarmThroughput() throws Exception {
        service.createTable("table-warm-provisioned",
                List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S")),
                3L, 7L, List.of(), "eu-west-1");

        JsonNode warmThroughput = warmThroughputOf(describedTable("table-warm-provisioned"));

        assertNotNull(warmThroughput);
        assertEquals(3, warmThroughput.get("ReadUnitsPerSecond").asLong());
        assertEquals(7, warmThroughput.get("WriteUnitsPerSecond").asLong());
        assertEquals("ACTIVE", warmThroughput.get("Status").asString());
    }

    @Test
    void describeTableReportsOnDemandTableWarmThroughput() throws Exception {
        handler.handle("CreateTable", json("""
                {
                    "TableName": "table-warm-on-demand",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """), "eu-west-1");

        JsonNode warmThroughput = warmThroughputOf(describedTable("table-warm-on-demand"));

        assertNotNull(warmThroughput);
        assertEquals(12000, warmThroughput.get("ReadUnitsPerSecond").asLong());
        assertEquals(4000, warmThroughput.get("WriteUnitsPerSecond").asLong());
        assertEquals("ACTIVE", warmThroughput.get("Status").asString());
    }

    @Test
    void updateTableWalksWarmThroughputThroughCutRaiseAndOnDemandSwitch() throws Exception {
        handler.handle("CreateTable", json("""
                {
                    "TableName": "table-warm-walk",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "ProvisionedThroughput": {"ReadCapacityUnits": 10, "WriteCapacityUnits": 20}
                }
                """), "eu-west-1");

        // cut: warm stays at the previous peak (10/20)
        handler.handle("UpdateTable", json("""
                {
                    "TableName": "table-warm-walk",
                    "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 8}
                }
                """), "eu-west-1");
        JsonNode warm = warmThroughputOf(describedTable("table-warm-walk"));
        assertEquals(10, warm.get("ReadUnitsPerSecond").asLong());
        assertEquals(20, warm.get("WriteUnitsPerSecond").asLong());

        // raise: warm follows the new capacity
        handler.handle("UpdateTable", json("""
                {
                    "TableName": "table-warm-walk",
                    "ProvisionedThroughput": {"ReadCapacityUnits": 15, "WriteCapacityUnits": 25}
                }
                """), "eu-west-1");
        warm = warmThroughputOf(describedTable("table-warm-walk"));
        assertEquals(15, warm.get("ReadUnitsPerSecond").asLong());
        assertEquals(25, warm.get("WriteUnitsPerSecond").asLong());

        // on-demand switch: warm only rises to the baseline, never drops the peak
        handler.handle("UpdateTable", json("""
                {
                    "TableName": "table-warm-walk",
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """), "eu-west-1");
        warm = warmThroughputOf(describedTable("table-warm-walk"));
        assertEquals(12000, warm.get("ReadUnitsPerSecond").asLong());
        assertEquals(4000, warm.get("WriteUnitsPerSecond").asLong());
    }

    @Test
    void describeTableFallsBackForLegacyZeroWarmThroughput() throws Exception {
        service.createTable("table-warm-legacy",
                List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S")),
                3L, 7L, List.of(), "eu-west-1");

        // Simulate a persisted table from before warm throughput was tracked.
        TableDefinition table = service.describeTable("table-warm-legacy", "eu-west-1");
        table.setWarmReadUnitsPerSecond(0);
        table.setWarmWriteUnitsPerSecond(0);
        service.persistTable("table-warm-legacy", table, "eu-west-1");

        JsonNode warmThroughput = warmThroughputOf(describedTable("table-warm-legacy"));

        assertNotNull(warmThroughput);
        assertEquals(3, warmThroughput.get("ReadUnitsPerSecond").asLong());
        assertEquals(7, warmThroughput.get("WriteUnitsPerSecond").asLong());
    }

    @Test
    void createTableOmitsTableWarmThroughput() throws Exception {
        Response response = handler.handle("CreateTable", json("""
                {
                    "TableName": "table-warm-create",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "ProvisionedThroughput": {"ReadCapacityUnits": 2, "WriteCapacityUnits": 4}
                }
                """), "eu-west-1");
        assertEquals(200, response.getStatus());
        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        assertFalse(body.get("TableDescription").has("WarmThroughput"),
                "CreateTable must omit table-level WarmThroughput");
    }

    @Test
    void describeTableReportsOnDemandGsiWarmThroughput() throws Exception {
        handler.handle("CreateTable", json("""
                {
                    "TableName": "gsi-warm-on-demand",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "g", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST",
                    "GlobalSecondaryIndexes": [{
                        "IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "ALL"}
                    }]
                }
                """), "eu-west-1");

        JsonNode warmThroughput = warmThroughputOf(describedGsi("gsi-warm-on-demand", "gsi1"));

        assertEquals(12000, warmThroughput.get("ReadUnitsPerSecond").asLong());
        assertEquals(4000, warmThroughput.get("WriteUnitsPerSecond").asLong());
        assertEquals("ACTIVE", warmThroughput.get("Status").asString());
    }

    @Test
    void updateTableCreatedGsiReportsItsWarmThroughput() throws Exception {
        handler.handle("CreateTable", json("""
                {
                    "TableName": "gsi-warm-created",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PROVISIONED",
                    "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}
                }
                """), "eu-west-1");

        Response response = handler.handle("UpdateTable", json("""
                {
                    "TableName": "gsi-warm-created",
                    "AttributeDefinitions": [{"AttributeName": "g", "AttributeType": "S"}],
                    "GlobalSecondaryIndexUpdates": [{"Create": {
                        "IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "ALL"},
                        "ProvisionedThroughput": {"ReadCapacityUnits": 2, "WriteCapacityUnits": 3}
                    }}]
                }
                """), "eu-west-1");

        assertEquals(200, response.getStatus());
        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        JsonNode updatedWarmThroughput = warmThroughputOf(
                body.get("TableDescription").get("GlobalSecondaryIndexes").get(0));
        assertEquals(2, updatedWarmThroughput.get("ReadUnitsPerSecond").asLong());
        assertEquals(3, updatedWarmThroughput.get("WriteUnitsPerSecond").asLong());
        JsonNode describedWarmThroughput = warmThroughputOf(describedGsi("gsi-warm-created", "gsi1"));
        assertEquals(2, describedWarmThroughput.get("ReadUnitsPerSecond").asLong());
        assertEquals(3, describedWarmThroughput.get("WriteUnitsPerSecond").asLong());
        assertEquals("ACTIVE", describedWarmThroughput.get("Status").asString());
    }

    private static final String ON_DEMAND_REASON = "initial throughput for OnDemand. See: https://docs.aws.amazon.com/"
            + "amazondynamodb/latest/developerguide/on-demand-capacity-mode.html#on-demand-capacity-mode-initial";
    private static final String CURRENT_REASON = "current WarmThroughput, decreasing WarmThroughput is not supported";

    private JsonNode warmTableRequest(String name, boolean onDemand, String tableWarm, String indexWarm) {
        String capacity = onDemand ? "\"BillingMode\": \"PAY_PER_REQUEST\","
                : "\"ProvisionedThroughput\": {\"ReadCapacityUnits\": 5, \"WriteCapacityUnits\": 6},";
        String indexCapacity = onDemand ? ""
                : "\"ProvisionedThroughput\": {\"ReadCapacityUnits\": 7, \"WriteCapacityUnits\": 8},";
        return json("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "g", "AttributeType": "S"}
                    ],
                    %s
                    %s
                    "GlobalSecondaryIndexes": [{
                        "IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        %s
                        %s
                        "Projection": {"ProjectionType": "ALL"}
                    }]
                }
                """.formatted(name, capacity,
                tableWarm == null ? "" : "\"WarmThroughput\": " + tableWarm + ",",
                indexCapacity, indexWarm == null ? "" : "\"WarmThroughput\": " + indexWarm + ","));
    }

    private JsonNode createWarmTable(String name, boolean onDemand, String tableWarm, String indexWarm)
            throws Exception {
        Response response = handler.handle("CreateTable", warmTableRequest(name, onDemand, tableWarm, indexWarm),
                "eu-west-1");
        assertEquals(200, response.getStatus());
        return mapper.convertValue(response.getEntity(), JsonNode.class).get("TableDescription");
    }

    private AwsException warmFailure(String operation, JsonNode request) {
        return assertThrows(AwsException.class, () -> handler.handle(operation, request, "eu-west-1"));
    }

    private JsonNode updateWarm(String body) throws Exception {
        Response response = handler.handle("UpdateTable", json(body), "eu-west-1");
        assertEquals(200, response.getStatus());
        return mapper.convertValue(response.getEntity(), JsonNode.class).get("TableDescription");
    }

    private static void assertWarm(JsonNode warm, long read, long write, String status) {
        assertEquals(read, warm.get("ReadUnitsPerSecond").asLong());
        assertEquals(write, warm.get("WriteUnitsPerSecond").asLong());
        assertEquals(status, warm.get("Status").asString());
    }

    @Test
    void createTableEchoesRequestedWarmThroughputAsUpdating() throws Exception {
        JsonNode description = createWarmTable("warm-create-echo", true,
                "{\"ReadUnitsPerSecond\": 15000, \"WriteUnitsPerSecond\": 5000}",
                "{\"ReadUnitsPerSecond\": 13000}");

        assertWarm(description.get("WarmThroughput"), 15000, 5000, "UPDATING");
        JsonNode indexWarm = description.get("GlobalSecondaryIndexes").get(0).get("WarmThroughput");
        assertEquals(2, indexWarm.size());
        assertEquals(13000, indexWarm.get("ReadUnitsPerSecond").asLong());
        assertFalse(indexWarm.has("WriteUnitsPerSecond"));
        assertEquals("UPDATING", indexWarm.get("Status").asString());
        assertWarm(warmThroughputOf(describedTable("warm-create-echo")), 15000, 5000, "ACTIVE");
        assertWarm(warmThroughputOf(describedGsi("warm-create-echo", "gsi1")), 13000, 4000, "ACTIVE");
    }

    @Test
    void createTableWithOneWarmMemberKeepsTheOtherAtItsBaseline() throws Exception {
        JsonNode description = createWarmTable("warm-create-one", true, "{\"ReadUnitsPerSecond\": 12000}", null);

        JsonNode warm = description.get("WarmThroughput");
        assertEquals(2, warm.size());
        assertEquals("UPDATING", warm.get("Status").asString());
        assertWarm(warmThroughputOf(describedTable("warm-create-one")), 12000, 4000, "ACTIVE");
    }

    @Test
    void createTableWithoutWarmThroughputOmitsTableAndIndexWarmThroughput() throws Exception {
        JsonNode description = createWarmTable("warm-create-none", false, null, null);

        assertFalse(description.has("WarmThroughput"));
        assertFalse(description.get("GlobalSecondaryIndexes").get(0).has("WarmThroughput"));
    }

    @Test
    void createTableIgnoresEmptyWarmThroughput() throws Exception {
        JsonNode description = createWarmTable("warm-create-empty", false, "{}", "{}");

        assertFalse(description.has("WarmThroughput"));
        assertFalse(description.get("GlobalSecondaryIndexes").get(0).has("WarmThroughput"));
        assertWarm(warmThroughputOf(describedTable("warm-create-empty")), 5, 6, "ACTIVE");
    }

    @Test
    void createTableRejectsWarmThroughputBelowOnDemandInitialThroughput() {
        AwsException readEx = warmFailure("CreateTable", warmTableRequest("warm-low-od", true,
                "{\"ReadUnitsPerSecond\": 11999, \"WriteUnitsPerSecond\": 1}", null));
        assertEquals("ValidationException", readEx.getErrorCode());
        assertEquals(400, readEx.getHttpStatus());
        assertEquals("One or more parameter values were invalid: Requested ReadUnitsPerSecond for WarmThroughput "
                + "for table is lower than " + ON_DEMAND_REASON, readEx.getMessage());

        AwsException writeEx = warmFailure("CreateTable", warmTableRequest("warm-low-od", true,
                "{\"WriteUnitsPerSecond\": 0}", null));
        assertEquals("One or more parameter values were invalid: Requested WriteUnitsPerSecond for WarmThroughput "
                + "for table is lower than " + ON_DEMAND_REASON, writeEx.getMessage());
        assertThrows(AwsException.class, () -> describedTable("warm-low-od"));
    }

    @Test
    void createTableRejectsIndexWarmThroughputBelowOnDemandInitialThroughput() {
        AwsException ex = warmFailure("CreateTable", warmTableRequest("warm-low-od-index", true, null,
                "{\"WriteUnitsPerSecond\": 3999}"));

        assertEquals("One or more parameter values were invalid: Requested WriteUnitsPerSecond for WarmThroughput "
                + "for index gsi1 is lower than " + ON_DEMAND_REASON, ex.getMessage());
        assertThrows(AwsException.class, () -> describedTable("warm-low-od-index"));
    }

    @Test
    void createTableRejectsWarmThroughputBelowProvisionedCapacity() {
        AwsException readEx = warmFailure("CreateTable", warmTableRequest("warm-low-prov", false,
                "{\"ReadUnitsPerSecond\": 4, \"WriteUnitsPerSecond\": 1}", null));
        assertEquals("One or more parameter values were invalid: Requested ReadUnitsPerSecond for WarmThroughput "
                + "for table is lower than ReadCapacityUnits of ProvisionedThroughput", readEx.getMessage());

        AwsException writeEx = warmFailure("CreateTable", warmTableRequest("warm-low-prov", false,
                "{\"ReadUnitsPerSecond\": 5, \"WriteUnitsPerSecond\": 5}", null));
        assertEquals("One or more parameter values were invalid: Requested WriteUnitsPerSecond for WarmThroughput "
                + "for table is lower than WriteCapacityUnits of ProvisionedThroughput", writeEx.getMessage());

        AwsException indexEx = warmFailure("CreateTable", warmTableRequest("warm-low-prov", false, null,
                "{\"ReadUnitsPerSecond\": 6}"));
        assertEquals("One or more parameter values were invalid: Requested ReadUnitsPerSecond for WarmThroughput "
                + "for index gsi1 is lower than ReadCapacityUnits of ProvisionedThroughput", indexEx.getMessage());
        assertThrows(AwsException.class, () -> describedTable("warm-low-prov"));
    }

    @Test
    void createTableChecksTheTableBeforeItsIndexes() {
        AwsException ex = warmFailure("CreateTable", warmTableRequest("warm-order-create", true,
                "{\"WriteUnitsPerSecond\": 1}", "{\"ReadUnitsPerSecond\": 1}"));

        assertTrue(ex.getMessage().contains("WriteUnitsPerSecond for WarmThroughput for table"));
    }

    @Test
    void updateTableRaisesTableWarmThroughputOnOnDemandAndProvisionedTables() throws Exception {
        createWarmTable("warm-raise-od", true, null, null);
        createWarmTable("warm-raise-prov", false, null, null);

        JsonNode onDemand = updateWarm("""
                {"TableName": "warm-raise-od", "WarmThroughput": {"ReadUnitsPerSecond": 20000}}
                """);
        JsonNode provisioned = updateWarm("""
                {"TableName": "warm-raise-prov", "WarmThroughput": {"WriteUnitsPerSecond": 50}}
                """);

        assertWarm(onDemand.get("WarmThroughput"), 20000, 4000, "UPDATING");
        assertWarm(provisioned.get("WarmThroughput"), 5, 50, "UPDATING");
        assertWarm(warmThroughputOf(describedTable("warm-raise-od")), 20000, 4000, "ACTIVE");
        assertWarm(warmThroughputOf(describedTable("warm-raise-prov")), 5, 50, "ACTIVE");
    }

    @Test
    void updateTableMarksOnlyRequestedTargetsAsUpdating() throws Exception {
        createWarmTable("warm-flags", true, null, null);

        JsonNode indexOnly = updateWarm("""
                {"TableName": "warm-flags", "GlobalSecondaryIndexUpdates": [
                    {"Update": {"IndexName": "gsi1", "WarmThroughput": {"ReadUnitsPerSecond": 13000}}}]}
                """);

        assertWarm(indexOnly.get("WarmThroughput"), 12000, 4000, "ACTIVE");
        assertWarm(indexOnly.get("GlobalSecondaryIndexes").get(0).get("WarmThroughput"), 13000, 4000, "UPDATING");
        assertWarm(warmThroughputOf(describedGsi("warm-flags", "gsi1")), 13000, 4000, "ACTIVE");

        JsonNode tableOnly = updateWarm("""
                {"TableName": "warm-flags", "WarmThroughput": {"WriteUnitsPerSecond": 4001}}
                """);

        assertWarm(tableOnly.get("WarmThroughput"), 12000, 4001, "UPDATING");
        assertWarm(tableOnly.get("GlobalSecondaryIndexes").get(0).get("WarmThroughput"), 13000, 4000, "ACTIVE");
    }

    @Test
    void updateTableAcceptsWarmThroughputEqualToTheCurrentValue() throws Exception {
        createWarmTable("warm-equal", true, null, null);

        JsonNode description = updateWarm("""
                {"TableName": "warm-equal", "WarmThroughput": {"ReadUnitsPerSecond": 12000, "WriteUnitsPerSecond": 4000}}
                """);

        assertWarm(description.get("WarmThroughput"), 12000, 4000, "UPDATING");
    }

    @Test
    void updateTableRejectsLoweringTableWarmThroughput() throws Exception {
        createWarmTable("warm-lower", true, "{\"ReadUnitsPerSecond\": 15000, \"WriteUnitsPerSecond\": 6000}", null);

        AwsException readEx = warmFailure("UpdateTable", json("""
                {"TableName": "warm-lower", "WarmThroughput": {"ReadUnitsPerSecond": 14999}}
                """));
        assertEquals("ValidationException", readEx.getErrorCode());
        assertEquals("One or more parameter values were invalid: Requested ReadUnitsPerSecond for WarmThroughput "
                + "for table is lower than " + CURRENT_REASON, readEx.getMessage());

        AwsException writeEx = warmFailure("UpdateTable", json("""
                {"TableName": "warm-lower", "WarmThroughput": {"WriteUnitsPerSecond": 5999}}
                """));
        assertEquals("One or more parameter values were invalid: Requested WriteUnitsPerSecond for WarmThroughput "
                + "for table is lower than " + CURRENT_REASON, writeEx.getMessage());
        assertWarm(warmThroughputOf(describedTable("warm-lower")), 15000, 6000, "ACTIVE");
    }

    @Test
    void updateTableRejectsLoweringIndexWarmThroughputAndChecksTableFirst() throws Exception {
        createWarmTable("warm-lower-index", true, null, "{\"ReadUnitsPerSecond\": 14000}");

        AwsException indexEx = warmFailure("UpdateTable", json("""
                {"TableName": "warm-lower-index", "GlobalSecondaryIndexUpdates": [
                    {"Update": {"IndexName": "gsi1", "WarmThroughput": {"ReadUnitsPerSecond": 13999}}}]}
                """));
        assertEquals("One or more parameter values were invalid: Requested ReadUnitsPerSecond for WarmThroughput "
                + "for index gsi1 is lower than " + CURRENT_REASON, indexEx.getMessage());

        AwsException orderEx = warmFailure("UpdateTable", json("""
                {"TableName": "warm-lower-index", "WarmThroughput": {"ReadUnitsPerSecond": 1},
                 "GlobalSecondaryIndexUpdates": [
                    {"Update": {"IndexName": "gsi1", "WarmThroughput": {"ReadUnitsPerSecond": 1}}}]}
                """));
        assertTrue(orderEx.getMessage().contains("for table"));
    }

    @Test
    void updateTableKeepsIndexWarmThroughputThroughACapacityCut() throws Exception {
        createWarmTable("warm-index-cut", false, null, null);
        String capacityUpdate = """
                {"TableName": "warm-index-cut", "GlobalSecondaryIndexUpdates": [{"Update": {"IndexName": "gsi1",
                    "ProvisionedThroughput": {"ReadCapacityUnits": %d, "WriteCapacityUnits": %d}}}]}
                """;
        updateWarm(capacityUpdate.formatted(20, 30));
        updateWarm(capacityUpdate.formatted(7, 8));

        assertWarm(warmThroughputOf(describedGsi("warm-index-cut", "gsi1")), 20, 30, "ACTIVE");
        AwsException ex = warmFailure("UpdateTable", json("""
                {"TableName": "warm-index-cut", "GlobalSecondaryIndexUpdates": [
                    {"Update": {"IndexName": "gsi1", "WarmThroughput": {"ReadUnitsPerSecond": 19}}}]}
                """));
        assertEquals("One or more parameter values were invalid: Requested ReadUnitsPerSecond for WarmThroughput "
                + "for index gsi1 is lower than " + CURRENT_REASON, ex.getMessage());
    }

    @Test
    void createTableReportsAnExistingTableBeforeAnyWarmThroughputCheck() throws Exception {
        createWarmTable("warm-create-order", true, null, null);

        AwsException ex = warmFailure("CreateTable",
                warmTableRequest("warm-create-order", true, "{\"ReadUnitsPerSecond\": 1}", null));

        assertEquals("ResourceInUseException", ex.getErrorCode());
    }

    @Test
    void createTableRejectsWarmThroughputAboveThePerTableQuota() {
        AwsException tableEx = warmFailure("CreateTable",
                warmTableRequest("warm-quota-create", true, "{\"ReadUnitsPerSecond\": 40001}", null));
        assertEquals("LimitExceededException", tableEx.getErrorCode());
        assertEquals("Subscriber limit exceeded: Requested ReadUnitsPerSecond for WarmThroughput for table exceeds "
                + "TableMaxReadCapacityUnits of the account in region eu-west-1", tableEx.getMessage());

        AwsException indexEx = warmFailure("CreateTable",
                warmTableRequest("warm-quota-create", false, null, "{\"WriteUnitsPerSecond\": 40001}"));
        assertEquals("Subscriber limit exceeded: Requested WriteUnitsPerSecond for WarmThroughput for index gsi1 "
                + "exceeds TableMaxWriteCapacityUnits of the account in region eu-west-1", indexEx.getMessage());

        AwsException lowFirst = warmFailure("CreateTable", warmTableRequest("warm-quota-create", true,
                "{\"ReadUnitsPerSecond\": 1, \"WriteUnitsPerSecond\": 40001}", null));
        assertEquals("ValidationException", lowFirst.getErrorCode());
        assertThrows(AwsException.class, () -> describedTable("warm-quota-create"));
    }

    @Test
    void updateTableRejectsWarmThroughputAboveThePerTableQuota() throws Exception {
        createWarmTable("warm-quota-update", true, null, null);

        AwsException tableEx = warmFailure("UpdateTable", json("""
                {"TableName": "warm-quota-update", "WarmThroughput": {"ReadUnitsPerSecond": 40001,
                    "WriteUnitsPerSecond": 1}}
                """));
        assertEquals("Subscriber limit exceeded: Requested ReadUnitsPerSecond for WarmThroughput for table exceeds "
                + "TableMaxReadCapacityUnits of the account in region eu-west-1", tableEx.getMessage());

        AwsException indexEx = warmFailure("UpdateTable", json("""
                {"TableName": "warm-quota-update", "GlobalSecondaryIndexUpdates": [
                    {"Update": {"IndexName": "gsi1", "WarmThroughput": {"WriteUnitsPerSecond": 40001}}}]}
                """));
        assertEquals("Subscriber limit exceeded: Requested WriteUnitsPerSecond for WarmThroughput for index gsi1 "
                + "exceeds TableMaxWriteCapacityUnits of the account in region eu-west-1", indexEx.getMessage());

        assertWarm(warmThroughputOf(describedTable("warm-quota-update")), 12000, 4000, "ACTIVE");
        updateWarm("""
                {"TableName": "warm-quota-update", "WarmThroughput": {"ReadUnitsPerSecond": 40000,
                    "WriteUnitsPerSecond": 40000}}
                """);
        assertWarm(warmThroughputOf(describedTable("warm-quota-update")), 40000, 40000, "ACTIVE");
    }

    @Test
    void updateTableRejectsEmptyTableWarmThroughputWithInternalFailure() throws Exception {
        createWarmTable("warm-empty-table", true, null, null);

        AwsException ex = warmFailure("UpdateTable", json("""
                {"TableName": "warm-empty-table", "WarmThroughput": {}}
                """));

        assertEquals("InternalFailure", ex.getErrorCode());
        assertEquals(500, ex.getHttpStatus());
    }

    @Test
    void updateTableReportsAMissingTableBeforeAnyWarmThroughputCheck() {
        AwsException ex = warmFailure("UpdateTable", json("""
                {"TableName": "warm-no-such-table", "WarmThroughput": {}}
                """));

        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void updateTableRejectsEmptyIndexWarmThroughput() throws Exception {
        createWarmTable("warm-empty-index", true, null, null);

        AwsException ex = warmFailure("UpdateTable", json("""
                {"TableName": "warm-empty-index", "GlobalSecondaryIndexUpdates": [
                    {"Update": {"IndexName": "gsi1", "WarmThroughput": {}}}]}
                """));

        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("One or more parameter values were invalid: WarmThroughput must have at least one of "
                + "ReadUnitsPerSecond or WriteUnitsPerSecond specified for index: gsi1", ex.getMessage());
    }

    @Test
    void updateTableRejectsWarmOnlyUpdateOfAMissingIndexWithInternalFailure() throws Exception {
        createWarmTable("warm-missing-index", true, null, null);

        AwsException ex = warmFailure("UpdateTable", json("""
                {"TableName": "warm-missing-index", "GlobalSecondaryIndexUpdates": [
                    {"Update": {"IndexName": "nope", "WarmThroughput": {"ReadUnitsPerSecond": 13000}}}]}
                """));
        assertEquals("InternalFailure", ex.getErrorCode());
        assertEquals(500, ex.getHttpStatus());

        AwsException other = warmFailure("UpdateTable", json("""
                {"TableName": "warm-missing-index", "GlobalSecondaryIndexUpdates": [
                    {"Update": {"IndexName": "nope", "OnDemandThroughput": {"MaxReadRequestUnits": 10}}}]}
                """));
        assertEquals("ResourceNotFoundException", other.getErrorCode());
    }

    @Test
    void updateTableCreatedIndexFollowsTheCreateTableWarmThroughputRules() throws Exception {
        createWarmTable("warm-index-create", true, null, null);
        String create = """
                {"TableName": "warm-index-create",
                 "AttributeDefinitions": [{"AttributeName": "h", "AttributeType": "S"}],
                 "GlobalSecondaryIndexUpdates": [{"Create": {
                    "IndexName": "gsi2",
                    "KeySchema": [{"AttributeName": "h", "KeyType": "HASH"}],
                    "Projection": {"ProjectionType": "ALL"},
                    "WarmThroughput": %s}}]}
                """;

        AwsException ex = warmFailure("UpdateTable", json(create.formatted("{\"ReadUnitsPerSecond\": 100}")));
        assertEquals("One or more parameter values were invalid: Requested ReadUnitsPerSecond for WarmThroughput "
                + "for index gsi2 is lower than " + ON_DEMAND_REASON, ex.getMessage());

        JsonNode description = updateWarm(create.formatted("{\"ReadUnitsPerSecond\": 12500}"));
        JsonNode created = description.get("GlobalSecondaryIndexes").get(1).get("WarmThroughput");
        assertWarm(created, 12500, 4000, "UPDATING");
        assertWarm(description.get("GlobalSecondaryIndexes").get(0).get("WarmThroughput"), 12000, 4000, "ACTIVE");
        assertWarm(warmThroughputOf(describedGsi("warm-index-create", "gsi2")), 12500, 4000, "ACTIVE");
    }

    @Test
    void updateTableIgnoresEmptyWarmThroughputOnACreatedIndex() throws Exception {
        createWarmTable("warm-index-create-empty", true, null, null);

        JsonNode description = updateWarm("""
                {"TableName": "warm-index-create-empty",
                 "AttributeDefinitions": [{"AttributeName": "h", "AttributeType": "S"}],
                 "GlobalSecondaryIndexUpdates": [{"Create": {
                    "IndexName": "gsi2",
                    "KeySchema": [{"AttributeName": "h", "KeyType": "HASH"}],
                    "Projection": {"ProjectionType": "ALL"},
                    "WarmThroughput": {}}}]}
                """);

        assertWarm(description.get("GlobalSecondaryIndexes").get(1).get("WarmThroughput"), 12000, 4000, "ACTIVE");
    }

    private JsonNode describedTable(String tableName) throws Exception {
        Response response = handler.handle("DescribeTable",
                mapper.createObjectNode().put("TableName", tableName), "eu-west-1");
        assertEquals(200, response.getStatus());
        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        return body.get("Table");
    }

    private JsonNode describedGsi(String tableName, String indexName) throws Exception {
        Response response = handler.handle("DescribeTable",
                mapper.createObjectNode().put("TableName", tableName), "eu-west-1");
        assertEquals(200, response.getStatus());
        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        for (JsonNode gsi : body.get("Table").get("GlobalSecondaryIndexes")) {
            if (indexName.equals(gsi.get("IndexName").asString())) {
                return gsi;
            }
        }
        throw new AssertionError("DescribeTable lists no GSI named " + indexName);
    }

    private static JsonNode warmThroughputOf(JsonNode gsi) {
        assertTrue(gsi.has("WarmThroughput"), "The GSI description must report its WarmThroughput");
        return gsi.get("WarmThroughput");
    }

    @Test
    void updateTableRejectsConflictingDeleteAndUpdateWithoutRemovingGsi() throws Exception {
        createProvisionedTableWithGsi("gsi-conflicting-update-table", "eu-west-1");

        ObjectNode updateRequest = mapper.createObjectNode();
        updateRequest.put("TableName", "gsi-conflicting-update-table");
        updateRequest.set("GlobalSecondaryIndexUpdates", mapper.createArrayNode()
                .add(mapper.createObjectNode().set("Delete",
                        mapper.createObjectNode().put("IndexName", "TitleIndex")))
                .add(mapper.createObjectNode().set("Update", mapper.createObjectNode()
                        .put("IndexName", "TitleIndex")
                        .set("ProvisionedThroughput", mapper.createObjectNode()
                                .put("ReadCapacityUnits", 20)
                                .put("WriteCapacityUnits", 30)))));

        RuntimeException error = assertThrows(RuntimeException.class,
                () -> handler.handle("UpdateTable", updateRequest, "eu-west-1"));

        ObjectNode describeRequest = mapper.createObjectNode();
        describeRequest.put("TableName", "gsi-conflicting-update-table");
        Response describeResponse = handler.handle("DescribeTable", describeRequest, "eu-west-1");
        JsonNode describeBody = mapper.convertValue(describeResponse.getEntity(), JsonNode.class);
        JsonNode describedIndexes = describeBody.get("Table").path("GlobalSecondaryIndexes");
        assertAll(
                () -> assertTrue(error instanceof AwsException awsError
                        && "ValidationException".equals(awsError.getErrorCode())),
                () -> assertEquals(1, describedIndexes.size()));
    }

    private static final String SEE_GUIDE =
            " Refer to the Amazon DynamoDB Developer Guide for current limits and how to request higher limits.";

    private JsonNode quotaTableRequest(String tableName, long read, long write, long gsiRead, long gsiWrite) {
        return json("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "g", "AttributeType": "S"}
                    ],
                    "ProvisionedThroughput": {"ReadCapacityUnits": %d, "WriteCapacityUnits": %d},
                    "GlobalSecondaryIndexes": [{
                        "IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "KEYS_ONLY"},
                        "ProvisionedThroughput": {"ReadCapacityUnits": %d, "WriteCapacityUnits": %d}
                    }]
                }
                """.formatted(tableName, read, write, gsiRead, gsiWrite));
    }

    private JsonNode throughputUpdate(String tableName, long read, long write) {
        return json("""
                {"TableName": "%s", "ProvisionedThroughput": {"ReadCapacityUnits": %d, "WriteCapacityUnits": %d}}
                """.formatted(tableName, read, write));
    }

    private AwsException expectLimitExceeded(String action, JsonNode request) {
        AwsException ex = assertThrows(AwsException.class, () -> handler.handle(action, request, "eu-west-2"));
        assertEquals("LimitExceededException", ex.getErrorCode());
        return ex;
    }

    // Answers of DynamoDB in us-east-1. OMP stands for "One or more parameter values were invalid".
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {} | NOTHING
            {"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | NOTHING
            {"GlobalSecondaryIndexUpdates":[]} | NOTHING
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"BillingMode":"PROVISIONED","OnDemandThroughput":{"MaxWriteRequestUnits":5}} | OMP: MaxWriteRequestUnits for OnDemandThroughput cannot be specified when the table BillingMode is PROVISIONED
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"BillingMode":"PROVISIONED","OnDemandThroughput":{"MaxReadRequestUnits":5},"SSESpecification":{"Enabled":true,"SSEType":"AES256"}} | OMP: MaxReadRequestUnits for OnDemandThroughput cannot be specified when the table BillingMode is PROVISIONED
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"BillingMode":"PROVISIONED","OnDemandThroughput":{}} | OMP: MaxWriteRequestUnits for OnDemandThroughput cannot be specified when the table BillingMode is PROVISIONED
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"BillingMode":"PROVISIONED","GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"gix","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"OnDemandThroughput":{}}}]} | OMP: MaxWriteRequestUnits for OnDemandThroughput for index : gix cannot be specified when table BillingMode is PROVISIONED
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"gix","WarmThroughput":{"ReadUnitsPerSecond":12000},"OnDemandThroughput":{}}}]} | OMP: WarmThroughput must be the only operation in the request for index: gix
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"OnDemandThroughput":{}} | Requested resource not found: Table: Missing not found
            {"GlobalSecondaryIndexUpdates":[],"TableClass":"STANDARD"} | OMP: List of GlobalSecondaryIndexUpdates is empty
            {"GlobalSecondaryIndexUpdates":[],"SSESpecification":{"Enabled":true,"SSEType":"AES256"}} | OMP: SSEType AES256 is not supported
            {"GlobalSecondaryIndexUpdates":[{}]} | OMP: One of GlobalSecondaryIndexUpdate.Update, GlobalSecondaryIndexUpdate.Create, GlobalSecondaryIndexUpdate.Delete must not be null
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}},"Delete":{"IndexName":"idx2"}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | OMP: Only one global secondary index action is allowed per GlobalSecondaryIndexUpdate object
            {"GlobalSecondaryIndexUpdates":[{},{"Delete":{"IndexName":"idx1"}},{"Delete":{"IndexName":"idx1"}}]} | OMP: Only one global secondary index update per index is allowed simultaneously. Index: idx1
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}},{"Delete":{"IndexName":"idx1"}},{"Delete":{"IndexName":"idx1"}}]} | OMP: Only one global secondary index update per index is allowed simultaneously. Index: idx1
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"BillingMode":"PROVISIONED","GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | OMP: ProvisionedThroughput is not specified for index: idx1
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"BillingMode":"PROVISIONED","GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx2","OnDemandThroughput":{"MaxReadRequestUnits":5}}},{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}]} | OMP: ProvisionedThroughput is not specified for index: idx2
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"BillingMode":"PROVISIONED","GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE"}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | OMP: ProvisionedThroughput is not specified for index: idx1
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"BillingMode":"PROVISIONED","GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"OnDemandThroughput":{"MaxReadRequestUnits":5}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | OMP: MaxReadRequestUnits for OnDemandThroughput for index : idx1 cannot be specified when table BillingMode is PROVISIONED
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"BillingMode":"PROVISIONED","GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"OnDemandThroughput":{"MaxWriteRequestUnits":5}}}]} | OMP: MaxWriteRequestUnits for OnDemandThroughput for index : idx1 cannot be specified when table BillingMode is PROVISIONED
            {"BillingMode":"PAY_PER_REQUEST","GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"StreamSpecification":{"StreamEnabled":true}} | OMP: ProvisionedThroughput should not be specified for index: idx1 when BillingMode is PAY_PER_REQUEST
            {"BillingMode":"PAY_PER_REQUEST","GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}}]} | OMP: ProvisionedThroughput cannot not be specified for index: idx1 when BillingMode is PAY_PER_REQUEST
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"StreamSpecification":{"StreamEnabled":true,"StreamViewType":"KEYS_ONLY"},"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | OMP: You cannot modify stream status while updating table IOPS
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"StreamSpecification":{"StreamEnabled":false}} | OMP: You cannot modify stream status while updating table IOPS
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"SSESpecification":{"Enabled":true}} | OMP: You cannot create or delete index while updating table IOPS
            {"StreamSpecification":{"StreamEnabled":true,"StreamViewType":"KEYS_ONLY"},"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"SSESpecification":{"Enabled":true}} | OMP: You cannot create or delete index while changing stream status
            {"SSESpecification":{"Enabled":true},"DeletionProtectionEnabled":true,"TableClass":"STANDARD"} | OMP: Server-Side Encryption modification must be the only operation in the request
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"SSESpecification":{"Enabled":false}} | OMP: Server-Side Encryption modification must be the only operation in the request
            {"SSESpecification":{},"TableClass":"STANDARD"} | OMP: Server-Side Encryption modification must be the only operation in the request
            {"DeletionProtectionEnabled":false,"TableClass":"STANDARD"} | OMP: TableClass modification must be the only operation in the request
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","OnDemandThroughput":{"MaxReadRequestUnits":5}}}],"TableClass":"STANDARD"} | OMP: TableClass modification must be the only operation in the request
            {"BillingMode":"PAY_PER_REQUEST","OnDemandThroughput":{"MaxReadRequestUnits":5},"TableClass":"STANDARD"} | OMP: TableClass modification must be the only operation in the request
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"DeletionProtectionEnabled":true} | OMP: DeletionProtection modification must be the only operation in the request
            {"OnDemandThroughput":{"MaxReadRequestUnits":0},"DeletionProtectionEnabled":true} | OMP: DeletionProtection modification must be the only operation in the request
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","OnDemandThroughput":{"MaxReadRequestUnits":5}}}]} | OMP: OnDemandThroughput can only be combined with BillingMode in an UpdateTable request
            {"BillingMode":"PAY_PER_REQUEST","StreamSpecification":{"StreamEnabled":true,"StreamViewType":"KEYS_ONLY"},"OnDemandThroughput":{"MaxReadRequestUnits":5}} | OMP: OnDemandThroughput can only be combined with BillingMode in an UpdateTable request
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"OnDemandThroughput":{"MaxReadRequestUnits":5}} | Requested resource not found: Table: Missing not found
            {"BillingMode":"PAY_PER_REQUEST","GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"OnDemandThroughput":{"MaxReadRequestUnits":5}} | Requested resource not found: Table: Missing not found
            {"BillingMode":"PAY_PER_REQUEST","StreamSpecification":{"StreamEnabled":true,"StreamViewType":"KEYS_ONLY"}} | Requested resource not found: Table: Missing not found
            {"OnDemandThroughput":{},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | Requested resource not found: Table: Missing not found
            {"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"TableClass":"STANDARD"} | Requested resource not found: Table: Missing not found
            {"SSESpecification":null,"TableClass":"STANDARD"} | Requested resource not found: Table: Missing not found
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}}],"SSESpecification":{"Enabled":true}} | OMP: Replica modification must be the only operation in the request
            {"MultiRegionConsistency":"EVENTUAL","GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx1"}}]} | OMP: Replica modification must be the only operation in the request
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}}],"StreamSpecification":{"StreamEnabled":true}} | OMP: Replica modification must be the only operation in the request
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}]} | OMP: AttributeDefinitions is not specified for index: idx1
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}}],"WarmThroughput":{"ReadUnitsPerSecond":12000},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | OMP: Replica modification must be the only operation in the request
            {"WarmThroughput":{"ReadUnitsPerSecond":12000},"TableClass":"STANDARD"} | OMP: TableClass modification must be the only operation in the request
            {"WarmThroughput":{"ReadUnitsPerSecond":12000},"BillingMode":"PAY_PER_REQUEST"} | OMP: WarmThroughput must be the only operation in the request
            {"WarmThroughput":{"ReadUnitsPerSecond":12000},"StreamSpecification":{"StreamEnabled":true,"StreamViewType":"KEYS_ONLY"}} | OMP: WarmThroughput must be the only operation in the request
            {"WarmThroughput":{"ReadUnitsPerSecond":12000},"OnDemandThroughput":{"MaxReadRequestUnits":5}} | OMP: OnDemandThroughput can only be combined with BillingMode in an UpdateTable request
            {"WarmThroughput":{"ReadUnitsPerSecond":12000},"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","OnDemandThroughput":{"MaxReadRequestUnits":5}}}]} | OMP: OnDemandThroughput can only be combined with BillingMode in an UpdateTable request
            {"WarmThroughput":{"ReadUnitsPerSecond":12000},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx1"}}]} | OMP: You cannot create or delete index while updating table IOPS
            {"WarmThroughput":{"ReadUnitsPerSecond":12000},"BillingMode":"PAY_PER_REQUEST","GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx1"}}]} | OMP: WarmThroughput must be the only operation in the request
            {"WarmThroughput":{"ReadUnitsPerSecond":12000},"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | Requested resource not found: Table: Missing not found
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","WarmThroughput":{"ReadUnitsPerSecond":12000}}}],"StreamSpecification":{"StreamEnabled":true,"StreamViewType":"KEYS_ONLY"}} | OMP: WarmThroughput must be the only operation in the request
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","WarmThroughput":{"ReadUnitsPerSecond":12000}}}],"OnDemandThroughput":{"MaxReadRequestUnits":5}} | OMP: OnDemandThroughput can only be combined with BillingMode in an UpdateTable request
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","WarmThroughput":{"ReadUnitsPerSecond":12000}}},{"Update":{"IndexName":"idx2","OnDemandThroughput":{"MaxReadRequestUnits":5}}}]} | Requested resource not found: Table: Missing not found
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","WarmThroughput":{"ReadUnitsPerSecond":12000},"OnDemandThroughput":{"MaxReadRequestUnits":5}}}]} | OMP: WarmThroughput must be the only operation in the request for index: idx1
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","WarmThroughput":{"ReadUnitsPerSecond":12000},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}}],"BillingMode":"PAY_PER_REQUEST"} | OMP: ProvisionedThroughput cannot not be specified for index: idx1 when BillingMode is PAY_PER_REQUEST
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","WarmThroughput":{"ReadUnitsPerSecond":12000}}}],"BillingMode":"PAY_PER_REQUEST","TableClass":"STANDARD"} | OMP: WarmThroughput must be the only operation in the request for index: idx1
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"WarmThroughput":{"ReadUnitsPerSecond":12000}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"BillingMode":"PAY_PER_REQUEST"} | Requested resource not found: Table: Missing not found
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"TableClass":"STANDARD"} | OMP: TableClass modification must be the only operation in the request
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | OMP: You cannot create or delete index while updating table IOPS
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"StreamSpecification":{"StreamEnabled":true,"StreamViewType":"KEYS_ONLY"}} | OMP: You cannot create or delete index while changing stream status
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"OnDemandThroughput":{"MaxReadRequestUnits":5}} | Requested resource not found: Table: Missing not found
            {"GlobalTableWitnessUpdates":[{"Create":{"RegionName":"us-east-1"}}],"TableClass":"STANDARD"} | OMP: Requests that modify replicas or witnesses must not also modify other fields
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}}],"GlobalTableWitnessUpdates":[{"Create":{"RegionName":"us-east-1"}}],"MultiRegionConsistency":"STRONG","TableClass":"STANDARD"} | OMP: Requests that modify replicas or witnesses must not also modify other fields
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}}],"GlobalTableWitnessUpdates":[{"Create":{"RegionName":"us-east-1"}}],"MultiRegionConsistency":"EVENTUAL"} | OMP: MultiRegionConsistency must be set as STRONG when GlobalTableWitnessUpdates parameter is present.
            {"GlobalTableSettingsReplicationMode":"ENABLED"} | Requested resource not found: Table: Missing not found
            {"GlobalTableSettingsReplicationMode":"ENABLED","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | OMP: GlobalTableSettingsReplicationMode modification must be the only operation in the request
            {"GlobalTableSettingsReplicationMode":"ENABLED","SSESpecification":{"Enabled":true},"TableClass":"STANDARD"} | OMP: GlobalTableSettingsReplicationMode modification must be the only operation in the request
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}}],"GlobalTableSettingsReplicationMode":"ENABLED"} | OMP: Replica modification must be the only operation in the request
            {"DisassociationProtectionEnabled":false} | Requested resource not found: Table: Missing not found
            {"DisassociationProtectionEnabled":false,"TableClass":"STANDARD"} | OMP: DisassociateProtectionEnabled modification must be the only operation in the request
            {"DisassociationProtectionEnabled":false,"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"StreamSpecification":{"StreamEnabled":true,"StreamViewType":"KEYS_ONLY"}} | OMP: DisassociateProtectionEnabled modification must be the only operation in the request
            {"DisassociationProtectionEnabled":false,"GlobalTableSettingsReplicationMode":"ENABLED"} | OMP: DisassociateProtectionEnabled modification must be the only operation in the request
            {"DisassociationProtectionEnabled":false,"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}}]} | OMP: Replica modification must be the only operation in the request
            {"DisassociationProtectionEnabled":false,"GlobalTableWitnessUpdates":[{"Create":{"RegionName":"us-east-1"}}]} | OMP: Requests that modify replicas or witnesses must not also modify other fields
            """)
    void updateTableRefusesChangesThatDoNotFitTogetherBeforeTheTable(String changes, String message) {
        ObjectNode request = (ObjectNode) mapper.readTree(changes);
        request.put("TableName", "Missing");

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("UpdateTable", request, "us-east-1"));

        assertEquals(message.replace("OMP", "One or more parameter values were invalid").replace("NOTHING",
                "At least one of ProvisionedThroughput, BillingMode, UpdateStreamEnabled, "
                        + "GlobalSecondaryIndexUpdates, SSESpecification, ReplicaUpdates, MultiAccountReplicaReady, "
                        + "ReplicaTransitRoleArn, MultiRegionConsistency, DeletionProtectionEnabled, "
                        + "OnDemandThroughput, WarmThroughput or TableClass is required"), ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"ProvisionedThroughput":{"ReadCapacityUnits":0,"WriteCapacityUnits":0}} | 2 validation errors detected: Value '0' at 'provisionedThroughput.writeCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value '0' at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            {"ProvisionedThroughput":{}} | 2 validation errors detected: Value null at 'provisionedThroughput.writeCapacityUnits' failed to satisfy constraint: Member must not be null; Value null at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must not be null
            {"ProvisionedThroughput":{"ReadCapacityUnits":0}} | 2 validation errors detected: Value null at 'provisionedThroughput.writeCapacityUnits' failed to satisfy constraint: Member must not be null; Value '0' at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            {"ProvisionedThroughput":{"ReadCapacityUnits":null,"WriteCapacityUnits":1}} | 1 validation error detected: Value null at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must not be null
            {"BillingMode":"X","ProvisionedThroughput":{},"StreamSpecification":{"StreamViewType":"X"},"SSESpecification":{"SSEType":"X"}} | 6 validation errors detected: Value 'X' at 'billingMode' failed to satisfy constraint: Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]; Value 'X' at 'sSESpecification.sSEType' failed to satisfy constraint: Member must satisfy enum value set: [AES256, KMS]; Value null at 'provisionedThroughput.writeCapacityUnits' failed to satisfy constraint: Member must not be null; Value null at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must not be null; Value 'X' at 'streamSpecification.streamViewType' failed to satisfy constraint: Member must satisfy enum value set: [OLD_IMAGE, KEYS_ONLY, NEW_AND_OLD_IMAGES, NEW_IMAGE]; Value null at 'streamSpecification.streamEnabled' failed to satisfy constraint: Member must not be null
            {"ProvisionedThroughput":{"ReadCapacityUnits":0,"WriteCapacityUnits":1},"StreamSpecification":{"StreamViewType":"X"}} | 3 validation errors detected: Value '0' at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value 'X' at 'streamSpecification.streamViewType' failed to satisfy constraint: Member must satisfy enum value set: [OLD_IMAGE, KEYS_ONLY, NEW_AND_OLD_IMAGES, NEW_IMAGE]; Value null at 'streamSpecification.streamEnabled' failed to satisfy constraint: Member must not be null
            {"TableClass":"X","ProvisionedThroughput":{"ReadCapacityUnits":0,"WriteCapacityUnits":1}} | Invalid table-class parameter provided. Please try again with a valid table-class value: [STANDARD, STANDARD_INFREQUENT_ACCESS].
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","ProvisionedThroughput":{"ReadCapacityUnits":0,"WriteCapacityUnits":0}}}]} | 2 validation errors detected: Value '0' at 'globalSecondaryIndexUpdates.1.member.update.provisionedThroughput.writeCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value '0' at 'globalSecondaryIndexUpdates.1.member.update.provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            {"GlobalSecondaryIndexUpdates":[{"Update":{"ProvisionedThroughput":{"ReadCapacityUnits":0,"WriteCapacityUnits":1}}}]} | 2 validation errors detected: Value null at 'globalSecondaryIndexUpdates.1.member.update.indexName' failed to satisfy constraint: Member must not be null; Value '0' at 'globalSecondaryIndexUpdates.1.member.update.provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"i","ProvisionedThroughput":{"ReadCapacityUnits":0,"WriteCapacityUnits":1}}}]} | 2 validation errors detected: Value 'i' at 'globalSecondaryIndexUpdates.1.member.update.indexName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value '0' at 'globalSecondaryIndexUpdates.1.member.update.provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            {"GlobalSecondaryIndexUpdates":[{"Create":{}}]} | 3 validation errors detected: Value null at 'globalSecondaryIndexUpdates.1.member.create.indexName' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.1.member.create.keySchema' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.1.member.create.projection' failed to satisfy constraint: Member must not be null
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[],"Projection":{"ProjectionType":"ALL"}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | 1 validation error detected: Value '[]' at 'globalSecondaryIndexUpdates.1.member.create.keySchema' failed to satisfy constraint: Member must have length greater than or equal to 1
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"X"}],"Projection":{"ProjectionType":"ALL"}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | 1 validation error detected: Value 'X' at 'globalSecondaryIndexUpdates.1.member.create.keySchema.1.member.keyType' failed to satisfy constraint: Member must satisfy enum value set: [HASH, RANGE]
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | 1 validation error detected: Value null at 'globalSecondaryIndexUpdates.1.member.create.keySchema.1.member.attributeName' failed to satisfy constraint: Member must not be null
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":[]}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | 1 validation error detected: Value '[]' at 'globalSecondaryIndexUpdates.1.member.create.projection.nonKeyAttributes' failed to satisfy constraint: Member must have length greater than or equal to 1
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"i","ProvisionedThroughput":{"ReadCapacityUnits":0,"WriteCapacityUnits":0},"Projection":{"ProjectionType":"X"}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | 5 validation errors detected: Value 'i' at 'globalSecondaryIndexUpdates.1.member.create.indexName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value null at 'globalSecondaryIndexUpdates.1.member.create.keySchema' failed to satisfy constraint: Member must not be null; Value 'X' at 'globalSecondaryIndexUpdates.1.member.create.projection.projectionType' failed to satisfy constraint: Member must satisfy enum value set: [ALL, INCLUDE, KEYS_ONLY]; Value '0' at 'globalSecondaryIndexUpdates.1.member.create.provisionedThroughput.writeCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value '0' at 'globalSecondaryIndexUpdates.1.member.create.provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","ProvisionedThroughput":{"ReadCapacityUnits":0,"WriteCapacityUnits":1}}},{"Delete":{}}]} | 2 validation errors detected: Value '0' at 'globalSecondaryIndexUpdates.1.member.update.provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value null at 'globalSecondaryIndexUpdates.2.member.delete.indexName' failed to satisfy constraint: Member must not be null
            {"GlobalSecondaryIndexUpdates":[{"Create":{},"Update":{}}]} | 4 validation errors detected: Value null at 'globalSecondaryIndexUpdates.1.member.create.indexName' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.1.member.create.keySchema' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.1.member.create.projection' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.1.member.update.indexName' failed to satisfy constraint: Member must not be null
            {"AttributeDefinitions":[{"AttributeName":"a"}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | 1 validation error detected: Value null at 'attributeDefinitions.1.member.attributeType' failed to satisfy constraint: Member must not be null
            {"AttributeDefinitions":[{"AttributeName":"a"}]} | 1 validation error detected: Value null at 'attributeDefinitions.1.member.attributeType' failed to satisfy constraint: Member must not be null
            {"AttributeDefinitions":[{}],"BillingMode":"X","ProvisionedThroughput":{"ReadCapacityUnits":0},"GlobalSecondaryIndexUpdates":[{"Create":{}}],"StreamSpecification":{"StreamViewType":"X"},"SSESpecification":{"SSEType":"X"},"ReplicaUpdates":[]} | 10 validation errors detected: Value '[]' at 'replicaUpdates' failed to satisfy constraint: Member must have length greater than or equal to 1; Value 'X' at 'billingMode' failed to satisfy constraint: Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]; Value 'X' at 'sSESpecification.sSEType' failed to satisfy constraint: Member must satisfy enum value set: [AES256, KMS]; Value null at 'provisionedThroughput.writeCapacityUnits' failed to satisfy constraint: Member must not be null; Value '0' at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value null at 'globalSecondaryIndexUpdates.1.member.create.indexName' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.1.member.create.keySchema' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.1.member.create.projection' failed to satisfy constraint: Member must not be null; Value 'X' at 'streamSpecification.streamViewType' failed to satisfy constraint: Member must satisfy enum value set: [OLD_IMAGE, KEYS_ONLY, NEW_AND_OLD_IMAGES, NEW_IMAGE]; Value null at 'streamSpecification.streamEnabled' failed to satisfy constraint: Member must not be null
            {"ReplicaUpdates":[],"ProvisionedThroughput":{"ReadCapacityUnits":0,"WriteCapacityUnits":1}} | 2 validation errors detected: Value '[]' at 'replicaUpdates' failed to satisfy constraint: Member must have length greater than or equal to 1; Value '0' at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | OMP: Unknown ProjectionType: null
            {"AttributeDefinitions":[{}],"TableClass":"STANDARD"} | 2 validation errors detected: Value null at 'attributeDefinitions.1.member.attributeType' failed to satisfy constraint: Member must not be null; Value null at 'attributeDefinitions.1.member.attributeName' failed to satisfy constraint: Member must not be null
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":null}}}]} | OMP: AttributeDefinitions is not specified for index: idx1
            {"GlobalSecondaryIndexUpdates":[{"Delete":{}},{"Delete":{}},{"Delete":{}},{"Delete":{}},{"Delete":{}},{"Delete":{}},{"Delete":{}},{"Delete":{}},{"Delete":{}},{"Delete":{}},{"Delete":{}}]} | 10 validation errors detected: Value null at 'globalSecondaryIndexUpdates.1.member.delete.indexName' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.2.member.delete.indexName' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.3.member.delete.indexName' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.4.member.delete.indexName' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.5.member.delete.indexName' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.6.member.delete.indexName' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.7.member.delete.indexName' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.8.member.delete.indexName' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.9.member.delete.indexName' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexUpdates.10.member.delete.indexName' failed to satisfy constraint: Member must not be null
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":10000000000000}} | Given value 10000000000000 for WriteCapacityUnits is out of bounds
            {"ProvisionedThroughput":{"ReadCapacityUnits":10000000000000,"WriteCapacityUnits":10000000000000}} | Given value 10000000000000 for ReadCapacityUnits is out of bounds
            {"ProvisionedThroughput":{"ReadCapacityUnits":18446744073709551617,"WriteCapacityUnits":1}} | Given value 9223372036854775807 for ReadCapacityUnits is out of bounds
            {"ProvisionedThroughput":{"ReadCapacityUnits":9223372036854775808,"WriteCapacityUnits":1}} | Given value 9223372036854775807 for ReadCapacityUnits is out of bounds
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":18446744073709551617}} | Given value 9223372036854775807 for WriteCapacityUnits is out of bounds
            {"ProvisionedThroughput":{"ReadCapacityUnits":-9223372036854775809,"WriteCapacityUnits":1}} | 1 validation error detected: Value '-9223372036854775808' at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            {"ProvisionedThroughput":{"ReadCapacityUnits":0.5,"WriteCapacityUnits":1}} | 1 validation error detected: Value '0' at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            {"ProvisionedThroughput":{"ReadCapacityUnits":10000000000000,"WriteCapacityUnits":1},"BillingMode":"PAY_PER_REQUEST"} | OMP: ProvisionedThroughput cannot be specified when BillingMode is PAY_PER_REQUEST
            {"ProvisionedThroughput":{"ReadCapacityUnits":10000000000000,"WriteCapacityUnits":1},"SSESpecification":{"Enabled":true,"SSEType":"AES256"}} | Given value 10000000000000 for ReadCapacityUnits is out of bounds
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"NonKeyAttributes":["x"]}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | OMP: Unknown ProjectionType: null
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"BillingMode":"PAY_PER_REQUEST"} | OMP: ProvisionedThroughput should not be specified for index: idx1 when BillingMode is PAY_PER_REQUEST
            """)
    void updateTableChecksItsValuesBeforeTheTable(String changes, String message) {
        ObjectNode request = (ObjectNode) json(changes);
        request.put("TableName", "Missing");

        assertEquals(message.replace("OMP", "One or more parameter values were invalid"),
                expectValidationException("UpdateTable", request).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}]} | ResourceNotFoundException | Requested resource not found: Table: Missing not found
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"SSESpecification":{"Enabled":true}} | ValidationException | OMP: Server-Side Encryption modification must be the only operation in the request
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | ValidationException | OMP: You cannot create or delete index while updating table IOPS
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"BillingMode":"PAY_PER_REQUEST"} | ResourceNotFoundException | Requested resource not found: Table: Missing not found
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"StreamSpecification":{"StreamEnabled":true,"StreamViewType":"KEYS_ONLY"}} | ValidationException | OMP: You cannot create or delete index while changing stream status
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx1"}}]} | ValidationException | OMP: Duplicate IndexName found across different index updates in the same request. Index: idx1
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | ValidationException | OMP: Duplicate IndexName found across different index updates in the same request. Index: idx1
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx1"}}]} | ValidationException | OMP: Duplicate IndexName found across different index updates in the same request. Index: idx1
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"StreamSpecification":{"StreamEnabled":true,"StreamViewType":"KEYS_ONLY"},"GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx1"}}]} | ValidationException | OMP: Duplicate IndexName found across different index updates in the same request. Index: idx1
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"SSESpecification":{"Enabled":true},"GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx1"}}]} | ValidationException | OMP: Duplicate IndexName found across different index updates in the same request. Index: idx1
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx2"}}]} | ResourceNotFoundException | Requested resource not found: Table: Missing not found
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","OnDemandThroughput":{"MaxReadRequestUnits":5}}}]} | ValidationException | OMP: Duplicate IndexName found across different index updates in the same request. Index: idx1
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}},{"Delete":{"IndexName":"idx1"}}]} | ValidationException | OMP: Only one vector index update per index is allowed simultaneously. Index: idx1
            {"VectorIndexUpdates":[],"TableClass":"STANDARD"} | ValidationException | OMP: List of VectorIndexUpdates is empty
            {"VectorIndexUpdates":[{}]} | ValidationException | OMP: One of VectorIndexUpdate.Create or VectorIndexUpdate.Delete must not be null
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"BillingMode":"PROVISIONED"} | ValidationException | OMP: Tables with vector indexes must be in PAY_PER_REQUEST mode
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"StreamSpecification":{"StreamEnabled":true}} | ValidationException | OMP: If stream is being enabled then UpdateViewType is required
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"StreamSpecification":{"StreamEnabled":true}} | ValidationException | OMP: Duplicate IndexName found across different index updates in the same request. Index: idx1
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx1"}},{"Delete":{"IndexName":"idx1"}}]} | ValidationException | OMP: Only one global secondary index update per index is allowed simultaneously. Index: idx1
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}}}]} | ResourceNotFoundException | Requested resource not found: Table: Missing not found
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}}}],"BillingMode":"PROVISIONED","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | ValidationException | OMP: Tables with vector indexes must be in PAY_PER_REQUEST mode
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}},"Delete":{"IndexName":"idx1"}}]} | ValidationException | OMP: Only one vector index action is allowed per VectorIndexUpdate object
            {"VectorIndexUpdates":[{"Create":{"IndexName":"idx1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}},"Delete":{"IndexName":"idx1"}}]} | ValidationException | OMP: Only one vector index update per index is allowed simultaneously. Index: idx1
            {"VectorIndexUpdates":[null]} | InternalFailure | ``
            {"VectorIndexUpdates":[{"Delete":{}}],"StreamSpecification":{}} | ValidationException | 2 validation errors detected: Value null at 'streamSpecification.streamEnabled' failed to satisfy constraint: Member must not be null; Value null at 'vectorIndexUpdates.1.member.delete.indexName' failed to satisfy constraint: Member must not be null
            {"VectorIndexUpdates":[{"Delete":{}}],"GlobalSecondaryIndexUpdates":[{"Delete":{}}],"ProvisionedThroughput":{"ReadCapacityUnits":0,"WriteCapacityUnits":1}} | ValidationException | 3 validation errors detected: Value '0' at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value null at 'globalSecondaryIndexUpdates.1.member.delete.indexName' failed to satisfy constraint: Member must not be null; Value null at 'vectorIndexUpdates.1.member.delete.indexName' failed to satisfy constraint: Member must not be null
            {"VectorIndexUpdates":[{"Create":{}}]} | ValidationException | 5 validation errors detected: Value null at 'vectorIndexUpdates.1.member.create.distanceFunction' failed to satisfy constraint: Member must not be null; Value null at 'vectorIndexUpdates.1.member.create.indexName' failed to satisfy constraint: Member must not be null; Value null at 'vectorIndexUpdates.1.member.create.projection' failed to satisfy constraint: Member must not be null; Value null at 'vectorIndexUpdates.1.member.create.vectorAttribute' failed to satisfy constraint: Member must not be null; Value null at 'vectorIndexUpdates.1.member.create.dimensions' failed to satisfy constraint: Member must not be null
            {"VectorIndexUpdates":[{"Create":{"IndexName":"x y","VectorAttribute":{},"Dimensions":0,"DistanceFunction":"X","Projection":{"ProjectionType":"X","NonKeyAttributes":[]},"SearchSchema":[{}]}}]} | ValidationException | 8 validation errors detected: Value 'X' at 'vectorIndexUpdates.1.member.create.distanceFunction' failed to satisfy constraint: Member must satisfy enum value set: [DOT_PRODUCT, COSINE, EUCLIDEAN]; Value 'x y' at 'vectorIndexUpdates.1.member.create.indexName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+; Value '[]' at 'vectorIndexUpdates.1.member.create.projection.nonKeyAttributes' failed to satisfy constraint: Member must have length greater than or equal to 1; Value 'X' at 'vectorIndexUpdates.1.member.create.projection.projectionType' failed to satisfy constraint: Member must satisfy enum value set: [ALL, INCLUDE, KEYS_ONLY]; Value null at 'vectorIndexUpdates.1.member.create.vectorAttribute.attributeName' failed to satisfy constraint: Member must not be null; Value null at 'vectorIndexUpdates.1.member.create.searchSchema.1.member.attributeName' failed to satisfy constraint: Member must not be null; Value null at 'vectorIndexUpdates.1.member.create.searchSchema.1.member.searchSchemaElementType' failed to satisfy constraint: Member must not be null; Value '0' at 'vectorIndexUpdates.1.member.create.dimensions' failed to satisfy constraint: Member must have value greater than or equal to 1
            {"VectorIndexUpdates":[{"Create":{}}],"AttributeDefinitions":[{}]} | ValidationException | 7 validation errors detected: Value null at 'attributeDefinitions.1.member.attributeType' failed to satisfy constraint: Member must not be null; Value null at 'attributeDefinitions.1.member.attributeName' failed to satisfy constraint: Member must not be null; Value null at 'vectorIndexUpdates.1.member.create.distanceFunction' failed to satisfy constraint: Member must not be null; Value null at 'vectorIndexUpdates.1.member.create.indexName' failed to satisfy constraint: Member must not be null; Value null at 'vectorIndexUpdates.1.member.create.projection' failed to satisfy constraint: Member must not be null; Value null at 'vectorIndexUpdates.1.member.create.vectorAttribute' failed to satisfy constraint: Member must not be null; Value null at 'vectorIndexUpdates.1.member.create.dimensions' failed to satisfy constraint: Member must not be null
            {"VectorIndexUpdates":[{"Create":{"IndexName":"x","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}}}]} | ValidationException | 1 validation error detected: Value 'x' at 'vectorIndexUpdates.1.member.create.indexName' failed to satisfy constraint: Member must have length greater than or equal to 3
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":0,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}}}]} | ValidationException | 1 validation error detected: Value '0' at 'vectorIndexUpdates.1.member.create.dimensions' failed to satisfy constraint: Member must have value greater than or equal to 1
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":5000,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}}}]} | ValidationException | OMP: Number of dimensions must be between 1 and 4096 inclusive.
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"INCLUDE"}}}]} | ValidationException | OMP: ProjectionType is INCLUDE, but NonKeyAttributes is not specified
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{}}}]} | ValidationException | OMP: Unknown ProjectionType: null
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}}},{"Delete":{"IndexName":"vix1"}}]} | ValidationException | OMP: Only one vector index update per index is allowed simultaneously. Index: vix1
            {"VectorIndexUpdates":[],"GlobalSecondaryIndexUpdates":[],"TableClass":"STANDARD"} | ValidationException | OMP: List of GlobalSecondaryIndexUpdates is empty
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}},{"Delete":{"IndexName":"idx1"}}],"GlobalSecondaryIndexUpdates":[]} | ValidationException | OMP: Only one vector index update per index is allowed simultaneously. Index: idx1
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}},{"Delete":{"IndexName":"idx1"}}],"GlobalSecondaryIndexUpdates":[{}]} | ValidationException | OMP: Only one vector index update per index is allowed simultaneously. Index: idx1
            {"VectorIndexUpdates":[{}],"GlobalSecondaryIndexUpdates":[{}]} | ValidationException | OMP: One of GlobalSecondaryIndexUpdate.Update, GlobalSecondaryIndexUpdate.Create, GlobalSecondaryIndexUpdate.Delete must not be null
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"zzz"}}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}]} | ValidationException | OMP: AttributeDefinitions is not specified for index: idx1
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx1"}},{}]} | ValidationException | OMP: Duplicate IndexName found across different index updates in the same request. Index: idx1
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"BillingMode":"PROVISIONED","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"SSESpecification":{"Enabled":true}} | ValidationException | OMP: Tables with vector indexes must be in PAY_PER_REQUEST mode
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"BillingMode":"PROVISIONED","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"SSESpecification":{"Enabled":true,"SSEType":"AES256"}} | ValidationException | OMP: SSEType AES256 is not supported
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"BillingMode":"PROVISIONED"} | ValidationException | OMP: ProvisionedThroughput must be specified when BillingMode is PROVISIONED
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"idx1"}}],"BillingMode":"PROVISIONED","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}}]} | ValidationException | OMP: Tables with vector indexes must be in PAY_PER_REQUEST mode
            {"VectorIndexUpdates":[],"BillingMode":"PROVISIONED","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | ValidationException | OMP: List of VectorIndexUpdates is empty
            {"VectorIndexUpdates":[{"Create":{"IndexName":"idx1","VectorAttribute":{"AttributeName":"v"},"Dimensions":5000,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}}}],"GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx1"}}]} | ValidationException | OMP: Duplicate IndexName found across different index updates in the same request. Index: idx1
            {"VectorIndexUpdates":[{}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}]} | ValidationException | OMP: AttributeDefinitions is not specified for index: idx1
            {"VectorIndexUpdates":[{"Delete":{"IndexName":"zzz"}}],"BillingMode":"PROVISIONED","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}]} | ValidationException | OMP: AttributeDefinitions is not specified for index: idx1
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":5000,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}}}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}]} | ValidationException | OMP: AttributeDefinitions is not specified for index: idx1
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"INCLUDE"}}}],"BillingMode":"PROVISIONED","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | ValidationException | OMP: Tables with vector indexes must be in PAY_PER_REQUEST mode
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":5000,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}}}],"TableClass":"STANDARD"} | ValidationException | OMP: Number of dimensions must be between 1 and 4096 inclusive.
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":5000,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}}}],"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}}]} | ValidationException | OMP: Number of dimensions must be between 1 and 4096 inclusive.
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":5000,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}}}],"StreamSpecification":{"StreamEnabled":true}} | ValidationException | OMP: Number of dimensions must be between 1 and 4096 inclusive.
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":5000,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}}},{"Create":{"IndexName":"vix2","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"INCLUDE"}}}]} | ValidationException | OMP: Number of dimensions must be between 1 and 4096 inclusive.
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"},"SearchSchema":[{"AttributeName":"s","SearchSchemaElementType":"INLINE_FILTER"}]}}]} | ValidationException | OMP: One element in SearchSchema is not defined in attribute definitions
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":5000,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"},"SearchSchema":[{"AttributeName":"s","SearchSchemaElementType":"INLINE_FILTER"}]}}]} | ValidationException | OMP: Number of dimensions must be between 1 and 4096 inclusive.
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"},"SearchSchema":[]}}]} | ValidationException | 1 validation error detected: Value '[]' at 'vectorIndexUpdates.1.member.create.searchSchema' failed to satisfy constraint: Member must have length greater than or equal to 1
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"INCLUDE"}}}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"g1x","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | ValidationException | OMP: Unknown ProjectionType: null
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":["v"]}}}]} | ResourceNotFoundException | Requested resource not found: Table: Missing not found
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"g1x","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":["x","x"]}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"s","AttributeType":"S"}]} | ValidationException | OMP: Duplicate element in NonKeyAttributes: x
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"g1x","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":[null,"x","x"]}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"s","AttributeType":"S"}]} | ValidationException | OMP: One element in NonKeyAttributes is null
            {"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"g1x","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL","NonKeyAttributes":["x","x"]}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"s","AttributeType":"S"}]} | ValidationException | OMP: ProjectionType is ALL, but NonKeyAttributes is specified
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":["y","x","x","y"]}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"s","AttributeType":"S"}]} | ValidationException | OMP: Duplicate element in NonKeyAttributes: x
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":[null,"x","x"]}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"s","AttributeType":"S"}]} | ValidationException | OMP: One element in NonKeyAttributes is null
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"},"SearchSchema":[{"AttributeName":"q","SearchSchemaElementType":"HASH"},{"AttributeName":"q","SearchSchemaElementType":"HASH"}]}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"s","AttributeType":"S"}]} | ValidationException | OMP: One element in SearchSchema is not defined in attribute definitions
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"INCLUDE"},"SearchSchema":[{"AttributeName":"q","SearchSchemaElementType":"HASH"}]}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"s","AttributeType":"S"}]} | ValidationException | OMP: One element in SearchSchema is not defined in attribute definitions
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"INCLUDE"},"SearchSchema":[{"AttributeName":"s","SearchSchemaElementType":"HASH"},{"AttributeName":"s","SearchSchemaElementType":"HASH"}]}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"s","AttributeType":"S"}]} | ValidationException | OMP: SearchSchema contains a duplicate AttributeName
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"},"SearchSchema":[{"AttributeName":"s","SearchSchemaElementType":"HASH"},{"AttributeName":"a","SearchSchemaElementType":"HASH"}]}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"s","AttributeType":"S"}]} | ValidationException | OMP: Value '2' at 'SearchSchema' failed to satisfy constraint: Member must have HASH count less than or equal to 1
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"},"SearchSchema":[{"AttributeName":"v","SearchSchemaElementType":"HASH"}]}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"s","AttributeType":"S"}]} | ValidationException | OMP: One element in SearchSchema is not defined in attribute definitions
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":5000,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":["x","x"]}}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"s","AttributeType":"S"}]} | ValidationException | OMP: Number of dimensions must be between 1 and 4096 inclusive.
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{},"SearchSchema":[{"AttributeName":"q","SearchSchemaElementType":"HASH"}]}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"s","AttributeType":"S"}]} | ValidationException | OMP: One element in SearchSchema is not defined in attribute definitions
            {"VectorIndexUpdates":[{"Create":{"IndexName":"vix1","VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"},"SearchSchema":[{"AttributeName":"s","SearchSchemaElementType":"HASH"},{"AttributeName":"a","SearchSchemaElementType":"INLINE_FILTER"}]}}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"s","AttributeType":"S"}]} | ResourceNotFoundException | Requested resource not found: Table: Missing not found
            """)
    void updateTableChecksVectorIndexUpdatesBeforeTheTable(String changes, String code, String message) {
        assertUpdateRefusedBeforeTheTable(changes, code, message);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"GlobalSecondaryIndexes\":[{\"IndexName\":\"gsi\",\"KeySchema\":[{\"AttributeName\":\"sk\",\"KeyType\":\"HASH\"}],",
            "\"VectorIndexes\":[{\"IndexName\":\"vec\",\"VectorAttribute\":{\"AttributeName\":\"v\"},\"Dimensions\":3,"
                    + "\"DistanceFunction\":\"COSINE\","})
    void createTableAndImportTableRefuseARepeatedOrNullNonKeyAttribute(String index) {
        assertNonKeyAttributesRefused(index, "[\"x\",\"x\",null]", "Duplicate element in NonKeyAttributes: x");
        assertNonKeyAttributesRefused(index, "[null,\"x\",\"x\"]", "One element in NonKeyAttributes is null");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"IndexName\":\"lsi\",\"Projection\":{\"ProjectionType\":\"ALL\"},\"KeySchema\":"
                    + "[{\"AttributeName\":\"pk\",\"KeyType\":\"HASH\"},{\"AttributeName\":\"a\",\"KeyType\":\"RANGE\"}]}",
            "{\"IndexName\":null}",
            "{\"IndexName\":\"l\"}",
            "{\"IndexName\":\"lsi\",\"Projection\":{\"ProjectionType\":\"INCLUDE\",\"NonKeyAttributes\":[null]}}"})
    void importTableIgnoresLocalSecondaryIndexes(String index) {
        JsonNode request = json("""
                {"S3BucketSource":{"S3Bucket":"bucket"},"InputFormat":"DYNAMODB_JSON","TableCreationParameters":
                 {"TableName":"Tbl","BillingMode":"PAY_PER_REQUEST",
                  "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"},{"AttributeName":"sk","KeyType":"RANGE"}],
                  "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"},
                                          {"AttributeName":"sk","AttributeType":"S"},
                                          {"AttributeName":"a","AttributeType":"S"}],
                  "LocalSecondaryIndexes":[%s]}}
                """.formatted(index));

        assertEquals("One or more parameter values were invalid: Number of attributes in KeySchema does not exactly "
                        + "match number of attributes defined in AttributeDefinitions",
                expectValidationException("ImportTable", request).getMessage());
    }

    private void assertNonKeyAttributesRefused(String index, String names, String message) {
        String table = """
                {"TableName":"Tbl","BillingMode":"PAY_PER_REQUEST",
                 "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"},{"AttributeName":"sk","KeyType":"RANGE"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"},
                                         {"AttributeName":"sk","AttributeType":"S"}],
                 %s"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":%s}}]}
                """.formatted(index, names);
        String importTable = """
                {"S3BucketSource":{"S3Bucket":"bucket"},"InputFormat":"DYNAMODB_JSON","TableCreationParameters":%s}
                """.formatted(table);

        assertEquals("One or more parameter values were invalid: " + message,
                expectValidationException("CreateTable", json(table)).getMessage());
        assertEquals("One or more parameter values were invalid: " + message,
                expectValidationException("ImportTable", json(importTable)).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"ReplicaUpdates":[{"Disassociate":{}}]} | 1 validation error detected: Value null at 'replicaUpdates.1.member.disassociate.regionName' failed to satisfy constraint: Member must not be null
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"X"}}]} | 1 validation error detected: Value 'X' at 'replicaUpdates.1.member.disassociate.disassociationMode' failed to satisfy constraint: Member must satisfy enum value set: [WAIT_FOR_REPLICATION]
            {"ReplicaUpdates":[{"Disassociate":{"DisassociationMode":"X"}}]} | 2 validation errors detected: Value null at 'replicaUpdates.1.member.disassociate.regionName' failed to satisfy constraint: Member must not be null; Value 'X' at 'replicaUpdates.1.member.disassociate.disassociationMode' failed to satisfy constraint: Member must satisfy enum value set: [WAIT_FOR_REPLICATION]
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1"}}]} | DisassociationMode must be specified for a Disassociate replica update.
            {"ReplicaUpdates":[{"Disassociate":null}]} | There are no actions specified in the Replica Update Action of the request.
            {"ReplicaUpdates":[{},{}]} | There are no actions specified in the Replica Update Action of the request.
            {"ReplicaUpdates":[{},{"Disassociate":{"RegionName":"us-east-1"}}]} | DisassociationMode must be specified for a Disassociate replica update.
            {"ReplicaUpdates":[{},{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}}]} | Requested resource not found: Table: Missing not found
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}},{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}}]} | Cannot add, delete, or update duplicate regions through ReplicaUpdates.
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}},{"Create":{"RegionName":"us-east-2"}}]} | Update table operation with more than one type of replica actions not allowed.
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}},{"Delete":{"RegionName":"us-east-2"}}]} | Update table operation with more than one type of replica actions not allowed.
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}},{"Update":{"RegionName":"us-east-2","TableClassOverride":"STANDARD"}}]} | Update table operation with more than one type of replica actions not allowed.
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-2"}},{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}}]} | Update table operation with more than one type of replica actions not allowed.
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"},"Create":{"RegionName":"us-east-2"}}]} | Update table operation with more than one type of replica actions not allowed.
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"X"}},{"Create":{"RegionName":"us-east-2"}}]} | 1 validation error detected: Value 'X' at 'replicaUpdates.1.member.disassociate.disassociationMode' failed to satisfy constraint: Member must satisfy enum value set: [WAIT_FOR_REPLICATION]
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}}],"TableClass":"STANDARD"} | OMP: Replica modification must be the only operation in the request
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}}],"DisassociationProtectionEnabled":false} | OMP: Replica modification must be the only operation in the request
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}}],"MultiRegionConsistency":"EVENTUAL"} | There are no actions specified in the Replica Update Action of the request.
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-2"}},{"Disassociate":{}}]} | 1 validation error detected: Value null at 'replicaUpdates.2.member.disassociate.regionName' failed to satisfy constraint: Member must not be null
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}}]} | Requested resource not found: Table: Missing not found
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-2","DisassociationMode":"WAIT_FOR_REPLICATION"}}]} | DisassociateReplicaAction can only disassociate the replica in the region receiving the request.
            """)
    void updateTableChecksADisassociationBeforeTheTable(String changes, String message) {
        ObjectNode request = (ObjectNode) json(changes);
        request.put("TableName", "Missing");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateTable", request, "us-east-1"));

        assertEquals(message.replace("OMP:", "One or more parameter values were invalid:"), ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"ReplicaUpdates":[{"Delete":{"RegionName":"us-east-1"}}]} | ValidationException | Cannot add or delete the local region through ReplicaUpdates. Use CreateTable, DeleteTable, or UpdateTable as required.
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1","TableClassOverride":"STANDARD"}}]} | ResourceNotFoundException | Requested resource not found: Table: Missing not found
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1"}}]} | ValidationException | There are no actions specified in the Replica Update Action of the request.
            {"ReplicaUpdates":[{"Create":{"RegionName":"xx-nope-1"}}]} | ValidationException | Region xx-nope-1 is not supported. The latest version of global tables are only supported in the following regions: [ap-south-2, ap-south-1, eu-south-1, eu-south-2, me-central-1, il-central-1, ca-central-1, ap-east-2, mx-central-1, eu-central-1, eu-central-2, us-west-1, us-west-2, me-west-1, af-south-1, eu-north-1, eu-west-3, eu-west-2, eu-west-1, ap-northeast-3, ap-northeast-2, ap-northeast-1, me-south-1, sa-west-1, sa-east-1, ap-east-1, ca-west-1, ap-southeast-1, ap-southeast-2, ap-southeast-3, ap-southeast-4, ap-southeast-5, us-east-1, ap-southeast-6, us-east-2, ap-southeast-7].
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}},{"Create":{"RegionName":"us-east-1"}}]} | ValidationException | Cannot add, delete, or update duplicate regions through ReplicaUpdates.
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}},{"Create":{"RegionName":"xx-nope-1"}}]} | ValidationException | Update table operation with more than one create or delete replica actions not allowed
            {"ReplicaUpdates":[{},{"Create":{"RegionName":"us-east-1"}}]} | ValidationException | Cannot add or delete the local region through ReplicaUpdates. Use CreateTable, DeleteTable, or UpdateTable as required.
            {"ReplicaUpdates":[{"Delete":{"RegionName":"us-east-1"}}],"MultiRegionConsistency":"EVENTUAL"} | ValidationException | Only Replica Create actions are supported when MultiRegionConsistency parameter is provided.
            {"ReplicaUpdates":[{"Delete":{}}],"BillingMode":"X"} | ValidationException | 2 validation errors detected: Value null at 'replicaUpdates.1.member.delete.regionName' failed to satisfy constraint: Member must not be null; Value 'X' at 'billingMode' failed to satisfy constraint: Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]
            {"ReplicaUpdates":[{"Disassociate":null,"Create":{"RegionName":"us-east-1"}}]} | ValidationException | Cannot add or delete the local region through ReplicaUpdates. Use CreateTable, DeleteTable, or UpdateTable as required.
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"xx-nope-1"}}]} | ValidationException | Region xx-nope-1 is not supported. The latest version of global tables are only supported in the following regions: [ap-south-2, ap-south-1, eu-south-1, eu-south-2, me-central-1, il-central-1, ca-central-1, ap-east-2, mx-central-1, eu-central-1, eu-central-2, us-west-1, us-west-2, me-west-1, af-south-1, eu-north-1, eu-west-3, eu-west-2, eu-west-1, ap-northeast-3, ap-northeast-2, ap-northeast-1, me-south-1, sa-west-1, sa-east-1, ap-east-1, ca-west-1, ap-southeast-1, ap-southeast-2, ap-southeast-3, ap-southeast-4, ap-southeast-5, us-east-1, ap-southeast-6, us-east-2, ap-southeast-7].
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}},{"Create":{"RegionName":"xx-nope-1"}}],"MultiRegionConsistency":"STRONG"} | ValidationException | Cannot add or delete the local region through ReplicaUpdates. Use CreateTable, DeleteTable, or UpdateTable as required.
            {"ReplicaUpdates":[{"Create":{"RegionName":"xx-nope-1"}},{"Create":{"RegionName":"yy-nope-1"}}],"MultiRegionConsistency":"STRONG"} | ValidationException | Unsupported Region(s) specified for global tables with MultiRegionConsistency set to STRONG: [yy-nope-1, xx-nope-1].
            {"ReplicaUpdates":[{"Create":{"RegionName":"xx-nope-1"}},{"Create":{"RegionName":"yy-nope-1"}}],"MultiRegionConsistency":"EVENTUAL"} | ValidationException | Update table operation with more than one create or delete replica actions not allowed
            {"ReplicaUpdates":[{"Delete":{"RegionName":"xx-nope-1"}},{"Delete":{"RegionName":"yy-nope-1"}}],"MultiRegionConsistency":"STRONG"} | ValidationException | Only Replica Create actions are supported when MultiRegionConsistency parameter is provided.
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1","GlobalSecondaryIndexes":[{"IndexName":"idx1"}]}}]} | ValidationException | There are no actions specified in the Replica Update Action of the request.
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1","GlobalSecondaryIndexes":[{"IndexName":"idx1","ProvisionedThroughputOverride":{"ReadCapacityUnits":1}}]}}]} | ResourceNotFoundException | Requested resource not found: Table: Missing not found
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1","OnDemandThroughputOverride":{}}}]} | ResourceNotFoundException | Requested resource not found: Table: Missing not found
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1"}},{"Create":{"RegionName":"us-east-1"}}]} | ValidationException | There are no actions specified in the Replica Update Action of the request.
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1"}}],"MultiRegionConsistency":"EVENTUAL"} | ValidationException | There are no actions specified in the Replica Update Action of the request.
            {"ReplicaUpdates":[{"Create":{"RegionName":"xx-nope-1"}},{"Create":{"RegionName":"yy-nope-1"}},{"Create":{"RegionName":"us-east-1"}}],"MultiRegionConsistency":"STRONG"} | ValidationException | Unsupported replica count for global tables with MultiRegionConsistency set to STRONG.
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}},{"Create":{"RegionName":"us-east-1"}}],"MultiRegionConsistency":"STRONG"} | ValidationException | Cannot add, delete, or update duplicate regions through ReplicaUpdates.
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}}],"MultiRegionConsistency":"STRONG","GlobalTableWitnessUpdates":[{"Create":{"RegionName":"xx-nope-1"}}]} | ValidationException | Cannot add or delete the local region through ReplicaUpdates. Use CreateTable, DeleteTable, or UpdateTable as required.
            {"ReplicaUpdates":[{"Create":{"RegionName":"xx-nope-1"}}],"MultiRegionConsistency":"STRONG","GlobalTableWitnessUpdates":[{"Create":{"RegionName":"xx-nope-1"}}]} | ValidationException | Cannot target multiple regions with the same action
            {"ReplicaUpdates":[{"Create":{"RegionName":"xx-nope-1"}},{"Create":{"RegionName":"yy-nope-1"}}],"MultiRegionConsistency":"STRONG","GlobalTableWitnessUpdates":[{"Create":{"RegionName":"us-east-1"}}]} | ValidationException | Unsupported replica count for global tables with MultiRegionConsistency set to STRONG.
            {"ReplicaUpdates":[{"Create":{"RegionName":"xx-nope-1"}},{"Delete":{"RegionName":"yy-nope-1"}}],"MultiRegionConsistency":"EVENTUAL"} | ValidationException | Update table operation with more than one type of replica actions not allowed.
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1","TableClassOverride":"X"}}]} | ValidationException | Invalid table-class-override parameter provided. Please try again with a valid table-class-override value: [STANDARD, STANDARD_INFREQUENT_ACCESS].
            {"ReplicaUpdates":[{"Create":{}}],"TableClass":"STANDARD"} | ValidationException | OMP
            {"ReplicaUpdates":[null,{"Create":{"RegionName":"us-east-1"}}]} | InternalFailure | ``
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"},"Update":{"RegionName":"xx-nope-1","TableClassOverride":"STANDARD"}}]} | ValidationException | Update table operation with more than one type of replica actions not allowed.
            {"ReplicaUpdates":[{"Delete":{"RegionName":"xx-nope-1"}},{"Delete":{"RegionName":"us-east-1"}}]} | ValidationException | Cannot add or delete the local region through ReplicaUpdates. Use CreateTable, DeleteTable, or UpdateTable as required.
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1","TableClassOverride":"STANDARD"}},{"Update":{"RegionName":"us-west-2","TableClassOverride":"STANDARD"}}]} | ResourceNotFoundException | Requested resource not found: Table: Missing not found
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-west-2"}}],"MultiRegionConsistency":"STRONG","GlobalTableWitnessUpdates":[{}]} | ValidationException | Unsupported replica count for global tables with MultiRegionConsistency set to STRONG.
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-west-2"}}],"MultiRegionConsistency":"STRONG","GlobalTableWitnessUpdates":[{"Delete":{"RegionName":"us-east-2"}}]} | ValidationException | Only Witness Create actions are supported when MultiRegionConsistency parameter is provided.
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-2"}}],"GlobalTableWitnessUpdates":[],"MultiRegionConsistency":"STRONG"} | ValidationException | 1 validation error detected: Value '[]' at 'globalTableWitnessUpdates' failed to satisfy constraint: Member must have length greater than or equal to 1
            {"GlobalTableWitnessUpdates":[]} | ValidationException | 1 validation error detected: Value '[]' at 'globalTableWitnessUpdates' failed to satisfy constraint: Member must have length greater than or equal to 1
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-2"}}],"GlobalTableWitnessUpdates":[{"Create":{"RegionName":"us-west-2"},"Delete":{"RegionName":"us-west-2"}}],"MultiRegionConsistency":"STRONG"} | ValidationException | Update table operation with more than one type of witness actions not allowed.
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}}],"GlobalTableWitnessUpdates":[{"Create":{"RegionName":"us-west-2"},"Delete":{"RegionName":"us-west-2"}}],"MultiRegionConsistency":"STRONG"} | ValidationException | Update table operation with more than one type of witness actions not allowed.
            {"ReplicaUpdates":[{"Delete":{"RegionName":"us-east-2"}}],"GlobalTableWitnessUpdates":[{"Create":{"RegionName":"us-west-2"},"Delete":{"RegionName":"us-west-2"}}],"MultiRegionConsistency":"STRONG"} | ValidationException | Update table operation with more than one type of witness actions not allowed.
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}},{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}}],"MultiRegionConsistency":"STRONG"} | ValidationException | Cannot add, delete, or update duplicate regions through ReplicaUpdates.
            {"ReplicaUpdates":[{"Delete":{"RegionName":"us-east-2"}},{"Delete":{"RegionName":"us-east-2"}}],"MultiRegionConsistency":"EVENTUAL"} | ValidationException | Cannot add, delete, or update duplicate regions through ReplicaUpdates.
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-2"}},{"Create":{"RegionName":"us-east-2"}}],"GlobalTableWitnessUpdates":[{"Delete":{"RegionName":"us-west-2"}}],"MultiRegionConsistency":"STRONG"} | ValidationException | Cannot add, delete, or update duplicate regions through ReplicaUpdates.
            {"ReplicaUpdates":[{"Disassociate":{"RegionName":"us-east-1","DisassociationMode":"WAIT_FOR_REPLICATION"}}],"GlobalTableWitnessUpdates":[{"Delete":{"RegionName":"us-west-2"}}],"MultiRegionConsistency":"STRONG"} | ValidationException | There are no actions specified in the Replica Update Action of the request.
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-2","TableClassOverride":"STANDARD"}}],"GlobalTableWitnessUpdates":[{"Delete":{"RegionName":"us-west-2"}}],"MultiRegionConsistency":"STRONG"} | ValidationException | Only Replica Create actions are supported when MultiRegionConsistency parameter is provided.
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1","TableClassOverride":"X"}}],"TableClass":"X"} | ValidationException | Invalid table-class-override parameter provided. Please try again with a valid table-class-override value: [STANDARD, STANDARD_INFREQUENT_ACCESS].
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-west-2","TableClassOverride":"X"}},{"Create":{}}]} | ValidationException | OMP
            {"ReplicaUpdates":[{"Create":{}}],"TableClass":"X"} | ValidationException | OMP
            {"ReplicaUpdates":[null],"TableClass":"X"} | InternalFailure | ``
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1","ProvisionedThroughputOverride":{"ReadCapacityUnits":0},"OnDemandThroughputOverride":{"MaxReadRequestUnits":0},"KMSMasterKeyId":"","GlobalSecondaryIndexes":[{"IndexName":"x y","ProvisionedThroughputOverride":{"ReadCapacityUnits":0},"OnDemandThroughputOverride":{"MaxReadRequestUnits":0}},{}]}}]} | ValidationException | 5 validation errors detected: Value '0' at 'replicaUpdates.1.member.create.globalSecondaryIndexes.1.member.provisionedThroughputOverride.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value 'x y' at 'replicaUpdates.1.member.create.globalSecondaryIndexes.1.member.indexName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+; Value null at 'replicaUpdates.1.member.create.globalSecondaryIndexes.2.member.indexName' failed to satisfy constraint: Member must not be null; Value '' at 'replicaUpdates.1.member.create.kMSMasterKeyId' failed to satisfy constraint: Member must have length greater than or equal to 1; Value '0' at 'replicaUpdates.1.member.create.provisionedThroughputOverride.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            {"ReplicaUpdates":[{"Update":{"ProvisionedThroughputOverride":{"ReadCapacityUnits":0},"GlobalSecondaryIndexes":[]}}]} | ValidationException | 3 validation errors detected: Value '[]' at 'replicaUpdates.1.member.update.globalSecondaryIndexes' failed to satisfy constraint: Member must have length greater than or equal to 1; Value '0' at 'replicaUpdates.1.member.update.provisionedThroughputOverride.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value null at 'replicaUpdates.1.member.update.regionName' failed to satisfy constraint: Member must not be null
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-1","OnDemandThroughputOverride":{"MaxReadRequestUnits":0}}}]} | ValidationException | Cannot add or delete the local region through ReplicaUpdates. Use CreateTable, DeleteTable, or UpdateTable as required.
            {"ReplicaUpdates":[{"Update":{},"Delete":{},"Disassociate":{},"Create":{"RegionName":"us-east-1","GlobalSecondaryIndexes":[]}}]} | ValidationException | 4 validation errors detected: Value '[]' at 'replicaUpdates.1.member.create.globalSecondaryIndexes' failed to satisfy constraint: Member must have length greater than or equal to 1; Value null at 'replicaUpdates.1.member.update.regionName' failed to satisfy constraint: Member must not be null; Value null at 'replicaUpdates.1.member.delete.regionName' failed to satisfy constraint: Member must not be null; Value null at 'replicaUpdates.1.member.disassociate.regionName' failed to satisfy constraint: Member must not be null
            {"GlobalTableWitnessUpdates":[{"Delete":{}}],"MultiRegionConsistency":"X","ReplicaUpdates":[{"Delete":{}}],"BillingMode":"X","SSESpecification":{"SSEType":"X"},"StreamSpecification":{},"AttributeDefinitions":[{}]} | ValidationException | 8 validation errors detected: Value null at 'replicaUpdates.1.member.delete.regionName' failed to satisfy constraint: Member must not be null; Value 'X' at 'billingMode' failed to satisfy constraint: Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]; Value 'X' at 'sSESpecification.sSEType' failed to satisfy constraint: Member must satisfy enum value set: [AES256, KMS]; Value null at 'globalTableWitnessUpdates.1.member.delete.regionName' failed to satisfy constraint: Member must not be null; Value 'X' at 'multiRegionConsistency' failed to satisfy constraint: Member must satisfy enum value set: [EVENTUAL, STRONG]; Value null at 'streamSpecification.streamEnabled' failed to satisfy constraint: Member must not be null; Value null at 'attributeDefinitions.1.member.attributeType' failed to satisfy constraint: Member must not be null; Value null at 'attributeDefinitions.1.member.attributeName' failed to satisfy constraint: Member must not be null
            {"GlobalTableSettingsReplicationMode":"X","MultiRegionConsistency":"X","BillingMode":"X","StreamSpecification":{},"GlobalSecondaryIndexUpdates":[{"Delete":{}}]} | ValidationException | 5 validation errors detected: Value 'X' at 'globalTableSettingsReplicationMode' failed to satisfy constraint: Member must satisfy enum value set: [ENABLED, ENABLED_WITH_OVERRIDES, DISABLED]; Value 'X' at 'billingMode' failed to satisfy constraint: Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]; Value 'X' at 'multiRegionConsistency' failed to satisfy constraint: Member must satisfy enum value set: [EVENTUAL, STRONG]; Value null at 'globalSecondaryIndexUpdates.1.member.delete.indexName' failed to satisfy constraint: Member must not be null; Value null at 'streamSpecification.streamEnabled' failed to satisfy constraint: Member must not be null
            {"GlobalSecondaryIndexUpdates":[null,{"Delete":{}}]} | InternalFailure | ``
            {"ReplicaUpdates":[{"Create":{}}],"GlobalSecondaryIndexUpdates":[null],"VectorIndexUpdates":[null]} | ValidationException | OMP
            {"ReplicaUpdates":[{"Create":{}},null]} | ValidationException | OMP
            {"ReplicaUpdates":[null,{"Create":{}}]} | InternalFailure | ``
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1","TableClassOverride":"X"}},{"Create":{}}]} | ValidationException | OMP
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1","TableClassOverride":"X"}},null]} | InternalFailure | ``
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1","TableClassOverride":"X"}}],"GlobalSecondaryIndexUpdates":[null]} | InternalFailure | ``
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1","TableClassOverride":"X"}}],"VectorIndexUpdates":[null]} | InternalFailure | ``
            {"ReplicaUpdates":[{"Create":{}}],"GlobalTableWitnessUpdates":[null]} | InternalFailure | ``
            {"ReplicaUpdates":[{"Update":{"RegionName":"us-east-1","TableClassOverride":"X"}}],"GlobalTableWitnessUpdates":[null]} | InternalFailure | ``
            {"ReplicaUpdates":[{"Delete":{"RegionName":"us-east-2"}}],"GlobalTableWitnessUpdates":[{"Delete":{"RegionName":"us-west-2"}}]} | ValidationException | OMP: MultiRegionConsistency must be set as STRONG when GlobalTableWitnessUpdates parameter is present.
            {"ReplicaUpdates":[{"Create":{"RegionName":"sa-east-1"}},{"Create":{"RegionName":"us-east-2"}}],"MultiRegionConsistency":"STRONG"} | ValidationException | Unsupported Region(s) specified for global tables with MultiRegionConsistency set to STRONG: [sa-east-1].
            {"ReplicaUpdates":[{"Create":{"RegionName":"us-east-2"}}],"MultiRegionConsistency":"STRONG","GlobalTableWitnessUpdates":[{"Create":{"RegionName":"us-west-1"}}]} | ValidationException | Unsupported Region(s) specified for global tables with MultiRegionConsistency set to STRONG: [us-west-1].
            {"ReplicaUpdates":[{"Delete":{"RegionName":"us-east-2"}}],"GlobalTableWitnessUpdates":[{"Delete":{"RegionName":"us-west-2"}},{"Delete":{"RegionName":"us-west-1"}}]} | ValidationException | 1 validation error detected: Value '[GlobalTableWitnessGroupUpdate(create=null, delete=DeleteGlobalTableWitnessGroupMemberAction(regionName=us-west-2)), GlobalTableWitnessGroupUpdate(create=null, delete=DeleteGlobalTableWitnessGroupMemberAction(regionName=us-west-1))]' at 'globalTableWitnessUpdates' failed to satisfy constraint: Member must have length less than or equal to 1
            """)
    void updateTableChecksReplicaUpdatesBeforeTheTable(String changes, String code, String message) {
        assertUpdateRefusedBeforeTheTable(changes, code, message);
    }

    private void assertUpdateRefusedBeforeTheTable(String changes, String code, String message) {
        ObjectNode request = (ObjectNode) json(changes);
        request.put("TableName", "Missing");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateTable", request, "us-east-1"));

        assertEquals(code, ex.getErrorCode());
        assertEquals(message.replace("OMP", "One or more parameter values were invalid"),
                Objects.requireNonNullElse(ex.getMessage(), ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"Update\":{\"RegionName\":\"eu-west-1\",\"TableClassOverride\":\"STANDARD\"}}",
            "{\"Update\":{\"RegionName\":\"us-west-2\",\"TableClassOverride\":\"STANDARD\"}}",
            "{\"Delete\":{\"RegionName\":\"us-west-2\"}}"})
    void updateTableRefusesAChangeToAReplicaThatIsNotThere(String update) throws Exception {
        createOnDemandTable("Tbl");

        assertEquals("Replica specified in the Replica Update or Replica Delete action of the request was not found.",
                expectValidationException("UpdateTable",
                        json("{\"TableName\":\"Tbl\",\"ReplicaUpdates\":[" + update + "]}")).getMessage());
    }

    @Test
    void disassociatedReplicaBecomesATableOfItsOwn() throws Exception {
        createOnDemandTable("Tbl");
        updateTable("""
                {"TableName":"Tbl","ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}}]}""");
        assertTrue(describedTable("Tbl").get("DisassociationProtectionEnabled").asBoolean());

        assertEquals("Cannot disassociate table Tbl in region eu-west-1 because it has disassociate protection enabled. "
                + "Disable disassociate protection first.", disassociationError("Tbl"));
        updateTable("""
                {"TableName":"Tbl","DisassociationProtectionEnabled":false}""");
        assertFalse(describedTable("Tbl").get("DisassociationProtectionEnabled").asBoolean());
        updateTable(DISASSOCIATE.formatted("Tbl"));

        JsonNode table = describedTable("Tbl");
        assertEquals("ACTIVE", table.get("TableStatus").asString());
        assertFalse(table.has("Replicas"));
        assertFalse(table.has("GlobalTableVersion"));
        assertFalse(table.has("DisassociationProtectionEnabled"));
        updateTable("""
                {"TableName":"Tbl","ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}}]}""");
        assertTrue(describedTable("Tbl").get("DisassociationProtectionEnabled").asBoolean());
    }

    @Test
    void tableThatIsNotGlobalHasNothingToDisassociate() throws Exception {
        createOnDemandTable("Tbl");
        assertFalse(describedTable("Tbl").has("DisassociationProtectionEnabled"));

        assertEquals("Replica specified in the Replica Disassociate action of the request was not found.",
                disassociationError("Tbl"));
        AwsException ex = assertThrows(AwsException.class, () -> updateTable("""
                {"TableName":"Tbl","DisassociationProtectionEnabled":false}"""));
        assertEquals("InternalFailure", ex.getErrorCode());
        assertEquals(500, ex.getHttpStatus());
    }

    private static final String STRONG_WITH_WITNESS = """
            {"TableName":"Tbl","MultiRegionConsistency":"STRONG","ReplicaUpdates":[{"Create":{"RegionName":"us-east-1"}}],
             "GlobalTableWitnessUpdates":[{"Create":{"RegionName":"us-west-2"}}]}""";

    @Test
    void stronglyConsistentTableKeepsItsWitnessUntilItLeavesTheGlobalTable() throws Exception {
        createOnDemandTable("Tbl");
        updateTable(STRONG_WITH_WITNESS);

        JsonNode table = describedTable("Tbl");
        assertEquals("STRONG", table.get("MultiRegionConsistency").asString());
        assertEquals(json("[{\"RegionName\":\"us-west-2\",\"WitnessStatus\":\"ACTIVE\"}]"),
                mapper.readTree(table.get("GlobalTableWitnesses").toString()));
        updateTable("""
                {"TableName":"Tbl","ReplicaUpdates":[{"Delete":{"RegionName":"us-east-1"}}],
                 "GlobalTableWitnessUpdates":[{"Delete":{"RegionName":"us-west-2"}}]}""");

        table = describedTable("Tbl");
        assertFalse(table.has("Replicas"));
        assertFalse(table.has("MultiRegionConsistency"));
        assertFalse(table.has("GlobalTableWitnesses"));
    }

    @Test
    void stronglyConsistentTableWithThreeReplicasHasNoWitness() throws Exception {
        createOnDemandTable("Tbl");
        updateTable("""
                {"TableName":"Tbl","MultiRegionConsistency":"STRONG","ReplicaUpdates":[
                    {"Create":{"RegionName":"us-east-1"}},{"Create":{"RegionName":"us-west-2"}}]}""");

        assertEquals("STRONG", describedTable("Tbl").get("MultiRegionConsistency").asString());
        assertFalse(describedTable("Tbl").has("GlobalTableWitnesses"));
        updateTable("""
                {"TableName":"Tbl","ReplicaUpdates":[
                    {"Delete":{"RegionName":"us-east-1"}},{"Delete":{"RegionName":"us-west-2"}}]}""");
        assertFalse(describedTable("Tbl").has("MultiRegionConsistency"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"ReplicaUpdates\":[{\"Delete\":{\"RegionName\":\"us-east-1\"}}]",
            "\"ReplicaUpdates\":[{\"Create\":{\"RegionName\":\"us-east-2\"}}]",
            "\"ReplicaUpdates\":[{\"Delete\":{\"RegionName\":\"us-east-1\"}}],"
                    + "\"GlobalTableWitnessUpdates\":[{\"Delete\":{\"RegionName\":\"us-east-2\"}}]",
            "\"ReplicaUpdates\":[{\"Update\":{\"RegionName\":\"us-east-1\",\"TableClassOverride\":\"STANDARD\"}}],"
                    + "\"GlobalTableWitnessUpdates\":[{\"Delete\":{\"RegionName\":\"us-west-2\"}}]",
            "\"ReplicaUpdates\":[{\"Disassociate\":{\"RegionName\":\"eu-west-1\","
                    + "\"DisassociationMode\":\"WAIT_FOR_REPLICATION\"}}]"})
    void stronglyConsistentTableChangesOnlyAsAWhole(String change) throws Exception {
        createOnDemandTable("Tbl");
        updateTable(STRONG_WITH_WITNESS);

        assertEquals("Unsupported replica count for global tables with MultiRegionConsistency set to STRONG.",
                expectValidationException("UpdateTable", json("{\"TableName\":\"Tbl\"," + change + "}")).getMessage());
        assertEquals(1, describedTable("Tbl").get("GlobalTableWitnesses").size());
    }

    @Test
    void globalTableCannotBecomeStronglyConsistent() throws Exception {
        createOnDemandTable("Tbl");
        updateTable("""
                {"TableName":"Tbl","ReplicaUpdates":[{"Create":{"RegionName":"eu-west-2"}}]}""");

        assertEquals("Unsupported replica count for global tables with MultiRegionConsistency set to STRONG.",
                expectValidationException("UpdateTable", json(STRONG_WITH_WITNESS)).getMessage());
        assertFalse(describedTable("Tbl").has("MultiRegionConsistency"));
    }

    @Test
    void witnessCannotBeInTheRegionOfTheTable() throws Exception {
        JsonNode request = json(STRONG_WITH_WITNESS.replace("us-west-2", "eu-west-1"));
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> handler.handle("UpdateTable", request, "eu-west-1")).getErrorCode());
        createOnDemandTable("Tbl");

        assertEquals("Unsupported replica count for global tables with MultiRegionConsistency set to STRONG.",
                expectValidationException("UpdateTable", request).getMessage());
        assertFalse(describedTable("Tbl").has("Replicas"));
    }

    @Test
    void tableWithItemsCanBecomeStronglyConsistent() throws Exception {
        createOnDemandTable("Tbl");
        handler.handle("PutItem", json("{\"TableName\":\"Tbl\",\"Item\":{\"pk\":{\"S\":\"a\"}}}"), "eu-west-1");
        updateTable(STRONG_WITH_WITNESS);

        assertEquals("STRONG", describedTable("Tbl").get("MultiRegionConsistency").asString());
    }

    @Test
    void tableWithLocalIndexCannotBecomeStronglyConsistent() throws Exception {
        handler.handle("CreateTable", json("""
                {"TableName":"Tbl","BillingMode":"PAY_PER_REQUEST","AttributeDefinitions":[
                    {"AttributeName":"pk","AttributeType":"S"},{"AttributeName":"sk","AttributeType":"S"},
                    {"AttributeName":"a","AttributeType":"S"}],
                 "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"},{"AttributeName":"sk","KeyType":"RANGE"}],
                 "LocalSecondaryIndexes":[{"IndexName":"byA","Projection":{"ProjectionType":"ALL"},
                    "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"},{"AttributeName":"a","KeyType":"RANGE"}]}]}
                """), "eu-west-1");

        assertStrongConsistencyRefused("local secondary indexes");
    }

    @Test
    void tableWithTimeToLiveCannotBecomeStronglyConsistent() throws Exception {
        createOnDemandTable("Tbl");
        handler.handle("UpdateTimeToLive", json("""
                {"TableName":"Tbl","TimeToLiveSpecification":{"AttributeName":"ttl","Enabled":true}}"""), "eu-west-1");

        assertStrongConsistencyRefused("TimeToLive");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            UpdateTimeToLive   | TimeToLive   | {"TableName":"Tbl","TimeToLiveSpecification":{"AttributeName":"ttl","Enabled":true}}
            TransactWriteItems | transactions | {"TransactItems":[{"Put":{"TableName":"Other","Item":{"pk":{"S":"a"}}}},{"Put":{"TableName":"Tbl","Item":{"pk":{"S":"a"}}}}]}
            TransactWriteItems | transactions | {"TransactItems":[{"ConditionCheck":{"TableName":"Tbl","Key":{"pk":{"S":"a"}},"ConditionExpression":"attribute_not_exists(pk)"}}]}
            TransactGetItems   | transactions | {"TransactItems":[{"Get":{"TableName":"Tbl","Key":{"pk":{"S":"a"}}}}]}
            ExecuteTransaction | transactions | {"TransactStatements":[{"Statement":"INSERT INTO \\"Tbl\\" VALUE {'pk':'a'}"}]}
            ExecuteTransaction | transactions | {"TransactStatements":[{"Statement":"SELECT * FROM \\"Tbl\\" WHERE pk='a'"}]}
            """)
    void stronglyConsistentTableRefusesTimeToLiveAndTransactions(String action, String feature, String request)
            throws Exception {
        createOnDemandTable("Tbl");
        createOnDemandTable("Other");
        updateTable(STRONG_WITH_WITNESS);

        assertUnsupportedWithStrongConsistency(feature, action, request);
    }

    private void assertUnsupportedWithStrongConsistency(String feature, String action, String request) {
        assertEquals("Unsupported " + feature + " for global tables with MultiRegionConsistency set to STRONG.",
                expectValidationException(action, json(request)).getMessage());
    }

    private void assertStrongConsistencyRefused(String feature) throws Exception {
        assertUnsupportedWithStrongConsistency(feature, "UpdateTable", STRONG_WITH_WITNESS);
        assertFalse(describedTable("Tbl").has("Replicas"));
    }

    private static final String DISASSOCIATE = """
            {"TableName":"%s","ReplicaUpdates":[{"Disassociate":{"RegionName":"eu-west-1",
                "DisassociationMode":"WAIT_FOR_REPLICATION"}}]}""";

    private String disassociationError(String tableName) {
        return assertThrows(AwsException.class, () -> updateTable(DISASSOCIATE.formatted(tableName))).getMessage();
    }

    private void createOnDemandTable(String tableName) throws Exception {
        handler.handle("CreateTable", json("""
                {"TableName":"%s","BillingMode":"PAY_PER_REQUEST","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}]}
                """.formatted(tableName)), "eu-west-1");
    }

    private void updateTable(String request) throws Exception {
        handler.handle("UpdateTable", json(request), "eu-west-1");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"TableName":"a"}                    | 1 validation error detected: Value 'a' at 'tableName' failed to satisfy constraint: Member must have length greater than or equal to 3
            {"TableName":"a","TableClass":"X"}   | 1 validation error detected: Value 'a' at 'tableName' failed to satisfy constraint: Member must have length greater than or equal to 3
            {"TableName":"a","BillingMode":"X"}  | 1 validation error detected: Value 'a' at 'tableName' failed to satisfy constraint: Member must have length greater than or equal to 3
            {}                                   | 1 validation error detected: Value null at 'tableName' failed to satisfy constraint: Member must not be null
            {"TableName":"Missing","MultiRegionConsistency":"STRONG","GlobalTableWitnessUpdates":[{"Create":{"RegionName":"us-east-1"}}]} | At least one of ProvisionedThroughput, BillingMode, UpdateStreamEnabled, GlobalSecondaryIndexUpdates, SSESpecification, ReplicaUpdates, MultiAccountReplicaReady, ReplicaTransitRoleArn, DeletionProtectionEnabled, OnDemandThroughput, WarmThroughput or TableClass is required
            {"TableName":"Missing","MultiRegionConsistency":"STRONG","DisassociationProtectionEnabled":false} | At least one of ProvisionedThroughput, BillingMode, UpdateStreamEnabled, GlobalSecondaryIndexUpdates, SSESpecification, ReplicaUpdates, MultiAccountReplicaReady, ReplicaTransitRoleArn, DeletionProtectionEnabled, OnDemandThroughput, WarmThroughput or TableClass is required
            {"TableName":"Missing","MultiRegionConsistency":"STRONG","GlobalTableSettingsReplicationMode":"ENABLED"} | At least one of ProvisionedThroughput, BillingMode, UpdateStreamEnabled, GlobalSecondaryIndexUpdates, SSESpecification, ReplicaUpdates, MultiAccountReplicaReady, ReplicaTransitRoleArn, DeletionProtectionEnabled, OnDemandThroughput, WarmThroughput or TableClass is required
            """)
    void updateTableChecksTheTableNameFirst(String request, String message) {
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateTable", mapper.readTree(request), "us-east-1"));

        assertEquals(message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            40001 | 1     | 1     | 1     | The requested ReadCapacityUnits, 40001, is above the per table maximum for the account in eu-west-2. Per table maximum: 40000.
            1     | 40001 | 1     | 1     | The requested WriteCapacityUnits, 40001, is above the per table maximum for the account in eu-west-2. Per table maximum: 40000.
            1     | 1     | 40001 | 1     | The requested ReadCapacityUnits for index gsi1, 40001, is above the per index maximum for the account in eu-west-2. Per table maximum: 40000.
            1     | 1     | 1     | 40001 | The requested WriteCapacityUnits for index gsi1, 40001, is above the per index maximum for the account in eu-west-2. Per table maximum: 40000.
            1     | 40001 | 40001 | 1     | The requested WriteCapacityUnits, 40001, is above the per table maximum for the account in eu-west-2. Per table maximum: 40000.
            79984 | 1     | 1     | 1     | The requested ReadCapacityUnits, 79984, is above the per table maximum for the account in eu-west-2. Per table maximum: 40000.
            79985 | 1     | 1     | 1     | This request would have caused the ReadCapacityUnits limit to be exceeded for the account in eu-west-2. Current ReadCapacityUnits reserved by the account: 15. Limit: 80000. Requested: 79986.
            1     | 1     | 79985 | 1     | This request would have caused the ReadCapacityUnits limit to be exceeded for the account in eu-west-2. Current ReadCapacityUnits reserved by the account: 15. Limit: 80000. Requested: 79986.
            40001 | 80001 | 1     | 1     | This request would have caused the WriteCapacityUnits limit to be exceeded for the account in eu-west-2. Current WriteCapacityUnits reserved by the account: 15. Limit: 80000. Requested: 80002.
            """)
    void createTableRefusesCapacityAboveTheQuotas(long read, long write, long gsiRead, long gsiWrite, String message) throws Exception {
        handler.handle("CreateTable", quotaTableRequest("held", 10, 10, 5, 5), "eu-west-2");
        handler.handle("CreateTable", quotaTableRequest("elsewhere", 30000, 30000, 30000, 30000), "us-east-1");

        AwsException ex = expectLimitExceeded("CreateTable", quotaTableRequest("quota", read, write, gsiRead, gsiWrite));

        assertEquals(message + SEE_GUIDE, ex.getMessage());
        assertEquals(List.of("held"), service.listTables("eu-west-2"));
    }

    @Test
    void createTableChecksTheQuotasAfterTheOtherErrors() throws Exception {
        handler.handle("CreateTable", quotaTableRequest("held", 10, 10, 5, 5), "eu-west-2");
        ObjectNode unusedAttribute = (ObjectNode) quotaTableRequest("quota", 40001, 1, 1, 1);
        ((ArrayNode) unusedAttribute.get("AttributeDefinitions")).addObject()
                .put("AttributeName", "unused").put("AttributeType", "S");

        AwsException taken = assertThrows(AwsException.class, () -> handler.handle("CreateTable",
                quotaTableRequest("held", 40001, 1, 1, 1), "eu-west-2"));
        AwsException invalid = assertThrows(AwsException.class,
                () -> handler.handle("CreateTable", unusedAttribute, "eu-west-2"));

        assertEquals("ResourceInUseException", taken.getErrorCode());
        assertEquals("ValidationException", invalid.getErrorCode());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"TableName":"quota","ProvisionedThroughput":{"ReadCapacityUnits":40001,"WriteCapacityUnits":10}} | The requested ReadCapacityUnits, 40001, is above the per table maximum for the account in eu-west-2. Per table maximum: 40000.
            {"TableName":"quota","ProvisionedThroughput":{"ReadCapacityUnits":10,"WriteCapacityUnits":40001}} | The requested WriteCapacityUnits, 40001, is above the per table maximum for the account in eu-west-2. Per table maximum: 40000.
            {"TableName":"quota","GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"gsi1","ProvisionedThroughput":{"ReadCapacityUnits":40001,"WriteCapacityUnits":5}}}],"ProvisionedThroughput":{"ReadCapacityUnits":40001,"WriteCapacityUnits":10}} | The requested ReadCapacityUnits, 40001, is above the per table maximum for the account in eu-west-2. Per table maximum: 40000.
            {"TableName":"quota","GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"gsi1","ProvisionedThroughput":{"ReadCapacityUnits":6,"WriteCapacityUnits":5}}},{"Update":{"IndexName":"nope","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":40001}}}]} | The requested WriteCapacityUnits for index nope, 40001, is above the per index maximum for the account in eu-west-2. Per table maximum: 40000.
            {"TableName":"quota","AttributeDefinitions":[{"AttributeName":"g","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],"Projection":{"ProjectionType":"KEYS_ONLY"},"ProvisionedThroughput":{"ReadCapacityUnits":40001,"WriteCapacityUnits":1}}}]} | The requested ReadCapacityUnits for index gsi2, 40001, is above the per index maximum for the account in eu-west-2. Per table maximum: 40000.
            {"TableName":"quota","AttributeDefinitions":[{"AttributeName":"g","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],"Projection":{"ProjectionType":"KEYS_ONLY"},"ProvisionedThroughput":{"ReadCapacityUnits":79971,"WriteCapacityUnits":1}}}]} | This request would have caused the ReadCapacityUnits limit to be exceeded for the account in eu-west-2. Current ReadCapacityUnits reserved by the account: 30. Limit: 80000. Current ReadCapacityUnits provisioned for the table and indexes: 15. Requested: 79986.
            """)
    void updateTableRefusesCapacityAboveTheQuotas(String request, String message) throws Exception {
        handler.handle("CreateTable", quotaTableRequest("held", 10, 10, 5, 5), "eu-west-2");
        handler.handle("CreateTable", quotaTableRequest("quota", 10, 10, 5, 5), "eu-west-2");

        AwsException ex = expectLimitExceeded("UpdateTable", json(request));

        assertEquals(message + SEE_GUIDE, ex.getMessage());
        TableDefinition table = service.describeTable("quota", "eu-west-2");
        assertEquals(10, table.getProvisionedThroughput().getReadCapacityUnits());
        assertEquals(1, table.getGlobalSecondaryIndexes().size());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"TableName":"quota","ProvisionedThroughput":{"ReadCapacityUnits":39996,"WriteCapacityUnits":10}} | ReadCapacityUnits | 40015 | 15 | 40001
            {"TableName":"quota","ProvisionedThroughput":{"ReadCapacityUnits":10,"WriteCapacityUnits":39996}} | WriteCapacityUnits | 40015 | 15 | 40001
            {"TableName":"quota","GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"gsi1","ProvisionedThroughput":{"ReadCapacityUnits":39991,"WriteCapacityUnits":5}}}]} | ReadCapacityUnits | 40015 | 15 | 40001
            {"TableName":"quota","AttributeDefinitions":[{"AttributeName":"g","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],"Projection":{"ProjectionType":"KEYS_ONLY"},"ProvisionedThroughput":{"ReadCapacityUnits":39986,"WriteCapacityUnits":1}}}]} | ReadCapacityUnits | 40015 | 15 | 40001
            {"TableName":"onDemand","BillingMode":"PROVISIONED","ProvisionedThroughput":{"ReadCapacityUnits":39986,"WriteCapacityUnits":1}} | ReadCapacityUnits | 40015 | 0 | 39986
            """)
    void updateTableRefusesATotalAboveTheAccountQuota(String request, String unit, long reserved, long current,
                                                      long requested) throws Exception {
        handler.handle("CreateTable", quotaTableRequest("held", 39990, 39990, 10, 10), "eu-west-2");
        handler.handle("CreateTable", quotaTableRequest("quota", 10, 10, 5, 5), "eu-west-2");
        handler.handle("CreateTable", json("""
                {
                    "TableName": "onDemand",
                    "BillingMode": "PAY_PER_REQUEST",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}]
                }
                """), "eu-west-2");

        AwsException ex = expectLimitExceeded("UpdateTable", json(request));

        assertEquals("This request would have caused the " + unit + " limit to be exceeded for the account in "
                + "eu-west-2. Current " + unit + " reserved by the account: " + reserved + ". Limit: 80000. Current "
                + unit + " provisioned for the table and indexes: " + current + ". Requested: " + requested + "."
                + SEE_GUIDE, ex.getMessage());
    }

    @Test
    void updateTableAcceptsATotalAtTheAccountQuotaAndAnyDecrease() throws Exception {
        handler.handle("CreateTable", quotaTableRequest("held", 39990, 39990, 10, 10), "eu-west-2");
        handler.handle("CreateTable", quotaTableRequest("quota", 10, 10, 5, 5), "eu-west-2");

        handler.handle("UpdateTable", throughputUpdate("quota", 39995, 10), "eu-west-2");
        handler.handle("UpdateTable", throughputUpdate("quota", 39994, 9), "eu-west-2");

        assertEquals(39994, service.describeTable("quota", "eu-west-2").getProvisionedThroughput().getReadCapacityUnits());
    }

    @Test
    void updateTableChecksTheQuotasAfterTheLookups() throws Exception {
        handler.handle("CreateTable", quotaTableRequest("quota", 10, 10, 5, 5), "eu-west-2");
        JsonNode existingIndexCreate = json("""
                {
                    "TableName": "quota",
                    "AttributeDefinitions": [{"AttributeName": "g", "AttributeType": "S"}],
                    "GlobalSecondaryIndexUpdates": [{"Create": {
                        "IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "KEYS_ONLY"},
                        "ProvisionedThroughput": {"ReadCapacityUnits": 80001, "WriteCapacityUnits": 1}
                    }}]
                }
                """);

        AwsException missingTable = assertThrows(AwsException.class,
                () -> handler.handle("UpdateTable", throughputUpdate("missing", 40001, 10), "eu-west-2"));
        AwsException existingIndex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateTable", existingIndexCreate, "eu-west-2"));

        assertEquals("ResourceNotFoundException", missingTable.getErrorCode());
        assertEquals("ValidationException", existingIndex.getErrorCode());
    }

    @Test
    void concurrentRequestsCannotPassTheAccountQuotaTogether() throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
            for (String region : AwsRegions.advertised(AwsRegions.DEFAULT_PARTITION)) {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Response>> results = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    handler.handle("CreateTable", quotaTableRequest("old" + i, 1, 1, 1, 1), region);
                    JsonNode create = quotaTableRequest("new" + i, 10000, 1, 1, 1);
                    JsonNode update = throughputUpdate("old" + i, 10000, 1);
                    results.add(pool.submit(() -> {
                        start.await();
                        return handler.handle("CreateTable", create, region);
                    }));
                    results.add(pool.submit(() -> {
                        start.await();
                        return handler.handle("UpdateTable", update, region);
                    }));
                }
                start.countDown();
                for (Future<Response> result : results) {
                    try {
                        result.get();
                    } catch (ExecutionException e) {
                        AwsException refused = assertInstanceOf(AwsException.class, e.getCause());
                        assertEquals("LimitExceededException", refused.getErrorCode());
                    }
                }

                long reserved = 0;
                for (String name : service.listTables(region)) {
                    reserved += DynamoDbCapacityQuotas.Capacity.of(service.describeTable(name, region)).read();
                }
                assertTrue(reserved <= DynamoDbCapacityQuotas.ACCOUNT_MAX_CAPACITY_UNITS, region + " " + reserved);
            }
        }
    }

    // Request validation for AWS parity: real DynamoDB rejects each of these with a
    // ValidationException (paritysuite dynamodb-conformance tier1).

    private JsonNode json(String body) {
        try {
            return mapper.readTree(body);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private AwsException expectValidationException(String action, JsonNode request) {
        AwsException ex = assertThrows(AwsException.class, () -> handler.handle(action, request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        return ex;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"LocalSecondaryIndexes":[{"IndexName":"l1","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],"Projection":{}}],"GlobalSecondaryIndexes":[{"IndexName":"g1","KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],"Projection":{}}]} | 2 validation errors detected: Value 'g1' at 'globalSecondaryIndexes.1.member.indexName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value 'l1' at 'localSecondaryIndexes.1.member.indexName' failed to satisfy constraint: Member must have length greater than or equal to 3
            {"BillingMode":"BOGUS","AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"X"}],"KeySchema":[{"AttributeName":"pk","KeyType":"BOGUS"}],"LocalSecondaryIndexes":[{"IndexName":"l1","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],"Projection":{}}],"ProvisionedThroughput":{"ReadCapacityUnits":0,"WriteCapacityUnits":0},"StreamSpecification":{"StreamViewType":"BOGUS"},"SSESpecification":{"SSEType":"BOGUS"},"GlobalSecondaryIndexes":[{"IndexName":"g1","KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],"Projection":{}}]} | 10 validation errors detected: Value 'g1' at 'globalSecondaryIndexes.1.member.indexName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value 'BOGUS' at 'billingMode' failed to satisfy constraint: Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]; Value 'BOGUS' at 'sSESpecification.sSEType' failed to satisfy constraint: Member must satisfy enum value set: [AES256, KMS]; Value 'BOGUS' at 'keySchema.1.member.keyType' failed to satisfy constraint: Member must satisfy enum value set: [HASH, RANGE]; Value '0' at 'provisionedThroughput.writeCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value '0' at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value 'BOGUS' at 'streamSpecification.streamViewType' failed to satisfy constraint: Member must satisfy enum value set: [OLD_IMAGE, KEYS_ONLY, NEW_AND_OLD_IMAGES, NEW_IMAGE]; Value null at 'streamSpecification.streamEnabled' failed to satisfy constraint: Member must not be null; Value 'X' at 'attributeDefinitions.1.member.attributeType' failed to satisfy constraint: Member must satisfy enum value set: [B, N, S]; Value 'l1' at 'localSecondaryIndexes.1.member.indexName' failed to satisfy constraint: Member must have length greater than or equal to 3
            {"GlobalSecondaryIndexes":[{"IndexName":"a!","KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],"Projection":{}}]} | 2 validation errors detected: Value 'a!' at 'globalSecondaryIndexes.1.member.indexName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value 'a!' at 'globalSecondaryIndexes.1.member.indexName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+
            {"GlobalSecondaryIndexes":[{"IndexName":"g1","KeySchema":[{"AttributeName":"g","KeyType":"BOGUS"}],"Projection":{"ProjectionType":"BOGUS","NonKeyAttributes":[]},"ProvisionedThroughput":{"ReadCapacityUnits":0,"WriteCapacityUnits":0}}]} | 6 validation errors detected: Value 'g1' at 'globalSecondaryIndexes.1.member.indexName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value 'BOGUS' at 'globalSecondaryIndexes.1.member.keySchema.1.member.keyType' failed to satisfy constraint: Member must satisfy enum value set: [HASH, RANGE]; Value '[]' at 'globalSecondaryIndexes.1.member.projection.nonKeyAttributes' failed to satisfy constraint: Member must have length greater than or equal to 1; Value 'BOGUS' at 'globalSecondaryIndexes.1.member.projection.projectionType' failed to satisfy constraint: Member must satisfy enum value set: [ALL, INCLUDE, KEYS_ONLY]; Value '0' at 'globalSecondaryIndexes.1.member.provisionedThroughput.writeCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value '0' at 'globalSecondaryIndexes.1.member.provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            {"GlobalSecondaryIndexes":[{"IndexName":"g1","KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":["","n0","n1","n2","n3","n4","n5","n6","n7","n8","n9","n10","n11","n12","n13","n14","n15","n16","n17","n18","n19"]}}]} | 3 validation errors detected: Value 'g1' at 'globalSecondaryIndexes.1.member.indexName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value '[, n0, n1, n2, n3, n4, n5, n6, n7, n8, n9, n10, n11, n12, n13, n14, n15, n16, n17, n18, n19]' at 'globalSecondaryIndexes.1.member.projection.nonKeyAttributes' failed to satisfy constraint: Member must have length less than or equal to 20; Value '[, n0, n1, n2, n3, n4, n5, n6, n7, n8, n9, n10, n11, n12, n13, n14, n15, n16, n17, n18, n19]' at 'globalSecondaryIndexes.1.member.projection.nonKeyAttributes' failed to satisfy constraint: Member must satisfy constraint: [Member must have length less than or equal to 255, Member must have length greater than or equal to 1]
            {"GlobalSecondaryIndexes":[{}]} | 3 validation errors detected: Value null at 'globalSecondaryIndexes.1.member.indexName' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexes.1.member.keySchema' failed to satisfy constraint: Member must not be null; Value null at 'globalSecondaryIndexes.1.member.projection' failed to satisfy constraint: Member must not be null
            {"KeySchema":[null],"GlobalSecondaryIndexes":[{"IndexName":"g1","KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],"Projection":{"NonKeyAttributes":[null]}}]} | 1 validation error detected: Value 'g1' at 'globalSecondaryIndexes.1.member.indexName' failed to satisfy constraint: Member must have length greater than or equal to 3
            {"KeySchema":[null,{"AttributeName":"","KeyType":"BOGUS"}],"GlobalSecondaryIndexes":[null,{"IndexName":"g1","KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],"Projection":{"NonKeyAttributes":[null,""]}}]} | 4 validation errors detected: Value 'g1' at 'globalSecondaryIndexes.2.member.indexName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value '[null, ]' at 'globalSecondaryIndexes.2.member.projection.nonKeyAttributes' failed to satisfy constraint: Member must satisfy constraint: [Member must have length less than or equal to 255, Member must have length greater than or equal to 1]; Value '' at 'keySchema.2.member.attributeName' failed to satisfy constraint: Member must have length greater than or equal to 1; Value 'BOGUS' at 'keySchema.2.member.keyType' failed to satisfy constraint: Member must satisfy enum value set: [HASH, RANGE]
            {"KeySchema":[],"AttributeDefinitions":[null,{"AttributeName":"","AttributeType":"X"}]} | 3 validation errors detected: Value '[]' at 'keySchema' failed to satisfy constraint: Member must have length greater than or equal to 1; Value 'X' at 'attributeDefinitions.2.member.attributeType' failed to satisfy constraint: Member must satisfy enum value set: [B, N, S]; Value '' at 'attributeDefinitions.2.member.attributeName' failed to satisfy constraint: Member must have length greater than or equal to 1
            {"KeySchema":[{"AttributeName":"","KeyType":"BOGUS"}]} | 2 validation errors detected: Value '' at 'keySchema.1.member.attributeName' failed to satisfy constraint: Member must have length greater than or equal to 1; Value 'BOGUS' at 'keySchema.1.member.keyType' failed to satisfy constraint: Member must satisfy enum value set: [HASH, RANGE]
            {"AttributeDefinitions":[{"AttributeName":"","AttributeType":"X"}]} | 2 validation errors detected: Value 'X' at 'attributeDefinitions.1.member.attributeType' failed to satisfy constraint: Member must satisfy enum value set: [B, N, S]; Value '' at 'attributeDefinitions.1.member.attributeName' failed to satisfy constraint: Member must have length greater than or equal to 1
            {"LocalSecondaryIndexes":[{"IndexName":"l1","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],"Projection":{},"ProvisionedThroughput":{"ReadCapacityUnits":0,"WriteCapacityUnits":0}}]} | 1 validation error detected: Value 'l1' at 'localSecondaryIndexes.1.member.indexName' failed to satisfy constraint: Member must have length greater than or equal to 3
            {"KeySchema":null} | 1 validation error detected: Value null at 'keySchema' failed to satisfy constraint: Member must not be null
            {"AttributeDefinitions":null} | 1 validation error detected: Value null at 'attributeDefinitions' failed to satisfy constraint: Member must not be null
            {"BillingMode":"BOGUS","KeySchema":null,"AttributeDefinitions":null,"ProvisionedThroughput":{"ReadCapacityUnits":0,"WriteCapacityUnits":0},"StreamSpecification":{"StreamEnabled":true,"StreamViewType":"BOGUS"}} | 4 validation errors detected: Value 'BOGUS' at 'billingMode' failed to satisfy constraint: Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]; Value '0' at 'provisionedThroughput.writeCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value '0' at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value 'BOGUS' at 'streamSpecification.streamViewType' failed to satisfy constraint: Member must satisfy enum value set: [OLD_IMAGE, KEYS_ONLY, NEW_AND_OLD_IMAGES, NEW_IMAGE]
            """)
    void createTableListsItsConstraintErrorsInOrder(String members, String message) {
        ObjectNode request = (ObjectNode) json("""
                {"TableName":"Tbl","BillingMode":"PAY_PER_REQUEST","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}]}
                """);
        request.setAll((ObjectNode) json(members));

        assertEquals(message, expectValidationException("CreateTable", request).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"BillingMode":null,"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"b","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}]} | OMP: ProvisionedThroughput is not specified for index: gix
            {"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"b","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}]} | OMP: ProvisionedThroughput should not be specified for index: gix when BillingMode is PAY_PER_REQUEST
            {"BillingMode":null,"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}},{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}]} | OMP: ProvisionedThroughput is not specified for index: gix
            {"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"b","AttributeType":"S"}],"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"b","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}},{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE"}}]} | OMP: Duplicate index name: gix
            {"AttributeDefinitions":[{"AttributeName":"z","AttributeType":"S"}],"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE"}}]} | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [a], AttributeDefinitions: [z]
            {"AttributeDefinitions":[{"AttributeName":"z","AttributeType":"S"}],"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL","NonKeyAttributes":["q"]}}]} | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [a], AttributeDefinitions: [z]
            {"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"z","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE"}}]} | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [z], AttributeDefinitions: [a]
            {"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"z","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL","NonKeyAttributes":["q"]}}]} | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [z], AttributeDefinitions: [a]
            {"KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"b","AttributeType":"S"}],"LocalSecondaryIndexes":[{"IndexName":"lix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"z","KeyType":"RANGE"}],"Projection":{"ProjectionType":"INCLUDE"}}]} | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [a, z], AttributeDefinitions: [a, b]
            {"BillingMode":null,"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE"}}]} | OMP: ProvisionedThroughput is not specified for index: gix
            {"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexes":[],"LocalSecondaryIndexes":[]} | OMP: List of LocalSecondaryIndexes is empty
            {"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"z","AttributeType":"S"}],"GlobalSecondaryIndexes":[]} | OMP: List of GlobalSecondaryIndexes is empty
            {"AttributeDefinitions":[{"AttributeName":"z","AttributeType":"S"}],"GlobalSecondaryIndexes":[]} | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [a], AttributeDefinitions: [z]
            {"AttributeDefinitions":[{"AttributeName":"z","AttributeType":"S"}],"GlobalSecondaryIndexes":[null]} | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [a], AttributeDefinitions: [z]
            {"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexes":[null]} | OMP: One of the supplied GlobalSecondaryIndexes is null
            {"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"z","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}},null]} | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [z], AttributeDefinitions: [a]
            {"KeySchema":[null],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | Invalid KeySchema: One element in KeySchema is null
            {"KeySchema":[{"AttributeName":"a","KeyType":"HASH"},null],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]} | Invalid KeySchema: Some index key attribute have no definition
            {"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},null]} | OMP: One element in AttriuteDefinitions is null
            {"AttributeDefinitions":[{"AttributeName":"z","AttributeType":"S"},null]} | OMP: One element in AttriuteDefinitions is null
            {"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"z","AttributeType":"S"}],"StreamSpecification":{"StreamEnabled":false,"StreamViewType":"KEYS_ONLY"}} | OMP: Number of attributes in KeySchema does not exactly match number of attributes defined in AttributeDefinitions
            {"BillingMode":null,"AttributeDefinitions":[{"AttributeName":"z","AttributeType":"S"}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"OnDemandThroughput":{"MaxReadRequestUnits":5}} | OMP: MaxReadRequestUnits for OnDemandThroughput cannot be specified when table BillingMode is PROVISIONED.
            {"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"z","AttributeType":"S"}],"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE"}}]} | OMP: ProjectionType is INCLUDE, but NonKeyAttributes is not specified
            {"VectorIndexes":[]} | OMP: List of VectorIndexes is empty
            {"VectorIndexes":[],"GlobalSecondaryIndexes":[]} | OMP: List of GlobalSecondaryIndexes is empty
            {"VectorIndexes":[],"LocalSecondaryIndexes":[]} | OMP: List of LocalSecondaryIndexes is empty
            {"KeySchema":[{"AttributeName":"b","KeyType":"HASH"}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"VectorIndexes":[]} | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [b], AttributeDefinitions: [a]
            {"BillingMode":null,"VectorIndexes":[],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | OMP: List of VectorIndexes is empty
            {"VectorIndexes":[{"IndexName":"vix","VectorAttribute":{"AttributeName":"v"},"Dimensions":5000,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}}],"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"q","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}]} | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [q], AttributeDefinitions: [a, zz]
            {"VectorIndexes":[{"IndexName":"vix","VectorAttribute":{"AttributeName":"v"},"Dimensions":5000,"DistanceFunction":"COSINE","Projection":{"ProjectionType":"ALL"}}],"GlobalSecondaryIndexes":[]} | OMP: List of GlobalSecondaryIndexes is empty
            {"VectorIndexes":[null],"GlobalSecondaryIndexes":[null]} | OMP: One of the supplied GlobalSecondaryIndexes is null
            {"GlobalSecondaryIndexes":[null,{"IndexName":"gix","KeySchema":[{"AttributeName":"q","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}]} | OMP: One of the supplied GlobalSecondaryIndexes is null
            {"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"q","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}},null]} | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [q], AttributeDefinitions: [a, zz]
            {"KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"b","AttributeType":"S"},{"AttributeName":"zz","AttributeType":"S"}],"LocalSecondaryIndexes":[null]} | OMP: One of the supplied LocalSecondaryIndexes is null
            {"LocalSecondaryIndexes":[null]} | OMP: Table KeySchema does not have a range key, which is required when specifying a LocalSecondaryIndex
            {"KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"b","AttributeType":"S"},{"AttributeName":"zz","AttributeType":"S"}],"LocalSecondaryIndexes":[{"IndexName":"lix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"q","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}},null]} | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [a, q], AttributeDefinitions: [a, b, zz]
            {"KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"b","AttributeType":"S"},{"AttributeName":"zz","AttributeType":"S"}],"LocalSecondaryIndexes":[null],"GlobalSecondaryIndexes":[]} | OMP: One of the supplied LocalSecondaryIndexes is null
            {"KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"b","AttributeType":"S"},{"AttributeName":"zz","AttributeType":"S"}],"LocalSecondaryIndexes":[{"IndexName":"lix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"q","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}}],"GlobalSecondaryIndexes":[null]} | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [a, q], AttributeDefinitions: [a, b, zz]
            {"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[null],"Projection":{"ProjectionType":"ALL"}}]} | Invalid KeySchema: One element in KeySchema is null
            {"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"q","KeyType":"HASH"},null],"Projection":{"ProjectionType":"ALL"}}]} | Invalid KeySchema: One element in KeySchema is null
            {"KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"b","AttributeType":"S"},{"AttributeName":"zz","AttributeType":"S"}],"LocalSecondaryIndexes":[{"IndexName":"lix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},null],"Projection":{"ProjectionType":"ALL"}}]} | Invalid KeySchema: One element in KeySchema is null
            {"KeySchema":[null,{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}]} | 1 validation error detected: Value '[null, KeySchemaElement(attributeName=a, keyType=HASH), KeySchemaElement(attributeName=b, keyType=RANGE)]' at 'keySchema' failed to satisfy constraint: Member must have length less than or equal to 2
            {"AttributeDefinitions":[null,{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexes":[null]} | OMP: One element in AttriuteDefinitions is null
            {"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":[null,"x"]}}]} | OMP: One element in NonKeyAttributes is null
            {"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":[null,"x","x"]}}]} | OMP: One element in NonKeyAttributes is null
            {"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":["x","x",null]}}]} | OMP: Duplicate element in NonKeyAttributes: x
            {"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL","NonKeyAttributes":[null]}}]} | OMP: ProjectionType is ALL, but NonKeyAttributes is specified
            {"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"NonKeyAttributes":[null]}}]} | OMP: Unknown ProjectionType: null
            {"KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"b","AttributeType":"S"},{"AttributeName":"zz","AttributeType":"S"}],"LocalSecondaryIndexes":[{"IndexName":"lix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":[null,"x"]}}]} | OMP: One element in NonKeyAttributes is null
            {"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{}}]} | OMP: Unknown ProjectionType: null
            {"KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"b","AttributeType":"S"},{"AttributeName":"zz","AttributeType":"S"}],"LocalSecondaryIndexes":[{"IndexName":"lix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"Projection":{}}]} | OMP: Unknown ProjectionType: null
            {"KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"b","AttributeType":"S"},{"AttributeName":"zz","AttributeType":"S"}],"LocalSecondaryIndexes":[{"IndexName":"lix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE"}}]} | OMP: Index KeySchema does not have a range key for index: lix
            {"KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"b","AttributeType":"S"},{"AttributeName":"zz","AttributeType":"S"}],"LocalSecondaryIndexes":[{"IndexName":"lix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}},{"IndexName":"lix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"Projection":{"ProjectionType":"INCLUDE"}}]} | OMP: Duplicate index name: lix
            {"KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"b","AttributeType":"S"},{"AttributeName":"zz","AttributeType":"S"}],"LocalSecondaryIndexes":[{"IndexName":"lix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"Projection":{"ProjectionType":"INCLUDE"}}],"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"q","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}]} | OMP: ProjectionType is INCLUDE, but NonKeyAttributes is not specified
            {"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":["x","x"]}}]} | OMP: Duplicate element in NonKeyAttributes: x
            {"BillingMode":null,"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | OMP: ProvisionedThroughput is not specified for index: gix
            {"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}]} | OMP: ProvisionedThroughput should not be specified for index: gix when BillingMode is PAY_PER_REQUEST
            {"BillingMode":null,"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"OnDemandThroughput":{"MaxReadRequestUnits":5},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | OMP: MaxReadRequestUnits for OnDemandThroughput for index: gix cannot be specified when table BillingMode is PROVISIONED.
            {"BillingMode":null,"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"OnDemandThroughput":{"MaxReadRequestUnits":5}} | OMP: MaxReadRequestUnits for OnDemandThroughput cannot be specified when table BillingMode is PROVISIONED.
            {"BillingMode":null,"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"OnDemandThroughput":{"MaxReadRequestUnits":5},"SSESpecification":{"Enabled":true,"SSEType":"AES256"}} | OMP: MaxReadRequestUnits for OnDemandThroughput cannot be specified when table BillingMode is PROVISIONED.
            {"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"StreamSpecification":{"StreamEnabled":true}} | OMP: Table is being created with a stream enabled, UpdateViewType is required
            {"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"q","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}],"StreamSpecification":{"StreamEnabled":true}} | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [q], AttributeDefinitions: [a, zz]
            {"BillingMode":null,"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"ProvisionedThroughput":{"ReadCapacityUnits":50000,"WriteCapacityUnits":1},"StreamSpecification":{"StreamEnabled":true}} | OMP: Table is being created with a stream enabled, UpdateViewType is required
            {"BillingMode":null,"AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"ProvisionedThroughput":{"ReadCapacityUnits":50000,"WriteCapacityUnits":1},"StreamSpecification":{"StreamEnabled":false,"StreamViewType":"KEYS_ONLY"}} | OMP: Table is being created with a stream disabled, UpdateViewType should not be specified
            {"BillingMode":null,"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"q","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"OnDemandThroughput":{"MaxReadRequestUnits":5},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | OMP: MaxReadRequestUnits for OnDemandThroughput for index: gix cannot be specified when table BillingMode is PROVISIONED.
            {"BillingMode":null,"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"OnDemandThroughput":{"MaxReadRequestUnits":5}}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | OMP: ProvisionedThroughput is not specified for index: gix
            {"BillingMode":null,"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"OnDemandThroughput":{"MaxWriteRequestUnits":5},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | OMP: MaxWriteRequestUnits for OnDemandThroughput for index: gix cannot be specified when table BillingMode is PROVISIONED.
            {"BillingMode":null,"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"OnDemandThroughput":{"MaxWriteRequestUnits":5,"MaxReadRequestUnits":5},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | OMP: MaxReadRequestUnits for OnDemandThroughput for index: gix cannot be specified when table BillingMode is PROVISIONED.
            {"BillingMode":null,"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"OnDemandThroughput":{},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | OMP: MaxWriteRequestUnits for OnDemandThroughput for index: gix cannot be specified when table BillingMode is PROVISIONED.
            {"BillingMode":null,"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"OnDemandThroughput":{}} | OMP: MaxWriteRequestUnits for OnDemandThroughput cannot be specified when table BillingMode is PROVISIONED.
            {"BillingMode":null,"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"OnDemandThroughput":{"MaxWriteRequestUnits":5,"MaxReadRequestUnits":5}} | OMP: MaxReadRequestUnits for OnDemandThroughput cannot be specified when table BillingMode is PROVISIONED.
            {"BillingMode":null,"ProvisionedThroughput":{"ReadCapacityUnits":10000000000000,"WriteCapacityUnits":1},"OnDemandThroughput":{"MaxReadRequestUnits":5}} | Given value 10000000000000 for ReadCapacityUnits is out of bounds
            {"BillingMode":null,"OnDemandThroughput":{"MaxReadRequestUnits":5}} | OMP: ReadCapacityUnits and WriteCapacityUnits must both be specified when BillingMode is PROVISIONED
            {"LocalSecondaryIndexes":[{"IndexName":"li0","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}},{"IndexName":"li1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}},{"IndexName":"li2","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}},{"IndexName":"li3","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}},{"IndexName":"li4","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}},{"IndexName":"li5","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}}]} | OMP: Number of LocalSecondaryIndexes exceeds per-table limit of 5
            {"BillingMode":null,"GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"b2","KeyType":"HASH"},{"AttributeName":"c2","KeyType":"RANGE"},{"AttributeName":"d2","KeyType":"RANGE"},{"AttributeName":"e2","KeyType":"RANGE"},{"AttributeName":"f2","KeyType":"RANGE"},{"AttributeName":"g2","KeyType":"RANGE"},{"AttributeName":"h2","KeyType":"RANGE"},{"AttributeName":"i2","KeyType":"RANGE"},{"AttributeName":"j2","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}}],"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | OMP: ProvisionedThroughput is not specified for index: gix
            """)
    void createTableChecksItsKeysAndIndexesInOrder(String members, String message) {
        ObjectNode request = (ObjectNode) json("""
                {"TableName":"Tbl","BillingMode":"PAY_PER_REQUEST","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},
                                         {"AttributeName":"zz","AttributeType":"S"}]}
                """);
        request.setAll((ObjectNode) json(members));

        assertEquals(message.replace("OMP", "One or more parameter values were invalid"),
                expectValidationException("CreateTable", request).getMessage());
        assertTrue(service.findTable("Tbl", "eu-west-1").isEmpty());
    }

    // namesN stands for the names n1 to nN. The table defines a, s and zz.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"Dimensions":5000,"SearchSchema":[null],"Projection":{}} | {} | Number of dimensions must be between 1 and 4096 inclusive.
            {"SearchSchema":[null,{"AttributeName":"q","SearchSchemaElementType":"HASH"}]} | {} | One element in SearchSchema is null
            {"SearchSchema":[{"AttributeName":"q","SearchSchemaElementType":"HASH"},null],"Projection":{}} | {} | One element in SearchSchema is not defined in attribute definitions
            {"SearchSchema":[{"AttributeName":"s","SearchSchemaElementType":"HASH"},{"AttributeName":"s","SearchSchemaElementType":"HASH"},{"AttributeName":"q","SearchSchemaElementType":"HASH"}]} | {} | SearchSchema contains a duplicate AttributeName
            {"SearchSchema":[{"AttributeName":"a","SearchSchemaElementType":"HASH"},{"AttributeName":"s","SearchSchemaElementType":"HASH"}],"Projection":{}} | {} | Value '2' at 'SearchSchema' failed to satisfy constraint: Member must have HASH count less than or equal to 1
            {"SearchSchema":[{"AttributeName":"a","SearchSchemaElementType":"HASH"},{"AttributeName":"s","SearchSchemaElementType":"HASH"},null]} | {} | One element in SearchSchema is null
            {"Projection":{}} | {"Dimensions":5000} | Unknown ProjectionType: null
            {"Projection":{"ProjectionType":null,"NonKeyAttributes":["x"]}} | {} | Unknown ProjectionType: null
            {"Projection":{"ProjectionType":"INCLUDE"}} | {} | ProjectionType is INCLUDE, but NonKeyAttributes is not specified
            {"Projection":{"ProjectionType":"ALL","NonKeyAttributes":["x"]}} | {} | ProjectionType is ALL, but NonKeyAttributes is specified
            {"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":[null,"x","x"]}} | {} | One element in NonKeyAttributes is null
            {"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":["x","x",names18]}} | {} | Duplicate element in NonKeyAttributes: x
            {"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":[names20]}} | {"Dimensions":5000} | Number of projected attributes for a vector index exceeds limit of 20, number of projected attributes:21
            {"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":[names19]},"SearchSchema":[{"AttributeName":"s","SearchSchemaElementType":"INLINE_FILTER"}]} | {} | Number of projected attributes for a vector index exceeds limit of 20, number of projected attributes:21
            {"Projection":{"ProjectionType":"INCLUDE","NonKeyAttributes":["s",names19]},"SearchSchema":[{"AttributeName":"s","SearchSchemaElementType":"HASH"}]} | {} | Number of projected attributes for a vector index exceeds limit of 20, number of projected attributes:21
            """)
    void createTableAndUpdateTableRefuseAnInvalidVectorIndex(String first, String second, String message) {
        assertEquals("One or more parameter values were invalid: " + message,
                expectValidationException("CreateTable", withVectorIndexes(first, second)).getMessage());
        assertEquals("One or more parameter values were invalid: " + message,
                expectValidationException("UpdateTable", vectorIndexUpdates(first, second)).getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"Projection\":{\"ProjectionType\":\"INCLUDE\",\"NonKeyAttributes\":[\"v\",names19]}}",
            "{\"Projection\":{\"ProjectionType\":\"INCLUDE\",\"NonKeyAttributes\":[names19]},"
                    + "\"SearchSchema\":[{\"AttributeName\":\"s\",\"SearchSchemaElementType\":\"HASH\"}]}",
            "{\"Projection\":{\"ProjectionType\":\"INCLUDE\",\"NonKeyAttributes\":[names18]},"
                    + "\"SearchSchema\":[{\"AttributeName\":\"s\",\"SearchSchemaElementType\":\"INLINE_FILTER\"}]}"})
    void aVectorIndexProjectsUpToTwentyAttributes(String index) {
        assertTrue(expectValidationException("CreateTable", withVectorIndexes(index, "{}")).getMessage()
                .startsWith("One or more parameter values were invalid: Some AttributeDefinitions are not used."));
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> handler.handle("UpdateTable", vectorIndexUpdates(index, "{}"), "eu-west-1")).getErrorCode());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"IndexName":"gix","Projection":{}} | {} | Duplicate index name: gix
            {"IndexName":"gix","SearchSchema":[null]} | {} | One element in SearchSchema is null
            {} | {"IndexName":"vix1","Dimensions":4} | Duplicate index name: vix1
            {} | {"Dimensions":4,"Projection":{}} | Conflicting attribute definition for 'v'. All VectorIndexes on the same vector attribute must use the same dimensions.
            {} | {"Dimensions":4,"SearchSchema":[null]} | One element in SearchSchema is null
            {"VectorAttribute":{"AttributeName":"s"}} | {"Projection":{}} | Unknown ProjectionType: null
            {"VectorAttribute":{"AttributeName":"s"}} | {"VectorAttribute":{"AttributeName":"a"}} | Conflicting attribute definition for 'a'. An attribute cannot be defined in AttributeDefinitions when used as a VectorAttribute.
            {} | null | One of the supplied VectorIndexes is null
            {"Dimensions":5000} | null | Number of dimensions must be between 1 and 4096 inclusive.
            """)
    void createTableChecksItsVectorIndexesInOrder(String first, String second, String message) {
        assertEquals("One or more parameter values were invalid: " + message,
                expectValidationException("CreateTable", withVectorIndexes(first, second)).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"VectorAttribute":{"AttributeName":"s"},"Dimensions":5000} | {} | Number of dimensions must be between 1 and 4096 inclusive.
            {"VectorAttribute":{"AttributeName":"s"},"SearchSchema":[null],"Projection":{}} | {} | Conflicting attribute definition for 's'. An attribute cannot be defined in AttributeDefinitions when used as a VectorAttribute.
            {"VectorAttribute":{"AttributeName":"s"}} | {"Dimensions":5000} | Conflicting attribute definition for 's'. An attribute cannot be defined in AttributeDefinitions when used as a VectorAttribute.
            """)
    void updateTableChecksEachVectorAttributeBeforeItsSearchSchema(String first, String second, String message) {
        assertEquals("One or more parameter values were invalid: " + message,
                expectValidationException("UpdateTable", vectorIndexUpdates(first, second)).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"IndexName":null} | {} | 1 validation error detected: Value null at 'vectorIndexes.1.member.indexName' failed to satisfy constraint: Member must not be null
            {"SearchSchema":[]} | {} | 1 validation error detected: Value '[]' at 'vectorIndexes.1.member.searchSchema' failed to satisfy constraint: Member must have length greater than or equal to 1
            {"SearchSchema":[{"AttributeName":"q"}]} | {} | 1 validation error detected: Value null at 'vectorIndexes.1.member.searchSchema.1.member.searchSchemaElementType' failed to satisfy constraint: Member must not be null
            null | {"DistanceFunction":"X"} | 1 validation error detected: Value 'X' at 'vectorIndexes.2.member.distanceFunction' failed to satisfy constraint: Member must satisfy enum value set: [DOT_PRODUCT, COSINE, EUCLIDEAN]
            """)
    void createTableListsTheFaultsOfItsVectorIndexes(String first, String second, String message) {
        assertEquals(message, expectValidationException("CreateTable", withVectorIndexes(first, second)).getMessage());
    }

    @Test
    void createTableListsVectorIndexesBetweenThroughputAndStream() {
        ObjectNode request = withVectorIndexes("{\"Dimensions\":0}", "{}");
        request.set("ProvisionedThroughput", json("{\"ReadCapacityUnits\":0,\"WriteCapacityUnits\":1}"));
        request.set("StreamSpecification", json("{\"StreamEnabled\":true,\"StreamViewType\":\"X\"}"));

        assertEquals("3 validation errors detected: Value '0' at 'provisionedThroughput.readCapacityUnits' failed to "
                        + "satisfy constraint: Member must have value greater than or equal to 1; Value '0' at "
                        + "'vectorIndexes.1.member.dimensions' failed to satisfy constraint: Member must have value "
                        + "greater than or equal to 1; Value 'X' at 'streamSpecification.streamViewType' failed to "
                        + "satisfy constraint: Member must satisfy enum value set: "
                        + "[OLD_IMAGE, KEYS_ONLY, NEW_AND_OLD_IMAGES, NEW_IMAGE]",
                expectValidationException("CreateTable", request).getMessage());
    }

    private ObjectNode withVectorIndexes(String first, String second) {
        ObjectNode request = (ObjectNode) json("""
                {"TableName":"Missing","BillingMode":"PAY_PER_REQUEST",
                 "KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},
                     {"AttributeName":"s","AttributeType":"S"},{"AttributeName":"zz","AttributeType":"S"}],
                 "GlobalSecondaryIndexes":[{"IndexName":"gix","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],
                     "Projection":{"ProjectionType":"ALL"}}]}
                """);
        request.putArray("VectorIndexes").add(vectorIndex("vix1", first)).add(vectorIndex("vix2", second));
        return request;
    }

    private ObjectNode vectorIndexUpdates(String first, String second) {
        ObjectNode request = withVectorIndexes("{}", "{}").retain("TableName", "AttributeDefinitions");
        ArrayNode updates = request.putArray("VectorIndexUpdates");
        updates.addObject().set("Create", vectorIndex("vix1", first));
        updates.addObject().set("Create", vectorIndex("vix2", second));
        return request;
    }

    private JsonNode vectorIndex(String name, String members) {
        JsonNode changes = json(Pattern.compile("names(\\d+)").matcher(members).replaceAll(names -> IntStream
                .rangeClosed(1, Integer.parseInt(names.group(1))).mapToObj(i -> "\"n" + i + "\"")
                .collect(Collectors.joining(","))));
        if (changes.isNull()) {
            return changes;
        }
        ObjectNode index = (ObjectNode) json("""
                {"VectorAttribute":{"AttributeName":"v"},"Dimensions":3,"DistanceFunction":"COSINE",
                 "Projection":{"ProjectionType":"ALL"}}
                """);
        return index.put("IndexName", name).setAll((ObjectNode) changes);
    }

    @Test
    void createTableRefusesMoreThanAHundredProjectedAttributes() {
        ObjectNode request = (ObjectNode) json("""
                {"TableName":"Tbl","BillingMode":"PAY_PER_REQUEST","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}]}
                """);
        ArrayNode indexes = request.putArray("GlobalSecondaryIndexes");
        for (int i = 0; i < 6; i++) {
            ObjectNode index = (ObjectNode) json("""
                    {"KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE"}}
                    """);
            index.put("IndexName", "gsi" + i);
            ArrayNode attributes = ((ObjectNode) index.get("Projection")).putArray("NonKeyAttributes");
            for (int j = 0; j < 17; j++) {
                attributes.add("n" + j);
            }
            indexes.add(index);
        }

        String message = "One or more parameter values were invalid: Number of projected attributes in all indexes "
                + "exceeds limit of 100, number of projected attributes:102";
        assertEquals(message, expectValidationException("CreateTable", request).getMessage());
        indexes.remove(5);
        request.putArray("VectorIndexes").add(vectorIndex("vix1",
                "{\"Projection\":{\"ProjectionType\":\"INCLUDE\",\"NonKeyAttributes\":[names16]}}"));
        assertEquals(message, expectValidationException("CreateTable", request).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"TableClass":"BOGUS"} | Invalid table-class parameter provided. Please try again with a valid table-class value: [STANDARD, STANDARD_INFREQUENT_ACCESS].
            {"TableClass":""} | Invalid table-class parameter provided. Please try again with a valid table-class value: [STANDARD, STANDARD_INFREQUENT_ACCESS].
            {"TableClass":"standard"} | Invalid table-class parameter provided. Please try again with a valid table-class value: [STANDARD, STANDARD_INFREQUENT_ACCESS].
            {"TableClass":"BOGUS","BillingMode":"BOGUS"} | Invalid table-class parameter provided. Please try again with a valid table-class value: [STANDARD, STANDARD_INFREQUENT_ACCESS].
            {"SSESpecification":{"Enabled":false,"SSEType":"KMS"}} | One or more parameter values were invalid: SSEType can not be specified if Enabled is false
            {"SSESpecification":{"Enabled":false,"SSEType":"AES256","KMSMasterKeyId":"k"}} | One or more parameter values were invalid: SSEType can not be specified if Enabled is false
            {"SSESpecification":{"Enabled":true,"SSEType":"AES256","KMSMasterKeyId":"k"}} | One or more parameter values were invalid: KMSMasterKeyId is only supported for KMS encryption type
            {"SSESpecification":{"Enabled":true,"SSEType":"AES256"}} | One or more parameter values were invalid: SSEType AES256 is not supported
            {"SSESpecification":{"SSEType":"AES256"}} | One or more parameter values were invalid: SSEType AES256 is not supported
            {"SSESpecification":{"Enabled":false,"KMSMasterKeyId":"k"}} | One or more parameter values were invalid: KMSMasterKeyId can not be specified if Enabled is false
            {"SSESpecification":{"Enabled":false,"SSEType":"BOGUS"}} | 1 validation error detected: Value 'BOGUS' at 'sSESpecification.sSEType' failed to satisfy constraint: Member must satisfy enum value set: [AES256, KMS]
            {"BillingMode":"BOGUS","SSESpecification":{"Enabled":true,"SSEType":"AES256"}} | 1 validation error detected: Value 'BOGUS' at 'billingMode' failed to satisfy constraint: Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]
            """)
    void createAndUpdateTableRefuseUnknownTableClassAndUnsupportedSse(String members, String message) {
        assertCreateTableRefused(members, message);
        assertUpdateTableRefusedBeforeTheTableLookup(members, message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"SSESpecification":{"Enabled":true,"SSEType":"AES256"}} | One or more parameter values were invalid: Neither ReadCapacityUnits nor WriteCapacityUnits can be specified when BillingMode is PAY_PER_REQUEST
            {"AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"},{"AttributeName":"x","AttributeType":"S"}],"SSESpecification":{"Enabled":true,"SSEType":"AES256"}} | One or more parameter values were invalid: SSEType AES256 is not supported
            """)
    void createTableOrdersUnsupportedSseAmongItsOtherFaults(String members, String message) {
        assertCreateTableRefused(members, message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"BillingMode":"PAY_PER_REQUEST","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"SSESpecification":{"Enabled":true,"SSEType":"AES256"}} | One or more parameter values were invalid: ProvisionedThroughput cannot be specified when BillingMode is PAY_PER_REQUEST
            {"BillingMode":"PROVISIONED","SSESpecification":{"Enabled":true,"SSEType":"AES256"}} | One or more parameter values were invalid: ProvisionedThroughput must be specified when BillingMode is PROVISIONED
            """)
    void updateTableOrdersUnsupportedSseAmongItsOtherFaults(String members, String message) {
        assertUpdateTableRefusedBeforeTheTableLookup(members, message);
    }

    private void assertCreateTableRefused(String members, String message) {
        ObjectNode request = (ObjectNode) json("""
                {"TableName":"Tbl","BillingMode":"PAY_PER_REQUEST","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}]}
                """);
        request.setAll((ObjectNode) json(members));

        assertEquals(message, expectValidationException("CreateTable", request).getMessage());
        assertTrue(service.findTable("Tbl", "eu-west-1").isEmpty());
    }

    private void assertUpdateTableRefusedBeforeTheTableLookup(String members, String message) {
        ObjectNode request = (ObjectNode) json("{\"TableName\":\"Absent\"}");
        request.setAll((ObjectNode) json(members));

        assertEquals(message, expectValidationException("UpdateTable", request).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            null                          | {"BillingMode":"PAY_PER_REQUEST"} | STANDARD
            "STANDARD"                    | {}                                | STANDARD
            "STANDARD_INFREQUENT_ACCESS"  | {}                                | STANDARD_INFREQUENT_ACCESS
            """)
    void createAndUpdateTableAcceptNullAndKnownTableClasses(String tableClass, String otherChange, String stored)
            throws Exception {
        ObjectNode create = (ObjectNode) json("""
                {"TableName":"Tbl","BillingMode":"PAY_PER_REQUEST","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}]}
                """);
        create.set("TableClass", json(tableClass));
        ObjectNode update = (ObjectNode) json(otherChange);
        update.put("TableName", "Tbl");
        update.set("TableClass", json(tableClass));

        assertEquals(stored, tableClassOf(handler.handle("CreateTable", create, "eu-west-1")));
        assertEquals(stored, tableClassOf(handler.handle("UpdateTable", update, "eu-west-1")));
    }

    private String tableClassOf(Response response) {
        return ((JsonNode) response.getEntity()).path("TableDescription").path("TableClassSummary")
                .path("TableClass").asString();
    }

    // DynamoDB gives the length and the pattern of an index name in either order here, the length first more often.
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"Create":{"IndexName":"%s","KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],"Projection":{}}} | create
            {"Delete":{"IndexName":"%s"}}                                                                    | delete
            {"Update":{"IndexName":"%s","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}} | update
            """)
    void indexUpdatesCheckTheirIndexNameAsTableNamesAre(String update, String member) {
        for (String name : List.of("a!", "ab", "a b c")) {
            ObjectNode request = (ObjectNode) json("{\"TableName\":\"Tbl\"}");
            request.putArray("GlobalSecondaryIndexUpdates").add(json(update.formatted(name)));

            List<String> violations = DynamoDbTableNames.olderNameViolations(name,
                    "globalSecondaryIndexUpdates.1.member." + member + ".indexName");
            assertEquals(SmithyValidationErrors.message(violations),
                    expectValidationException("UpdateTable", request).getMessage());
            if ("a!".equals(name)) {
                assertTrue(violations.getFirst().contains("length greater than or equal to 3"));
                assertTrue(violations.get(1).contains("regular expression pattern"));
            }
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"ReadCapacityUnits":10000000000000,"WriteCapacityUnits":1} | Given value 10000000000000 for ReadCapacityUnits is out of bounds
            {"ReadCapacityUnits":1,"WriteCapacityUnits":10000000000000} | Given value 10000000000000 for WriteCapacityUnits is out of bounds
            {"ReadCapacityUnits":18446744073709551617,"WriteCapacityUnits":1} | Given value 9223372036854775807 for ReadCapacityUnits is out of bounds
            """)
    void createTableChecksTheThroughputBoundBeforeTheKeys(String throughput, String message) {
        ObjectNode request = (ObjectNode) json("""
                {"TableName":"Tbl","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"other","AttributeType":"S"}],
                 "SSESpecification":{"Enabled":true,"SSEType":"AES256"}}
                """);
        request.set("ProvisionedThroughput", json(throughput));

        assertEquals(message, expectValidationException("CreateTable", request).getMessage());
    }

    @Test
    void createTableChecksTheKeysBeforeTheNameIsTaken() throws Exception {
        ObjectNode request = (ObjectNode) json("""
                {"TableName":"Tbl","BillingMode":"PAY_PER_REQUEST","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}]}
                """);
        handler.handle("CreateTable", request, "eu-west-1");
        assertEquals("ResourceInUseException", assertThrows(AwsException.class,
                () -> handler.handle("CreateTable", request, "eu-west-1")).getErrorCode());

        request.set("AttributeDefinitions", json("""
                [{"AttributeName":"other","AttributeType":"S"}]
                """));

        assertEquals("One or more parameter values were invalid: Some index key attributes are not defined in "
                + "AttributeDefinitions. Keys: [pk], AttributeDefinitions: [other]",
                expectValidationException("CreateTable", request).getMessage());
    }

    @Test
    void createTableReportsTheFirstTenConstraintErrors() {
        ObjectNode request = (ObjectNode) json("""
                {"TableName":"Tbl","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}]}
                """);
        ArrayNode indexes = request.putArray("GlobalSecondaryIndexes");
        List<String> violations = new ArrayList<>();
        for (int i = 1; i <= 11; i++) {
            String name = "g" + (char) ('a' + i);
            indexes.add(json("{\"IndexName\":\"" + name + "\",\"KeySchema\":[{\"AttributeName\":\"g\",\"KeyType\":\"HASH\"}],"
                    + "\"Projection\":{}}"));
            violations.add(SmithyValidationErrors.lengthTooShort(
                    "globalSecondaryIndexes." + i + ".member.indexName", name, 3));
        }

        assertEquals(SmithyValidationErrors.message(violations.subList(0, 10)),
                expectValidationException("CreateTable", request).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            k            | 0    | 2 validation errors detected: Value 'BOGUS' at 'billingMode' failed to satisfy constraint: Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]; Value '%s' at 'sSESpecification.kMSMasterKeyId' failed to satisfy constraint: Member must have length greater than or equal to 1
            k            | 2048 | 1 validation error detected: Value 'BOGUS' at 'billingMode' failed to satisfy constraint: Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]
            k            | 2049 | 2 validation errors detected: Value 'BOGUS' at 'billingMode' failed to satisfy constraint: Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]; Value '%s' at 'sSESpecification.kMSMasterKeyId' failed to satisfy constraint: Member must have length less than or equal to 2048
            😀 | 1025 | 1 validation error detected: Value 'BOGUS' at 'billingMode' failed to satisfy constraint: Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]
            """)
    void createTableChecksTheKmsMasterKeyIdLength(String character, int count, String message) {
        String key = character.repeat(count);
        ObjectNode request = (ObjectNode) json("""
                {"TableName":"Tbl","BillingMode":"BOGUS","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}]}
                """);
        request.putObject("SSESpecification").put("Enabled", true).put("SSEType", "KMS").put("KMSMasterKeyId", key);

        assertEquals(message.formatted(key), expectValidationException("CreateTable", request).getMessage());
    }

    @Test
    void createTableRejectsProvisionedThroughputWithPayPerRequest() {
        AwsException ex = expectValidationException("CreateTable", json("""
                {
                    "TableName": "PprTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST",
                    "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}
                }
                """));
        assertEquals("One or more parameter values were invalid: Neither ReadCapacityUnits nor "
                + "WriteCapacityUnits can be specified when BillingMode is PAY_PER_REQUEST", ex.getMessage());
    }

    @Test
    void createTableReportsAMissingKeySchemaAlone() {
        AwsException ex = expectValidationException("CreateTable", json("""
                {"TableName":"Tbl"}
                """));

        assertEquals(SmithyValidationErrors.message(List.of(SmithyValidationErrors.notNull("keySchema"))), ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"BillingMode\":null}",
            "{\"BillingMode\":\"PROVISIONED\"}",
            "{\"ProvisionedThroughput\":null}",
            "{\"BillingMode\":null,\"ProvisionedThroughput\":null}",
            "{\"OnDemandThroughput\":{\"MaxReadRequestUnits\":1,\"MaxWriteRequestUnits\":1}}",
            "{\"AttributeDefinitions\":[{\"AttributeName\":\"pk\",\"AttributeType\":\"S\"},"
                    + "{\"AttributeName\":\"unused\",\"AttributeType\":\"S\"}]}",
            "{\"StreamSpecification\":{\"StreamEnabled\":false,\"StreamViewType\":\"KEYS_ONLY\"}}",
            "{\"GlobalSecondaryIndexes\":[],\"LocalSecondaryIndexes\":[]}"
    })
    void createTableRequiresThroughputForAProvisionedTable(String members) {
        ObjectNode request = (ObjectNode) json("""
                {"TableName":"Tbl","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}]}
                """);
        request.setAll((ObjectNode) json(members));

        assertEquals("One or more parameter values were invalid: ReadCapacityUnits and WriteCapacityUnits must both "
                + "be specified when BillingMode is PROVISIONED",
                expectValidationException("CreateTable", request).getMessage());
        assertTrue(service.findTable("Tbl", "eu-west-1").isEmpty());
    }

    @Test
    void createTableIgnoresANullThroughputOnDemand() throws Exception {
        handler.handle("CreateTable", json("""
                {"TableName":"Tbl","BillingMode":"PAY_PER_REQUEST","ProvisionedThroughput":null,
                 "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}]}
                """), "eu-west-1");

        assertEquals("PAY_PER_REQUEST", service.describeTable("Tbl", "eu-west-1").getBillingMode());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"BillingMode":"PROVISIONED"} | ProvisionedThroughput must be specified when BillingMode is PROVISIONED
            {"BillingMode":"PROVISIONED","ProvisionedThroughput":null} | ProvisionedThroughput must be specified when BillingMode is PROVISIONED
            {"BillingMode":"PROVISIONED","ReplicaUpdates":[{"Create":{"RegionName":"nowhere"}}]} | ProvisionedThroughput must be specified when BillingMode is PROVISIONED
            {"BillingMode":"PAY_PER_REQUEST","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | ProvisionedThroughput cannot be specified when BillingMode is PAY_PER_REQUEST
            """)
    void updateTableChecksThroughputAgainstBillingModeBeforeTheTable(String members, String problem) {
        ObjectNode request = (ObjectNode) json("{\"TableName\":\"absent\"}");
        request.setAll((ObjectNode) json(members));

        assertEquals("One or more parameter values were invalid: " + problem,
                expectValidationException("UpdateTable", request).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | OMP: Neither ReadCapacityUnits nor WriteCapacityUnits can be specified when BillingMode is PAY_PER_REQUEST
            {"ProvisionedThroughput":{"ReadCapacityUnits":100000,"WriteCapacityUnits":100000}} | OMP: Neither ReadCapacityUnits nor WriteCapacityUnits can be specified when BillingMode is PAY_PER_REQUEST
            {"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"nope","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}}]} | OMP: Neither ReadCapacityUnits nor WriteCapacityUnits can be specified when BillingMode is PAY_PER_REQUEST
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}}]} | OMP: The only Updates for index: idx1 when TableThroughputMode is PAY_PER_REQUEST can be to OnDemandThroughput, WarmThroughput
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","ProvisionedThroughput":{"ReadCapacityUnits":100000,"WriteCapacityUnits":100000}}}]} | OMP: The only Updates for index: idx1 when TableThroughputMode is PAY_PER_REQUEST can be to OnDemandThroughput, WarmThroughput
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},"OnDemandThroughput":{"MaxReadRequestUnits":5}}}]} | OMP: The only Updates for index: idx1 when TableThroughputMode is PAY_PER_REQUEST can be to OnDemandThroughput, WarmThroughput
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1"}}]} | OMP: The only Updates for index: idx1 when TableThroughputMode is PAY_PER_REQUEST can be to OnDemandThroughput, WarmThroughput
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","OnDemandThroughput":{}}}]} | OMP: The only Updates for index: idx1 when TableThroughputMode is PAY_PER_REQUEST can be to OnDemandThroughput, WarmThroughput
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","OnDemandThroughput":{"MaxReadRequestUnits":null}}}]} | OMP: The only Updates for index: idx1 when TableThroughputMode is PAY_PER_REQUEST can be to OnDemandThroughput, WarmThroughput
            {"BillingMode":"PAY_PER_REQUEST","GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1"}}]} | OMP: The only Updates for index: idx1 when TableThroughputMode is PAY_PER_REQUEST can be to OnDemandThroughput, WarmThroughput
            {"StreamSpecification":{"StreamEnabled":false},"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}}]} | OMP: The only Updates for index: idx1 when TableThroughputMode is PAY_PER_REQUEST can be to OnDemandThroughput, WarmThroughput
            {"GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"nope","ProvisionedThroughput":{"ReadCapacityUnits":100000,"WriteCapacityUnits":100000}}}]} | Requested resource not found: Index nope for table Tbl
            """)
    void updateTableOfAnOnDemandTableRefusesProvisionedThroughput(String members, String message) throws Exception {
        handler.handle("CreateTable", json("""
                {"TableName":"Tbl","BillingMode":"PAY_PER_REQUEST",
                 "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"},
                    {"AttributeName":"a","AttributeType":"S"}],
                 "GlobalSecondaryIndexes":[{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],
                    "Projection":{"ProjectionType":"ALL"}}]}
                """), "eu-west-1");
        ObjectNode request = (ObjectNode) json("{\"TableName\":\"Tbl\"}");
        request.setAll((ObjectNode) json(members));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateTable", request, "eu-west-1"));

        assertEquals(message.replace("OMP:", "One or more parameter values were invalid:"), ex.getMessage());
    }

    @Test
    void indexUpdateWaitingForASwitchToOnDemandIsRefused() throws Exception {
        handler.handle("CreateTable", json("""
                {"TableName":"Tbl","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},
                 "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"},
                    {"AttributeName":"a","AttributeType":"S"}],
                 "GlobalSecondaryIndexes":[{"IndexName":"idx1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],
                    "Projection":{"ProjectionType":"ALL"},
                    "ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}]}
                """), "eu-west-1");
        FutureTask<Response> indexUpdate = new FutureTask<>(() -> handler.handle("UpdateTable", json("""
                {"TableName":"Tbl","GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"idx1",
                    "ProvisionedThroughput":{"ReadCapacityUnits":2,"WriteCapacityUnits":2}}}]}
                """), "eu-west-1"));
        Thread caller = new Thread(indexUpdate);

        synchronized (service.tableControlLock("Tbl", "eu-west-1")) {
            caller.start();
            await().until(() -> caller.getState() == Thread.State.BLOCKED);
            handler.handle("UpdateTable", json("{\"TableName\":\"Tbl\",\"BillingMode\":\"PAY_PER_REQUEST\"}"),
                    "eu-west-1");
        }

        ExecutionException ex = assertThrows(ExecutionException.class, () -> indexUpdate.get(10, TimeUnit.SECONDS));
        assertEquals("One or more parameter values were invalid: The only Updates for index: idx1 when "
                + "TableThroughputMode is PAY_PER_REQUEST can be to OnDemandThroughput, WarmThroughput",
                ex.getCause().getMessage());
    }

    @Test
    void createTableRejectsGsiIncludeProjectionWithoutNonKeyAttributes() {
        AwsException ex = expectValidationException("CreateTable", json("""
                {
                    "TableName": "GsiIncTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "g", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST",
                    "GlobalSecondaryIndexes": [{
                        "IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "INCLUDE"}
                    }]
                }
                """));
        assertEquals("One or more parameter values were invalid: "
                + "ProjectionType is INCLUDE, but NonKeyAttributes is not specified", ex.getMessage());
    }

    @Test
    void createTableRejectsLsiIncludeProjectionWithoutNonKeyAttributes() {
        AwsException ex = expectValidationException("CreateTable", json("""
                {
                    "TableName": "LsiIncTable",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "sk", "AttributeType": "S"},
                        {"AttributeName": "lsiSk", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST",
                    "LocalSecondaryIndexes": [{
                        "IndexName": "lsi1",
                        "KeySchema": [
                            {"AttributeName": "pk", "KeyType": "HASH"},
                            {"AttributeName": "lsiSk", "KeyType": "RANGE"}
                        ],
                        "Projection": {"ProjectionType": "INCLUDE"}
                    }]
                }
                """));
        assertEquals("One or more parameter values were invalid: "
                + "ProjectionType is INCLUDE, but NonKeyAttributes is not specified", ex.getMessage());
    }

    @Test
    void createTableRejectsKeysOnlyProjectionCarryingNonKeyAttributes() {
        AwsException ex = expectValidationException("CreateTable", json("""
                {
                    "TableName": "KeysOnlyTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "g", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST",
                    "GlobalSecondaryIndexes": [{
                        "IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "KEYS_ONLY", "NonKeyAttributes": ["x"]}
                    }]
                }
                """));
        assertEquals("One or more parameter values were invalid: "
                + "ProjectionType is KEYS_ONLY, but NonKeyAttributes is specified", ex.getMessage());
    }

    @Test
    void updateTableRejectsGsiIncludeProjectionWithoutNonKeyAttributes() {
        createUsersTable("eu-west-1");
        AwsException ex = expectValidationException("UpdateTable", json("""
                {
                    "TableName": "Users",
                    "AttributeDefinitions": [{"AttributeName": "g", "AttributeType": "S"}],
                    "GlobalSecondaryIndexUpdates": [{"Create": {
                        "IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "INCLUDE"}
                    }}]
                }
                """));
        assertEquals("One or more parameter values were invalid: "
                + "ProjectionType is INCLUDE, but NonKeyAttributes is not specified", ex.getMessage());
        assertTrue(service.describeTable("Users", "eu-west-1").getGlobalSecondaryIndexes().isEmpty());
    }

    @Test
    void updateTableRejectsAllProjectionCarryingNonKeyAttributes() {
        createUsersTable("eu-west-1");
        AwsException ex = expectValidationException("UpdateTable", json("""
                {
                    "TableName": "Users",
                    "AttributeDefinitions": [{"AttributeName": "g", "AttributeType": "S"}],
                    "GlobalSecondaryIndexUpdates": [{"Create": {
                        "IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "ALL", "NonKeyAttributes": ["x"]}
                    }}]
                }
                """));
        assertEquals("One or more parameter values were invalid: "
                + "ProjectionType is ALL, but NonKeyAttributes is specified", ex.getMessage());
    }

    @Test
    void updateTableDropsADefinitionNoKeyUses() throws Exception {
        handler.handle("CreateTable", json("""
                {
                    "TableName": "Drops",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """), "eu-west-1");

        Response response = handler.handle("UpdateTable", json("""
                {
                    "TableName": "Drops",
                    "AttributeDefinitions": [
                        {"AttributeName": "g1", "AttributeType": "S"},
                        {"AttributeName": "extraUnused", "AttributeType": "S"}
                    ],
                    "GlobalSecondaryIndexUpdates": [{"Create": {
                        "IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "g1", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "KEYS_ONLY"}
                    }}]
                }
                """), "eu-west-1");

        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        assertEquals(List.of("g1", "pk"), sortedAttributeNames(body.get("TableDescription")));
    }

    @Test
    void updateTableDeletingAGsiPrunesOnlyThatIndexKeyAttribute() throws Exception {
        handler.handle("CreateTable", json("""
                {
                    "TableName": "Prunes",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "sk", "AttributeType": "S"},
                        {"AttributeName": "gsiSk", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST",
                    "GlobalSecondaryIndexes": [{
                        "IndexName": "gsi1",
                        "KeySchema": [
                            {"AttributeName": "pk", "KeyType": "HASH"},
                            {"AttributeName": "gsiSk", "KeyType": "RANGE"}
                        ],
                        "Projection": {"ProjectionType": "KEYS_ONLY"}
                    }]
                }
                """), "eu-west-1");

        Response response = handler.handle("UpdateTable", json("""
                {
                    "TableName": "Prunes",
                    "GlobalSecondaryIndexUpdates": [{"Delete": {"IndexName": "gsi1"}}]
                }
                """), "eu-west-1");

        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        assertEquals(List.of("pk", "sk"), sortedAttributeNames(body.get("TableDescription")));
    }

    @Test
    void updateTableDeletingAGsiKeepsTheAttributesAnLsiStillUses() throws Exception {
        handler.handle("CreateTable", json("""
                {
                    "TableName": "SharedKeys",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "sk", "AttributeType": "S"},
                        {"AttributeName": "lsiSk", "AttributeType": "N"},
                        {"AttributeName": "gsiSk", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST",
                    "LocalSecondaryIndexes": [{
                        "IndexName": "lsi1",
                        "KeySchema": [
                            {"AttributeName": "pk", "KeyType": "HASH"},
                            {"AttributeName": "lsiSk", "KeyType": "RANGE"}
                        ],
                        "Projection": {"ProjectionType": "KEYS_ONLY"}
                    }],
                    "GlobalSecondaryIndexes": [{
                        "IndexName": "gsi1",
                        "KeySchema": [
                            {"AttributeName": "pk", "KeyType": "HASH"},
                            {"AttributeName": "gsiSk", "KeyType": "RANGE"}
                        ],
                        "Projection": {"ProjectionType": "KEYS_ONLY"}
                    }]
                }
                """), "eu-west-1");

        Response response = handler.handle("UpdateTable", json("""
                {
                    "TableName": "SharedKeys",
                    "GlobalSecondaryIndexUpdates": [{"Delete": {"IndexName": "gsi1"}}]
                }
                """), "eu-west-1");

        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        assertEquals(List.of("lsiSk", "pk", "sk"), sortedAttributeNames(body.get("TableDescription")));
    }

    @Test
    void updateTableRejectsAnIndexKeyOnlyTheStoredDefinitionsCarry() {
        createUsersTable("eu-west-1");
        AwsException ex = expectValidationException("UpdateTable", json("""
                {
                    "TableName": "Users",
                    "AttributeDefinitions": [
                        {"AttributeName": "g3", "AttributeType": "S"},
                        {"AttributeName": "g4", "AttributeType": "S"}
                    ],
                    "GlobalSecondaryIndexUpdates": [{"Create": {
                        "IndexName": "gsiSharedPk",
                        "KeySchema": [
                            {"AttributeName": "userId", "KeyType": "HASH"},
                            {"AttributeName": "g3", "KeyType": "RANGE"}
                        ],
                        "Projection": {"ProjectionType": "KEYS_ONLY"}
                    }}]
                }
                """));
        assertEquals("One or more parameter values were invalid: Some index key attributes are not defined in "
                + "AttributeDefinitions. Keys: [userId, g3], AttributeDefinitions: [g3, g4]", ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '^', quoteCharacter = '`', textBlock = """
            {"TableName":"absent","GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ One or more parameter values were invalid: AttributeDefinitions is not specified for index: gsi2
            {"TableName":"absent","AttributeDefinitions":null,"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ One or more parameter values were invalid: AttributeDefinitions is not specified for index: gsi2
            {"TableName":"absent","AttributeDefinitions":[],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ Invalid KeySchema: Some index key attribute have no definition
            {"TableName":"absent","AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"a","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ Invalid KeySchema: Some index key attribute have no definition
            {"TableName":"absent","AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"a","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ Both the Hash Key and the Range Key element in the KeySchema have the same name
            {"TableName":"absent","AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"},{"AttributeName":"a","AttributeType":"N"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ Attribute Name is duplicated: a
            {"TableName":"absent","AttributeDefinitions":[{"AttributeName":"c","AttributeType":"S"},{"AttributeName":"c","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"HASH"},{"AttributeName":"b","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ Attribute Name is duplicated: c
            {"TableName":"absent","AttributeDefinitions":[{"AttributeName":"d","AttributeType":"S"},{"AttributeName":"c","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"b","KeyType":"HASH"},{"AttributeName":"a","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ One or more parameter values were invalid: Some index key attributes are not defined in AttributeDefinitions. Keys: [b, a], AttributeDefinitions: [d, c]
            {"TableName":"absent","AttributeDefinitions":[{"AttributeName":"c","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ One or more parameter values were invalid: Some index key attributes are not defined in AttributeDefinitions. Keys: [a], AttributeDefinitions: [c]
            {"TableName":"absent","AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ Invalid KeySchema: The first KeySchemaElement is not a HASH key type
            {"TableName":"absent","AttributeDefinitions":[{"AttributeName":"b","AttributeType":"S"},{"AttributeName":"c","AttributeType":"S"},{"AttributeName":"d","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"b","KeyType":"HASH"},{"AttributeName":"c","KeyType":"RANGE"},{"AttributeName":"d","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ One or more parameter values were invalid: All HASH key attributes must precede RANGE key attributes in the KeySchema
            {"TableName":"absent","AttributeDefinitions":[{"AttributeName":"b","AttributeType":"S"},{"AttributeName":"c","AttributeType":"S"},{"AttributeName":"x","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"b","KeyType":"HASH"},{"AttributeName":"b","KeyType":"HASH"},{"AttributeName":"c","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ The KeySchema contains multiple key attributes with the same name
            {"TableName":"absent","AttributeDefinitions":[{"AttributeName":"b","AttributeType":"S"},{"AttributeName":"c","AttributeType":"S"},{"AttributeName":"d","AttributeType":"S"},{"AttributeName":"e","AttributeType":"S"},{"AttributeName":"f","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"b","KeyType":"HASH"},{"AttributeName":"c","KeyType":"HASH"},{"AttributeName":"d","KeyType":"HASH"},{"AttributeName":"e","KeyType":"HASH"},{"AttributeName":"f","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ One or more parameter values were invalid: The KeySchema exceeds the maximum allowed number of HASH key attributes
            {"TableName":"absent","AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"RANGE"}],"Projection":{"ProjectionType":"INCLUDE"}}}]} ^ Invalid KeySchema: The first KeySchemaElement is not a HASH key type
            {"TableName":"onDemand","AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE"},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}}]} ^ One or more parameter values were invalid: ProjectionType is INCLUDE, but NonKeyAttributes is not specified
            {"TableName":"provisioned","AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"INCLUDE"}}}]} ^ One or more parameter values were invalid: ProjectionType is INCLUDE, but NonKeyAttributes is not specified
            {"TableName":"onDemand","AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}}]} ^ Attempting to create an index which already exists
            {"TableName":"provisioned","AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi1","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ Attempting to create an index which already exists
            {"TableName":"onDemand","AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}}]} ^ One or more parameter values were invalid: Neither ReadCapacityUnits nor WriteCapacityUnits can be specified for index: gsi2 when BillingMode is PAY_PER_REQUEST
            {"TableName":"provisioned","AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"}}}]} ^ One or more parameter values were invalid: Both ReadCapacityUnits and WriteCapacityUnits must be specified for index: gsi2
            {"TableName":"provisioned","AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],"GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"gsi2","KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL"},"ProvisionedThroughput":null}}]} ^ One or more parameter values were invalid: Both ReadCapacityUnits and WriteCapacityUnits must be specified for index: gsi2
            """)
    void updateTableChecksANewIndexInOrder(String request, String message) throws Exception {
        createTableWithIndex("onDemand", """
                "BillingMode": "PAY_PER_REQUEST"
                """, "");
        createTableWithIndex("provisioned", """
                "ProvisionedThroughput": {"ReadCapacityUnits": 1, "WriteCapacityUnits": 1}
                """, """
                , "ProvisionedThroughput": {"ReadCapacityUnits": 1, "WriteCapacityUnits": 1}
                """);

        AwsException ex = expectValidationException("UpdateTable", json(request));

        assertEquals(message, ex.getMessage());
    }

    @Test
    void updateTableAcceptsAMultiAttributeIndexKeyAndAnUnusedDefinition() throws Exception {
        createTableWithIndex("onDemand", """
                "BillingMode": "PAY_PER_REQUEST"
                """, "");

        handler.handle("UpdateTable", json("""
                {
                    "TableName": "onDemand",
                    "AttributeDefinitions": [
                        {"AttributeName": "a", "AttributeType": "S"},
                        {"AttributeName": "b", "AttributeType": "S"},
                        {"AttributeName": "c", "AttributeType": "S"},
                        {"AttributeName": "unused", "AttributeType": "S"}
                    ],
                    "GlobalSecondaryIndexUpdates": [{"Create": {
                        "IndexName": "gsi2",
                        "KeySchema": [
                            {"AttributeName": "a", "KeyType": "HASH"},
                            {"AttributeName": "b", "KeyType": "HASH"},
                            {"AttributeName": "c", "KeyType": "RANGE"}
                        ],
                        "Projection": {"ProjectionType": "ALL"}
                    }}]
                }
                """), "eu-west-1");

        assertTrue(service.describeTable("onDemand", "eu-west-1").findGsi("gsi2").isPresent());
    }

    private void createTableWithIndex(String tableName, String billing, String indexThroughput) throws Exception {
        handler.handle("CreateTable", json("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "GlobalSecondaryIndexes": [{"IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "ALL"}%s}],
                    %s
                }
                """.formatted(tableName, indexThroughput, billing)), "eu-west-1");
    }

    private List<String> sortedAttributeNames(JsonNode tableDescription) {
        List<String> names = new ArrayList<>();
        tableDescription.path("AttributeDefinitions")
                .forEach(definition -> names.add(definition.path("AttributeName").asString()));
        names.sort(Comparator.naturalOrder());
        return names;
    }

    // Checked against real DynamoDB: the projection is validated before the table lookup.
    @Test
    void updateTableValidatesGsiProjectionBeforeTableLookup() {
        AwsException ex = expectValidationException("UpdateTable", json("""
                {
                    "TableName": "NoSuchTable",
                    "AttributeDefinitions": [{"AttributeName": "g", "AttributeType": "S"}],
                    "GlobalSecondaryIndexUpdates": [{"Create": {
                        "IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "INCLUDE"}
                    }}]
                }
                """));
        assertEquals("One or more parameter values were invalid: "
                + "ProjectionType is INCLUDE, but NonKeyAttributes is not specified", ex.getMessage());
    }

    // The empty-list, null, and index-position cases below were checked against real DynamoDB.
    @Test
    void createTableRejectsEmptyGsiNonKeyAttributesWithItsPosition() {
        AwsException ex = expectValidationException("CreateTable", json("""
                {
                    "TableName": "EmptyGsiNonKey",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "g", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST",
                    "GlobalSecondaryIndexes": [
                        {
                            "IndexName": "gsi1",
                            "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                            "Projection": {"ProjectionType": "ALL"}
                        },
                        {
                            "IndexName": "gsi2",
                            "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                            "Projection": {"ProjectionType": "KEYS_ONLY", "NonKeyAttributes": []}
                        }
                    ]
                }
                """));
        assertEquals("1 validation error detected: Value '[]' at "
                + "'globalSecondaryIndexes.2.member.projection.nonKeyAttributes' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1", ex.getMessage());
    }

    @Test
    void createTableRejectsEmptyLsiNonKeyAttributes() {
        AwsException ex = expectValidationException("CreateTable", json("""
                {
                    "TableName": "EmptyLsiNonKey",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "sk", "AttributeType": "S"},
                        {"AttributeName": "lsiSk", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST",
                    "LocalSecondaryIndexes": [{
                        "IndexName": "lsi1",
                        "KeySchema": [
                            {"AttributeName": "pk", "KeyType": "HASH"},
                            {"AttributeName": "lsiSk", "KeyType": "RANGE"}
                        ],
                        "Projection": {"ProjectionType": "KEYS_ONLY", "NonKeyAttributes": []}
                    }]
                }
                """));
        assertEquals("1 validation error detected: Value '[]' at "
                + "'localSecondaryIndexes.1.member.projection.nonKeyAttributes' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1", ex.getMessage());
    }

    @Test
    void updateTableRejectsEmptyGsiNonKeyAttributesBeforeProjectionTypeCheck() {
        createUsersTable("eu-west-1");
        AwsException ex = expectValidationException("UpdateTable", json("""
                {
                    "TableName": "Users",
                    "AttributeDefinitions": [{"AttributeName": "g", "AttributeType": "S"}],
                    "GlobalSecondaryIndexUpdates": [{"Create": {
                        "IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "INCLUDE", "NonKeyAttributes": []}
                    }}]
                }
                """));
        assertEquals("1 validation error detected: Value '[]' at "
                + "'globalSecondaryIndexUpdates.1.member.create.projection.nonKeyAttributes' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1", ex.getMessage());
    }

    @Test
    void createTableTreatsNullNonKeyAttributesAsNotSpecified() throws Exception {
        Response response = handler.handle("CreateTable", json("""
                {
                    "TableName": "NullNonKey",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "g", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST",
                    "GlobalSecondaryIndexes": [{
                        "IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "KEYS_ONLY", "NonKeyAttributes": null}
                    }]
                }
                """), "eu-west-1");
        assertEquals(200, response.getStatus());
        GlobalSecondaryIndex gsi = service.describeTable("NullNonKey", "eu-west-1").findGsi("gsi1").orElseThrow();
        assertEquals("KEYS_ONLY", gsi.getProjectionType());
    }

    @Test
    void createTableRejectsStreamViewTypeWithStreamEnabledFalse() {
        AwsException ex = expectValidationException("CreateTable", json("""
                {
                    "TableName": "StreamFalseTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST",
                    "StreamSpecification": {"StreamEnabled": false, "StreamViewType": "NEW_AND_OLD_IMAGES"}
                }
                """));
        assertEquals("One or more parameter values were invalid: Table is being created with a stream "
                + "disabled, UpdateViewType should not be specified", ex.getMessage());
    }

    @Test
    void scanRejectsTotalSegmentsAboveTheMaximum() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Users", "Segment": 0, "TotalSegments": 1000001}
                """));
        assertEquals("1 validation error detected: Value at 'TotalSegments' failed to "
                + "satisfy constraint: Member must have value less than or equal to 1000000", ex.getMessage());
    }

    @Test
    void updateItemRejectsExpressionAttributeNamesWithNoExpression() {
        createUsersTable("eu-west-1");
        AwsException ex = expectValidationException("UpdateItem", json("""
                {
                    "TableName": "Users",
                    "Key": {"userId": {"S": "u1"}},
                    "ExpressionAttributeNames": {"#s": "status"}
                }
                """));
        assertEquals("1 validation error detected: ExpressionAttributeNames can only be specified when using "
                + "expressions", ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            PutItem    | "Item":{"userId":{"S":"a"}},"ConditionExpression":"a = =","ExpressionAttributeNames":{"n":"p"},"ExpressionAttributeValues":{"v":{"S":"x"}} | 1 validation error detected: ExpressionAttributeNames contains invalid key: Syntax error; key: "n"
            DeleteItem | "Key":{"userId":{"S":"a"}},"ConditionExpression":"a = :v","ExpressionAttributeValues":{"v":{"S":"x"}} | 1 validation error detected: ExpressionAttributeValues contains invalid key: Syntax error; key: "v"
            UpdateItem | "Key":{"userId":{"S":"a"}},"UpdateExpression":"SET SET","ExpressionAttributeValues":{"v":{"S":"x"}},"ExpressionAttributeNames":{"n":"p"} | 1 validation error detected: ExpressionAttributeNames contains invalid key: Syntax error; key: "n"
            UpdateItem | "Key":{"userId":{"S":"a"}},"UpdateExpression":"SET SET","ExpressionAttributeValues":{"v":{"S":"x"}} | 1 validation error detected: ExpressionAttributeValues contains invalid key: Syntax error; key: "v"
            UpdateItem | "Key":{"userId":{"S":"a"}},"ExpressionAttributeNames":{"n":"p"} | 1 validation error detected: ExpressionAttributeNames contains invalid key: Syntax error; key: "n"
            UpdateItem | "Key":{"userId":{"S":"a"}},"UpdateExpression":"SET a = b","ExpressionAttributeNames":{} | 1 validation error detected: ExpressionAttributeNames must not be empty
            UpdateItem | "Key":{"userId":{"S":"a"}},"UpdateExpression":"SET a = b","ExpressionAttributeValues":{} | 1 validation error detected: ExpressionAttributeValues must not be empty
            UpdateItem | "Key":{"userId":{"S":"a"}},"UpdateExpression":"SET SET","Expected":{"q":{"Exists":false}},"ExpressionAttributeNames":{"n":"p"} | 1 validation error detected: Can not use both expression and non-expression parameters in the same request: Non-expression parameters: {Expected} Expression parameters: {UpdateExpression}
            UpdateItem | "Key":{"userId":{"S":"a"}},"ExpressionAttributeValues":{":v":{"S":"x"}},"ExpressionAttributeNames":{"#n":"p"} | 1 validation error detected: ExpressionAttributeNames can only be specified when using expressions
            GetItem    | "Key":{"userId":{"S":"a"}},"ProjectionExpression":"a,,b","ExpressionAttributeNames":{"n":"p"} | ExpressionAttributeNames contains invalid key: Syntax error; key: "n"
            GetItem    | "Key":{"userId":{"S":"a"}},"ExpressionAttributeNames":{"#n":"p"} | ExpressionAttributeNames can only be specified when using expressions
            Query      | "KeyConditionExpression":"a = =","ExpressionAttributeNames":{"n":"p"},"ExpressionAttributeValues":{"v":{"S":"x"}} | ExpressionAttributeNames contains invalid key: Syntax error; key: "n"
            Query      | "KeyConditionExpression":"a = =","ExpressionAttributeValues":{"v":{"S":"x"}} | ExpressionAttributeValues contains invalid key: Syntax error; key: "v"
            Query      | "ConditionalOperator":"AND","ExpressionAttributeNames":{"n":"p"} | ExpressionAttributeNames contains invalid key: Syntax error; key: "n"
            Query      | "ExpressionAttributeValues":{":v":{"S":"x"}} | ExpressionAttributeValues can only be specified when using expressions
            Scan       | "FilterExpression":"a = =","ExpressionAttributeNames":{"n":"p"},"ExpressionAttributeValues":{"v":{"S":"x"}} | ExpressionAttributeNames contains invalid key: Syntax error; key: "n"
            Scan       | "FilterExpression":"a = =","ExpressionAttributeValues":{"v":{"S":"x"}} | ExpressionAttributeValues contains invalid key: Syntax error; key: "v"
            Scan       | "ConditionalOperator":"AND","ExpressionAttributeNames":{"n":"p"} | ExpressionAttributeNames contains invalid key: Syntax error; key: "n"
            Scan       | "ExpressionAttributeValues":{":v":{"S":"x"}} | ExpressionAttributeValues can only be specified when using expressions
            """)
    void checksThePlaceholdersBeforeTheExpressionAndTheTable(String action, String members, String message) {
        AwsException e = expectValidationException(action, json("{\"TableName\":\"Missing\"," + members + "}"));

        assertEquals(message, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            PutItem    | "Item":{"userId":{"S":"a"},"":{"S":"x"}},"ConditionExpression":"a = :v","Expected":{"a":{"Exists":false}} | 1 validation error detected: Empty attribute name
            PutItem    | "Item":{"userId":{"S":"a"},"m":{"M":{"":{"S":"x"}}}},"ConditionExpression":"a = :v","ExpressionAttributeNames":{"n":"p"} | 1 validation error detected: Empty attribute name
            DeleteItem | "Key":{"userId":{"S":"a"},"":{"S":"x"}},"ConditionExpression":"a = :v","ExpressionAttributeNames":{"n":"p"} | 1 validation error detected: Empty attribute name
            UpdateItem | "Key":{"userId":{"S":"a"},"":{"S":"x"}},"UpdateExpression":"SET a = :v","ReturnConsumedCapacity":"X" | 1 validation error detected: Empty attribute name
            GetItem    | "Key":{"userId":{"S":"a"},"":{"S":"x"}},"ProjectionExpression":"a","ExpressionAttributeNames":{"n":"p"} | Empty attribute name
            PutItem    | "Item":{"userId":{"S":"a"}},"ConditionExpression":"a = = b","ExpressionAttributeValues":{"v":{"N":"abc"}} | 1 validation error detected: The parameter cannot be converted to a numeric value: abc
            DeleteItem | "Key":{"userId":{"S":"a"}},"ExpressionAttributeValues":{"v":{"M":{"":{"S":"x"}}}} | 1 validation error detected: Empty attribute name
            UpdateItem | "Key":{"userId":{"S":"a"}},"ExpressionAttributeValues":{":v":{"N":"abc"}} | 1 validation error detected: The parameter cannot be converted to a numeric value: abc
            UpdateItem | "Key":{"userId":{"S":"a"}},"UpdateExpression":"SET SET","ExpressionAttributeValues":{"v":{"SS":[]}} | 1 validation error detected: One or more parameter values were invalid: An string set  may not be empty
            Query      | "KeyConditionExpression":"a = :v","ExpressionAttributeValues":{"v":{"N":"abc"}} | The parameter cannot be converted to a numeric value: abc
            Scan       | "FilterExpression":"a = :v","ExpressionAttributeValues":{"v":{"M":{"":{"S":"x"}}}} | Empty attribute name
            PutItem    | "Item":{"userId":{"S":"a"}},"ConditionExpression":"a = :v","ExpressionAttributeValues":{":w":{"N":"abc"},":v":null} | ExpressionAttributeValues contains invalid value: The supplied Item contains a null AttributeValue for key :v
            DeleteItem | "Key":{"userId":{"S":"a"}},"ExpressionAttributeValues":{":v":null} | ExpressionAttributeValues can only be specified when using expressions: ConditionExpression is null
            UpdateItem | "Key":{"userId":{"S":"a"}},"UpdateExpression":"SET a = :v","ExpressionAttributeValues":{":v":null,"w":{"S":"x"}} | ExpressionAttributeValues contains invalid key: Syntax error; key: "w"
            UpdateItem | "Key":{"userId":{"S":"a"}},"UpdateExpression":"SET a = :v","ExpressionAttributeNames":{"#x":null},"ExpressionAttributeValues":{":v":{"N":"abc"}} | ExpressionAttributeValues contains invalid value: The parameter cannot be converted to a numeric value: abc for key :v
            PutItem    | "Item":{"userId":{"S":"a","Foo":"y"}},"ConditionExpression":"a = :v","ExpressionAttributeValues":{":v":{"M":{"b":{"N":"abc"},"":{"S":"x"}}}} | ExpressionAttributeValues contains invalid value: Empty attribute name for key :v
            PutItem    | "Item":{"userId":{"S":"a"}},"ConditionExpression":"a = b","ExpressionAttributeNames":{"#x":null} | ExpressionAttributeNames contains invalid value: Empty attribute name for key #x
            Query      | "KeyConditionExpression":"a = :v","ExpressionAttributeValues":{":v":null} | ExpressionAttributeValues contains invalid value: The supplied Item contains a null AttributeValue for key :v
            Scan       | "FilterExpression":"a = :v","ExpressionAttributeValues":{":v":null} | ExpressionAttributeValues contains invalid value: The supplied Item contains a null AttributeValue for key :v
            GetItem    | "Key":{"userId":{"S":"a"}},"ProjectionExpression":"#x","ExpressionAttributeNames":{"#x":null} | ExpressionAttributeNames contains invalid value: Empty attribute name for key #x
            SearchVectors | "IndexName":"vix","SearchVector":[{"N":"1"}],"TopK":1,"ExpressionAttributeValues":{"v":{"N":"abc"}} | The parameter cannot be converted to a numeric value: abc
            Query      | "KeyConditionExpression":"a = :v","Select":"X","ExpressionAttributeNames":{"#u":"u"},"ExpressionAttributeValues":{":v":{"S":"x"}} | Value provided in ExpressionAttributeNames unused in expressions: keys: {#u}
            """)
    void readsTheItemAndTheValuesInFullBeforeThePlaceholderKeys(String action, String members, String message) {
        AwsException e = expectValidationException(action, json("{\"TableName\":\"Missing\"," + members + "}"));

        assertEquals(message, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"v":{"N":"abc"}}             | The parameter cannot be converted to a numeric value: abc
            {":v":null,":w":{"N":"abc"}}  | ExpressionAttributeValues contains invalid value: The supplied Item contains a null AttributeValue for key :v
            """)
    void readsTheValuesOfATransactionActionBeforeTheKeys(String values, String message) {
        createUsersTable("eu-west-1");
        AwsException e = expectValidationException("TransactWriteItems", json("""
                {"TransactItems":[{"Put":{"TableName":"Users","Item":{"userId":{"S":"a"}},
                 "ConditionExpression":"a = :v","ExpressionAttributeValues":%s}}]}
                """.formatted(values)));

        assertEquals(message, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            BatchGetItem       | {"RequestItems":{"Users":{"Keys":[{"userId":{"S":"a"}}],"ProjectionExpression":"a,,b",NAMES}}}
            BatchGetItem       | {"RequestItems":{"Users":{"Keys":[{"userId":{"S":"a"}}],NAMES}}}
            TransactGetItems   | {"TransactItems":[{"Get":{"TableName":"Users","Key":{"userId":{"S":"a"}},"ProjectionExpression":"a,,b",NAMES}},{"Get":{"TableName":"Users","Key":{"userId":{}}}}]}
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Users","Item":{"userId":{"S":"a"}},"ConditionExpression":"a = =",NAMES}}]}
            TransactWriteItems | {"TransactItems":[{"Update":{"TableName":"Users","Key":{"userId":{"S":"a"}},"UpdateExpression":"SET SET",NAMES}}]}
            """)
    void checksThePlaceholdersOfEachBatchOrTransactionMember(String action, String request) {
        createUsersTable("eu-west-1");
        AwsException e = expectValidationException(action,
                json(request.replace("NAMES", "\"ExpressionAttributeNames\":{\"n\":\"p\"}")));

        assertEquals("ExpressionAttributeNames contains invalid key: Syntax error; key: \"n\"", e.getMessage());
    }

    @Test
    void scanRejectsANegativeSegment() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Users", "Segment": -1, "TotalSegments": 4}
                """));
        assertEquals("1 validation error detected: Value at 'Segment' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 0", ex.getMessage());
    }

    @Test
    void scanRejectsTotalSegmentsBelowOne() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Users", "Segment": 0, "TotalSegments": 0}
                """));
        assertEquals("1 validation error detected: Value at 'TotalSegments' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 1", ex.getMessage());
    }

    @Test
    void scanReportsSegmentBeforeTotalSegmentsWhenBothAreOutOfRange() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Users", "Segment": -1, "TotalSegments": 0}
                """));
        assertEquals("2 validation errors detected: "
                + "Value at 'Segment' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 0; "
                + "Value at 'TotalSegments' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 1", ex.getMessage());
    }

    @Test
    void scanReportsLimitAndSegmentTogetherBeforeTheTableLookup() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Missing", "Limit": 0, "Segment": -1, "TotalSegments": 2}
                """));
        assertEquals("2 validation errors detected: "
                + "Value at 'Limit' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 1; "
                + "Value at 'Segment' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 0", ex.getMessage());
    }

    @Test
    void scanRejectsASegmentNotBelowTotalSegments() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Users", "Segment": 5, "TotalSegments": 5}
                """));
        assertEquals("The Segment parameter is zero-based and must be less than parameter TotalSegments",
                ex.getMessage());
    }

    @Test
    void scanPrefixesTheMissingProjectionForSpecificAttributes() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Users", "Select": "SPECIFIC_ATTRIBUTES"}
                """));
        assertEquals("1 validation error detected: Must specify the AttributesToGet or ProjectionExpression "
                + "when choosing to get SPECIFIC_ATTRIBUTES", ex.getMessage());
    }

    @Test
    void scanPrefixesTheSelectConflicts() {
        createUsersTable("eu-west-1");

        AwsException count = expectValidationException("Scan", json("""
                {"TableName": "Users", "Select": "COUNT", "ProjectionExpression": "userId"}
                """));
        assertEquals("1 validation error detected: Cannot specify the ProjectionExpression "
                + "when choosing to get only the Count", count.getMessage());

        AwsException allProjected = expectValidationException("Scan", json("""
                {"TableName": "Users", "Select": "ALL_PROJECTED_ATTRIBUTES"}
                """));
        assertEquals("1 validation error detected: ALL_PROJECTED_ATTRIBUTES can be used only "
                + "when Querying using an IndexName", allProjected.getMessage());
    }

    @Test
    void queryPrefixesTheSelectConflicts() {
        createUsersTable("eu-west-1");

        AwsException allAttributes = expectValidationException("Query", json("""
                {"TableName": "Users", "KeyConditionExpression": "userId = :u",
                 "ExpressionAttributeValues": {":u": {"S": "a"}},
                 "Select": "ALL_ATTRIBUTES", "ProjectionExpression": "userId"}
                """));
        assertEquals("1 validation error detected: Cannot specify the ProjectionExpression "
                + "when choosing to get ALL_ATTRIBUTES", allAttributes.getMessage());

        AwsException allProjected = expectValidationException("Query", json("""
                {"TableName": "Users", "KeyConditionExpression": "userId = :u",
                 "ExpressionAttributeValues": {":u": {"S": "a"}},
                 "Select": "ALL_PROJECTED_ATTRIBUTES"}
                """));
        assertEquals("1 validation error detected: ALL_PROJECTED_ATTRIBUTES can be used only "
                + "when Querying using an IndexName", allProjected.getMessage());
    }

    @Test
    void scanNamesTheSelectWhenRejectingAttributesToGet() {
        createUsersTable("eu-west-1");

        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Users", "Select": "COUNT", "AttributesToGet": ["userId"]}
                """));
        assertEquals("1 validation error detected: Cannot specify the AttributesToGet "
                + "when choosing to get only the Count", ex.getMessage());
    }

    @Test
    void queryReportsTheAttributesToGetConflictBeforeTheMissingIndex() {
        createUsersTable("eu-west-1");

        AwsException ex = expectValidationException("Query", json("""
                {"TableName": "Users",
                 "KeyConditions": {"userId": {"ComparisonOperator": "EQ", "AttributeValueList": [{"S": "a"}]}},
                 "Select": "ALL_PROJECTED_ATTRIBUTES", "AttributesToGet": ["userId"]}
                """));
        assertEquals("1 validation error detected: Cannot specify the AttributesToGet "
                + "when choosing to get ALL_PROJECTED_ATTRIBUTES", ex.getMessage());
    }

    @Test
    void queryListsEveryMixedParameter() {
        AwsException ex = expectValidationException("Query", json("""
                {"TableName": "Users", "KeyConditionExpression": "userId = :u",
                 "ExpressionAttributeValues": {":u": {"S": "a"}},
                 "KeyConditions": {"userId": {"ComparisonOperator": "EQ", "AttributeValueList": [{"S": "a"}]}},
                 "FilterExpression": "attribute_exists(x)", "ProjectionExpression": "userId",
                 "AttributesToGet": ["userId"], "ConditionalOperator": "AND",
                 "QueryFilter": {"x": {"ComparisonOperator": "NOT_NULL"}}}
                """));
        assertEquals("Can not use both expression and non-expression parameters in the same request: "
                + "Non-expression parameters: {AttributesToGet, QueryFilter, ConditionalOperator, KeyConditions} "
                + "Expression parameters: {ProjectionExpression, FilterExpression, KeyConditionExpression}",
                ex.getMessage());
    }

    @Test
    void queryAllowsAFilterExpressionWithKeyConditions() throws Exception {
        createUsersTable("eu-west-1");

        Response response = handler.handle("Query", json("""
                {"TableName": "Users",
                 "KeyConditions": {"userId": {"ComparisonOperator": "EQ", "AttributeValueList": [{"S": "a"}]}},
                 "FilterExpression": "attribute_exists(x)"}
                """), "eu-west-1");
        assertEquals(200, response.getStatus());
    }

    @Test
    void scanListsEveryMixedParameter() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Users", "FilterExpression": "attribute_exists(x)",
                 "ProjectionExpression": "userId", "AttributesToGet": ["userId"],
                 "ConditionalOperator": "AND", "ScanFilter": {"x": {"ComparisonOperator": "NOT_NULL"}}}
                """));
        assertEquals("Can not use both expression and non-expression parameters in the same request: "
                + "Non-expression parameters: {AttributesToGet, ScanFilter, ConditionalOperator} "
                + "Expression parameters: {ProjectionExpression, FilterExpression}", ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"a"}]}},"QueryFilter":{"b":{"ComparisonOperator":"NULL"},"c":{"ComparisonOperator":"NULL"}},"ConditionalOperator":"XOR","Select":"BOGUS"} | Value 'XOR' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [AND, OR]
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"a"}]}},"ConditionalOperator":"AND"} | ConditionalOperator cannot be used without Filter or Expected
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"a"}]}},"QueryFilter":null,"ConditionalOperator":"AND"} | ConditionalOperator cannot be used without Filter or Expected
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"a"}]}},"QueryFilter":{"b":{"ComparisonOperator":"EQ","AttributeValueList":[{"N":"abc"}]}},"ConditionalOperator":"AND"} | ConditionalOperator can only be used when Filter or Expected has two or more elements
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"a"}]}},"QueryFilter":{"b":{"ComparisonOperator":"EQ","AttributeValueList":["DEEP"]}},"ConditionalOperator":"AND"} | ConditionalOperator can only be used when Filter or Expected has two or more elements
            Query | {"TableName":"Missing","QueryFilter":{"b":{"ComparisonOperator":"NULL"},"c":{"ComparisonOperator":"NULL"}},"ConditionalOperator":"XOR"} | Value 'XOR' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [AND, OR]
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"a"}]}},"QueryFilter":{"b":{"ComparisonOperator":"NULL"},"c":{"ComparisonOperator":"NULL"}},"ConditionalOperator":""} | Value '' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [AND, OR]
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"a"}]}},"QueryFilter":{"b":{"ComparisonOperator":"NULL"},"c":{"ComparisonOperator":"NULL"}},"ConditionalOperator":"XOR","Limit":0} | 1 validation error detected: Value at 'Limit' failed to satisfy constraint: Member must have value greater than or equal to 1
            Scan  | {"TableName":"Missing","ScanFilter":{"a":{"ComparisonOperator":"EQ","AttributeValueList":["DEEP"]}},"ConditionalOperator":"AND"} | ConditionalOperator can only be used when Filter or Expected has two or more elements
            Scan  | {"TableName":"Missing","ScanFilter":{},"ConditionalOperator":"AND"} | ConditionalOperator cannot be used without Filter or Expected
            Scan  | {"TableName":"Missing","ConditionalOperator":"XOR"} | ConditionalOperator cannot be used without Filter or Expected
            Scan  | {"TableName":"Missing","ScanFilter":{"b":{"ComparisonOperator":"NULL"}},"ConditionalOperator":"AND","Select":"BOGUS"} | ConditionalOperator can only be used when Filter or Expected has two or more elements
            Scan  | {"TableName":"Missing","ScanFilter":{"b":{"ComparisonOperator":"NULL"}},"ConditionalOperator":"AND","Segment":1} | ConditionalOperator can only be used when Filter or Expected has two or more elements
            Scan  | {"TableName":"Missing","ScanFilter":{"b":{"ComparisonOperator":"NULL"},"c":{"ComparisonOperator":"NULL"}},"ConditionalOperator":"XOR","Segment":1} | Value 'XOR' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [AND, OR]
            Scan  | {"TableName":"Missing","ScanFilter":{"b":{"ComparisonOperator":"NULL"},"c":{"ComparisonOperator":"NULL"}},"ConditionalOperator":"XOR","ReturnConsumedCapacity":"BOGUS"} | 1 validation error detected: Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            Scan  | {"TableName":"a!","ScanFilter":{"b":{"ComparisonOperator":"NULL"}},"ConditionalOperator":"AND"} | 1 validation error detected: Value 'a!' at 'tableName' failed to satisfy constraint: Member must have length greater than or equal to 3
            """)
    void queryAndScanCheckTheConditionalOperatorBeforeTheFilterValues(String operation, String request,
            String message) throws Exception {
        JsonNode body = mapper.readTree(request.replace("\"DEEP\"", mapper.writeValueAsString(nestedMaps(40))));

        assertEquals(message, expectValidationException(operation, body).getMessage());
    }

    @Test
    void aNullConditionalOperatorIsTreatedAsAbsent() {
        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("Scan", json("""
                {"TableName": "Missing", "ScanFilter": {"b": {"ComparisonOperator": "NULL"}},
                 "ConditionalOperator": null}
                """), "eu-west-1"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void scanReportsTheLimitBeforeMixedParameters() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Users", "Limit": 0, "FilterExpression": "attribute_exists(x)",
                 "ScanFilter": {"x": {"ComparisonOperator": "NOT_NULL"}}}
                """));
        assertEquals("1 validation error detected: Value at 'Limit' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 1", ex.getMessage());
    }

    @Test
    void scanRejectsAnUnknownReturnConsumedCapacityBeforeTheTableLookup() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Missing", "ReturnConsumedCapacity": "BOGUS", "Select": "BOGUS"}
                """));
        assertEquals("1 validation error detected: Value 'BOGUS' at 'returnConsumedCapacity' "
                + "failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]",
                ex.getMessage());
    }

    @Test
    void nullReturnConsumedCapacityIsTreatedAsAbsent() throws Exception {
        createUsersTable("eu-west-1");
        String key = "{\"userId\": {\"S\": \"a\"}}";
        String select = "\"SELECT * FROM \\\"Users\\\" WHERE userId = 'a'\"";
        Map<String, String> requests = Map.ofEntries(
                Map.entry("PutItem", "{\"TableName\": \"Users\", \"Item\": " + key),
                Map.entry("GetItem", "{\"TableName\": \"Users\", \"Key\": " + key),
                Map.entry("DeleteItem", "{\"TableName\": \"Users\", \"Key\": " + key),
                Map.entry("UpdateItem", "{\"TableName\": \"Users\", \"Key\": " + key),
                Map.entry("Query", "{\"TableName\": \"Users\", \"KeyConditionExpression\": \"userId = :u\", "
                        + "\"ExpressionAttributeValues\": {\":u\": {\"S\": \"a\"}}"),
                Map.entry("Scan", "{\"TableName\": \"Users\""),
                Map.entry("BatchGetItem", "{\"RequestItems\": {\"Users\": {\"Keys\": [" + key + "]}}"),
                Map.entry("BatchWriteItem", "{\"RequestItems\": {\"Users\": [{\"PutRequest\": {\"Item\": " + key + "}}]}"),
                Map.entry("TransactGetItems", "{\"TransactItems\": [{\"Get\": {\"TableName\": \"Users\", \"Key\": " + key + "}}]"),
                Map.entry("TransactWriteItems", "{\"TransactItems\": [{\"Put\": {\"TableName\": \"Users\", \"Item\": " + key + "}}]"),
                Map.entry("ExecuteStatement", "{\"Statement\": " + select),
                Map.entry("BatchExecuteStatement", "{\"Statements\": [{\"Statement\": " + select + "}]"),
                Map.entry("ExecuteTransaction", "{\"TransactStatements\": [{\"Statement\": " + select + "}]"));

        for (Map.Entry<String, String> request : requests.entrySet()) {
            Response response = handler.handle(request.getKey(),
                    json(request.getValue() + ", \"ReturnConsumedCapacity\": null}"), "eu-west-1");
            assertEquals(200, response.getStatus(), request.getKey());
            JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
            assertFalse(body.has("ConsumedCapacity"), request.getKey());
        }
    }

    @Test
    void scanReportsTheLimitBeforeReturnConsumedCapacity() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Users", "Limit": 0, "ReturnConsumedCapacity": "BOGUS"}
                """));
        assertEquals("1 validation error detected: Value at 'Limit' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 1", ex.getMessage());
    }

    @Test
    void scanReportsTheMissingProjectionBeforeTheSegmentPairing() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Users", "Select": "SPECIFIC_ATTRIBUTES", "Segment": 5, "TotalSegments": 5}
                """));
        assertEquals("1 validation error detected: Must specify the AttributesToGet or ProjectionExpression "
                + "when choosing to get SPECIFIC_ATTRIBUTES", ex.getMessage());
    }

    @Test
    void scanReportsAnUnknownSelectBeforeAMissingTotalSegments() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Users", "Select": "BOGUS", "Segment": 1}
                """));
        assertEquals("1 validation error detected: Value 'BOGUS' at 'select' failed to satisfy constraint: "
                + "Member must satisfy enum value set: "
                + "[SPECIFIC_ATTRIBUTES, COUNT, ALL_ATTRIBUTES, ALL_PROJECTED_ATTRIBUTES]", ex.getMessage());
    }

    @Test
    void scanReportsACountProjectionBeforeTheSegmentPairingOnAMissingTable() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Missing", "Select": "COUNT", "ProjectionExpression": "a", "Segment": 1}
                """));
        assertEquals("1 validation error detected: "
                + "Cannot specify the ProjectionExpression when choosing to get only the Count", ex.getMessage());
    }

    @Test
    void scanReportsAllProjectedWithoutAnIndexBeforeAMissingSegment() {
        AwsException ex = expectValidationException("Scan", json("""
                {"TableName": "Missing", "Select": "ALL_PROJECTED_ATTRIBUTES", "TotalSegments": 2}
                """));
        assertEquals("1 validation error detected: "
                + "ALL_PROJECTED_ATTRIBUTES can be used only when Querying using an IndexName", ex.getMessage());
    }

    @Test
    void scanAcceptsSegmentsAtTheBounds() throws Exception {
        createUsersTable("eu-west-1");

        Response response = handler.handle("Scan", json("""
                {"TableName": "Users", "Segment": 0, "TotalSegments": 1000000}
                """), "eu-west-1");
        assertEquals(200, response.getStatus());
    }

    @Test
    void parallelScanSegmentsAreStableWhenItemsDeleted() throws Exception {
        String region = "eu-west-1";
        createUsersTable(region);

        for (int i = 0; i < 10; i++) {
            service.putItem("Users", item("userId", "item-" + i), region);
        }

        int totalSegments = 10;
        int totalDeleted = 0;
        for (int segment = 0; segment < totalSegments; segment++) {
            ObjectNode scanReq = mapper.createObjectNode();
            scanReq.put("TableName", "Users");
            scanReq.put("Segment", segment);
            scanReq.put("TotalSegments", totalSegments);

            Response response = handler.handle("Scan", scanReq, region);
            assertEquals(200, response.getStatus());
            JsonNode entity = mapper.readTree(response.getEntity().toString());
            JsonNode items = entity.get("Items");
            for (JsonNode item : items) {
                totalDeleted++;
                String key = item.get("userId").get("S").asString();
                service.deleteItem("Users", item("userId", key), region);
            }
        }

        assertEquals(10, totalDeleted, "All 10 items should have been returned and deleted across segments");

        Response checkResponse = handler.handle("Scan", json("""
                {"TableName": "Users", "Select": "COUNT"}
                """), region);
        JsonNode checkEntity = mapper.readTree(checkResponse.getEntity().toString());
        assertEquals(0, checkEntity.get("Count").asInt(), "No remaining items should be in the table");
    }

    @Test
    void parallelScanPaginationWithLimit() throws Exception {
        String region = "eu-west-1";
        createUsersTable(region);

        for (int i = 0; i < 20; i++) {
            service.putItem("Users", item("userId", "user-" + i), region);
        }

        int totalSegments = 4;
        Set<String> collectedKeys = new HashSet<>();
        for (int segment = 0; segment < totalSegments; segment++) {
            JsonNode exclusiveStartKey = null;
            do {
                ObjectNode scanReq = mapper.createObjectNode();
                scanReq.put("TableName", "Users");
                scanReq.put("Segment", segment);
                scanReq.put("TotalSegments", totalSegments);
                scanReq.put("Limit", 2);
                if (exclusiveStartKey != null) {
                    scanReq.set("ExclusiveStartKey", exclusiveStartKey);
                }

                Response response = handler.handle("Scan", scanReq, region);
                assertEquals(200, response.getStatus());
                JsonNode entity = mapper.readTree(response.getEntity().toString());
                JsonNode items = entity.get("Items");
                assertTrue(items.size() <= 2, "Page size must not exceed limit");
                for (JsonNode item : items) {
                    String key = item.get("userId").get("S").asString();
                    assertTrue(collectedKeys.add(key), "Item must not be returned multiple times: " + key);
                }
                exclusiveStartKey = entity.get("LastEvaluatedKey");
            } while (exclusiveStartKey != null && !exclusiveStartKey.isNull());
        }

        assertEquals(20, collectedKeys.size(), "All 20 items must be collected across paginated segments");
    }

    @Test
    void parallelScanSelectCount() throws Exception {
        String region = "eu-west-1";
        createUsersTable(region);

        for (int i = 0; i < 15; i++) {
            service.putItem("Users", item("userId", "id-" + i), region);
        }

        int totalSegments = 5;
        int sumCount = 0;
        int sumScannedCount = 0;
        for (int segment = 0; segment < totalSegments; segment++) {
            ObjectNode scanReq = mapper.createObjectNode();
            scanReq.put("TableName", "Users");
            scanReq.put("Segment", segment);
            scanReq.put("TotalSegments", totalSegments);
            scanReq.put("Select", "COUNT");

            Response response = handler.handle("Scan", scanReq, region);
            assertEquals(200, response.getStatus());
            JsonNode entity = mapper.readTree(response.getEntity().toString());
            sumCount += entity.get("Count").asInt();
            sumScannedCount += entity.get("ScannedCount").asInt();
        }

        assertEquals(15, sumCount, "Sum of Count across segments must equal total items");
        assertEquals(15, sumScannedCount, "Sum of ScannedCount across segments must equal total items");
    }

    @Test
    void parallelScanSamePartitionKeySameSegment() throws Exception {
        String region = "eu-west-1";
        service.createTable("Orders",
                List.of(
                        new KeySchemaElement("userId", "HASH"),
                        new KeySchemaElement("orderId", "RANGE")),
                List.of(
                        new AttributeDefinition("userId", "S"),
                        new AttributeDefinition("orderId", "S")),
                5L, 5L, region);

        for (int i = 0; i < 5; i++) {
            service.putItem("Orders", item("userId", "alice", "orderId", "ord-" + i), region);
            service.putItem("Orders", item("userId", "bob", "orderId", "ord-" + i), region);
        }

        int totalSegments = 10;
        Map<String, Set<Integer>> userSegments = new HashMap<>();
        userSegments.put("alice", new HashSet<>());
        userSegments.put("bob", new HashSet<>());

        for (int segment = 0; segment < totalSegments; segment++) {
            ObjectNode scanReq = mapper.createObjectNode();
            scanReq.put("TableName", "Orders");
            scanReq.put("Segment", segment);
            scanReq.put("TotalSegments", totalSegments);

            Response response = handler.handle("Scan", scanReq, region);
            assertEquals(200, response.getStatus());
            JsonNode entity = mapper.readTree(response.getEntity().toString());
            JsonNode items = entity.get("Items");
            for (JsonNode item : items) {
                String userId = item.get("userId").get("S").asString();
                userSegments.get(userId).add(segment);
            }
        }

        assertEquals(1, userSegments.get("alice").size(), "All alice items must belong to the exact same segment");
        assertEquals(1, userSegments.get("bob").size(), "All bob items must belong to the exact same segment");
    }

    private ObjectNode updateUserRequest() {
        ObjectNode request = mapper.createObjectNode();
        request.put("TableName", "Users");
        request.set("Key", mapper.createObjectNode().set("userId", attributeValue("S", "u1")));
        return request;
    }

    @Test
    void updateItemUpdatedNewReturnsOnlyTheChangedMapFragment() throws Exception {
        createUsersTable("eu-west-1");
        ObjectNode parent = mapper.createObjectNode();
        parent.set("keep", attributeValue("S", "k"));
        parent.set("child", attributeValue("S", "old"));
        ObjectNode putRequest = mapper.createObjectNode();
        putRequest.put("TableName", "Users");
        ObjectNode item = mapper.createObjectNode();
        item.set("userId", attributeValue("S", "u1"));
        item.set("parent", mapper.createObjectNode().set("M", parent));
        putRequest.set("Item", item);
        handler.handle("PutItem", putRequest, "eu-west-1");

        ObjectNode request = updateUserRequest();
        request.put("UpdateExpression", "SET parent.child = :v");
        request.set("ExpressionAttributeValues",
                mapper.createObjectNode().set(":v", attributeValue("S", "new")));
        request.put("ReturnValues", "UPDATED_NEW");

        Response response = handler.handle("UpdateItem", request, "eu-west-1");
        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        JsonNode attributes = body.get("Attributes");
        assertEquals("new", attributes.get("parent").get("M").get("child").get("S").asString());
        assertFalse(attributes.get("parent").get("M").has("keep"));
    }

    @Test
    void updateItemRemoveWithUpdatedNewOmitsAttributes() throws Exception {
        createUsersTable("eu-west-1");
        ObjectNode putRequest = mapper.createObjectNode();
        putRequest.put("TableName", "Users");
        ObjectNode item = mapper.createObjectNode();
        item.set("userId", attributeValue("S", "u1"));
        item.set("y", attributeValue("S", "drop"));
        putRequest.set("Item", item);
        handler.handle("PutItem", putRequest, "eu-west-1");

        ObjectNode request = updateUserRequest();
        request.put("UpdateExpression", "REMOVE y");
        request.put("ReturnValues", "UPDATED_NEW");

        Response response = handler.handle("UpdateItem", request, "eu-west-1");
        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        assertFalse(body.has("Attributes"));
    }

    @Test
    void updateItemReportsOnlyTheFirstInvalidEnum() {
        createUsersTable("eu-west-1");
        ObjectNode request = updateUserRequest();
        request.put("ReturnValues", "INVALID");
        request.put("ReturnConsumedCapacity", "INVALID");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("1 validation error detected: Failed to satisfy constraint: Member must satisfy enum value set: "
                + "[ALL_OLD, UPDATED_OLD, ALL_NEW, UPDATED_NEW, NONE]", ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            PutItem    | "Item":{"userId":{"S":"a"}},"ReturnValues":"X" | 1 validation error detected: Failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, UPDATED_OLD, ALL_NEW, UPDATED_NEW, NONE]
            UpdateItem | "Key":{"userId":{"S":"a"}},"ReturnValues":"X","ReturnValuesOnConditionCheckFailure":"X" | 1 validation error detected: Failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, UPDATED_OLD, ALL_NEW, UPDATED_NEW, NONE]
            UpdateItem | "Key":{"userId":{"S":"a"}},"ReturnValuesOnConditionCheckFailure":"X","ReturnItemCollectionMetrics":"X" | Value 'X' at 'returnValuesOnConditionCheckFailure' failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, NONE]
            UpdateItem | "Key":{"userId":{"N":"abc"}},"ReturnItemCollectionMetrics":"X","ReturnConsumedCapacity":"X" | 1 validation error detected: Value 'X' at 'returnItemCollectionMetrics' failed to satisfy constraint: Member must satisfy enum value set: [SIZE, NONE]
            UpdateItem | "Key":{"userId":{"S":"a"}},"ReturnConsumedCapacity":"X" | Value 'X' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            PutItem    | "Item":{"userId":{"S":"a"}},"ConditionalOperator":"X" | 1 validation error detected: ConditionalOperator cannot be used without Filter or Expected
            DeleteItem | "Key":{"userId":{"S":"a"}},"ConditionalOperator":"AND","Expected":{} | 1 validation error detected: ConditionalOperator cannot be used without Filter or Expected
            UpdateItem | "Key":{"userId":{"S":"a"}},"ConditionalOperator":"AND","AttributeUpdates":{"a":{"Value":{"S":"x"}}} | 1 validation error detected: ConditionalOperator cannot be used without Filter or Expected
            PutItem    | "Item":{"userId":{"S":"a"}},"ConditionalOperator":"AND","Expected":{"a":{"Exists":false}} | 1 validation error detected: ConditionalOperator can only be used when Filter or Expected has two or more elements
            UpdateItem | "Key":{"userId":{"S":"a"}},"ConditionalOperator":"X","Expected":{"a":{"Exists":false}} | 1 validation error detected: ConditionalOperator can only be used when Filter or Expected has two or more elements
            DeleteItem | "Key":{"userId":{"S":"a"}},"ConditionalOperator":"X","Expected":{"a":{"Exists":false},"b":{"Exists":false}} | 1 validation error detected: Value 'X' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [AND, OR]
            PutItem    | "Item":{"userId":{"S":"a"}},"ConditionalOperator":"AND","ExpressionAttributeNames":{"#n":"p"} | 1 validation error detected: ExpressionAttributeNames can only be specified when using expressions
            UpdateItem | "Key":{"userId":{"S":"a"}},"ConditionalOperator":"AND","AttributeUpdates":{"a":{"Value":{"N":"abc"}}} | 1 validation error detected: The parameter cannot be converted to a numeric value: abc
            """)
    void checksTheEnumsAndTheConditionalOperatorOfAWriteBeforeTheTable(String action, String members, String message) {
        AwsException e = expectValidationException(action, json("{\"TableName\":\"Missing\"," + members + "}"));

        assertEquals(message, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            PutItem            | {"TableName":"Users","Item":{"userId":PK,"v":X,"m":{"M":{"x":X}},"l":{"L":[X]}},"ConditionExpression":"v = :v","ExpressionAttributeValues":{":v":X}}
            PutItem            | {"TableName":"Users","Item":{"userId":PK,"v":X},"Expected":{"v":{"ComparisonOperator":"IN","AttributeValueList":[X]}}}
            UpdateItem         | {"TableName":"Users","Key":{"userId":PK},"UpdateExpression":"SET w = :v","ConditionExpression":"v = :v","ExpressionAttributeValues":{":v":X}}
            UpdateItem         | {"TableName":"Users","Key":{"userId":PK},"AttributeUpdates":{"w":{"Value":X}},"Expected":{"v":{"Value":X}}}
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Users","Item":{"userId":PK,"v":X},"ConditionExpression":"v = :v","ExpressionAttributeValues":{":v":X}}}]}
            TransactWriteItems | {"TransactItems":[{"Update":{"TableName":"Users","Key":{"userId":PK},"UpdateExpression":"SET w = :v","ExpressionAttributeValues":{":v":X}}}]}
            BatchWriteItem     | {"RequestItems":{"Users":[{"PutRequest":{"Item":{"userId":PK,"v":X}}}]}}
            ExecuteStatement   | {"Statement":"UPDATE Users SET w = ? WHERE userId = ?","Parameters":[X,PK]}
            """)
    void storesAValueWithoutItsUnknownAndNullMembers(String action, String request) throws Exception {
        for (String member : UNKNOWN_MEMBERS) {
            createTableWithV();

            assertEquals(200, handler.handle(action, withMember(request, member), "eu-west-1").getStatus());

            JsonNode stored = service.getItem("Users", item("userId", "u1"), "eu-west-1");
            assertFalse(stored.toString().contains("Foo") || stored.toString().contains("null"), stored.toString());
            assertEquals(json("{\"S\":\"x\"}"), stored.get("v"));
            service.deleteTable("Users", "eu-west-1");
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            GetItem          | {"TableName":"Users","Key":{"userId":PK}}
            Query            | {"TableName":"Users","KeyConditionExpression":"userId = :u","FilterExpression":"v = :v","ExpressionAttributeValues":{":u":PK,":v":X}}
            Query            | {"TableName":"Users","KeyConditions":{"userId":{"ComparisonOperator":"EQ","AttributeValueList":[PK]}},"QueryFilter":{"v":{"ComparisonOperator":"EQ","AttributeValueList":[X]}}}
            Scan             | {"TableName":"Users","FilterExpression":"v = :v","ExpressionAttributeValues":{":v":X}}
            Scan             | {"TableName":"Users","ScanFilter":{"v":{"ComparisonOperator":"EQ","AttributeValueList":[X]}}}
            BatchGetItem     | {"RequestItems":{"Users":{"Keys":[{"userId":PK}]}}}
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Users","Key":{"userId":PK}}}]}
            ExecuteStatement | {"Statement":"SELECT * FROM Users WHERE userId = ?","Parameters":[PK]}
            DeleteItem       | {"TableName":"Users","Key":{"userId":PK},"ConditionExpression":"v = :v","ExpressionAttributeValues":{":v":X},"ReturnValues":"ALL_OLD"}
            """)
    void findsTheItemByAValueWithUnknownAndNullMembers(String action, String request) throws Exception {
        for (String member : UNKNOWN_MEMBERS) {
            createTableWithV();

            Response response = handler.handle(action, withMember(request, member), "eu-west-1");

            assertEquals(200, response.getStatus());
            assertTrue(mapper.writeValueAsString(response.getEntity()).contains("\"v\":{\"S\":\"x\"}"));
            service.deleteTable("Users", "eu-west-1");
        }
    }

    private static final List<String> UNKNOWN_MEMBERS = List.of("\"Foo\":\"y\"", "\"N\":null", "\"Foo\":null");

    private void createTableWithV() throws Exception {
        createUsersTable("eu-west-1");
        service.putItem("Users", json("{\"userId\":{\"S\":\"u1\"},\"v\":{\"S\":\"x\"}}"), "eu-west-1");
    }

    private JsonNode withMember(String request, String member) throws Exception {
        return json(request.replace("PK", "{\"S\":\"u1\"," + member + "}").replace("X", "{\"S\":\"x\"," + member + "}"));
    }

    private static String nameOfBytes(int bytes) {
        return "a".repeat(bytes);
    }

    private ObjectNode singleValue(String placeholder) {
        return (ObjectNode) mapper.createObjectNode().set(placeholder, attributeValue("S", "x"));
    }

    // Defines each placeholder the expression uses: :v and :s a string, :n a number, :l a list,
    // :ss a string set and :m a map.
    private void addValuesFor(ObjectNode request, String expression) {
        ObjectNode values = mapper.createObjectNode();
        Matcher placeholder = Pattern.compile(":[a-z]+").matcher(expression);
        while (placeholder.find()) {
            switch (placeholder.group()) {
                case ":v", ":s" -> values.set(placeholder.group(), attributeValue("S", "x"));
                case ":n" -> values.set(":n", attributeValue("N", "1"));
                case ":l" -> values.putObject(":l").putArray("L");
                case ":ss" -> values.putObject(":ss").putArray("SS").add("x");
                case ":m" -> values.putObject(":m").putObject("M");
                default -> { }
            }
        }
        if (!values.isEmpty()) {
            request.set("ExpressionAttributeValues", values);
        }
    }

    @Test
    void updateItemRejectsAnUpdateExpressionOver4096BytesBeforeTheTableLookup() {
        ObjectNode request = updateUserRequest();
        request.put("TableName", "Missing");
        request.put("UpdateExpression", "SET " + nameOfBytes(4088) + " = :v");
        request.set("ExpressionAttributeValues", singleValue(":v"));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("1 validation error detected: Invalid UpdateExpression: "
                + "Expression size has exceeded the maximum allowed size;", ex.getMessage());
    }

    @Test
    void updateItemRejectsAnUnclosedCallAtTheEndBeforeTheTableLookup() {
        Map<String, String> nearByExpression = Map.of(
                "SET a = list_append(l, :v", ":v",
                "SET a = if_not_exists(a,:v", ":v",
                "SET a = list_append(l, :v ", ":v ",
                "SET a = list_append(if_not_exists(l, :v, :v)", ")",
                "SET a = if_not_exists(a.b[1], c[0]", "]",
                "SET a = list_append(", "(",
                "SET a = :v, b = if_not_exists(b, :v", ":v",
                "SET a = :v + (:v", ":v");
        nearByExpression.forEach((expression, near) -> {
            ObjectNode request = updateUserRequest();
            request.put("TableName", "Missing");
            request.put("UpdateExpression", expression);

            AwsException ex = assertThrows(AwsException.class,
                    () -> handler.handle("UpdateItem", request, "eu-west-1"), expression);
            assertEquals("ValidationException", ex.getErrorCode());
            assertEquals("1 validation error detected: Invalid UpdateExpression: Syntax error; "
                    + "token: \"<EOF>\", near: \"" + near + "\"", ex.getMessage());
        });
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SET a, b = :v                            | a, b
            SET a ,  b = :v                          | a ,  b
            SET a,b = :v                             | a,b
            set a, b = :v                            | a, b
            SET a = :v, b, c = :v                    | b, c
            SET a.b[1], c = :v                       | ], c
            SET #n, b = :v                           | #n, b
            SET , b = :v                             | SET , b
            SET ,                                    | SET ,
            SET a,                                   | a,
            SET a = :v, , b = :v                     | , , b
            SET a, b = (:v                           | a, b
            SET a = if_not_exists(b, :v), c, d = :v  | c, d
            REMOVE b SET a, c = :v                   | a, c
            SET a, b = :v $                          | a, b
            """)
    void updateItemRejectsACommaInASetTargetBeforeTheTableLookup(String expression, String near) {
        ObjectNode request = updateUserRequest();
        request.put("TableName", "Missing");
        request.put("UpdateExpression", expression);
        request.set("ExpressionAttributeValues", singleValue(":v"));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("1 validation error detected: Invalid UpdateExpression: Syntax error; "
                + "token: \",\", near: \"" + near + "\"", ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SET a = :v REMOVE b, c", "SET a = if_not_exists(b, :v), c = :v", "SET a = b + :n, c = :n"})
    void updateItemReadsACommaOutsideASetTargetAsASeparator(String expression) {
        ObjectNode request = updateUserRequest();
        request.put("TableName", "Missing");
        request.put("UpdateExpression", expression);
        addValuesFor(request, expression);

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode(), ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SET                               | <EOF>         | SET
            `   `                             | <EOF>         | `   `
            SET a = :v,                       | <EOF>         | ,
            SET a = :v b = :v                 | b             | :v b =
            REMOVE a = :v                     | =             | a = :v
            ADD a b                           | b             | a b
            ADD a :v + :v                     | +             | :v + :v
            ADD a if_not_exists(b, :v)        | if_not_exists | a if_not_exists(
            ADD a :v ADD b                    | <EOF>         | b
            ADD ADD :v                        | ADD           | ADD ADD :v
            ADD a :v, ADD b :v                | ADD           | , ADD b
            SET a = :v,REMOVE b               | REMOVE        | ,REMOVE b
            SET set = :v                      | set           | SET set =
            SET and = :v                      | and           | SET and =
            SET :v = a                        | :v            | SET :v =
            SET a[] = :v                      | ]             | [] =
            SET a[01] = :v                    | 1             | 01]
            SET a.[1] = :v                    | [             | .[1
            SET a[1]b = :v                    | b             | ]b =
            SET a = :v + :v + :v              | +             | :v + :v
            SET a = -:v                       | -             | = -:v
            SET a = (:v + :v) + :v            | +             | ) + :v
            SET a = :v - (:v + :v)            | +             | :v + :v
            SET a = if_not_exists(b, :v + :v) | +             | :v + :v
            SET a = if_not_exists()           | )             | ()
            SET a = if_not_exists(b, :v).c    | .             | ).c
            SET a = #f(:v)                    | (             | #f(:v
            SET a = :v[1]                     | [             | :v[1
            SET a = 1                         | 1             | = 1
            SET a = (:v = :v)                 | =             | :v = :v
            SET a = $ ((:v))                  | $             | = $ (
            FOO a = :v                        | FOO           | FOO a
            """)
    void updateItemRejectsAMalformedUpdateExpressionBeforeTheTableLookup(String expression, String token,
                                                                          String near) {
        ObjectNode request = updateUserRequest();
        request.put("TableName", "Missing");
        request.put("UpdateExpression", expression);
        request.set("ExpressionAttributeValues", singleValue(":v"));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("1 validation error detected: Invalid UpdateExpression: Syntax error; "
                + "token: \"" + token + "\", near: \"" + near + "\"", ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            ADD a :v ADD b | <EOF> | b
            `   `          | <EOF> | `   `
            SET a = -:v    | -     | = -:v
            """)
    void updateItemCallersThatSkipTheHandlerGetTheSameSyntaxError(String expression, String token, String near) {
        createUsersTable("eu-west-1");

        AwsException ex = assertThrows(AwsException.class, () -> service.updateItem("Users", item("userId", "u1"),
                null, expression, null, singleValue(":v"), "NONE", "eu-west-1"));
        assertEquals("Invalid UpdateExpression: Syntax error; token: \"" + token + "\", near: \"" + near + "\"",
                ex.getMessage());
        assertNull(service.getItem("Users", item("userId", "u1"), "eu-west-1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SET a = ((:v)) $", "SET a = ((:v)) REMOVE", "SET a = :v + ((:v))",
            "SET a = list_append(((:v)), :v)", "SET a = (((:v) + :v))", "SET a = ((:v + :v))"})
    void updateItemRefusesRedundantParenthesesAsSoonAsItClosesThem(String expression) {
        ObjectNode request = updateUserRequest();
        request.put("TableName", "Missing");
        request.put("UpdateExpression", expression);
        request.set("ExpressionAttributeValues", singleValue(":v"));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("1 validation error detected: Invalid UpdateExpression: "
                + "The expression has redundant parentheses;", ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SET a = (:n) + (:n)", "SET a = ((:n) + :n)", "SET a = (:n + :n)", "SET a = (b)",
            "SET a = list_append((:l), :l)", "SET a = list_append(if_not_exists(b, :l), :l)",
            "SET a = (if_not_exists(b, :n) + :n)", "SET a[ 1 ] = :v", "SET a[0].b[10] = :v",
            "REMOVE a[0], b.c", "set a = :v remove b", "SET\ta = :v\nREMOVE b"})
    void updateItemAcceptsTheUpdateExpressionGrammar(String expression) {
        ObjectNode request = updateUserRequest();
        request.put("TableName", "Missing");
        request.put("UpdateExpression", expression);
        if (expression.contains(":")) {
            addValuesFor(request, expression);
        }

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode(), ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SET a =        | a = = b  | Invalid ConditionExpression: Syntax error; token: "=", near: "= = b"
            SET a =        | a = :zz  | Invalid ConditionExpression: An expression attribute value used in expression is not defined; attribute value: :zz
            SET a = :zz    | a = :yy  | Invalid ConditionExpression: An expression attribute value used in expression is not defined; attribute value: :yy
            SET a = ((:v)) | a = :zz  | Invalid ConditionExpression: An expression attribute value used in expression is not defined; attribute value: :zz
            """)
    void updateItemChecksTheConditionInFullBeforeItParsesTheUpdate(String expression, String condition,
                                                                    String message) {
        ObjectNode request = updateUserRequest();
        request.put("TableName", "Missing");
        request.put("UpdateExpression", expression);
        request.put("ConditionExpression", condition);

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("1 validation error detected: " + message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SET a =   | attribute_exists(a) | Invalid UpdateExpression: Syntax error; token: "<EOF>", near: "="
            ADD a :v, |                     | Invalid UpdateExpression: Syntax error; token: "<EOF>", near: ","
            SET a =   | a = = b             | Invalid ConditionExpression: Syntax error; token: "=", near: "= = b"
            SET a =   | a = :zz             | Invalid ConditionExpression: An expression attribute value used in expression is not defined; attribute value: :zz
            """)
    void transactWriteItemsParsesTheUpdateAfterTheConditionAndBeforeTheTableLookup(String expression,
                                                                                    String condition,
                                                                                    String message) {
        ObjectNode update = mapper.createObjectNode();
        update.set("Key", item("userId", "u1"));
        update.put("UpdateExpression", expression);
        if (condition != null) {
            update.put("ConditionExpression", condition);
        }
        ObjectNode request = transactWrite("Update", update);
        update.put("TableName", "Missing");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SET a = foo(:n)                                  | Invalid function name; function: foo
            SET a = IF_NOT_EXISTS(b, :n)                     | Invalid function name; function: IF_NOT_EXISTS
            SET a = size(b)                                  | The function is not allowed in an update expression; function: size
            SET a = begins_with(b, :s)                       | The function is not allowed in an update expression; function: begins_with
            SET a = size(b, c)                               | The function is not allowed in an update expression; function: size
            SET a = if_not_exists(b)                         | Incorrect number of operands for operator or function; operator or function: if_not_exists, number of operands: 1
            SET a = if_not_exists(b, :n, :n)                 | Incorrect number of operands for operator or function; operator or function: if_not_exists, number of operands: 3
            SET a = list_append(:l)                          | Incorrect number of operands for operator or function; operator or function: list_append, number of operands: 1
            SET a = if_not_exists(:n, b)                     | Operator or function requires a document path; operator or function: if_not_exists
            SET a = if_not_exists(if_not_exists(b, :n), :n)  | Operator or function requires a document path; operator or function: if_not_exists
            SET a = list_append(:l, :l) + :n                 | The function is not allowed to be used this way in an expression; function: list_append
            SET a = (list_append(:l, :l)) + :n               | The function is not allowed to be used this way in an expression; function: list_append
            SET a = list_append(:n, :l) + :n                 | The function is not allowed to be used this way in an expression; function: list_append
            SET a = if_not_exists(b, list_append(:l, :l))    | The function is not allowed to be used this way in an expression; function: list_append
            SET a = list_append(list_append(:l, :l), :l)     | The function is not allowed to be used this way in an expression; function: list_append
            SET a = list_append(:n, :l)                      | Incorrect operand type for operator or function; operator or function: list_append, operand type: N
            SET a = list_append(b, :s)                       | Incorrect operand type for operator or function; operator or function: list_append, operand type: S
            SET a = :s + :n                                  | Incorrect operand type for operator or function; operator or function: +, operand type: S
            SET a = :n - :l                                  | Incorrect operand type for operator or function; operator or function: -, operand type: L
            SET a = b + (:ss)                                | Incorrect operand type for operator or function; operator or function: +, operand type: SS
            ADD a :l                                         | Incorrect operand type for operator or function; operator: ADD, operand type: LIST, typeSet: ALLOWED_FOR_ADD_OPERAND
            DELETE a :n                                      | Incorrect operand type for operator or function; operator: DELETE, operand type: NUMBER, typeSet: ALLOWED_FOR_DELETE_OPERAND
            """)
    void updateItemChecksTheFunctionsAndOperandTypesBeforeTheTableLookup(String expression, String message) {
        ObjectNode request = updateUserRequest();
        request.put("TableName", "Missing");
        request.put("UpdateExpression", expression);
        addValuesFor(request, expression);

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("1 validation error detected: Invalid UpdateExpression: " + message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SET a = foo(:u)                  | An expression attribute value used in expression is not defined; attribute value: :u
            SET a = foo(#u)                  | An expression attribute name used in the document path is not defined; attribute name: #u
            SET a = foo(:n), b = :u          | Invalid function name; function: foo
            SET a = :u, b = foo(:n)          | An expression attribute value used in expression is not defined; attribute value: :u
            SET a = if_not_exists(:n, :u)    | An expression attribute value used in expression is not defined; attribute value: :u
            SET a = list_append(:l, :l) + :u | The function is not allowed to be used this way in an expression; function: list_append
            SET a = :s + :u                  | An expression attribute value used in expression is not defined; attribute value: :u
            SET out = foo(:n)                | Attribute name is a reserved keyword; reserved keyword: out
            SET a = foo(:n), out = :n        | Invalid function name; function: foo
            SET out = :u                     | Attribute name is a reserved keyword; reserved keyword: out
            ADD c :u SET a = foo(:n)         | An expression attribute value used in expression is not defined; attribute value: :u
            ADD b :s SET a = foo(:n)         | Incorrect operand type for operator or function; operator: ADD, operand type: STRING, typeSet: ALLOWED_FOR_ADD_OPERAND
            SET a = foo(:n) ADD b :s         | Invalid function name; function: foo
            SET a = foo(:n) SET b = :n       | Invalid function name; function: foo
            SET a = true                     | Attribute name is a reserved keyword; reserved keyword: true
            ADD true :s                      | Attribute name is a reserved keyword; reserved keyword: true
            REMOVE false                     | Attribute name is a reserved keyword; reserved keyword: false
            """)
    void updateItemChecksNamesValuesAndCallsInWrittenOrder(String expression, String message) {
        ObjectNode request = updateUserRequest();
        request.put("TableName", "Missing");
        request.put("UpdateExpression", expression);
        addValuesFor(request, expression);

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("1 validation error detected: Invalid UpdateExpression: " + message, ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SET a = if_not_exists(b, :n) + :n", "SET a = :n - if_not_exists(b, :s)",
            "SET a = (list_append(:l, :l))", "SET a = list_append(:l, if_not_exists(b, :n))",
            "SET a = if_not_exists(b, if_not_exists(c, :n))", "SET a = if_not_exists((b), :n)",
            "SET a = list_append(b, c)", "SET size = :n", "SET a = size", "ADD a :n, b :ss", "DELETE a :ss"})
    void updateItemAcceptsTheUpdateFunctionsAndOperandTypes(String expression) {
        ObjectNode request = updateUserRequest();
        request.put("TableName", "Missing");
        request.put("UpdateExpression", expression);
        addValuesFor(request, expression);

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode(), ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SET a = foo(:n)           | Invalid function name; function: foo
            SET out = :n              | Attribute name is a reserved keyword; reserved keyword: out
            SET a = foo(:n), out = :n | Invalid function name; function: foo
            DELETE a :n               | Incorrect operand type for operator or function; operator: DELETE, operand type: NUMBER, typeSet: ALLOWED_FOR_DELETE_OPERAND
            """)
    void transactWriteItemsChecksTheFunctionsAndReservedWordsBeforeTheTableLookup(String expression,
                                                                                    String message) {
        ObjectNode update = mapper.createObjectNode();
        update.set("Key", item("userId", "u1"));
        update.put("UpdateExpression", expression);
        addValuesFor(update, expression);
        ObjectNode request = transactWrite("Update", update);
        update.put("TableName", "Missing");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("Invalid UpdateExpression: " + message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Scan               | {"TableName":"Missing","FilterExpression":"name = :w","ExpressionAttributeValues":{":w":{"S":"w"}}} | Invalid FilterExpression
            Scan               | {"TableName":"Missing","ProjectionExpression":"name"} | Invalid ProjectionExpression
            Query              | {"TableName":"Missing","KeyConditionExpression":"userId = :w AND name = :w","ExpressionAttributeValues":{":w":{"S":"w"}}} | Invalid KeyConditionExpression
            Query              | {"TableName":"Missing","KeyConditionExpression":"userId = :w","FilterExpression":"name = :w","ExpressionAttributeValues":{":w":{"S":"w"}}} | Invalid FilterExpression
            GetItem            | {"TableName":"Missing","Key":{"userId":{"S":"u1"}},"ProjectionExpression":"a.name"} | Invalid ProjectionExpression
            TransactGetItems   | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"userId":{"S":"u1"}},"ProjectionExpression":"a"}},{"Get":{"TableName":"Missing","Key":{"userId":{"S":"u1"}},"ProjectionExpression":"name"}}]} | Invalid ProjectionExpression
            PutItem            | {"TableName":"Missing","Item":{"userId":{"S":"u1"}},"ConditionExpression":"attribute_exists(name)"} | 1 validation error detected: Invalid ConditionExpression
            DeleteItem         | {"TableName":"Missing","Key":{"userId":{"S":"u1"}},"ConditionExpression":"a[0].name = :w","ExpressionAttributeValues":{":w":{"S":"w"}}} | 1 validation error detected: Invalid ConditionExpression
            UpdateItem         | {"TableName":"Missing","Key":{"userId":{"S":"u1"}},"UpdateExpression":"SET status = :w","ConditionExpression":"name = :w","ExpressionAttributeValues":{":w":{"S":"w"}}} | 1 validation error detected: Invalid ConditionExpression
            UpdateItem         | {"TableName":"Missing","Key":{"userId":{"S":"u1"}},"UpdateExpression":"SET name = :w","ExpressionAttributeValues":{":w":{"S":"w"}}} | 1 validation error detected: Invalid UpdateExpression
            TransactWriteItems | {"TransactItems":[{"ConditionCheck":{"TableName":"Missing","Key":{"userId":{"S":"u1"}},"ConditionExpression":"NOT name = :w","ExpressionAttributeValues":{":w":{"S":"w"}}}}]} | Invalid ConditionExpression
            """)
    void everyExpressionRefusesAReservedWordBeforeTheTableLookup(String operation, String request, String prefix)
            throws Exception {
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle(operation, mapper.readTree(request), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(prefix + ": Attribute name is a reserved keyword; reserved keyword: name", ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            name = :missing             | Attribute name is a reserved keyword; reserved keyword: name
            :missing = name             | An expression attribute value used in expression is not defined; attribute value: :missing
            name.#u = :w                | Attribute name is a reserved keyword; reserved keyword: name
            '#u.name = :w'              | An expression attribute name used in the document path is not defined; attribute name: #u
            name < :b                   | Attribute name is a reserved keyword; reserved keyword: name
            a < :b AND name = :w        | Incorrect operand type for operator or function; operator or function: <, operand type: BOOL
            name = :w AND a < :b        | Attribute name is a reserved keyword; reserved keyword: name
            contains(name, name)        | Attribute name is a reserved keyword; reserved keyword: name
            status = :w AND name = :w   | Attribute name is a reserved keyword; reserved keyword: status
            NaMe = :w                   | Attribute name is a reserved keyword; reserved keyword: NaMe
            true = :w                   | Attribute name is a reserved keyword; reserved keyword: true
            attribute_exists(false)     | Attribute name is a reserved keyword; reserved keyword: false
            """)
    void conditionExpressionChecksReservedWordsInWrittenOrder(String expression, String message) throws Exception {
        ObjectNode request = (ObjectNode) mapper.readTree("""
                {"TableName":"Missing","Item":{"userId":{"S":"u1"}},
                 "ExpressionAttributeValues":{":w":{"S":"w"},":b":{"BOOL":true},":z":{"S":"z"}}}
                """);
        request.put("ConditionExpression", expression);

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("PutItem", request, "eu-west-1"));
        assertEquals("1 validation error detected: Invalid ConditionExpression: " + message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            userId = :w AND name = :w           | status | Invalid KeyConditionExpression: Attribute name is a reserved keyword; reserved keyword: name
            userId = :w AND sk > :w AND sk < :w | a, a   | Invalid KeyConditionExpression: KeyConditionExpressions must only contain one condition per key
            userId = :w                         | status | Invalid ProjectionExpression: Attribute name is a reserved keyword; reserved keyword: status
            """)
    void queryChecksTheKeyConditionBeforeTheProjection(String keyCondition, String projection, String message)
            throws Exception {
        ObjectNode request = (ObjectNode) mapper.readTree("""
                {"TableName":"Missing","ExpressionAttributeValues":{":w":{"S":"w"}}}
                """);
        request.put("KeyConditionExpression", keyCondition);
        request.put("ProjectionExpression", projection);

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("Query", request, "eu-west-1"));
        assertEquals(message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SET a = :v SET b = :v                                   | SET
            REMOVE a REMOVE b                                       | REMOVE
            ADD a :s ADD b :s                                       | ADD
            DELETE a :s DELETE b :s                                 | DELETE
            add a :s\tADD b :s                                      | ADD
            REMOVE a REMOVE b REMOVE c                              | REMOVE
            ADD a :s REMOVE b REMOVE c ADD d :s                     | REMOVE
            SET a = :v DELETE b :s ADD c :s DELETE d :s SET e = :v  | DELETE
            """)
    void updateItemRejectsARepeatedSectionBeforeTheTableLookup(String expression, String section) {
        ObjectNode request = updateUserRequest();
        request.put("TableName", "Missing");
        request.put("UpdateExpression", expression);
        request.set("ExpressionAttributeValues", valueAndSet());

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("1 validation error detected: Invalid UpdateExpression: The \"" + section
                + "\" section can only be used once in an update expression;", ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ADD a :v ADD b :v     | Incorrect operand type for operator or function; operator: ADD, operand type: STRING, typeSet: ALLOWED_FOR_ADD_OPERAND
            ADD a :s ADD b :w     | An expression attribute value used in expression is not defined; attribute value: :w
            """)
    void updateItemChecksARepeatedSectionAfterTheOtherUpdateExpressionErrors(String expression, String message) {
        ObjectNode request = updateUserRequest();
        request.put("TableName", "Missing");
        request.put("UpdateExpression", expression);
        request.set("ExpressionAttributeValues", valueAndSet());

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("1 validation error detected: Invalid UpdateExpression: " + message, ex.getMessage());
    }

    @Test
    void updateItemRefusesARepeatedSectionForACallerThatSkipsTheHandler() throws Exception {
        createUsersTable("eu-west-1");
        ObjectNode key = item("userId", "u1");

        AwsException ex = assertThrows(AwsException.class, () -> service.updateItem("Users", key, null,
                "ADD a :s ADD b :s", null, valueAndSet(), "NONE", "eu-west-1"));
        assertEquals("Invalid UpdateExpression: The \"ADD\" section can only be used once in an update expression;",
                ex.getMessage());
        assertNull(service.getItem("Users", key, "eu-west-1"));
    }

    private ObjectNode overlapRequest(String expression) {
        ObjectNode request = updateUserRequest();
        request.put("UpdateExpression", expression);
        addValuesFor(request, expression);
        Map<String, String> aliases = Map.of("#m", "parent", "#k", "child", "#d", "parent.child");
        ObjectNode names = mapper.createObjectNode();
        aliases.forEach((alias, name) -> {
            if (expression.contains(alias)) {
                names.put(alias, name);
            }
        });
        if (!names.isEmpty()) {
            request.set("ExpressionAttributeNames", names);
        }
        return request;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SET a = :v, a = :v             | [a]         | [a]
            SET #m = :m, #m.#k = :v        | [parent]    | [parent, child]
            SET a = :v REMOVE a            | [a]         | [a]
            SET l[0] = :v REMOVE l         | [l, [0]]    | [l]
            ADD s :ss DELETE s :ss         | [s]         | [s]
            SET l[1] = :v, l[1] = :v       | [l, [1]]    | [l, [1]]
            """)
    void updateItemOverlappingPaths_rejected(String expression, String pathOne, String pathTwo) throws Exception {
        seedUpdateReturnValuesItem();
        ObjectNode key = item("userId", "u1");
        JsonNode before = service.getItem("Users", key, "eu-west-1").deepCopy();

        AwsException ex = expectValidationException("UpdateItem", overlapRequest(expression));
        assertEquals(400, ex.getHttpStatus());
        assertEquals("1 validation error detected: Invalid UpdateExpression: Two document paths overlap with each "
                + "other; must remove or rewrite one of these paths; path one: " + pathOne
                + ", path two: " + pathTwo, ex.getMessage());
        assertEquals(before, service.getItem("Users", key, "eu-west-1"));
    }

    @Test
    void updateItemOverlappingPaths_rejectedBeforeTheTableLookup() {
        ObjectNode request = overlapRequest("SET a = :v, a = :v");
        request.put("TableName", "Missing");

        AwsException ex = expectValidationException("UpdateItem", request);
        assertTrue(ex.getMessage().contains("Two document paths overlap with each other"), ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SET l[0] = :v, l[1] = :v", "SET parent.a = :v, parent.b = :v", "REMOVE l[0], l[2]",
            "SET #d = :v, a = :v", "SET #d = :v, parent.child = :v", "SET #d = :v, parent = :m"})
    void updateItemDisjointPaths_accepted(String expression) throws Exception {
        seedUpdateReturnValuesItem();

        Response response = handler.handle("UpdateItem", overlapRequest(expression), "eu-west-1");
        assertEquals(200, response.getStatus());
    }

    @Test
    void updateItemAliasWithDot_isOneTopLevelAttribute() throws Exception {
        seedUpdateReturnValuesItem();
        ObjectNode request = overlapRequest("SET #d = :v, parent.child = :v");
        request.put("ReturnValues", "ALL_NEW");

        JsonNode body = mapper.convertValue(handler.handle("UpdateItem", request, "eu-west-1").getEntity(),
                JsonNode.class);
        JsonNode attributes = body.get("Attributes");
        assertEquals("x", attributes.get("parent.child").get("S").asString());
        assertEquals("x", attributes.get("parent").get("M").get("child").get("S").asString());
    }

    @Test
    void transactWriteItemsOverlappingUpdatePaths_rejected() throws Exception {
        seedUpdateReturnValuesItem();
        ObjectNode key = item("userId", "u1");
        JsonNode before = service.getItem("Users", key, "eu-west-1").deepCopy();
        ObjectNode update = mapper.createObjectNode();
        update.set("Key", key);
        update.put("UpdateExpression", "SET parent = :m, parent.child = :v");
        addValuesFor(update, "SET parent = :m, parent.child = :v");

        AwsException ex = expectValidationException("TransactWriteItems", transactWrite("Update", update));
        assertEquals(400, ex.getHttpStatus());
        assertEquals("Invalid UpdateExpression: Two document paths overlap with each other; must remove or "
                + "rewrite one of these paths; path one: [parent], path two: [parent, child]", ex.getMessage());
        assertEquals(before, service.getItem("Users", key, "eu-west-1"));
    }

    @Test
    void updateItemRepeatedSection_reportsTheSectionErrorNotAnOverlap() {
        AwsException ex = expectValidationException("UpdateItem", overlapRequest("SET a = :v SET a = :v"));
        assertTrue(ex.getMessage().contains("The \"SET\" section can only be used once"), ex.getMessage());
    }

    @Test
    void updateItemOutOfRangeListIndex_reportsTheRangeErrorNotAnOverlap() throws Exception {
        seedUpdateReturnValuesItem();

        AwsException ex = expectValidationException("UpdateItem",
                overlapRequest("SET l[99999999999] = :v, l[99999999998] = :v"));
        assertTrue(ex.getMessage().contains("List index is not within the allowable range"), ex.getMessage());
    }

    private ObjectNode valueAndSet() {
        ObjectNode values = singleValue(":v");
        values.putObject(":s").putArray("SS").add("x");
        return values;
    }

    @Test
    void updateItemAcceptsAnUpdateExpressionOfExactly4096Bytes() throws Exception {
        createUsersTable("eu-west-1");
        ObjectNode request = updateUserRequest();
        request.put("UpdateExpression", "SET " + nameOfBytes(4087) + " = :v");
        request.set("ExpressionAttributeValues", singleValue(":v"));

        Response response = handler.handle("UpdateItem", request, "eu-west-1");
        assertEquals(200, response.getStatus());
    }

    @Test
    void putItemNamesTheSetTypeWhenABinarySetHasDuplicates() {
        createUsersTable("eu-west-1");
        ObjectNode request = mapper.createObjectNode();
        request.put("TableName", "Users");
        ObjectNode item = item("userId", "u1");
        ObjectNode binarySet = mapper.createObjectNode();
        binarySet.putArray("BS").add("").add("");
        item.set("bad", binarySet);
        request.set("Item", item);

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("PutItem", request, "eu-west-1"));
        assertEquals("1 validation error detected: One or more parameter values were invalid: "
                + "Input collection [\"\",\"\"]of type BS contains duplicates.", ex.getMessage());
    }

    @Test
    void putItemRejectsAConditionExpressionOver4096Bytes() {
        createUsersTable("eu-west-1");
        ObjectNode request = mapper.createObjectNode();
        request.put("TableName", "Users");
        request.set("Item", item("userId", "u1"));
        request.put("ConditionExpression", "attribute_not_exists(" + nameOfBytes(4075) + ")");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("PutItem", request, "eu-west-1"));
        assertEquals("1 validation error detected: Invalid ConditionExpression: "
                + "Expression size has exceeded the maximum allowed size;", ex.getMessage());
    }

    @Test
    void queryRejectsAFilterExpressionOver4096Bytes() {
        createUsersTable("eu-west-1");
        ObjectNode request = mapper.createObjectNode();
        request.put("TableName", "Users");
        request.put("KeyConditionExpression", "userId = :pk");
        request.put("FilterExpression", nameOfBytes(4092) + " = :v");
        ObjectNode values = singleValue(":pk");
        values.set(":v", attributeValue("S", "x"));
        request.set("ExpressionAttributeValues", values);

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("Query", request, "eu-west-1"));
        assertEquals("Invalid FilterExpression: Expression size has exceeded the maximum allowed size;",
                ex.getMessage());
    }

    @Test
    void scanRejectsAFilterExpressionOver4096BytesAndReportsTheSize() {
        createUsersTable("eu-west-1");
        ObjectNode request = mapper.createObjectNode();
        request.put("TableName", "Users");
        request.put("FilterExpression", nameOfBytes(4092) + " = :v");
        request.set("ExpressionAttributeValues", singleValue(":v"));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("Scan", request, "eu-west-1"));
        assertEquals("Invalid FilterExpression: Expression size has exceeded the maximum allowed size; "
                + "expression size: 4097", ex.getMessage());
    }

    @Test
    void getItemRejectsAProjectionExpressionOver4096Bytes() {
        createUsersTable("eu-west-1");
        ObjectNode request = updateUserRequest();
        request.put("ProjectionExpression", nameOfBytes(4097));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("GetItem", request, "eu-west-1"));
        assertEquals("Invalid ProjectionExpression: Expression size has exceeded the maximum allowed size;",
                ex.getMessage());
    }

    private ObjectNode nestedMaps(int levels) {
        ObjectNode value = attributeValue("S", "leaf");
        for (int i = 0; i < levels; i++) {
            ObjectNode map = mapper.createObjectNode();
            map.set("n", value);
            value = mapper.createObjectNode();
            value.set("M", map);
        }
        return value;
    }

    private ObjectNode putRequest(JsonNode value) {
        ObjectNode request = mapper.createObjectNode();
        request.put("TableName", "Users");
        ObjectNode item = item("userId", "u1");
        item.set("data", value);
        request.set("Item", item);
        return request;
    }

    private static final String NESTING_MESSAGE = "1 validation error detected: Nesting Levels have exceeded "
            + "supported limits: Attributes in the item have nested levels beyond supported limit";

    @Test
    void putItemAcceptsAnAttributeWithALeafAtLevel32() throws Exception {
        createUsersTable("eu-west-1");

        Response response = handler.handle("PutItem", putRequest(nestedMaps(31)), "eu-west-1");
        assertEquals(200, response.getStatus());
    }

    @Test
    void putItemRejectsAnAttributeWithALeafAtLevel33BeforeTheTableLookup() {
        ObjectNode request = putRequest(nestedMaps(32));
        request.put("TableName", "Missing");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("PutItem", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(NESTING_MESSAGE, ex.getMessage());
    }

    @Test
    void updateItemRejectsAnExpressionAttributeValueWithALeafAtLevel34() {
        createUsersTable("eu-west-1");
        ObjectNode request = updateUserRequest();
        request.put("UpdateExpression", "SET touched = :t");
        request.put("ConditionExpression", "#d = :deep");
        request.set("ExpressionAttributeNames", mapper.createObjectNode().put("#d", "data"));
        ObjectNode values = singleValue(":t");
        values.set(":deep", nestedMaps(33));
        request.set("ExpressionAttributeValues", values);

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals(NESTING_MESSAGE, ex.getMessage());
    }

    @Test
    void updateItemRejectsAValueThatLeavesALeafAtLevel33UnderANestedPath() throws Exception {
        createUsersTable("eu-west-1");
        ObjectNode create = updateUserRequest();
        create.put("UpdateExpression", "SET parent = :empty");
        ObjectNode emptyMap = mapper.createObjectNode();
        emptyMap.putObject("M");
        create.set("ExpressionAttributeValues", mapper.createObjectNode().set(":empty", emptyMap));
        handler.handle("UpdateItem", create, "eu-west-1");

        ObjectNode request = updateUserRequest();
        request.put("UpdateExpression", "SET parent.deep = :deep");
        request.set("ExpressionAttributeValues", mapper.createObjectNode().set(":deep", nestedMaps(31)));
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("Nesting Levels have exceeded supported limits", ex.getMessage());
    }

    private ObjectNode transactWrite(String action, ObjectNode op) {
        op.put("TableName", "Users");
        ObjectNode member = mapper.createObjectNode();
        member.set(action, op);
        ObjectNode request = mapper.createObjectNode();
        request.set("TransactItems", mapper.createArrayNode().add(member));
        return request;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            60 | Invalid ConditionExpression: Expression size has exceeded the maximum allowed size;
            61 | Invalid ConditionExpression: Expression size has exceeded the maximum allowed size; expression size: 4097
            """)
    void transactWriteItemsRejectsAConditionExpressionOver4096BytesBeforeTheTableLookup(int levels, String message) {
        ObjectNode put = mapper.createObjectNode();
        put.set("Item", item("userId", "u1"));
        put.put("ConditionExpression", "attribute_not_exists(" + nameOfBytes(4075) + ")");
        ObjectNode request = transactWrite("Put", put);
        ((ObjectNode) request.get("TransactItems").get(0).get("Put")).put("TableName", "Missing");
        ((ArrayNode) request.get("TransactItems")).add(transactMember("Put", "Missing", "Item",
                mapper.createObjectNode().set("d", nestedMaps(levels))));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(message, ex.getMessage());
    }

    @Test
    void transactWriteItemsRejectsANonTextConditionExpression() {
        ObjectNode put = mapper.createObjectNode();
        put.set("Item", item("userId", "u1"));
        put.put("ConditionExpression", 1);

        AwsException exception = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", transactWrite("Put", put), "eu-west-1"));
        assertEquals("ValidationException", exception.getErrorCode());
        assertEquals("Invalid ConditionExpression: Syntax error; token: \"1\", near: \"1\"",
                exception.getMessage());
    }

    @Test
    void transactWriteItemsRejectsAnUpdateExpressionOver4096Bytes() {
        createUsersTable("eu-west-1");
        ObjectNode update = mapper.createObjectNode();
        update.set("Key", item("userId", "u1"));
        update.put("UpdateExpression", "SET " + nameOfBytes(4088) + " = :v");
        update.set("ExpressionAttributeValues", singleValue(":v"));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", transactWrite("Update", update), "eu-west-1"));
        assertEquals("Invalid UpdateExpression: Expression size has exceeded the maximum allowed size;",
                ex.getMessage());
    }

    @Test
    void transactWriteItemsRejectsAnUnclosedCallAtTheEnd() {
        createUsersTable("eu-west-1");
        ObjectNode update = mapper.createObjectNode();
        update.set("Key", item("userId", "u1"));
        update.put("UpdateExpression", "SET a = list_append(l, :v");
        update.set("ExpressionAttributeValues", singleValue(":v"));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", transactWrite("Update", update), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("Invalid UpdateExpression: Syntax error; token: \"<EOF>\", near: \":v\"", ex.getMessage());
    }

    @Test
    void transactWriteItemsRejectsACommaInASetTarget() {
        createUsersTable("eu-west-1");
        ObjectNode update = mapper.createObjectNode();
        update.set("Key", item("userId", "u1"));
        update.put("UpdateExpression", "SET a, b = :v");
        update.set("ExpressionAttributeValues", singleValue(":v"));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", transactWrite("Update", update), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("Invalid UpdateExpression: Syntax error; token: \",\", near: \"a, b\"", ex.getMessage());
        assertNull(service.getItem("Users", item("userId", "u1"), "eu-west-1"));
    }

    @Test
    void transactWriteItemsRejectsARepeatedSection() {
        createUsersTable("eu-west-1");
        ObjectNode update = mapper.createObjectNode();
        update.set("Key", item("userId", "u1"));
        update.put("UpdateExpression", "REMOVE a REMOVE b");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", transactWrite("Update", update), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("Invalid UpdateExpression: The \"REMOVE\" section can only be used once in an update expression;",
                ex.getMessage());
        assertNull(service.getItem("Users", item("userId", "u1"), "eu-west-1"));
    }

    @Test
    void transactWriteItemsRejectsARepeatedSectionBeforeUnusedValuesAndTheTableLookup() {
        ObjectNode update = mapper.createObjectNode();
        update.set("Key", item("userId", "u1"));
        update.put("UpdateExpression", "REMOVE a REMOVE b");
        update.put("ConditionExpression", "attribute_exists(c)");
        update.set("ExpressionAttributeValues", singleValue(":u"));
        update.putObject("ExpressionAttributeNames").put("#u", "u");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", transactWrite("Update", update), "eu-west-1"));
        assertEquals("Invalid UpdateExpression: The \"REMOVE\" section can only be used once in an update expression;",
                ex.getMessage());
    }

    @Test
    void transactWriteItemsRejectsAPutItemWithALeafAtLevel33() {
        createUsersTable("eu-west-1");
        ObjectNode put = mapper.createObjectNode();
        ObjectNode item = item("userId", "u1");
        item.set("data", nestedMaps(32));
        put.set("Item", item);

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", transactWrite("Put", put), "eu-west-1"));
        assertEquals("Nesting Levels have exceeded supported limits: "
                + "Attributes in the item have nested levels beyond supported limit", ex.getMessage());
    }

    @Test
    void batchWriteItemRejectsAPutItemWithALeafAtLevel33BeforeTheTableLookup() {
        ObjectNode item = item("userId", "u1");
        item.set("data", nestedMaps(32));
        ObjectNode putRequest = mapper.createObjectNode();
        putRequest.set("PutRequest", mapper.createObjectNode().set("Item", item));
        ObjectNode request = mapper.createObjectNode();
        request.set("RequestItems", mapper.createObjectNode().set("Missing", mapper.createArrayNode().add(putRequest)));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("BatchWriteItem", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("Nesting Levels have exceeded supported limits: "
                + "Attributes in the item have nested levels beyond supported limit", ex.getMessage());
    }

    @Test
    void transactWriteItemsRejectsAnUpdateValueWithALeafAtLevel34() {
        createUsersTable("eu-west-1");
        ObjectNode update = mapper.createObjectNode();
        update.set("Key", item("userId", "u1"));
        update.put("UpdateExpression", "SET deep = :deep");
        update.set("ExpressionAttributeValues", mapper.createObjectNode().set(":deep", nestedMaps(33)));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", transactWrite("Update", update), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("Nesting Levels have exceeded supported limits: "
                + "Attributes in the item have nested levels beyond supported limit", ex.getMessage());
        assertNull(service.getItem("Users", item("userId", "u1"), "eu-west-1"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            UpdateItem | {"TableName":"Users","Key":{"userId":{"S":"u1"}},"UpdateExpression":"SET t = :t","ConditionExpression":"#d = :deep","ExpressionAttributeNames":{"#d":"d"},"ExpressionAttributeValues":{":t":{"S":"y"},":deep":"DEEP"}}
            PutItem    | {"TableName":"Users","Item":{"userId":{"S":"u1"}},"ConditionExpression":"#d = :deep","ExpressionAttributeNames":{"#d":"d"},"ExpressionAttributeValues":{":deep":"DEEP"}}
            DeleteItem | {"TableName":"Users","Key":{"userId":{"S":"u1"}},"ConditionExpression":"#d = :deep","ExpressionAttributeNames":{"#d":"d"},"ExpressionAttributeValues":{":deep":"DEEP"}}
            PutItem    | {"TableName":"Users","Item":{"userId":{"S":"u1"}},"ConditionExpression":"#d = :deep OR #d = :x","ExpressionAttributeNames":{"#d":"d"},"ExpressionAttributeValues":{":deep":"DEEP",":x":{"S":"y","Foo":"z"}}}
            PutItem    | {"TableName":"Users","Item":{"userId":{"S":"u1"}},"Expected":{"d":{"Value":"DEEP"}}}
            """)
    void aConditionValueWithALeafAtLevel33IsEvaluated(String operation, String request) throws Exception {
        createUsersTable("eu-west-1");
        service.putItem("Users", item("userId", "u1"), "eu-west-1");
        JsonNode body = mapper.readTree(request.replace("\"DEEP\"", mapper.writeValueAsString(nestedMaps(32))));

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle(operation, body, "eu-west-1"));
        assertEquals("ConditionalCheckFailedException", ex.getErrorCode());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Scan  | {"TableName":"Users","FilterExpression":"#d = :deep","ExpressionAttributeNames":{"#d":"d"},"ExpressionAttributeValues":{":deep":"DEEP"}}
            Scan  | {"TableName":"Users","ScanFilter":{"d":{"ComparisonOperator":"EQ","AttributeValueList":["DEEP"]}}}
            Query | {"TableName":"Users","KeyConditionExpression":"userId = :u","FilterExpression":"#d = :deep","ExpressionAttributeNames":{"#d":"d"},"ExpressionAttributeValues":{":u":{"S":"u1"},":deep":"DEEP"}}
            """)
    void aReadFiltersOnAValueWithALeafAtLevel33AndRefusesOneAtLevel34Bare(String operation, String request)
            throws Exception {
        createUsersTable("eu-west-1");
        JsonNode accepted = mapper.readTree(request.replace("\"DEEP\"", mapper.writeValueAsString(nestedMaps(32))));
        JsonNode refused = mapper.readTree(request.replace("\"DEEP\"", mapper.writeValueAsString(nestedMaps(33))));

        assertEquals(200, handler.handle(operation, accepted, "eu-west-1").getStatus());
        AwsException ex = assertThrows(AwsException.class, () -> handler.handle(operation, refused, "eu-west-1"));
        assertEquals("Nesting Levels have exceeded supported limits: "
                + "Attributes in the item have nested levels beyond supported limit", ex.getMessage());
    }

    @Test
    void anUpdateThatWritesAValueWithALeafAtLevel33FailsOnTheFinishedItem() throws Exception {
        createUsersTable("eu-west-1");
        ObjectNode request = updateUserRequest();
        request.put("UpdateExpression", "SET deep = :deep");
        request.set("ExpressionAttributeValues", mapper.createObjectNode().set(":deep", nestedMaps(32)));
        ObjectNode update = request.deepCopy();
        update.remove("TableName");

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("Nesting Levels have exceeded supported limits", ex.getMessage());
        assertEquals("Nesting Levels have exceeded supported limits",
                onlyValidationErrorMessage(handler.handle("TransactWriteItems", transactWrite("Update", update), "eu-west-1")));
        assertNull(service.getItem("Users", item("userId", "u1"), "eu-west-1"));
    }

    @Test
    void transactWriteItemsRejectsAConditionCheckValueWithALeafAtLevel34BeforeTheTableLookup() {
        ObjectNode check = mapper.createObjectNode();
        check.set("Key", item("userId", "u1"));
        check.put("ConditionExpression", "#d = :deep");
        check.set("ExpressionAttributeNames", mapper.createObjectNode().put("#d", "data"));
        check.set("ExpressionAttributeValues", mapper.createObjectNode().set(":deep", nestedMaps(33)));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", transactWrite("ConditionCheck", check), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("Nesting Levels have exceeded supported limits: "
                + "Attributes in the item have nested levels beyond supported limit", ex.getMessage());
    }

    @Test
    void transactWriteItemsIgnoresTheValuesOfAnActionWithoutAnExpression() throws Exception {
        createUsersTable("eu-west-1");
        ObjectNode delete = mapper.createObjectNode();
        delete.set("Key", item("userId", "u1"));
        delete.set("ExpressionAttributeValues", mapper.createObjectNode().set(":deep", nestedMaps(33)));

        assertEquals(200, handler.handle("TransactWriteItems", transactWrite("Delete", delete), "eu-west-1").getStatus());
    }

    @Test
    void transactWriteItemsChecksDepthBeforeTheExpressionsOfLaterMembersOnly() {
        createUsersTable("eu-west-1");
        ObjectNode deep = transactMember("ConditionCheck", "Users", "Key", item("userId", "u1"));
        ObjectNode deepCheck = (ObjectNode) deep.get("ConditionCheck");
        deepCheck.put("ConditionExpression", "#d = :deep");
        deepCheck.set("ExpressionAttributeNames", mapper.createObjectNode().put("#d", "data"));
        deepCheck.set("ExpressionAttributeValues", mapper.createObjectNode().set(":deep", nestedMaps(33)));
        ObjectNode broken = transactMember("ConditionCheck", "Users", "Key", item("userId", "u2"));
        ((ObjectNode) broken.get("ConditionCheck")).put("ConditionExpression", "attribute_exists(");

        AwsException deepEx = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", transactWriteOf(deep, broken), "eu-west-1"));
        assertEquals("Nesting Levels have exceeded supported limits: "
                + "Attributes in the item have nested levels beyond supported limit", deepEx.getMessage());

        AwsException syntaxEx = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", transactWriteOf(broken, deep), "eu-west-1"));
        assertTrue(syntaxEx.getMessage().startsWith("Invalid ConditionExpression: Syntax error"),
                syntaxEx.getMessage());
    }

    @Test
    void updateItemRejectsAnOutOfRangeAddOperandBeforeTheTableLookup() {
        ObjectNode request = updateUserRequest();
        request.put("TableName", "Missing");
        request.put("UpdateExpression", "ADD n :a");
        request.set("ExpressionAttributeValues", mapper.createObjectNode().set(":a", attributeValue("N", "1e126")));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("1 validation error detected: Number overflow. "
                + "Attempting to store a number with magnitude larger than supported range", ex.getMessage());
    }

    @Test
    void updateItemRejectsATooSmallExpressionAttributeValue() {
        createUsersTable("eu-west-1");
        ObjectNode request = updateUserRequest();
        request.put("UpdateExpression", "SET x = :a");
        request.set("ExpressionAttributeValues", mapper.createObjectNode().set(":a", attributeValue("N", "1e-131")));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("1 validation error detected: Number underflow. "
                + "Attempting to store a number with magnitude smaller than supported range", ex.getMessage());
    }

    @Test
    void updateItemRejectsAnAttributeUpdatesValueWithTooManyDigits() {
        createUsersTable("eu-west-1");
        ObjectNode request = updateUserRequest();
        ObjectNode update = mapper.createObjectNode();
        update.put("Action", "ADD");
        update.set("Value", attributeValue("N", "123456789012345678901234567890123456789"));
        request.set("AttributeUpdates", mapper.createObjectNode().set("n", update));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("1 validation error detected: Attempting to store more than 38 significant digits in a Number",
                ex.getMessage());
    }

    @Test
    void queryRejectsAnOutOfRangeExpressionAttributeValueWithoutTheEnvelope() {
        createUsersTable("eu-west-1");
        ObjectNode request = mapper.createObjectNode();
        request.put("TableName", "Users");
        request.put("KeyConditionExpression", "userId = :p");
        request.put("FilterExpression", "n = :a");
        ObjectNode values = singleValue(":p");
        values.set(":a", attributeValue("N", "1e126"));
        request.set("ExpressionAttributeValues", values);

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("Query", request, "eu-west-1"));
        assertEquals("Number overflow. Attempting to store a number with magnitude larger than supported range",
                ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            abc                                          | NOT_NUMERIC
            ''                                           | NOT_NUMERIC
            1e                                           | NOT_NUMERIC
            1e9223372036854775808                        | NOT_NUMERIC
            1e-9223372036854775809                       | NOT_NUMERIC
            1e126                                        | OVERFLOW
            0.1e127                                      | OVERFLOW
            0e126                                        | OVERFLOW
            1e2147483647                                 | OVERFLOW
            1.5e9223372036854775807                      | OVERFLOW
            1e-131                                       | UNDERFLOW
            0.000e-128                                   | UNDERFLOW
            1e-9223372036854775808                       | UNDERFLOW
            1234567890123456789012345678901234567890     | DIGITS
            1234567890123456789012345678901234567890e200 | DIGITS
            9.9999999999999999999999999999999999999e125  | NONE
            0.000e126                                    | NONE
            1e-130                                       | NONE
            1e+000000000000000000000000000005            | NONE
            """)
    void putItemReadsANumberExponentAsALongBeforeTheTableLookup(String number, String problem) {
        ObjectNode request = mapper.createObjectNode();
        request.put("TableName", "Missing");
        request.set("Item", item("userId", "u1").set("n", attributeValue("N", number)));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("PutItem", request, "eu-west-1"));
        String expected = numberProblem(problem, number);
        if (expected == null) {
            assertEquals("ResourceNotFoundException", ex.getErrorCode());
        } else {
            assertEquals("1 validation error detected: " + expected, ex.getMessage());
        }
    }

    private static String numberProblem(String problem, String number) {
        return switch (problem) {
            case "NOT_NUMERIC" -> DynamoDbNumberUtils.PARAMETER_NOT_NUMERIC + ": " + number;
            case "OVERFLOW" -> DynamoDbNumberUtils.NUMBER_OVERFLOW;
            case "UNDERFLOW" -> DynamoDbNumberUtils.NUMBER_UNDERFLOW;
            case "DIGITS" -> DynamoDbNumberUtils.TOO_MANY_DIGITS;
            default -> null;
        };
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            PutItem            | true  | OVERFLOW  | {"TableName":"Missing","Item":{"userId":{"S":"u1"},"n":{"NS":["1","%s"]}}}
            PutItem            | true  | OVERFLOW  | {"TableName":"Users","Item":{"userId":{"S":"u1"}},"Expected":{"n":{"ComparisonOperator":"EQ","AttributeValueList":[{"N":"%s"}]}}}
            PutItem            | true  | OVERFLOW  | {"TableName":"Missing","Item":{"userId":{"S":"u1"}},"ConditionExpression":"n = :v","ExpressionAttributeValues":{":v":{"M":{"x":{"L":[{"N":"%s"}]}}}}}
            UpdateItem         | true  | OVERFLOW  | {"TableName":"Missing","Key":{"userId":{"N":"%s"}},"UpdateExpression":"SET a = :a","ExpressionAttributeValues":{":a":{"S":"x"}}}
            UpdateItem         | true  | OVERFLOW  | {"TableName":"Missing","Key":{"userId":{"S":"u1"}},"AttributeUpdates":{"n":{"Action":"PUT","Value":{"N":"%s"}}}}
            DeleteItem         | true  | OVERFLOW  | {"TableName":"Users","Key":{"userId":{"S":"u1"}},"Expected":{"n":{"Value":{"N":"%s"}}}}
            GetItem            | false | OVERFLOW  | {"TableName":"Missing","Key":{"userId":{"N":"%s"}},"ProjectionExpression":"a","AttributesToGet":["a"]}
            BatchGetItem       | false | OVERFLOW  | {"RequestItems":{"Missing":{"Keys":[{"userId":{"N":"%s"}}]}}}
            Query              | false | OVERFLOW  | {"TableName":"Missing","KeyConditionExpression":"userId = :p","ExpressionAttributeValues":{":p":{"S":"u1"}},"ExclusiveStartKey":{"userId":{"S":"u1"},"n":{"N":"%s"}}}
            Query              | false | OVERFLOW  | {"TableName":"Missing","KeyConditions":{"userId":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"u1"}]}},"QueryFilter":{"n":{"ComparisonOperator":"EQ","AttributeValueList":[{"N":"%s"}]}}}
            Scan               | false | OVERFLOW  | {"TableName":"Missing","ScanFilter":{"n":{"ComparisonOperator":"EQ","AttributeValueList":[{"N":"%s"}]}}}
            TransactWriteItems | false | OVERFLOW  | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"userId":{"S":"u1"},"n":{"N":"%s"}},"ConditionExpression":"a = = b"}}]}
            TransactWriteItems | false | OVERFLOW  | {"TransactItems":[{"Update":{"TableName":"Missing","Key":{"userId":{"S":"u1"}},"UpdateExpression":"SET n = :v","ExpressionAttributeValues":{":v":{"N":"%s"}}}}]}
            TransactGetItems   | false | OVERFLOW  | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"userId":{"N":"%s"}}}}]}
            BatchWriteItem     | false | UNDERFLOW | {"RequestItems":{"Missing":[{"DeleteRequest":{"Key":{"userId":{"N":"%s"}}}}]}}
            """)
    void everyNumberInARequestIsReadBeforeTheOtherChecks(String operation, boolean enveloped, String problem,
            String template) throws Exception {
        createUsersTable("eu-west-1");
        String number = "1e2147483647";
        JsonNode request = mapper.readTree(template.formatted(number));

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle(operation, request, "eu-west-1"));
        assertEquals((enveloped ? "1 validation error detected: " : "") + numberProblem(problem, number),
                ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            GetItem            | {"TableName":"Missing","Key":{"userId":{"S":"u1"}},"Item":{"n":{"N":"abc"}}}
            PutItem            | {"TableName":"Missing","Item":{"userId":{"S":"u1"}},"Key":{"userId":{"N":"abc"}}}
            UpdateItem         | {"TableName":"Missing","Key":{"userId":{"S":"u1"}},"UpdateExpression":"SET a = :a","ExpressionAttributeValues":{":a":{"S":"x"}},"Item":{"n":{"N":"abc"}}}
            DeleteItem         | {"TableName":"Missing","Key":{"userId":{"S":"u1"}},"ExclusiveStartKey":{"userId":{"N":"abc"}}}
            Query              | {"TableName":"Missing","KeyConditionExpression":"userId = :p","ExpressionAttributeValues":{":p":{"S":"u1"}},"Key":{"userId":{"N":"abc"}}}
            Scan               | {"TableName":"Missing","KeyConditions":{"userId":{"ComparisonOperator":"EQ","AttributeValueList":[{"N":"abc"}]}}}
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"userId":{"S":"u1"}},"Key":{"userId":{"N":"abc"}}}}]}
            TransactWriteItems | {"TransactItems":[{"Delete":{"TableName":"Missing","Key":{"userId":{"S":"u1"}},"ExpressionAttributeValues":{":v":{"N":"abc"}}}}]}
            TransactGetItems   | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"userId":{"S":"u1"}},"Item":{"n":{"N":"abc"}}}}]}
            """)
    void aNumberThatTheOperationDoesNotReadIsIgnored(String operation, String request) throws Exception {
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle(operation, mapper.readTree(request), "eu-west-1"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode(), ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            PutItem    | {"TableName":"Missing","Item":{"userId":{"S":"u1"}},"ConditionExpression":"n = :v","ExpressionAttributeValues":{":v":{"N":"abc"}},"Expected":{"n":{"Exists":false}}} | Can not use both expression and non-expression parameters
            PutItem    | {"TableName":"Users","Item":{"userId":{"S":"u1"}},"Expected":{"n":{"Value":{"N":"abc"},"Exists":false}}} | Value cannot be used when Exists is false for Attribute: n
            UpdateItem | {"TableName":"Missing","Key":{"userId":{"S":"u1"}},"UpdateExpression":"SET a = :a","ExpressionAttributeValues":{":a":{"S":"x"}},"AttributeUpdates":{"n":{"Action":"PUT","Value":{"N":"abc"}}}} | Can not use both expression and non-expression parameters
            UpdateItem | {"TableName":"Missing","Key":{"userId":{"S":"u1"}},"ExpressionAttributeValues":{":a":{"S":"x"}},"AttributeUpdates":{"n":{"Action":"PUT","Value":{"N":"abc"}}}} | ExpressionAttributeValues can only be specified when using expressions
            """)
    void numbersInValuesAndLegacyConditionsAreReadAfterTheMemberChecks(String operation, String request,
            String message) throws Exception {
        createUsersTable("eu-west-1");
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle(operation, mapper.readTree(request), "eu-west-1"));
        assertTrue(ex.getMessage().contains(message), ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            GetItem        | {"TableName":"Missing","Key":{"userId":{"N":"abc"}},"ReturnConsumedCapacity":"BAD"}
            BatchWriteItem | {"RequestItems":{"Missing":[{"PutRequest":{"Item":{"userId":{"N":"abc"}}}}]},"ReturnConsumedCapacity":"BAD"}
            """)
    void returnConsumedCapacityIsCheckedBeforeTheNumbers(String operation, String request) throws Exception {
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle(operation, mapper.readTree(request), "eu-west-1"));
        assertTrue(ex.getMessage().startsWith("1 validation error detected: Value 'BAD' at 'returnConsumedCapacity'"),
                ex.getMessage());
    }

    @Test
    void batchGetItemRefusesRepeatedKeysBeforeItReadsTheirNumbers() throws Exception {
        JsonNode request = mapper.readTree(
                "{\"RequestItems\":{\"Missing\":{\"Keys\":[{\"userId\":{\"N\":\"abc\"}},{\"userId\":{\"N\":\"abc\"}}]}}}");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("BatchGetItem", request, "eu-west-1"));
        assertEquals("Provided list of item keys contains duplicates", ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            PutItem            | true  | {"TableName":"Missing","Item":{"userId":{"S":"u1"},"s":{"SS":["b","a","b"]}},"Expected":{"a":{"Exists":false}},"ConditionExpression":"attribute_not_exists(a)"}
            PutItem            | true  | {"TableName":"Missing","Item":{"userId":{"S":"u1"}},"ExpressionAttributeValues":{":v":{"SS":["b","a","b"]}}}
            UpdateItem         | true  | {"TableName":"Missing","Key":{"userId":{"SS":["b","a","b"]}},"UpdateExpression":"SET a = :a","ExpressionAttributeValues":{":a":{"S":"x"}}}
            UpdateItem         | true  | {"TableName":"Missing","Key":{"userId":{"S":"u1"}},"AttributeUpdates":{"s":{"Action":"ADD","Value":{"SS":["b","a","b"]}}}}
            DeleteItem         | true  | {"TableName":"Missing","Key":{"userId":{"SS":["b","a","b"]}}}
            GetItem            | false | {"TableName":"Missing","Key":{"userId":{"S":"u1"},"s":{"SS":["b","a","b"]}}}
            BatchGetItem       | false | {"RequestItems":{"Missing":{"Keys":[{"userId":{"SS":["b","a","b"]}}]}}}
            Query              | false | {"TableName":"Missing","KeyConditionExpression":"userId = :p","ExpressionAttributeValues":{":p":{"SS":["b","a","b"]}}}
            Scan               | false | {"TableName":"Missing","ScanFilter":{"s":{"ComparisonOperator":"EQ","AttributeValueList":[{"SS":["b","a","b"]}]}}}
            TransactWriteItems | false | {"TransactItems":[{"Delete":{"TableName":"Missing","Key":{"userId":{"SS":["b","a","b"]}}}}]}
            TransactGetItems   | false | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"userId":{"SS":["b","a","b"]}}}}]}
            """)
    void aRepeatedSetMemberIsRefusedWithTheNumbers(String operation, boolean enveloped, String request)
            throws Exception {
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle(operation, mapper.readTree(request), "eu-west-1"));
        assertEquals((enveloped ? "1 validation error detected: " : "")
                + "One or more parameter values were invalid: Input collection [\"a\", \"b\", \"b\"] contains duplicates.",
                ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            [{"NULL":false},{"N":"abc"}]           | One or more parameter values were invalid: Null attribute value types must have the value of true
            [{"N":"abc"},{"SS":[]}]                | The parameter cannot be converted to a numeric value: abc
            [{"SS":[]},{"N":"abc"}]                | One or more parameter values were invalid: An string set  may not be empty
            [{"NS":[]}]                            | One or more parameter values were invalid: An number set  may not be empty
            [{"BS":[]}]                            | One or more parameter values were invalid: Binary sets should not be empty
            [{"NS":["1","1","abc"]}]               | The parameter cannot be converted to a numeric value: abc
            [{"NS":["1e2","100"]}]                 | One or more parameter values were invalid: Input collection contains duplicates.
            [{"BS":["/w==","AA==","AA=="]}]        | One or more parameter values were invalid: Input collection ["AA==","/w==","AA=="]of type BS contains duplicates.
            [{"SS":["c","b","c","a"]},{"N":"abc"}] | One or more parameter values were invalid: Input collection ["b", "c", "c", "a"] contains duplicates.
            """)
    void putItemReadsTheValuesInOrder(String values, String problem) throws Exception {
        ObjectNode request = mapper.createObjectNode();
        request.put("TableName", "Missing");
        request.set("Item", item("userId", "u1").set("m", mapper.createObjectNode().set("L", mapper.readTree(values))));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("PutItem", request, "eu-west-1"));
        assertEquals("1 validation error detected: " + problem, ex.getMessage());
    }

    @Test
    void aRepeatedStringIsQuotedAsRustsDebugFormatDoes() {
        String member = "a\"\\\t\r\n\0\u0001\u007f \u00a0\u00e9\u0301\u09be\u0903\u200b\ue000\uD83D\uDE00";
        ObjectNode set = mapper.createObjectNode();
        set.putArray("SS").add(member).add(member);
        ObjectNode request = mapper.createObjectNode();
        request.put("TableName", "Missing");
        request.set("Item", item("userId", "u1").set("s", set));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("PutItem", request, "eu-west-1"));
        String quoted = "\"a\\\"\\\\\\t\\r\\n\\0\\u{1}\\u{7f} \\u{a0}\u00e9\\u{301}\\u{9be}\u0903\\u{200b}\\u{e000}\uD83D\uDE00\"";
        assertEquals("1 validation error detected: One or more parameter values were invalid: Input collection ["
                + quoted + ", " + quoted + "] contains duplicates.", ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"Missing":[{"PutRequest":{"Item":{"userId":{"S":"u1"},"s":{"SS":["b","a","b"]}}}}]}  | One or more parameter values were invalid: Input collection [b, a, b] contains duplicates.
            {"Missing":[{"PutRequest":{"Item":{"userId":{"S":"u1"},"s":{"NS":["1","1.0","abc"]}}}}]} | Input collection contains duplicates
            {"Missing":[{"DeleteRequest":{"Key":{"userId":{"NULL":false}}}}]}                     | One or more parameter values were invalid: Null attribute value types must have the value of true
            """)
    void batchWriteItemReadsTheValuesInItsOlderWording(String requestItems, String message) throws Exception {
        ObjectNode request = mapper.createObjectNode();
        request.set("RequestItems", mapper.readTree(requestItems));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("BatchWriteItem", request, "eu-west-1"));
        assertEquals(message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            PutItem          | {"TableName":"Missing","Item":{"userId":{"S":"u1"},"n":{"NULL":"TRUE"}}}                          |
            PutItem          | {"TableName":"Missing","Item":{"userId":{"S":"u1"},"n":{"NULL":"False"}}}                         | 1 validation error detected: One or more parameter values were invalid: Null attribute value types must have the value of true
            BatchWriteItem   | {"RequestItems":{"Missing":[{"PutRequest":{"Item":{"userId":{"S":"u1"},"n":{"NULL":"True"}}}}]}} |
            BatchWriteItem   | {"RequestItems":{"Missing":[{"PutRequest":{"Item":{"userId":{"S":"u1"},"n":{"NULL":"FALSE"}}}}]}} | One or more parameter values were invalid: Null attribute value types must have the value of true
            ExecuteStatement | {"Statement":"SELECT * FROM Absent WHERE userId = ?","Parameters":[{"L":[{"NULL":"TRUE"}]}]}     |
            """)
    void aNullFlagWrittenAsAStringIsReadInAnyCase(String operation, String request, String message) throws Exception {
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle(operation, mapper.readTree(request), "eu-west-1"));
        if (message == null) {
            assertEquals("ResourceNotFoundException", ex.getErrorCode(), ex.getMessage());
        } else {
            assertEquals(message, ex.getMessage());
        }
    }

    @Test
    void aNullFlagWrittenAsAStringIsStoredAndComparedAsTrue() throws Exception {
        createUsersTable("eu-west-1");
        handler.handle("PutItem", mapper.readTree("""
                {"TableName":"Users","Item":{"userId":{"S":"u1"},"n":{"NULL":"TRUE"},"l":{"L":[{"NULL":"True"}]}}}
                """), "eu-west-1");
        handler.handle("UpdateItem", mapper.readTree("""
                {"TableName":"Users","Key":{"userId":{"S":"u1"}},"UpdateExpression":"SET m = :m",
                 "ConditionExpression":"n = :v AND contains(l, :v)",
                 "ExpressionAttributeValues":{":m":{"M":{"x":{"NULL":"tRuE"}}},":v":{"NULL":true}}}
                """), "eu-west-1");

        Response response = handler.handle("GetItem", mapper.readTree("""
                {"TableName":"Users","Key":{"userId":{"S":"u1"}}}
                """), "eu-west-1");
        JsonNode item = mapper.convertValue(response.getEntity(), JsonNode.class).get("Item");
        assertEquals(mapper.readTree("""
                {"userId":{"S":"u1"},"n":{"NULL":true},"l":{"L":[{"NULL":true}]},"m":{"M":{"x":{"NULL":true}}}}
                """), item);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            [{"userId":{"N":"abc"}},{"userId":{"NULL":true}}]                    | The supplied Item contains a null AttributeValue
            [{"userId":{"NULL":true}},{"userId":{"NULL":true}}]                  | The supplied Item contains a null AttributeValue
            [{"userId":{"S":"a"}},{"userId":{"S":"a"}},{"userId":{"NULL":true}}] | Provided list of item keys contains duplicates
            [{"userId":{"L":[{"NULL":false}]}}]                                  | One or more parameter values were invalid: Null attribute value types must have the value of true
            """)
    void batchGetItemRefusesANullKeyValueWhileItComparesTheKeys(String keys, String message) throws Exception {
        ObjectNode request = mapper.createObjectNode();
        request.set("RequestItems", mapper.createObjectNode().set("Missing",
                mapper.createObjectNode().set("Keys", mapper.readTree(keys))));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("BatchGetItem", request, "eu-west-1"));
        assertEquals(message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Tbl","Item":{}}},{"Update":{"TableName":"bad!name","Key":{},"UpdateExpression":"SET a = :a"}}]} | 1 validation error detected: Value 'bad!name' at 'transactItems.2.member.update.tableName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+
            TransactWriteItems | {"TransactItems":[{"ConditionCheck":{"TableName":"a!","Key":{},"ConditionExpression":"x"}}],"ReturnConsumedCapacity":"BOGUS","ReturnItemCollectionMetrics":"BOGUS2"} | 4 validation errors detected: Value 'a!' at 'transactItems.1.member.conditionCheck.tableName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+; Value 'a!' at 'transactItems.1.member.conditionCheck.tableName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]; Value 'BOGUS2' at 'returnItemCollectionMetrics' failed to satisfy constraint: Member must satisfy enum value set: [SIZE, NONE]
            TransactWriteItems | {"TransactItems":[],"ClientRequestToken":"0123456789012345678901234567890123456"} | 2 validation errors detected: Value at 'ClientRequestToken' failed to satisfy constraint: Member must have length less than or equal to 36; Value at 'TransactItems' failed to satisfy constraint: Member must have length greater than or equal to 1
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"bad!name","Item":{}}},{"Delete":{"TableName":"","Key":{}}}],"ReturnConsumedCapacity":"BOGUS"} | 1 validation error detected: Value at 'TransactItems.1.member.Delete.TableName' failed to satisfy constraint: Member must have length greater than or equal to 1
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":""}}],"ClientRequestToken":"0123456789012345678901234567890123456","ReturnConsumedCapacity":"BOGUS"} | 4 validation errors detected: Value null at 'transactItems.1.member.put.item' failed to satisfy constraint: Member must not be null; Value '' at 'transactItems.1.member.put.tableName' failed to satisfy constraint: Member must have length greater than or equal to 1; Value '0123456789012345678901234567890123456' at 'clientRequestToken' failed to satisfy constraint: Member must have length less than or equal to 36; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            TransactWriteItems | {"TransactItems":[{"Update":{}},{"Put":{"TableName":"bad!name","Item":{}}}]} | 3 validation errors detected: Value null at 'transactItems.1.member.update.updateExpression' failed to satisfy constraint: Member must not be null; Value null at 'transactItems.1.member.update.key' failed to satisfy constraint: Member must not be null; Value null at 'transactItems.1.member.update.tableName' failed to satisfy constraint: Member must not be null
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"bad!name","Item":{}}},{"Foo":{}}],"ReturnConsumedCapacity":"BOGUS"} | 2 validation errors detected: Value '' at 'transactItems' failed to satisfy constraint: TransactWriteRequest should contain Delete or Put or Update or ConditionCheck; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Tbl"}},{"Put":null}]} | 1 validation error detected: Value null at 'transactItems.1.member.put.item' failed to satisfy constraint: Member must not be null
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Tbl","Item":{}},"Delete":{"TableName":"bad!name","Key":{}}}],"ReturnItemCollectionMetrics":"BOGUS2"} | 1 validation error detected: Value 'BOGUS2' at 'returnItemCollectionMetrics' failed to satisfy constraint: Member must satisfy enum value set: [SIZE, NONE]
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Tbl","Item":{}},"Delete":{"TableName":"bad!name","Key":{}}}]} | TransactItems can only contain one of Check, Put, Update or Delete
            TransactGetItems   | {"TransactItems":[{"Get":{"TableName":"Tbl","Key":{}}},{"Get":{"TableName":"bad!name","Key":{}}}]} | 1 validation error detected: Value 'bad!name' at 'transactItems.2.member.get.tableName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+
            TransactGetItems   | {"TransactItems":[{"Get":{"TableName":""}},{"Put":{}}],"ReturnConsumedCapacity":"BOGUS"} | 4 validation errors detected: Value null at 'transactItems.1.member.get.key' failed to satisfy constraint: Member must not be null; Value '' at 'transactItems.1.member.get.tableName' failed to satisfy constraint: Member must have length greater than or equal to 1; Value null at 'transactItems.2.member.get' failed to satisfy constraint: Member must not be null; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            TransactWriteItems | {"TransactItems":null,"ClientRequestToken":"0123456789012345678901234567890123456","ReturnConsumedCapacity":"BOGUS","ReturnItemCollectionMetrics":"BOGUS2"} | 4 validation errors detected: Value null at 'transactItems' failed to satisfy constraint: Member must not be null; Value '0123456789012345678901234567890123456' at 'clientRequestToken' failed to satisfy constraint: Member must have length less than or equal to 36; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]; Value 'BOGUS2' at 'returnItemCollectionMetrics' failed to satisfy constraint: Member must satisfy enum value set: [SIZE, NONE]
            TransactGetItems   | {"ReturnConsumedCapacity":"BOGUS"} | 2 validation errors detected: Value null at 'transactItems' failed to satisfy constraint: Member must not be null; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            BatchGetItem       | {"RequestItems":{"bad!name":{"ProjectionExpression":"pk","Foo":1,"AttributesToGet":null,"ConsistentRead":true,"Keys":[{"pk":{"S":"q\\"\\u001f"}}]}},"ReturnConsumedCapacity":"BOGUS"} | 2 validation errors detected: Value '{"bad!name":{"ConsistentRead":true,"Keys":[{"pk":{"S":"q\\"\\u001f"}}],"ProjectionExpression":"pk"}}' at 'requestItems' failed to satisfy constraint: Map keys must satisfy constraint: [Member must have length less than or equal to 255, Member must have length greater than or equal to 3, Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+]; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            BatchGetItem       | {"RequestItems":{"Missing":{"AttributesToGet":[],"Keys":[]}},"ReturnConsumedCapacity":"BOGUS"} | 2 validation errors detected: Value at 'RequestItems.Missing.member.AttributesToGet' failed to satisfy constraint: Member must have length greater than or equal to 1; Value at 'RequestItems.Missing.member.Keys' failed to satisfy constraint: Member must have length greater than or equal to 1
            BatchGetItem       | {"RequestItems":{"":{"Keys":[]}}} | 2 validation errors detected: Value at 'RequestItems.' failed to satisfy constraint: Member must have length greater than or equal to 1; Value at 'RequestItems..member.Keys' failed to satisfy constraint: Member must have length greater than or equal to 1
            BatchGetItem       | {"RequestItems":{"arn:aws:dynamodb:us-east-1:123456789012:table/abc":{"Keys":[{"pk":{"S":"a"}}]}}} | 1 validation error detected: Value '{"arn:aws:dynamodb:us-east-1:123456789012:table/abc":{"Keys":[{"pk":{"S":"a"}}]}}' at 'requestItems' failed to satisfy constraint: Map keys must satisfy constraint: [Valid resource name or resource arn must be given. Valid resource arn format is 'arn:<awsPartition>:<vendor>:<region>:<subscriber>:resourceType/resourceName', where Resource name must have length less than or equal to 255, Resource name must have length greater than or equal to 3, Resource name must satisfy regular expression pattern: [a-zA-Z0-9_.-]+]
            BatchGetItem       | {"RequestItems":{"a!b":{"Keys":[{"pk":{"S":"a"}}]},"arn:aws:dynamodb:eu-west-1:123456789012:table/a!b":{"Keys":[{"pk":{"S":"a"}}]}}} | 1 validation error detected: Value '{"a!b":{"Keys":[{"pk":{"S":"a"}}]},"arn:aws:dynamodb:eu-west-1:123456789012:table/a!b":{"Keys":[{"pk":{"S":"a"}}]}}' at 'requestItems' failed to satisfy constraint: Map keys must satisfy constraint: [Member must have length less than or equal to 255, Member must have length greater than or equal to 3, Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+]
            BatchWriteItem     | {"RequestItems":{"bad!name":[{"PutRequest":{"Item":{"pk":{"S":"x"}},"Foo":1},"DeleteRequest":{"Key":{"pk":{"S":"y"}}}},{}]},"ReturnConsumedCapacity":"BOGUS","ReturnItemCollectionMetrics":""} | 2 validation errors detected: Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]; Value '' at 'returnItemCollectionMetrics' failed to satisfy constraint: Member must satisfy enum value set: [SIZE, NONE]
            BatchWriteItem     | {"RequestItems":{"Missing":[]},"ReturnConsumedCapacity":"BOGUS"} | 2 validation errors detected: Value '{Missing=[]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            BatchWriteItem     | {"RequestItems":{},"ReturnItemCollectionMetrics":"BOGUS2"} | The requestItems parameter is required for BatchWriteItem
            TransactWriteItems | {"TransactItems":[{"Delete":{"TableName":"Tbl","Key":{},"ReturnValuesOnConditionCheckFailure":"BOGUS"}},{"Put":{"TableName":"Tbl"}}]} | 2 validation errors detected: Value 'BOGUS' at 'transactItems.1.member.delete.returnValuesOnConditionCheckFailure' failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, NONE]; Value null at 'transactItems.2.member.put.item' failed to satisfy constraint: Member must not be null
            """)
    void aTransactionOrBatchReportsItsMemberErrorsTogether(String operation, String request, String message)
            throws Exception {
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle(operation, mapper.readTree(request), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            BatchGetItem       | {"RequestItems":{"tbl1":{}}} | 1 validation error detected: Value null at 'requestItems.tbl1.member.keys' failed to satisfy constraint: Member must not be null
            BatchGetItem       | {"RequestItems":{"ab":{"Keys":null}},"ReturnConsumedCapacity":"BAD"} | 2 validation errors detected: Value null at 'requestItems.ab.member.keys' failed to satisfy constraint: Member must not be null; Value 'BAD' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            BatchGetItem       | {"RequestItems":{"tbl1":{"AttributesToGet":[],"Keys":[]},"tbl2":{}}} | 3 validation errors detected: Value '[]' at 'requestItems.tbl1.member.keys' failed to satisfy constraint: Member must have length greater than or equal to 1; Value '[]' at 'requestItems.tbl1.member.attributesToGet' failed to satisfy constraint: Member must have length greater than or equal to 1; Value null at 'requestItems.tbl2.member.keys' failed to satisfy constraint: Member must not be null
            BatchGetItem       | {"RequestItems":{"tbl1":{},"zeta":{},"alpha":{},"xyz":{}}} | 4 validation errors detected: Value null at 'requestItems.zeta.member.keys' failed to satisfy constraint: Member must not be null; Value null at 'requestItems.xyz.member.keys' failed to satisfy constraint: Member must not be null; Value null at 'requestItems.tbl1.member.keys' failed to satisfy constraint: Member must not be null; Value null at 'requestItems.alpha.member.keys' failed to satisfy constraint: Member must not be null
            BatchGetItem       | {"RequestItems":{"tbl1":null}} | The list of keys in RequestItems for BatchGetItem is required: tbl1 has empty list
            BatchGetItem       | {"RequestItems":{"tbl1":{"Keys":[null]}}} | The list of keys in RequestItems for BatchGetItem may not contain null or empty values: tbl1 has one or more empty keys
            BatchGetItem       | {"RequestItems":{"tbl1":null},"ReturnConsumedCapacity":"BAD"} | 1 validation error detected: Value 'BAD' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            BatchGetItem       | {"RequestItems":{"xyz":null,"alpha":null,"zeta":null,"tbl1":null}} | The list of keys in RequestItems for BatchGetItem is required: xyz has empty list
            BatchWriteItem     | {"RequestItems":{"tbl1":[{"PutRequest":{}},{"PutRequest":{"Item":{"pk":{"S":"x"}}}},{"DeleteRequest":{}}]}} | 2 validation errors detected: Value null at 'requestItems.tbl1.member.1.member.putRequest.item' failed to satisfy constraint: Member must not be null; Value null at 'requestItems.tbl1.member.3.member.deleteRequest.key' failed to satisfy constraint: Member must not be null
            BatchWriteItem     | {"RequestItems":{"ab":[{"PutRequest":{"Item":null}}]}} | 1 validation error detected: Value null at 'requestItems.ab.member.1.member.putRequest.item' failed to satisfy constraint: Member must not be null
            BatchWriteItem     | {"RequestItems":{"tbl1":[{"PutRequest":{}}]},"ReturnConsumedCapacity":"BAD","ReturnItemCollectionMetrics":"BAD"} | 3 validation errors detected: Value null at 'requestItems.tbl1.member.1.member.putRequest.item' failed to satisfy constraint: Member must not be null; Value 'BAD' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]; Value 'BAD' at 'returnItemCollectionMetrics' failed to satisfy constraint: Member must satisfy enum value set: [SIZE, NONE]
            BatchWriteItem     | {"RequestItems":{"users":[{"PutRequest":{}}],"mid":[{"PutRequest":{}}],"zeta":[{"PutRequest":{}}],"tbl1":[{"PutRequest":{}}]}} | 4 validation errors detected: Value null at 'requestItems.zeta.member.1.member.putRequest.item' failed to satisfy constraint: Member must not be null; Value null at 'requestItems.mid.member.1.member.putRequest.item' failed to satisfy constraint: Member must not be null; Value null at 'requestItems.tbl1.member.1.member.putRequest.item' failed to satisfy constraint: Member must not be null; Value null at 'requestItems.users.member.1.member.putRequest.item' failed to satisfy constraint: Member must not be null
            BatchWriteItem     | {"RequestItems":{"tbl1":null}} | The batch write request list for a table cannot be null or empty: tbl1
            BatchWriteItem     | {"RequestItems":{"tbl1":[null,{}]}} | The batch write request list for a table cannot be null or empty
            BatchWriteItem     | {"RequestItems":{"tbl1":[{},null]}} | Supplied AttributeValue has more than one datatypes set, must contain exactly one of the supported datatypes
            BatchWriteItem     | {"RequestItems":{"tbl1":[{"PutRequest":null}]}} | Supplied AttributeValue has more than one datatypes set, must contain exactly one of the supported datatypes
            BatchWriteItem     | {"RequestItems":{"tbl1":[{"PutRequest":{"Item":{"pk":{"S":"x"}}},"DeleteRequest":{"Key":{"pk":{"S":"x"}}}}]}} | Supplied AttributeValue has more than one datatypes set, must contain exactly one of the supported datatypes
            BatchWriteItem     | {"RequestItems":{"tbl1":[{"PutRequest":null,"DeleteRequest":null}]}} | Supplied AttributeValue has more than one datatypes set, must contain exactly one of the supported datatypes
            BatchWriteItem     | {"RequestItems":{"tbl1":[{"PutRequest":{},"DeleteRequest":null}]}} | 1 validation error detected: Value null at 'requestItems.tbl1.member.1.member.putRequest.item' failed to satisfy constraint: Member must not be null
            BatchWriteItem     | {"RequestItems":{"tbl1":null},"ReturnConsumedCapacity":"BAD"} | 1 validation error detected: Value 'BAD' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            BatchWriteItem     | {"RequestItems":{"tbl2":[{}],"tbl1":null}} | The batch write request list for a table cannot be null or empty: tbl1
            BatchGetItem       | {"RequestItems":null} | The requestItems parameter is required for BatchGetItem
            BatchWriteItem     | {} | The requestItems parameter is required for BatchWriteItem
            """)
    void aBatchRefusesNullMembersBeforeTheTableLookup(String operation, String request, String message)
            throws Exception {
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle(operation, mapper.readTree(request), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":{"N":"1.50"}}}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=null, n=1.50, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":{"B":"YWJj"}}}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=null, n=null, b=java.nio.HeapByteBuffer[pos=0 lim=3 cap=3], iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":{"SS":["b","a"]}}}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=null, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=[b, a], nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":{"BS":["YQ==","Yg=="]}}}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=null, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=[java.nio.HeapByteBuffer[pos=0 lim=1 cap=1], java.nio.HeapByteBuffer[pos=0 lim=1 cap=1]], iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":{"M":{"x":{"S":"y"},"a":{"N":"1"}}}}}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=null, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m={x=AttributeValue(s=y, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null), a=AttributeValue(s=null, n=1, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":{"L":[{"S":"y"},{"N":"1"}]}}}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=null, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=[AttributeValue(s=y, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null), AttributeValue(s=null, n=1, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)], nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":{"NULL":true}}}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=null, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=true, bOOL=null)}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":{"BOOL":false}}}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=null, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=false)}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":{"S":"x"},"zeta":{"S":"z"},"alpha":{"S":"a"},"mid":{"S":"m"}}}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={zeta=AttributeValue(s=z, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null), mid=AttributeValue(s=m, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null), pk=AttributeValue(s=x, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null), alpha=AttributeValue(s=a, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{"DeleteRequest":{"Key":{"pk":{"S":"x"}}}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=null, deleteRequest=DeleteRequest(key={pk=AttributeValue(s=x, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null))]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":{"S":"x"}},"Foo":1},"Bar":2}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=x, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[]},"ReturnConsumedCapacity":"BAD","ReturnItemCollectionMetrics":"BAD"} | 3 validation errors detected: Value '{tbl1=[]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]; Value 'BAD' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]; Value 'BAD' at 'returnItemCollectionMetrics' failed to satisfy constraint: Member must satisfy enum value set: [SIZE, NONE]
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{}}]},"ReturnConsumedCapacity":"BAD"} | 3 validation errors detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item=null, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]; Value null at 'requestItems.tbl2.member.1.member.putRequest.item' failed to satisfy constraint: Member must not be null; Value 'BAD' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            {"RequestItems":{"ab":[{"PutRequest":{"Item":{"pk":{"S":"x"}}}}],"tbl2":[{"DeleteRequest":{"Key":{"pk":{"S":"x"}}}}]}} | 1 validation error detected: Value '{ab=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=x, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)], tbl2=[WriteRequest(putRequest=null, deleteRequest=DeleteRequest(key={pk=AttributeValue(s=x, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null))]}' at 'requestItems' failed to satisfy constraint: Map keys must satisfy constraint: [Member must have length less than or equal to 255, Member must have length greater than or equal to 3, Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+]
            {"RequestItems":{}} | The requestItems parameter is required for BatchWriteItem
            {"RequestItems":{},"ReturnConsumedCapacity":"BAD"} | The requestItems parameter is required for BatchWriteItem
            {"RequestItems":{"":[{"PutRequest":{"Item":{"pk":{"S":"x"}}}}]},"ReturnConsumedCapacity":"BAD"} | 2 validation errors detected: Value '{=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=x, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map keys must satisfy constraint: [Member must have length less than or equal to 1024, Member must have length greater than or equal to 1]; Value 'BAD' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            {"RequestItems":{"":[{"PutRequest":{"Item":{"pk":{"S":"x"}}}}],"tbl2":[]}} | 2 validation errors detected: Value '{=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=x, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)], tbl2=[]}' at 'requestItems' failed to satisfy constraint: Map keys must satisfy constraint: [Member must have length less than or equal to 1024, Member must have length greater than or equal to 1]; Value '{=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=x, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)], tbl2=[]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"":[{"PutRequest":{}}]}} | 2 validation errors detected: Value '{=[WriteRequest(putRequest=PutRequest(item=null, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map keys must satisfy constraint: [Member must have length less than or equal to 1024, Member must have length greater than or equal to 1]; Value null at 'requestItems..member.1.member.putRequest.item' failed to satisfy constraint: Member must not be null
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":null}}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={pk=null}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[null]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[null]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=null, deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{}}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":{"S":"x"}},"WorkloadProfileName":"w"}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=x, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=w), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":{"M":{}}}}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=null, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m={}, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":{"N":"1e2"}}}}]}} | 1 validation error detected: Value '{tbl1=[], tbl2=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=null, n=1e2, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"tbl1":null,"tbl2":[]}} | 1 validation error detected: Value '{tbl1=null, tbl2=[]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have length less than or equal to 25, Member must have length greater than or equal to 1]
            {"RequestItems":{"ab":[{}]}} | 1 validation error detected: Value '{ab=[WriteRequest(putRequest=null, deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map keys must satisfy constraint: [Member must have length less than or equal to 255, Member must have length greater than or equal to 3, Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+]
            {"RequestItems":{"ab":null}} | 1 validation error detected: Value '{ab=null}' at 'requestItems' failed to satisfy constraint: Map keys must satisfy constraint: [Member must have length less than or equal to 255, Member must have length greater than or equal to 3, Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+]
            {"RequestItems":{"ab":[{"PutRequest":{"Item":{"pk":{"S":"x"}}}}]},"ReturnConsumedCapacity":"BAD"} | 1 validation error detected: Value 'BAD' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            """)
    void aBatchWriteListsItsRequestItemsFaultsWithAJavaEcho(String request, String message) throws Exception {
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("BatchWriteItem", mapper.readTree(request), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(message, ex.getMessage());
    }

    @Test
    void aBatchWriteOfTooManyTablesListsThemInTheOrderOfAJavaHashMap() throws Exception {
        StringBuilder request = new StringBuilder("{\"RequestItems\":{");
        for (int i = 0; i <= 25; i++) {
            request.append(i > 0 ? "," : "").append(String.format("\"t%02dx\"", i))
                    .append(":[{\"PutRequest\":{\"Item\":{\"pk\":{\"S\":\"x\"}}}}]");
        }
        request.append("}}");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("BatchWriteItem", mapper.readTree(request.toString()), "eu-west-1"));

        String message = ex.getMessage();
        assertTrue(message.startsWith("1 validation error detected: Value '{t18x=[WriteRequest("), message);
        assertTrue(message.endsWith("' at 'requestItems' failed to satisfy constraint: "
                + "Member must have length less than or equal to 25"), message);
        List<String> names = new ArrayList<>();
        Matcher matcher = Pattern.compile("(?:\\{|, )(t\\d\\dx)=\\[WriteRequest\\(").matcher(message);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        assertEquals(List.of("t18x", "t08x", "t16x", "t06x", "t21x", "t11x", "t03x", "t25x", "t15x", "t01x", "t23x",
                "t13x", "t07x", "t19x", "t05x", "t17x", "t09x", "t10x", "t00x", "t22x", "t20x", "t14x", "t04x", "t12x",
                "t02x", "t24x"), names);
    }

    private static final String JAVA_ECHO_PUT = "WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=x, n=null, "
            + "b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, "
            + "dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)";

    @Test
    void aBatchWriteListsAnOverlongTableNameBeforeTheNameRules() throws Exception {
        String name = "a".repeat(1025);
        String put = "[{\"PutRequest\":{\"Item\":{\"pk\":{\"S\":\"x\"}}}}]";

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("BatchWriteItem",
                mapper.readTree("{\"RequestItems\":{\"" + name + "\":" + put + ",\"ab\":" + put + "}}"), "eu-west-1"));

        assertEquals("1 validation error detected: Value '{ab=[" + JAVA_ECHO_PUT + "], " + name + "=[" + JAVA_ECHO_PUT
                + "]}' at 'requestItems' failed to satisfy constraint: Map keys must satisfy constraint: [Member must have "
                + "length less than or equal to 1024, Member must have length greater than or equal to 1]", ex.getMessage());
    }

    @Test
    void aBatchWriteListsALongListBeforeTheNameRules() throws Exception {
        String puts = String.join(",", Collections.nCopies(26, "{\"PutRequest\":{\"Item\":{\"pk\":{\"S\":\"x\"}}}}"));

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("BatchWriteItem",
                mapper.readTree("{\"RequestItems\":{\"ab\":[" + puts + "]}}"), "eu-west-1"));

        assertEquals("1 validation error detected: Value '{ab=[" + String.join(", ", Collections.nCopies(26, JAVA_ECHO_PUT))
                + "]}' at 'requestItems' failed to satisfy constraint: Map value must satisfy constraint: [Member must have "
                + "length less than or equal to 25, Member must have length greater than or equal to 1]", ex.getMessage());
    }

    @Test
    void aBatchWriteEchoesAContainerWhereTextBelongsWithoutFailing() throws Exception {
        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("BatchWriteItem", mapper.readTree("""
                {"RequestItems":{"tbl1":[],"tbl2":[{"PutRequest":{"Item":{"pk":{"S":"x","INT":{"a":1}}},
                 "WorkloadProfileName":["w"]}}]}}
                """), "eu-west-1"));

        assertEquals("ValidationException", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("item={pk=AttributeValue(s=x, n=null, b=null, iNT=, "), ex.getMessage());
        assertTrue(ex.getMessage().contains("workloadProfileName=), deleteRequest=null)]}"), ex.getMessage());
    }

    @Test
    void aBatchWriteRequestReadsANullSiblingAsAbsent() throws Exception {
        createUsersTable("eu-west-1");
        service.putItem("Users", item("userId", "u1"), "eu-west-1");

        handler.handle("BatchWriteItem", mapper.readTree("""
                {"RequestItems":{"Users":[{"PutRequest":null,"DeleteRequest":{"Key":{"userId":{"S":"u1"}}}},
                 {"PutRequest":{"Item":{"userId":{"S":"u2"}}},"DeleteRequest":null}]},
                 "ReturnConsumedCapacity":"TOTAL"}
                """), "eu-west-1");

        assertNull(service.getItem("Users", item("userId", "u1"), "eu-west-1"));
        assertNotNull(service.getItem("Users", item("userId", "u2"), "eu-west-1"));
    }

    @Test
    void aBatchWriteWithoutAnItemIsRefusedOnAnExistingTable() throws Exception {
        createUsersTable("eu-west-1");

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("BatchWriteItem",
                mapper.readTree("{\"RequestItems\":{\"Users\":[{\"PutRequest\":{}}]}}"), "eu-west-1"));

        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("1 validation error detected: Value null at 'requestItems.Users.member.1.member.putRequest.item' "
                + "failed to satisfy constraint: Member must not be null", ex.getMessage());
    }

    @Test
    void aBatchGetWithoutKeysIsRefusedOnAnExistingTable() throws Exception {
        createUsersTable("eu-west-1");

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("BatchGetItem",
                mapper.readTree("{\"RequestItems\":{\"Users\":{}}}"), "eu-west-1"));

        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("1 validation error detected: Value null at 'requestItems.Users.member.keys' failed to satisfy "
                + "constraint: Member must not be null", ex.getMessage());
    }

    @Test
    void aBatchGetThatSkippedTheShapeCheckFindsNoTablesInAnArray() throws Exception {
        JsonNode request = mapper.readTree("{\"RequestItems\":[{}]}");

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("BatchGetItem", request, "eu-west-1"));
        assertEquals("1 validation error detected: Value at 'RequestItems' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1", ex.getMessage());
    }

    @Test
    void aBatchWriteWithAnArrayAsRequestItemsIsMissingItsTables() throws Exception {
        JsonNode request = mapper.readTree("{\"RequestItems\":[{}]}");

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("BatchWriteItem", request, "eu-west-1"));
        assertEquals("The requestItems parameter is required for BatchWriteItem", ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"ExclusiveStartTableName":"ab"}             | 1 validation error detected: Value 'ab' at 'exclusiveStartTableName' failed to satisfy constraint: Member must have length greater than or equal to 3
            {"ExclusiveStartTableName":"😀😀"}           | 2 validation errors detected: Value '😀😀' at 'exclusiveStartTableName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value '😀😀' at 'exclusiveStartTableName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+
            {"ExclusiveStartTableName":""}               | 2 validation errors detected: Value '' at 'exclusiveStartTableName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value '' at 'exclusiveStartTableName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+
            {"ExclusiveStartTableName":"arn:aws:dynamodb:eu-west-2:123456789012:table/abc"} | 1 validation error detected: Value 'arn:aws:dynamodb:eu-west-2:123456789012:table/abc' at 'exclusiveStartTableName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+
            {"ExclusiveStartTableName":"ab","Limit":0}   | 2 validation errors detected: Value '0' at 'limit' failed to satisfy constraint: Member must have value greater than or equal to 1; Value 'ab' at 'exclusiveStartTableName' failed to satisfy constraint: Member must have length greater than or equal to 3
            {"ExclusiveStartTableName":"a!","Limit":101} | 3 validation errors detected: Value '101' at 'limit' failed to satisfy constraint: Member must have value less than or equal to 100; Value 'a!' at 'exclusiveStartTableName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value 'a!' at 'exclusiveStartTableName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+
            """)
    void listTablesChecksItsStartNameBesideItsLimit(String request, String message) throws Exception {
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("ListTables", mapper.readTree(request), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            GetItem      | {"TableName":"Users","Key":{"userId":{"S":"a"}},"ProjectionExpression":""} | Invalid ProjectionExpression: The expression can not be empty;
            Query        | {"TableName":"Users","KeyConditionExpression":"userId = :u","ExpressionAttributeValues":{":u":{"S":"a"}},"FilterExpression":""} | Invalid FilterExpression: The expression can not be empty;
            Query        | {"TableName":"Users","KeyConditionExpression":"userId = :u","ExpressionAttributeValues":{":u":{"S":"a"}},"ProjectionExpression":""} | Invalid ProjectionExpression: The expression can not be empty;
            Scan         | {"TableName":"Users","FilterExpression":""} | Invalid FilterExpression: The expression can not be empty;
            Scan         | {"TableName":"Users","ProjectionExpression":""} | Invalid ProjectionExpression: The expression can not be empty;
            BatchGetItem | {"RequestItems":{"Users":{"Keys":[{"userId":{"S":"a"}}],"ProjectionExpression":""}}} | Invalid ProjectionExpression: The expression can not be empty;
            BatchGetItem | {"RequestItems":{"Users":{"Keys":[{"userId":{"S":"a"}},{"userId":{"S":"a"}}],"ProjectionExpression":""}}} | Invalid ProjectionExpression: The expression can not be empty;
            """)
    void aReadRefusesAnEmptyFilterOrProjectionExpression(String operation, String request, String message)
            throws Exception {
        createUsersTable("eu-west-1");
        service.putItem("Users", item("userId", "a"), "eu-west-1");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle(operation, mapper.readTree(request), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            Query | {"TableName":"Users","KeyConditionExpression":"userId = :u","ExpressionAttributeValues":{":u":{"S":"a"}},"FilterExpression":"a = :missing","ProjectionExpression":""} | Invalid FilterExpression:
            Query | {"TableName":"Users","KeyConditionExpression":"userId = :missing","ProjectionExpression":""} | Invalid KeyConditionExpression:
            Scan  | {"TableName":"Users","FilterExpression":"a = :missing","ProjectionExpression":""} | Invalid FilterExpression:
            """)
    void anEmptyProjectionIsReportedAfterTheOtherExpressions(String operation, String request, String prefix)
            throws Exception {
        createUsersTable("eu-west-1");

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle(operation, mapper.readTree(request), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertTrue(ex.getMessage().startsWith(prefix), ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"ExclusiveStartTableName\":\"Aaa\"}", "{\"ExclusiveStartTableName\":null}"})
    void listTablesAcceptsAStartNameNoTableHasAndANullOne(String request) throws Exception {
        createUsersTable("eu-west-1");

        Response response = handler.handle("ListTables", mapper.readTree(request), "eu-west-1");
        assertTrue(response.getEntity().toString().contains("Users"), response.getEntity().toString());
    }

    /**
     * A caller that asks for no page size still gets the page AWS gives it, at most 100 names with the
     * last one as the start of the page after, because the absence of that member is what tells a
     * client the listing is over.
     */
    @Test
    void listTablesWithoutALimitAnswersWithAPageOf100NamesAndTheStartAfterIt() throws Exception {
        for (int suffix = 1; suffix <= 101; suffix++) {
            service.createTable(String.format("Table%03d", suffix),
                    List.of(new KeySchemaElement("pk", "HASH")),
                    List.of(new AttributeDefinition("pk", "S")),
                    5L, 5L, "eu-west-1");
        }

        JsonNode first = mapper.readTree(
                handler.handle("ListTables", mapper.readTree("{}"), "eu-west-1").getEntity().toString());
        assertEquals(100, first.path("TableNames").size(), "AWS sends at most 100 names on a page");
        assertEquals("Table100", first.path("LastEvaluatedTableName").asString());

        JsonNode second = mapper.readTree(handler.handle("ListTables",
                mapper.readTree("{\"ExclusiveStartTableName\":\"Table100\"}"), "eu-west-1")
                .getEntity().toString());
        assertEquals(1, second.path("TableNames").size());
        assertEquals("Table101", second.path("TableNames").get(0).asString());
        assertFalse(second.has("LastEvaluatedTableName"), "the page that ends the list says so");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            PutItem    | {"TableName":"Missing","Item":{},"ReturnValues":"ALL_NEW"} | 1 validation error detected: ReturnValues can only be ALL_OLD or NONE
            DeleteItem | {"TableName":"Missing","Key":{},"ReturnValues":"BOGUS"} | 1 validation error detected: Failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, UPDATED_OLD, ALL_NEW, UPDATED_NEW, NONE]
            DeleteItem | {"TableName":"bad!name","Key":{},"ReturnValuesOnConditionCheckFailure":"BOGUS","ReturnItemCollectionMetrics":"BOGUS","ReturnValues":"UPDATED_NEW","ReturnConsumedCapacity":"BOGUS"} | 5 validation errors detected: Value 'bad!name' at 'tableName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]; ReturnValues can only be ALL_OLD or NONE; Value 'BOGUS' at 'returnItemCollectionMetrics' failed to satisfy constraint: Member must satisfy enum value set: [SIZE, NONE]; Value 'BOGUS' at 'returnValuesOnConditionCheckFailure' failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, NONE]
            PutItem    | {"TableName":"a!","Item":{},"ReturnValuesOnConditionCheckFailure":"ALL_NEW"} | 2 validation errors detected: Value 'a!' at 'tableName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value 'ALL_NEW' at 'returnValuesOnConditionCheckFailure' failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, NONE]
            """)
    void aPutOrDeleteReportsItsTableNameAndEnumErrorsTogether(String operation, String request, String message)
            throws Exception {
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle(operation, mapper.readTree(request), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            DeleteItem | {"TableName":"Missing","Key":{"pk":{"S":"a"},"d":"DEEP"},"ConditionExpression":"attribute_exists(pk)","Expected":{"a":{"Exists":false}}} | 1 validation error detected: Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit
            PutItem    | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"ConditionExpression":"","ExpressionAttributeValues":{},"Expected":{"a":{"Exists":false}}} | 1 validation error detected: Can not use both expression and non-expression parameters in the same request: Non-expression parameters: {Expected} Expression parameters: {ConditionExpression}
            DeleteItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"ConditionExpression":"attribute_exists(pk)","ConditionalOperator":"AND"} | 1 validation error detected: Can not use both expression and non-expression parameters in the same request: Non-expression parameters: {ConditionalOperator} Expression parameters: {ConditionExpression}
            PutItem    | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"ConditionExpression":"a = = b","ExpressionAttributeNames":{},"ExpressionAttributeValues":{}} | 1 validation error detected: ExpressionAttributeNames must not be empty
            DeleteItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"ExpressionAttributeNames":{"#a":"a"},"ExpressionAttributeValues":{}} | 1 validation error detected: ExpressionAttributeValues must not be empty
            PutItem    | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"ConditionExpression":"attribute_exists(pk)","ExpressionAttributeNames":{},"ExpressionAttributeValues":{":w":"DEEP"}} | 1 validation error detected: ExpressionAttributeNames must not be empty
            PutItem    | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"ExpressionAttributeNames":{"#a":"a"},"ExpressionAttributeValues":{":v":{"N":"x"}}} | 1 validation error detected: The parameter cannot be converted to a numeric value: x
            DeleteItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"ExpressionAttributeValues":{":v":{"S":"x"}},"ExpressionAttributeNames":{"#a":"a"}} | 1 validation error detected: ExpressionAttributeNames can only be specified when using expressions
            PutItem    | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"ConditionExpression":"","ExpressionAttributeValues":{":v":{"S":"x"}}} | 1 validation error detected: Invalid ConditionExpression: The expression can not be empty;
            DeleteItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"ConditionExpression":"a = :v"} | 1 validation error detected: Invalid ConditionExpression: An expression attribute value used in expression is not defined; attribute value: :v
            PutItem    | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"ConditionExpression":"a BETWEEN :b AND :a","ExpressionAttributeValues":{":a":{"N":"1"},":b":{"N":"5"}}} | 1 validation error detected: Invalid ConditionExpression: The BETWEEN operator requires upper bound to be greater than or equal to lower bound; lower bound operand: AttributeValue: {N:5}, upper bound operand: AttributeValue: {N:1}
            DeleteItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"ConditionExpression":"a < :v","ExpressionAttributeValues":{":v":{"BOOL":true}}} | 1 validation error detected: Invalid ConditionExpression: Incorrect operand type for operator or function; operator or function: <, operand type: BOOL
            """)
    void aPutOrDeleteChecksItsConditionMembersInOrderInsideTheEnvelope(String operation, String request,
            String message) throws Exception {
        JsonNode body = mapper.readTree(request.replace("\"DEEP\"", mapper.writeValueAsString(nestedMaps(40))));

        assertEquals(message, expectValidationException(operation, body).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            DeleteItem | 0  | {"TableName":"Tbl","ReturnValues":"BOGUS","ConditionalOperator":"XOR","ReturnValuesOnConditionCheckFailure":"BOGUS","ReturnConsumedCapacity":"BOGUS","ReturnItemCollectionMetrics":"BOGUS"} | 6 validation errors detected: Value 'BOGUS' at 'returnValues' failed to satisfy constraint: Member must satisfy enum value set: [ALL_NEW, UPDATED_OLD, ALL_OLD, NONE, UPDATED_NEW]; Value 'XOR' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [OR, AND]; Value 'BOGUS' at 'returnValuesOnConditionCheckFailure' failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, NONE]; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]; Value 'BOGUS' at 'returnItemCollectionMetrics' failed to satisfy constraint: Member must satisfy enum value set: [SIZE, NONE]; Value null at 'key' failed to satisfy constraint: Member must not be null
            PutItem    | 0  | {"TableName":"","ReturnValues":"BOGUS"} | 3 validation errors detected: Value 'BOGUS' at 'returnValues' failed to satisfy constraint: Member must satisfy enum value set: [ALL_NEW, UPDATED_OLD, ALL_OLD, NONE, UPDATED_NEW]; Value null at 'item' failed to satisfy constraint: Member must not be null; Value '' at 'tableName' failed to satisfy constraint: Member must have length greater than or equal to 1
            PutItem    | 0  | {"TableName":"bad!name","Item":null,"ReturnValues":"ALL_NEW"} | 1 validation error detected: Value null at 'item' failed to satisfy constraint: Member must not be null
            PutItem    | 63 | {"TableName":"a!","Item":{"pk":{"S":"a"}},"Expected":{"d":{"Value":"DEEP"}},"ReturnValues":"ALL_NEW"} | 2 validation errors detected: Value 'a!' at 'tableName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value 'a!' at 'tableName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+
            DeleteItem | 63 | {"TableName":"Missing","Key":{"pk":"DEEP"},"ReturnValues":"UPDATED_NEW"} | ReturnValues can only be ALL_OLD or NONE
            PutItem    | 63 | {"TableName":"Missing","Item":{"d":"DEEP"},"ExpressionAttributeValues":{":v":{"S":"x"}}} | ExpressionAttributeValues can only be specified when using expressions: ConditionExpression is null
            DeleteItem | 63 | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"Expected":{"d":{"Value":"DEEP"}},"ExpressionAttributeNames":{"#d":"d"},"ExpressionAttributeValues":{":v":{"S":"x"}}} | ExpressionAttributeNames can only be specified when using expressions
            PutItem    | 63 | {"TableName":"Missing","Item":{"n":{"N":"x"}},"Expected":{"d":{"Value":"DEEP"}}} | The parameter cannot be converted to a numeric value: x
            DeleteItem | 63 | {"TableName":"Missing","Key":{"pk":{"S":"a"},"m":{"M":{"":{"S":"x"}}}},"ConditionExpression":"d = :deep","ExpressionAttributeValues":{":deep":"DEEP"}} | Empty attribute name
            PutItem    | 63 | {"TableName":"Missing","Item":{"d":"DEEP"}} | Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit
            DeleteItem | 63 | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"ConditionExpression":"d = :deep","ExpressionAttributeValues":{":deep":"DEEP"}} | ExpressionAttributeValues contains invalid value: Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit for key :deep
            DeleteItem | 63 | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"Expected":{"d":{"Value":"DEEP"}},"ConditionalOperator":"AND"} | Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit
            DeleteItem | 62 | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"Expected":{"d":{"Value":"DEEP"}},"ReturnValues":"BOGUS"} | 1 validation error detected: Value 'BOGUS' at 'returnValues' failed to satisfy constraint: Member must satisfy enum value set: [ALL_NEW, UPDATED_OLD, ALL_OLD, NONE, UPDATED_NEW]
            DeleteItem | 62 | {"TableName":"Missing","Key":{"pk":"DEEP"},"ReturnValues":"BOGUS"} | 1 validation error detected: Failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, UPDATED_OLD, ALL_NEW, UPDATED_NEW, NONE]
            PutItem    | 0  | {"TableName":"Missing","Item":{"pk":{"S":"a"},"d":{"L":[{"S":"x","Foo":"y"}]}},"ReturnValues":"BOGUS"} | 1 validation error detected: Value 'BOGUS' at 'returnValues' failed to satisfy constraint: Member must satisfy enum value set: [ALL_NEW, UPDATED_OLD, ALL_OLD, NONE, UPDATED_NEW]
            DeleteItem | 0  | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"Expected":{"d":{"ComparisonOperator":"IN","AttributeValueList":[{"S":"x","Foo":"y"}]}},"ReturnValues":"BOGUS"} | 1 validation error detected: Value 'BOGUS' at 'returnValues' failed to satisfy constraint: Member must satisfy enum value set: [ALL_NEW, UPDATED_OLD, ALL_OLD, NONE, UPDATED_NEW]
            DeleteItem | 63 | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"Expected":{"d":{"Value":{"S":"x"},"Foo":"DEEP"}},"ReturnValues":"BOGUS"} | 1 validation error detected: Failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, UPDATED_OLD, ALL_NEW, UPDATED_NEW, NONE]
            PutItem    | 63 | {"TableName":"Missing","Item":{"pk":"DEEP","n":{"N":"x"}}} | The parameter cannot be converted to a numeric value: x
            DeleteItem | 63 | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"ConditionExpression":"#d = :a OR #d = :b","ExpressionAttributeNames":{"#d":"d"},"ExpressionAttributeValues":{":a":"DEEP",":b":"DEEP"}} | ExpressionAttributeValues contains invalid value: Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit for key :b
            UpdateItem | 0  | {"TableName":"","AttributeUpdates":{"b":{"Action":"BOGUS2"},"a":{"Action":"BOGUS"}},"Expected":{"k":{"ComparisonOperator":"BOGUS2"},"i":{"ComparisonOperator":"BOGUS"}},"ReturnValues":"BOGUS","ConditionalOperator":"XOR","ReturnValuesOnConditionCheckFailure":"BOGUS","ReturnConsumedCapacity":"BOGUS","ReturnItemCollectionMetrics":"BOGUS"} | 10 validation errors detected: Value 'BOGUS' at 'expected.i.member.comparisonOperator' failed to satisfy constraint: Member must satisfy enum value set: [IN, NULL, BETWEEN, LT, NOT_CONTAINS, EQ, GT, NOT_NULL, NE, LE, BEGINS_WITH, GE, CONTAINS]; Value 'BOGUS2' at 'expected.k.member.comparisonOperator' failed to satisfy constraint: Member must satisfy enum value set: [IN, NULL, BETWEEN, LT, NOT_CONTAINS, EQ, GT, NOT_NULL, NE, LE, BEGINS_WITH, GE, CONTAINS]; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]; Value '' at 'tableName' failed to satisfy constraint: Member must have length greater than or equal to 1; Value 'BOGUS' at 'returnValues' failed to satisfy constraint: Member must satisfy enum value set: [ALL_NEW, UPDATED_OLD, ALL_OLD, NONE, UPDATED_NEW]; Value 'XOR' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [OR, AND]; Value 'BOGUS' at 'returnValuesOnConditionCheckFailure' failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, NONE]; Value 'BOGUS' at 'attributeUpdates.a.member.action' failed to satisfy constraint: Member must satisfy enum value set: [ADD, DELETE, PUT]; Value 'BOGUS2' at 'attributeUpdates.b.member.action' failed to satisfy constraint: Member must satisfy enum value set: [ADD, DELETE, PUT]; Value 'BOGUS' at 'returnItemCollectionMetrics' failed to satisfy constraint: Member must satisfy enum value set: [SIZE, NONE]
            UpdateItem | 0  | {"AttributeUpdates":{"a":{"Action":"PUT","Value":{"S":"x"}}}} | 2 validation errors detected: Value null at 'tableName' failed to satisfy constraint: Member must not be null; Value null at 'key' failed to satisfy constraint: Member must not be null
            UpdateItem | 62 | {"TableName":"a!","Key":{"pk":{"S":"a"}},"AttributeUpdates":{"a":{"Action":"PUT","Value":"DEEP"}}} | 2 validation errors detected: Value 'a!' at 'tableName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value 'a!' at 'tableName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+
            UpdateItem | 63 | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"UpdateExpression":"SET a = :a","ConditionExpression":"a = = b","ExpressionAttributeValues":{":a":"DEEP"},"AttributeUpdates":{"b":{"Action":"PUT","Value":{"S":"1"}}},"Expected":{"b":{"Exists":false}},"ConditionalOperator":"AND"} | Can not use both expression and non-expression parameters in the same request: Non-expression parameters: {AttributeUpdates, Expected, ConditionalOperator} Expression parameters: {UpdateExpression, ConditionExpression}
            UpdateItem | 62 | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"AttributeUpdates":{"a":{"Action":"PUT","Value":"DEEP"}},"ExpressionAttributeValues":{":v":{"S":"v"}},"ExpressionAttributeNames":{"#n":"n"}} | ExpressionAttributeNames can only be specified when using expressions
            UpdateItem | 62 | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"AttributeUpdates":{"a":{"Action":"PUT","Value":"DEEP"}},"ExpressionAttributeValues":{":v":{"S":"v"}}} | ExpressionAttributeValues can only be specified when using expressions: UpdateExpression and ConditionExpression are null
            UpdateItem | 33 | {"TableName":"Missing","Key":{"pk":"DEEP","n":{"N":"x"}},"UpdateExpression":"SET a = :a","ExpressionAttributeValues":{":a":{"S":"x","Foo":"y"}}} | The parameter cannot be converted to a numeric value: x
            UpdateItem | 0  | {"TableName":"Missing","Key":{"pk":{"S":"a","Foo":"y"},"z":{"N":"x"},"m":{"M":{"":{"S":"x"}}}},"AttributeUpdates":{"a":{"Action":"PUT","Value":{"N":"y"}}}} | Empty attribute name
            UpdateItem | 0  | {"TableName":"Missing","Key":{"pk":{"S":"a","Foo":"y"},"n":{"N":"x"}},"AttributeUpdates":{"":{"Action":"PUT","Value":{"S":"x"}},"a":{"Action":"PUT","Value":{"S":"x"}}}} | The parameter cannot be converted to a numeric value: x
            UpdateItem | 0  | {"TableName":"Missing","Key":{"pk":{"S":"a","Foo":"y"}},"AttributeUpdates":{"z":{"Action":"PUT","Value":{"N":"x"}},"m":{"Action":"PUT","Value":{"M":{"":{"S":"x"}}}}}} | Empty attribute name
            UpdateItem | 33 | {"TableName":"Missing","Key":{"pk":{"S":"a","Foo":"y"}},"AttributeUpdates":{"m":{"Action":"PUT","Value":"DEEP"},"a":{"Action":"PUT","Value":{"N":"x"}}}} | Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit
            UpdateItem | 33 | {"TableName":"Missing","Key":{"pk":{"S":"a","Foo":"y"}},"UpdateExpression":"SET a = :q + :b + :x + :e + :k + :c","ExpressionAttributeValues":{":q":{"N":"x"},":b":{"S":"x"},":x":{"S":"x"},":e":{"S":"x"},":k":"DEEP",":c":{"S":"x"}}} | ExpressionAttributeValues contains invalid value: Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit for key :k
            UpdateItem | 62 | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"AttributeUpdates":{"a":{"Action":"PUT","Value":{"S":"x"}}},"Expected":{"e":{"Value":"DEEP"}}} | Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit
            PutItem    | 63 | {"Item":{"pk":{"S":"a"}},"Expected":{"d":{"Value":"DEEP"}}} | 1 validation error detected: Value null at 'tableName' failed to satisfy constraint: Member must not be null
            PutItem    | 63 | {"Item":{"pk":{"S":"a"}},"Expected":{"d":{"Value":"DEEP"}},"ReturnValues":"BOGUS"} | 2 validation errors detected: Value 'BOGUS' at 'returnValues' failed to satisfy constraint: Member must satisfy enum value set: [ALL_NEW, UPDATED_OLD, ALL_OLD, NONE, UPDATED_NEW]; Value null at 'tableName' failed to satisfy constraint: Member must not be null
            DeleteItem | 0  | {"TableName":null,"ConditionalOperator":"XOR"} | 3 validation errors detected: Value 'XOR' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [OR, AND]; Value null at 'key' failed to satisfy constraint: Member must not be null; Value null at 'tableName' failed to satisfy constraint: Member must not be null
            UpdateItem | 0  | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"AttributeUpdates":{"a":{"Action":"PUT","Value":{"S":"x","Foo":"y"}}},"ReturnValues":"BOGUS"} | 1 validation error detected: Value 'BOGUS' at 'returnValues' failed to satisfy constraint: Member must satisfy enum value set: [ALL_NEW, UPDATED_OLD, ALL_OLD, NONE, UPDATED_NEW]
            """)
    void theOlderValidatorChecksAnItemWriteTheNewerOneGivesUpOn(String operation, int levels,
            String request, String message) throws Exception {
        JsonNode body = mapper.readTree(request.replace("\"DEEP\"", mapper.writeValueAsString(nestedMaps(levels))));

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle(operation, body, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            GetItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"ProjectionExpression":"a","ExpressionAttributeNames":{"#a":"b"}} | Value provided in ExpressionAttributeNames unused in expressions: keys: {#a}
            GetItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"ProjectionExpression":"#ab","ExpressionAttributeNames":{"#ab":"b","#a":"c"}} | Value provided in ExpressionAttributeNames unused in expressions: keys: {#a}
            GetItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"ProjectionExpression":"#c","ExpressionAttributeNames":{"#a":"b"}} | Invalid ProjectionExpression: An expression attribute name used in the document path is not defined; attribute name: #c
            GetItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"ProjectionExpression":"a, a","ExpressionAttributeNames":{"#a":"b"}} | Invalid ProjectionExpression: Two document paths overlap with each other; must remove or rewrite one of these paths; path one: [a], path two: [a]
            GetItem | {"TableName":"Missing","Key":{"pk":{"N":"abc"}},"ProjectionExpression":"a","ExpressionAttributeNames":{"#a":"b"}} | The parameter cannot be converted to a numeric value: abc
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":{"S":"a"}}],"ProjectionExpression":"a","ExpressionAttributeNames":{"#a":"b"}}}} | Value provided in ExpressionAttributeNames unused in expressions: keys: {#a}
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":{"S":"a"}}],"ProjectionExpression":"#ab","ExpressionAttributeNames":{"#ab":"b","#a":"c"}}}} | Value provided in ExpressionAttributeNames unused in expressions: keys: {#a}
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":{"S":"a"}}],"ProjectionExpression":"#c","ExpressionAttributeNames":{"#a":"b"}}}} | Invalid ProjectionExpression: An expression attribute name used in the document path is not defined; attribute name: #c
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":{"S":"a"}}],"ProjectionExpression":"a, a","ExpressionAttributeNames":{"#a":"b"}}}} | Invalid ProjectionExpression: Two document paths overlap with each other; must remove or rewrite one of these paths; path one: [a], path two: [a]
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":{"N":"abc"}}],"ProjectionExpression":"a","ExpressionAttributeNames":{"#a":"b"}}}} | Value provided in ExpressionAttributeNames unused in expressions: keys: {#a}
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":{"S":"a"}},"ProjectionExpression":"a","ExpressionAttributeNames":{"#a":"b"}}}]} | Value provided in ExpressionAttributeNames unused in expressions: keys: {#a}
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":{"S":"a"}},"ProjectionExpression":"#ab","ExpressionAttributeNames":{"#ab":"b","#a":"c"}}}]} | Value provided in ExpressionAttributeNames unused in expressions: keys: {#a}
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":{"S":"a"}},"ProjectionExpression":"#c","ExpressionAttributeNames":{"#a":"b"}}}]} | Invalid ProjectionExpression: An expression attribute name used in the document path is not defined; attribute name: #c
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":{"S":"a"}},"ProjectionExpression":"a, a","ExpressionAttributeNames":{"#a":"b"}}}]} | Invalid ProjectionExpression: Two document paths overlap with each other; must remove or rewrite one of these paths; path one: [a], path two: [a]
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":{"N":"abc"}},"ProjectionExpression":"a","ExpressionAttributeNames":{"#a":"b"}}}]} | The parameter cannot be converted to a numeric value: abc
            """)
    void aReadRefusesAnExpressionAttributeNameItsProjectionDoesNotUse(String operation, String request,
            String message) throws Exception {
        assertEquals(message, expectValidationException(operation, mapper.readTree(request)).getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"#a\":\"b\"}", "{\"a\":\"b\"}", "{}"})
    void transactGetItemsIgnoresTheNamesOfAGetWithoutAProjection(String names) throws Exception {
        JsonNode request = mapper.readTree("""
                {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":{"S":"a"}},"ExpressionAttributeNames":%s}}]}
                """.formatted(names));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactGetItems", request, "eu-west-1"));

        assertEquals("ResourceNotFoundException", ex.getErrorCode(), ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            PutItem | {"TableName":"Missing","Item":{"n":{"L":[{"N":"x"},"DEEP"]}}} | 1 validation error detected: The parameter cannot be converted to a numeric value: x
            PutItem | {"TableName":"Missing","Item":{"n":{"L":["DEEP",{"N":"x"}]}}} | 1 validation error detected: Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit
            UpdateItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"UpdateExpression":"SET a = :v","ExpressionAttributeValues":{":v":{"L":[{"M":{"":{"S":"x"}}},"DEEP"]}}} | 1 validation error detected: Empty attribute name
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a","Foo":"y"},"n":{"M":{"b":{"N":"x"},"a":{"SS":[]}}}}} | One or more parameter values were invalid: An string set  may not be empty
            PutItem | {"TableName":"Missing","Item":{"a":{"N":"x"},"n":{"S":"x","N":"1"}}} | The parameter cannot be converted to a numeric value: x
            PutItem | {"TableName":"Missing","Item":{"n":{"L":[{"S":"x","N":"1"},{"N":"x"}]}}} | Supplied AttributeValue has more than one datatypes set, must contain exactly one of the supported datatypes
            DeleteItem | {"TableName":"Missing","Key":{"pk":{}},"ReturnValues":"UPDATED_NEW"} | ReturnValues can only be ALL_OLD or NONE
            GetItem | {"TableName":"Missing","Key":{"pk":{"M":{"x":{}}}}} | Supplied AttributeValue is empty, must contain exactly one of the supported datatypes
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"ConditionExpression":"a = :v","ExpressionAttributeValues":{":v":{"S":"x","N":"1"}}} | ExpressionAttributeValues contains invalid value: Supplied AttributeValue has more than one datatypes set, must contain exactly one of the supported datatypes for key :v
            Query | {"TableName":"Missing","KeyConditionExpression":"pk = :v","ExpressionAttributeValues":{":v":{}}} | ExpressionAttributeValues contains invalid value: Supplied AttributeValue is empty, must contain exactly one of the supported datatypes for key :v
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"n":{"L":[{}]}}}},{}]} | Invalid Request: TransactWriteRequest should contain Delete or Put or Update request
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":{"L":[{"N":"abc"},"DEEP"]}},"ProjectionExpression":"a = ="}}]} | The parameter cannot be converted to a numeric value: abc
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":{"S":"x","N":"1"}}}}]} | Supplied AttributeValue has more than one datatypes set, must contain exactly one of the supported datatypes
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":{"S":"x","N":"1"}},"ProjectionExpression":"a = ="}}]} | Invalid ProjectionExpression: Syntax error; token: "=", near: "a = ="
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":{"S":"x","N":"1"}}}},{"Get":{"TableName":"Missing","Key":{"pk":{"S":"a"}},"ProjectionExpression":"a = ="}}]} | Supplied AttributeValue has more than one datatypes set, must contain exactly one of the supported datatypes
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":{"N":"abc"}},"ProjectionExpression":"#a","ExpressionAttributeNames":{"#a":null}}}]} | ExpressionAttributeNames contains invalid value: Empty attribute name for key #a
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"pk":{"L":[{"N":"abc"},"DEEP"]}}}}]} | The parameter cannot be converted to a numeric value: abc
            TransactWriteItems | {"TransactItems":[{"Delete":{"TableName":"Missing","Key":{"pk":{"S":"x","N":"1"}},"ConditionExpression":"a = ="}}]} | Invalid ConditionExpression: Syntax error; token: "=", near: "= ="
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"pk":{"S":"a"}},"ConditionExpression":"a = :v","ExpressionAttributeNames":{"a":"b"},"ExpressionAttributeValues":{":v":{"N":"abc"}}}}]} | The parameter cannot be converted to a numeric value: abc
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"pk":{"N":"abc"}},"ConditionExpression":"a = :v","ExpressionAttributeValues":{":v":null}}}]} | ExpressionAttributeValues contains invalid value: The supplied Item contains a null AttributeValue for key :v
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"pk":{"S":"a"}},"ExpressionAttributeValues":{":v":null}}},{}]} | Invalid Request: TransactWriteRequest should contain Delete or Put or Update request
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"pk":{"N":"abc"}},"ConditionExpression":"a = ="}},{"Put":{"TableName":"Missing","Item":{"pk":{"S":"a"}},"ExpressionAttributeNames":{"#a":null}}}]} | Invalid ConditionExpression: Syntax error; token: "=", near: "= ="
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":{"S":"a"}},"ProjectionExpression":"#a","ExpressionAttributeNames":{"#a":null}}},{"Get":{"TableName":"a!","Key":{"pk":{"S":"a"}}}}]} | 2 validation errors detected: Value 'a!' at 'transactItems.2.member.get.tableName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value 'a!' at 'transactItems.2.member.get.tableName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"pk":{"S":"a"}},"ExpressionAttributeNames":{"#a":null}}},{"Put":{"TableName":"a!","Item":{"pk":{"S":"b"}}}}]} | 2 validation errors detected: Value 'a!' at 'transactItems.2.member.put.tableName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value 'a!' at 'transactItems.2.member.put.tableName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"pk":{"S":"a"}},"ExpressionAttributeValues":{":v":{"S":"x","N":"1"}}}},{"Put":{"TableName":"a!","Item":{"pk":{"S":"b"}}}}]} | 2 validation errors detected: Value 'a!' at 'transactItems.2.member.put.tableName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value 'a!' at 'transactItems.2.member.put.tableName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"b":{"N":"x"},"a":{"SS":[]},"c":{"S":"x","Foo":"y"}}]}}} | One or more parameter values were invalid: An string set  may not be empty
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":{"L":["DEEP",{"N":"abc"}]}}]}}} | Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":{"M":{"":{"S":"a"}}}}]}}} | Empty attribute name
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":{}}]}}} | Supplied AttributeValue is empty, must contain exactly one of the supported datatypes
            Query | {"TableName":"Missing","KeyConditionExpression":"pk = :v","ExpressionAttributeValues":{":v":{"S":"a"}},"ExclusiveStartKey":{"pk":{"M":{"b":{"N":"x"},"a":{"SS":[]}},"Foo":"y"}}} | The provided starting key is invalid: One or more parameter values were invalid: An string set  may not be empty
            Query | {"TableName":"Missing","KeyConditionExpression":"pk = :v","ExpressionAttributeValues":{":v":{"S":"a"}},"ExclusiveStartKey":{"pk":{"L":["DEEP",{"N":"abc"}]}}} | Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit
            Query | {"TableName":"Missing","KeyConditionExpression":"pk = :v","ExpressionAttributeValues":{":v":{"S":"a"}},"ExclusiveStartKey":{"pk":{}}} | The provided starting key is invalid: Supplied AttributeValue is empty, must contain exactly one of the supported datatypes
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[{"SS":[]}]}},"ExclusiveStartKey":{"pk":{"N":"abc"},"z":{"S":"x","Foo":"y"}}} | The parameter cannot be converted to a numeric value: abc
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"a"}]}},"QueryFilter":{"a":{"ComparisonOperator":"EQ","AttributeValueList":[{"SS":[]}]}},"ExclusiveStartKey":{"pk":{"N":"abc"},"z":{"S":"x","Foo":"y"}}} | One or more parameter values were invalid: An string set  may not be empty
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[{"SS":[]}]}},"ExclusiveStartKey":{"pk":{"N":"abc"}}} | One or more parameter values were invalid: An string set  may not be empty
            Query | {"TableName":"Missing","KeyConditionExpression":"pk = =","ExpressionAttributeValues":{":v":{"S":"a"}},"ExclusiveStartKey":{"pk":{"N":"abc"}}} | Invalid KeyConditionExpression: Syntax error; token: "=", near: "= ="
            Scan | {"TableName":"Missing","ExclusiveStartKey":{"":{"S":"a"},"z":{"S":"x","Foo":"y"}}} | The provided starting key is invalid: Empty attribute name
            Scan | {"TableName":"Missing","Segment":5,"TotalSegments":5,"ExclusiveStartKey":{"pk":{"N":"abc"},"z":{"S":"x","Foo":"y"}}} | The parameter cannot be converted to a numeric value: abc
            Scan | {"TableName":"Missing","Segment":5,"TotalSegments":5,"ExclusiveStartKey":{"pk":{"N":"abc"}}} | The Segment parameter is zero-based and must be less than parameter TotalSegments
            Scan | {"TableName":"Missing","ExclusiveStartKey":{"pk":{"NS":[]},"z":{"S":"x","Foo":"y"}}} | One or more parameter values were invalid: An number set  may not be empty
            Scan | {"TableName":"Missing","ExclusiveStartKey":{"pk":{"NULL":false},"z":{"S":"x","Foo":"y"}}} | The provided starting key is invalid: One or more parameter values were invalid: Null attribute value types must have the value of true
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[{"M":{"b":{"N":"x"},"a":{"SS":[]}},"Foo":"y"}]}}} | One or more parameter values were invalid: An string set  may not be empty
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":["DEEP"]}}} | Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[{"L":["DEEP",{"N":"abc"}]}]}}} | Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit
            Scan | {"TableName":"Missing","ScanFilter":{"a":{"ComparisonOperator":"EQ","AttributeValueList":[{"M":{"b":{"N":"x"},"a":{"SS":[]}},"Foo":"y"}]}}} | One or more parameter values were invalid: An string set  may not be empty
            Scan | {"TableName":"Missing","ScanFilter":{"a":{"ComparisonOperator":"EQ","AttributeValueList":["DEEP",{"S":"a"}]}}} | Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit
            Scan | {"TableName":"Missing","ScanFilter":{"a":{"ComparisonOperator":"IN","AttributeValueList":[{"M":{"":{"S":"a"}}}]}}} | Empty attribute name
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[{"N":"abc"},{"S":"x","Foo":"y"}]}},"QueryFilter":{"a":{"ComparisonOperator":"EQ","AttributeValueList":[{"SS":[]}]}}} | One or more parameter values were invalid: An string set  may not be empty
            """)
    void aValueIsReadFromStartToEndAndWithoutOneTypeByTheOlderValidator(String operation, String request,
            String message) throws Exception {
        JsonNode body = mapper.readTree(request.replace("\"DEEP\"", mapper.writeValueAsString(nestedMaps(33))));

        assertEquals(message, expectValidationException(operation, body).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"ComparisonOperator":"X","Exists":true,"Value":{"S":"x"}}}} | 1 validation error detected: One or more parameter values were invalid: Exists and ComparisonOperator cannot be used together for Attribute: a
            DeleteItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"Expected":{"a":{"ComparisonOperator":"X","Value":{"S":"x"},"AttributeValueList":[{"S":"x"}]}}} | 1 validation error detected: One or more parameter values were invalid: Value and AttributeValueList cannot be used together for Attribute: a
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"Exists":false,"AttributeValueList":[{"S":"x"}]}}} | 1 validation error detected: One or more parameter values were invalid: AttributeValueList can only be used with a ComparisonOperator for Attribute: a
            UpdateItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"Expected":{"a":{"ComparisonOperator":"X","Value":{"N":"abc"}}}} | 1 validation error detected: The parameter cannot be converted to a numeric value: abc
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"ComparisonOperator":"X","AttributeValueList":[{"S":"x"},{"S":"y"}]}}} | 1 validation error detected: Value 'X' at 'expected.a.member.comparisonOperator' failed to satisfy constraint: Member must satisfy enum value set: [IN, NULL, BETWEEN, LT, NOT_CONTAINS, EQ, GT, NOT_NULL, NE, LE, BEGINS_WITH, GE, CONTAINS]
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"x"},{"N":"1"}]}}} | 1 validation error detected: One or more parameter values were invalid: Invalid number of argument(s) for the EQ ComparisonOperator
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"ComparisonOperator":"IN","AttributeValueList":[{"SS":["a"]},{"S":"x"}]}}} | 1 validation error detected: One or more parameter values were invalid: ComparisonOperator IN is not valid for SS AttributeValue type
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"ComparisonOperator":"IN","AttributeValueList":[{"S":"x"},{"SS":["a"]}]}}} | 1 validation error detected: One or more parameter values were invalid: AttributeValues inside AttributeValueList must be of same type
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"ComparisonOperator":"BETWEEN","AttributeValueList":[{"BOOL":true},{"BOOL":false}]}}} | 1 validation error detected: One or more parameter values were invalid: ComparisonOperator BETWEEN is not valid for BOOL AttributeValue type
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"ComparisonOperator":"BETWEEN","AttributeValueList":[{"N":"10"},{"N":"9"}]}}} | 1 validation error detected: One or more parameter values were invalid: The BETWEEN condition was provided a range where the lower bound is greater than the upper bound
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"ComparisonOperator":"CONTAINS","AttributeValueList":[{"L":[]}]}}} | 1 validation error detected: One or more parameter values were invalid: ComparisonOperator CONTAINS is not valid for L AttributeValue type
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"ComparisonOperator":"BEGINS_WITH","AttributeValueList":[{"N":"1"}]}}} | 1 validation error detected: One or more parameter values were invalid: ComparisonOperator BEGINS_WITH is not valid for N AttributeValue type
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"Value":{"N":"abc"}},"b":{}}} | 1 validation error detected: One or more parameter values were invalid: Value must be provided when Exists is null for Attribute: b
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"Value":{"N":"abc"}},"b":{"Exists":true}}} | 1 validation error detected: One or more parameter values were invalid: Value must be provided when Exists is true for Attribute: b
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"Value":{"N":"abc"}},"b":{"Exists":false,"Value":{"S":"x"}}}} | 1 validation error detected: One or more parameter values were invalid: Value cannot be used when Exists is false for Attribute: b
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"Value":{"N":"abc"}},"b":{"ComparisonOperator":"EQ"}}} | 1 validation error detected: One or more parameter values were invalid: Value or AttributeValueList must be used with ComparisonOperator: EQ for Attribute: b
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"a":{"Value":{"N":"abc"}},"b":null}} | The parameter cannot be converted to a numeric value: abc
            UpdateItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"AttributeUpdates":{"a":{"Action":"X","Value":{"N":"abc"}}}} | 1 validation error detected: Value 'X' at 'attributeUpdates.a.member.action' failed to satisfy constraint: Member must satisfy enum value set: [ADD, DELETE, PUT]
            UpdateItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"AttributeUpdates":{"a":{"Action":"ADD","Value":{"S":"x"}}}} | 1 validation error detected: One or more parameter values were invalid: ADD action is not supported for the type S
            UpdateItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"AttributeUpdates":{"a":{"Action":"DELETE","Value":{"N":"1"}}}} | 1 validation error detected: One or more parameter values were invalid: DELETE action with value is not supported for the type N
            UpdateItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"AttributeUpdates":{"a":{}},"Expected":{"a":{"Exists":false}},"ConditionalOperator":"AND"} | 1 validation error detected: One or more parameter values were invalid: Only DELETE action is allowed when no attribute value is specified
            UpdateItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"Expected":{"a":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"x"},{"S":"y"}]}},"ConditionalOperator":"AND"} | 1 validation error detected: ConditionalOperator can only be used when Filter or Expected has two or more elements
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a","Foo":"y"}},"Expected":{"a":{"ComparisonOperator":"X","Value":{"N":"abc"}}}} | 1 validation error detected: Value 'X' at 'expected.a.member.comparisonOperator' failed to satisfy constraint: Member must satisfy enum value set: [IN, NULL, BETWEEN, LT, NOT_CONTAINS, EQ, GT, NOT_NULL, NE, LE, BEGINS_WITH, GE, CONTAINS]
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a","Foo":"y"}},"Expected":{"a":{"ComparisonOperator":"IN","AttributeValueList":[{"S":"x"},{"SS":["a"]}]}}} | One or more parameter values were invalid: ComparisonOperator IN is not valid for SS AttributeValue type
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a","Foo":"y"}},"Expected":{"a":{"ComparisonOperator":"BETWEEN","AttributeValueList":[{"N":"10"},{"N":"9"}]}}} | The BETWEEN condition was provided a range where the lower bound is greater than the upper bound
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a","Foo":"y"}},"Expected":{"a":{"Value":{"N":"abc"}},"b":{}}} | The parameter cannot be converted to a numeric value: abc
            UpdateItem | {"TableName":"Missing","Key":{"pk":{"S":"a","Foo":"y"}},"Expected":{"b":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"x"},{"S":"y"}]},"a":{"Value":{"N":"abc"}}}} | The parameter cannot be converted to a numeric value: abc
            UpdateItem | {"TableName":"Missing","Key":{"pk":{"S":"a","Foo":"y"}},"Expected":{"a":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"x"},{"S":"y"}]}},"AttributeUpdates":{"a":null}} | Supplied AttributeValueUpdate is empty, must contain one of the supported actions: a is null
            UpdateItem | {"TableName":"Missing","Key":{"pk":{"S":"a","Foo":"y"}},"AttributeUpdates":{"a":{"Action":"ADD","Value":{"S":"x"}},"b":{"Value":{"N":"abc"}}}} | One or more parameter values were invalid: ADD action is not supported for the type S
            DeleteItem | {"TableName":"Missing","Key":{"pk":{"S":"a","Foo":"y"}},"ConditionalOperator":"AND","Expected":{"a":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"x"},{"S":"y"}]}}} | One or more parameter values were invalid: Invalid number of argument(s) for the EQ ComparisonOperator
            DeleteItem | {"TableName":"Missing","Key":{"pk":{"S":"a","Foo":"y"}},"ConditionalOperator":"AND","Expected":{"a":{"Value":{"S":"x"}}}} | ConditionalOperator can only be used when Filter or Expected has two or more elements
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a","Foo":"y"}},"ConditionalOperator":"Y","Expected":{"a":{"ComparisonOperator":"X","Value":{"S":"x"}}}} | 2 validation errors detected: Value 'Y' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [OR, AND]; Value 'X' at 'expected.a.member.comparisonOperator' failed to satisfy constraint: Member must satisfy enum value set: [IN, NULL, BETWEEN, LT, NOT_CONTAINS, EQ, GT, NOT_NULL, NE, LE, BEGINS_WITH, GE, CONTAINS]
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"x"},{"S":"y"}]}}} | 1 validation error detected: Empty attribute name
            UpdateItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"AttributeUpdates":{"":{"Action":"X","Value":{"S":"x"}}}} | 1 validation error detected: Empty attribute name
            UpdateItem | {"TableName":"Missing","Key":{"pk":{"S":"a"}},"AttributeUpdates":{"n":{"Value":{"M":{"b":{"N":"x"},"a":{"SS":[]}}}}}} | 1 validation error detected: One or more parameter values were invalid: An string set  may not be empty
            PutItem | {"TableName":"Missing","Item":{"pk":{"S":"a"}},"Expected":{"n":{"Value":{"M":{"b":{"N":"x"},"a":{"SS":[]}}}}}} | 1 validation error detected: One or more parameter values were invalid: An string set  may not be empty
            """)
    void anItemWriteChecksExpectedAndAttributeUpdatesBeforeTheTable(String operation, String request,
            String message) throws Exception {
        assertEquals(message, expectValidationException(operation, mapper.readTree(request)).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', nullValues = "none", textBlock = """
            {"L":[{"S":"a"}]} | ADD    | {"L":[{"N":"1"},{"S":"a"}]} | {"L":[{"S":"a"},{"N":"1"},{"S":"a"}]}
            {"L":[{"S":"a"}]} | ADD    | {"L":[]}                    | {"L":[{"S":"a"}]}
            none              | ADD    | {"L":[{"N":"1"}]}           | {"L":[{"N":"1"}]}
            none              | ADD    | {"L":[]}                    | {"L":[]}
            {"N":"5"}         | ADD    | {"N":"1"}                   | {"N":"6"}
            {"SS":["a"]}      | DELETE | {"SS":["b"]}                | {"SS":["a"]}
            """)
    void aLegacyUpdateAddsToAListAndToAValueOfItsType(String stored, String action, String value, String result)
            throws Exception {
        createUsersTable("eu-west-1");

        updateStored(stored, "{\"v\":{\"Action\":\"" + action + "\",\"Value\":" + value + "}}");

        JsonNode item = ((JsonNode) handler.handle("GetItem", mapper.readTree("""
                {"TableName":"Users","Key":{"userId":{"S":"u1"}}}
                """), "eu-west-1").getEntity()).get("Item");
        assertEquals(mapper.readTree(result), item.get("v"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"S":"a"}         | {"v":{"Action":"ADD","Value":{"N":"1"}}}       | Type mismatch for attribute to update
            {"M":{}}          | {"v":{"Action":"ADD","Value":{"L":[]}}}        | Type mismatch for attribute to update
            {"L":[{"S":"a"}]} | {"v":{"Action":"ADD","Value":{"SS":["a"]}}}    | Type mismatch for attribute to update
            {"NS":["1"]}      | {"v":{"Action":"DELETE","Value":{"SS":["a"]}}} | Type mismatch for attribute to update
            {"S":"a"}         | {"v":{"Action":"ADD","Value":{"N":"1"}},"userId":{"Value":{"S":"u2"}}} | One or more parameter values were invalid: Cannot update attribute userId. This attribute is part of the key
            {"S":"a"}         | {"userId":{"Value":{"S":"u1"}}}                | One or more parameter values were invalid: Cannot update attribute userId. This attribute is part of the key
            {"S":"a"}         | {"userId":{"Action":"ADD","Value":{"N":"1"}}}  | One or more parameter values were invalid: Cannot update attribute userId. This attribute is part of the key
            """)
    void aLegacyUpdateRefusesAnotherTypeAndTheKey(String stored, String updates, String message) throws Exception {
        createUsersTable("eu-west-1");

        AwsException ex = assertThrows(AwsException.class, () -> updateStored(stored, updates));

        assertEquals(message, ex.getMessage());
    }

    private void updateStored(String stored, String updates) throws Exception {
        if (stored != null) {
            handler.handle("PutItem", mapper.readTree(
                    "{\"TableName\":\"Users\",\"Item\":{\"userId\":{\"S\":\"u1\"},\"v\":" + stored + "}}"), "eu-west-1");
        }
        handler.handle("UpdateItem", mapper.readTree("{\"TableName\":\"Users\",\"Key\":{\"userId\":{\"S\":\"u1\"}},"
                + "\"AttributeUpdates\":" + updates + "}"), "eu-west-1");
    }

    @Test
    void anItemWriteReadsANullMemberOfALegacyEntryAsAnAbsentOne() throws Exception {
        createUsersTable("eu-west-1");
        handler.handle("UpdateItem", mapper.readTree("""
                {"TableName":"Users","Key":{"userId":{"S":"u1"}},
                 "AttributeUpdates":{"a":{"Action":null,"Value":{"S":"x"}}}}
                """), "eu-west-1");

        Response response = handler.handle("UpdateItem", mapper.readTree("""
                {"TableName":"Users","Key":{"userId":{"S":"u1"}},"ReturnValues":"ALL_OLD",
                 "Expected":{"a":{"Exists":null,"ComparisonOperator":null,"Value":{"S":"x"}}},
                 "AttributeUpdates":{"b":{"Action":"DELETE","Value":null}}}
                """), "eu-west-1");

        assertEquals("x", ((JsonNode) response.getEntity()).at("/Attributes/a/S").asString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            DescribeTable | {}                                                                 | pattern
            UpdateTable   | {"BillingMode":"PAY_PER_REQUEST"}                                  | pattern
            PutItem       | {"Item":{"userId":{"S":"u1"}},"Expected":{"d":{"Value":"DEEP"}}} | pattern
            GetItem       | {"Key":{"userId":{"S":"u1"}}}                                      | short
            Query         | {"KeyConditionExpression":"userId = :v","ExpressionAttributeValues":{":v":{"S":"u1"}}} | short
            UpdateItem    | {"Key":{"userId":{"S":"u1"}}}                                      | pattern, short
            """)
    void eachCallMeasuresATableNameItsOwnWay(String operation, String request, String problems) throws Exception {
        ObjectNode body = (ObjectNode) mapper.readTree(
                request.replace("\"DEEP\"", mapper.writeValueAsString(nestedMaps(63))));
        body.put("TableName", "😀😀");

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle(operation, body, "eu-west-1"));
        assertEquals(DynamoDbTableNamesTest.nameErrors("😀😀", problems), ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            61 | {"TransactItems":[{},{"Delete":{"TableName":"bad!name","Key":{}}}]}     | Invalid Request: TransactWriteRequest should contain Delete or Put or Update request
            61 | {"TransactItems":[{}],"ReturnConsumedCapacity":"BOGUS"}                 | 1 validation error detected: Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            61 | {"TransactItems":[{"Put":{"TableName":"","Item":{}}}]}                  | 1 validation error detected: Value '' at 'transactItems.1.member.put.tableName' failed to satisfy constraint: Member must have length greater than or equal to 1
            60 | {"TransactItems":[{"Put":{"TableName":"","Item":{}}}]}                  | 1 validation error detected: Value at 'TransactItems.0.member.Put.TableName' failed to satisfy constraint: Member must have length greater than or equal to 1
            60 | {"TransactItems":[{}],"ReturnConsumedCapacity":"BOGUS"}                 | 2 validation errors detected: Value '' at 'transactItems' failed to satisfy constraint: TransactWriteRequest should contain Delete or Put or Update or ConditionCheck; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            63 | {"TransactItems":[{"ConditionCheck":{"TableName":"Missing","Key":{"pk":{"S":"a"}},"ConditionExpression":"a IN (:q, :b, :x, :e, :k, :c)","ExpressionAttributeValues":{":q":{"N":"x"},":b":{"S":"x"},":x":{"S":"x"},":e":{"S":"x"},":k":{"N":"y"},":c":{"S":"x"}}}}]} | ExpressionAttributeValues contains invalid value: The parameter cannot be converted to a numeric value: y for key :k
            """)
    void aTransactionNestedTooDeepForTheNewerValidatorIsCheckedByTheOlderOne(int levels, String request,
            String message) throws Exception {
        ObjectNode body = (ObjectNode) mapper.readTree(request);
        ObjectNode put = mapper.createObjectNode().put("TableName", "Tbl");
        put.set("Item", mapper.createObjectNode().set("d", nestedMaps(levels)));
        ((ArrayNode) body.get("TransactItems")).add(mapper.createObjectNode().set("Put", put));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", body, "eu-west-1"));
        assertEquals(message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            [{"Delete":{"TableName":"Missing","Key":{"k":"DEEP"},"ConditionExpression":""}}] | Invalid ConditionExpression: The expression can not be empty;
            [{"Put":{"TableName":"Missing","Item":{"d":"DEEP"},"ConditionExpression":"a = :zz"}}] | Invalid ConditionExpression: An expression attribute value used in expression is not defined; attribute value: :zz
            [{"Delete":{"TableName":"Missing","Key":{"k":"DEEP"},"ConditionExpression":"attribute_exists(a)","ExpressionAttributeValues":{":v":{"S":"x"}}}}] | Value provided in ExpressionAttributeValues unused in expressions: keys: {:v}
            [{"ConditionCheck":{"TableName":"Missing","Key":{},"ConditionExpression":"d = :deep","ExpressionAttributeValues":{":deep":"DEEP"}}}] | ExpressionAttributeValues contains invalid value: Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit for key :deep
            [{"Put":{"TableName":"Missing","Item":{"d":"DEEP"},"ConditionExpression":"a = :n","ExpressionAttributeValues":{":n":{"N":"abc"}}}}] | ExpressionAttributeValues contains invalid value: The parameter cannot be converted to a numeric value: abc for key :n
            [{"Put":{"TableName":"Missing","Item":{},"ExpressionAttributeValues":{":deep":"DEEP"}}}] | Requested resource not found
            [{"Put":{"TableName":"Missing","Item":{"":{"S":"x"},"d":"DEEP"}}}] | Empty attribute name
            [{"Put":{"TableName":"Missing","Item":{"d":"DEEP","m":{"M":{"":{"S":"x"}}}}}}] | Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit
            [{"Put":{"TableName":"Missing","Item":{"":{"S":"x"},"d":"DEEP"},"ConditionExpression":"a = = b"}}] | Invalid ConditionExpression: Syntax error; token: "=", near: "= = b"
            [{"Put":{"TableName":"Missing","Item":{"d":"DEEP"},"ConditionExpression":"a = :v","ExpressionAttributeValues":{":v":{"M":{"":{"S":"x"}}}}}}] | ExpressionAttributeValues contains invalid value: Empty attribute name for key :v
            [{"Put":{"TableName":"bad!name","Item":{"d":"DEEP"},"ReturnValuesOnConditionCheckFailure":"BOGUS"}}] | 1 validation error detected: Value 'BOGUS' at 'transactItems.1.member.put.returnValuesOnConditionCheckFailure' failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, NONE]
            """)
    void aTransactionTooDeepForTheNewerValidatorChecksItsExpressionsBeforeItsItem(String items, String message)
            throws Exception {
        ObjectNode request = mapper.createObjectNode();
        request.set("TransactItems", mapper.readTree(items.replace("\"DEEP\"",
                mapper.writeValueAsString(nestedMaps(61)))));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", request, "eu-west-1"));
        assertEquals(message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            TransactWriteItems | {"TransactItems":[]}                                   | 1 validation error detected: Value at 'TransactItems' failed to satisfy constraint: Member must have length greater than or equal to 1
            TransactGetItems   | {"TransactItems":[]}                                   | 1 validation error detected: Value at 'TransactItems' failed to satisfy constraint: Member must have length greater than or equal to 1
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"","Item":{}}}]} | 1 validation error detected: Value at 'TransactItems.0.member.Put.TableName' failed to satisfy constraint: Member must have length greater than or equal to 1
            """)
    void aTransactionNestedDeepInUnknownMembersIsCheckedByTheNewerValidator(String operation, String request,
            String message) throws Exception {
        ObjectNode body = (ObjectNode) mapper.readTree(request);
        body.set("Foo", nestedMaps(63));
        for (JsonNode action : body.get("TransactItems")) {
            action.forEach(op -> ((ObjectNode) op).set("Foo", nestedMaps(63)));
            ((ObjectNode) action).set("Foo", nestedMaps(63));
        }

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle(operation, body, "eu-west-1"));
        assertEquals(message, ex.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            [{"Update":{"TableName":"Missing","Key":{},"UpdateExpression":"SET a = :a","ExpressionAttributeValues":{":a":{"S":"x"}},"ReturnValuesOnConditionCheckFailure":"BOGUS"}}] | 1 validation error detected: Value 'BOGUS' at 'transactItems.1.member.update.returnValuesOnConditionCheckFailure' failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, NONE]
            [{"Put":{"TableName":"Missing","Item":{},"ConditionExpression":"a = :n","ExpressionAttributeValues":{":n":{"N":"abc"}},"ReturnValuesOnConditionCheckFailure":"all_old"}}] | 1 validation error detected: Value 'all_old' at 'transactItems.1.member.put.returnValuesOnConditionCheckFailure' failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, NONE]
            [{"Put":{"TableName":"Missing","Item":{},"ConditionExpression":""}}] | Invalid ConditionExpression: The expression can not be empty;
            [{"Update":{"TableName":"Missing","Key":{},"UpdateExpression":"","ConditionExpression":""}}] | Invalid ConditionExpression: The expression can not be empty;
            [{"Update":{"TableName":"Missing","Key":{},"UpdateExpression":""}}] | Invalid UpdateExpression: The expression can not be empty;
            [{"Put":{"TableName":"Missing","Item":{},"ConditionExpression":"   "}}] | Invalid ConditionExpression: Syntax error; token: "<EOF>", near: "   "
            [{"Put":{"TableName":"Missing","Item":{}}},{"ConditionCheck":{"TableName":"Missing","Key":{},"ConditionExpression":"attribute_not_exists("}}] | Invalid ConditionExpression: Syntax error; token: "<EOF>", near: "("
            [{"Put":{"TableName":"Missing","Item":{"":{"S":"x"}},"ReturnValuesOnConditionCheckFailure":"BOGUS"}}] | Empty attribute name
            [{"Delete":{"TableName":"Missing","Key":{"l":{"L":[{"M":{"":{"S":"x"}}}]}}}}] | Empty attribute name
            [{"ConditionCheck":{"TableName":"Missing","Key":{},"ConditionExpression":"a = = b","ExpressionAttributeValues":{":v":{"M":{"":{"S":"x"}}}}}}] | Empty attribute name
            [{"Put":{"TableName":"Missing","Item":{},"ExpressionAttributeValues":{":v":{"M":{"":{"S":"x"}}}}}}] | Requested resource not found
            [{"Update":{"TableName":"Missing","Key":{},"UpdateExpression":"SET a = :zz","ConditionExpression":"a = :yy"}}] | Invalid ConditionExpression: An expression attribute value used in expression is not defined; attribute value: :yy
            [{"Update":{"TableName":"Missing","Key":{},"UpdateExpression":"SET a = :zz","ConditionExpression":"contains(a, a)"}}] | Invalid ConditionExpression: The first operand must be distinct from the remaining operands for this operator or function; operator: contains, first operand: [a]
            [{"Put":{"TableName":"Missing","Item":{},"ConditionExpression":"attribute_not_exists(a)","ExpressionAttributeNames":{"#n":"n"},"ExpressionAttributeValues":{":v":{"S":"x"}}}}] | Value provided in ExpressionAttributeNames unused in expressions: keys: {#n}
            [{"Update":{"TableName":"Missing","Key":{},"UpdateExpression":"SET a = :a","ConditionExpression":"b = :b","ExpressionAttributeValues":{":a":{"S":"x"},":b":{"S":"y"},":v":{"S":"z"}}}}] | Value provided in ExpressionAttributeValues unused in expressions: keys: {:v}
            [{"Put":{"TableName":"Missing","Item":{}}},{"Delete":{"TableName":"Missing","Key":{},"ConditionExpression":"attribute_exists(a)","ExpressionAttributeValues":{":v":{"S":"x"}}}}] | Value provided in ExpressionAttributeValues unused in expressions: keys: {:v}
            [{"Put":{"TableName":"Missing","Item":{},"ExpressionAttributeNames":{"#n":"n"}}}] | Requested resource not found
            """)
    void aTransactionChecksEachActionBeforeAnyTable(String items, String message) throws Exception {
        ObjectNode request = mapper.createObjectNode();
        request.set("TransactItems", mapper.readTree(items));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", request, "eu-west-1"));
        assertEquals(message, ex.getMessage());
    }

    @Test
    void updateItemRejectsAnAttributeUpdatesValueWithALeafAtLevel33BeforeTheTableLookup() {
        ObjectNode request = updateUserRequest();
        request.put("TableName", "Missing");
        ObjectNode update = mapper.createObjectNode();
        update.put("Action", "PUT");
        update.set("Value", nestedMaps(32));
        request.set("AttributeUpdates", mapper.createObjectNode().set("data", update));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("UpdateItem", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(NESTING_MESSAGE, ex.getMessage());
    }

    @Test
    void putItemRejectsAnExpectedValueWithALeafAtLevel34() {
        createUsersTable("eu-west-1");
        ObjectNode request = putRequest(attributeValue("S", "x"));
        request.set("Expected", mapper.createObjectNode().set("data",
                mapper.createObjectNode().set("Value", nestedMaps(33))));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("PutItem", request, "eu-west-1"));
        assertEquals(NESTING_MESSAGE, ex.getMessage());
    }

    @Test
    void queryRejectsAQueryFilterValueWithALeafAtLevel34WithoutTheEnvelope() {
        createUsersTable("eu-west-1");
        ObjectNode request = mapper.createObjectNode();
        request.put("TableName", "Users");
        ObjectNode keyCondition = mapper.createObjectNode();
        keyCondition.put("ComparisonOperator", "EQ");
        keyCondition.set("AttributeValueList", mapper.createArrayNode().add(attributeValue("S", "u1")));
        request.set("KeyConditions", mapper.createObjectNode().set("userId", keyCondition));
        ObjectNode filter = mapper.createObjectNode();
        filter.put("ComparisonOperator", "EQ");
        filter.set("AttributeValueList", mapper.createArrayNode().add(nestedMaps(33)));
        request.set("QueryFilter", mapper.createObjectNode().set("data", filter));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("Query", request, "eu-west-1"));
        assertEquals("Nesting Levels have exceeded supported limits: "
                + "Attributes in the item have nested levels beyond supported limit", ex.getMessage());
    }

    private void seedUpdateReturnValuesItem() throws Exception {
        createUsersTable("eu-west-1");
        ObjectNode parent = mapper.createObjectNode();
        parent.set("keep", attributeValue("S", "k"));
        parent.set("child", attributeValue("S", "old"));
        ArrayNode list = mapper.createArrayNode()
                .add(attributeValue("S", "l0")).add(attributeValue("S", "l1")).add(attributeValue("S", "l2"));
        ObjectNode item = item("userId", "u1");
        item.set("parent", mapper.createObjectNode().set("M", parent));
        item.set("l", mapper.createObjectNode().set("L", list));
        ObjectNode putRequest = mapper.createObjectNode();
        putRequest.put("TableName", "Users");
        putRequest.set("Item", item);
        handler.handle("PutItem", putRequest, "eu-west-1");
    }

    private JsonNode updateAttributes(String expression, ObjectNode values, String returnValues) throws Exception {
        ObjectNode request = updateUserRequest();
        request.put("UpdateExpression", expression);
        if (values != null) {
            request.set("ExpressionAttributeValues", values);
        }
        request.put("ReturnValues", returnValues);
        JsonNode body = mapper.convertValue(handler.handle("UpdateItem", request, "eu-west-1").getEntity(), JsonNode.class);
        return body.get("Attributes");
    }

    @Test
    void updateItemUpdatedNewReturnsTheWholeMapWhenTheMapItselfIsSet() throws Exception {
        seedUpdateReturnValuesItem();
        ObjectNode parent = mapper.createObjectNode();
        parent.set("keep", attributeValue("S", "k"));
        parent.set("child", attributeValue("S", "new"));
        ObjectNode values = mapper.createObjectNode();
        values.set(":v", mapper.createObjectNode().set("M", parent));

        JsonNode attributes = updateAttributes("SET parent = :v", values, "UPDATED_NEW");
        assertEquals("k", attributes.get("parent").get("M").get("keep").get("S").asString());
        assertEquals("new", attributes.get("parent").get("M").get("child").get("S").asString());
    }

    @Test
    void updateItemUpdatedOldReturnsTheWholeOldMapWhenTheMapItselfIsSet() throws Exception {
        seedUpdateReturnValuesItem();
        ObjectNode values = mapper.createObjectNode();
        values.set(":v", mapper.createObjectNode().set("M", mapper.createObjectNode().set("child", attributeValue("S", "new"))));

        JsonNode attributes = updateAttributes("SET parent = :v", values, "UPDATED_OLD");
        assertEquals("k", attributes.get("parent").get("M").get("keep").get("S").asString());
        assertEquals("old", attributes.get("parent").get("M").get("child").get("S").asString());
    }

    @Test
    void updateItemUpdatedNewReturnsANestedSetEvenWhenTheValueDidNotChange() throws Exception {
        seedUpdateReturnValuesItem();

        JsonNode attributes = updateAttributes("SET parent.child = :v", singleValueOf("old"), "UPDATED_NEW");
        assertEquals("old", attributes.get("parent").get("M").get("child").get("S").asString());
        assertFalse(attributes.get("parent").get("M").has("keep"));
    }

    @Test
    void updateItemUpdatedNewPacksTouchedListElementsInIndexOrder() throws Exception {
        seedUpdateReturnValuesItem();
        ObjectNode values = mapper.createObjectNode();
        values.set(":v", attributeValue("S", "L2"));
        values.set(":w", attributeValue("S", "L0"));

        JsonNode attributes = updateAttributes("SET l[2] = :v, l[0] = :w", values, "UPDATED_NEW");
        JsonNode packed = attributes.get("l").get("L");
        assertEquals(2, packed.size());
        assertEquals("L0", packed.get(0).get("S").asString());
        assertEquals("L2", packed.get(1).get("S").asString());
    }

    @Test
    void updateItemUpdatedNewAfterRemovingAListElementReturnsTheElementNowAtThatIndex() throws Exception {
        seedUpdateReturnValuesItem();

        JsonNode attributes = updateAttributes("REMOVE l[1]", null, "UPDATED_NEW");
        assertEquals(1, attributes.get("l").get("L").size());
        assertEquals("l2", attributes.get("l").get("L").get(0).get("S").asString());
    }

    @Test
    void updateItemUpdatedNewOmitsAttributesWhenAppendingPastTheEndOfAList() throws Exception {
        seedUpdateReturnValuesItem();

        assertNull(updateAttributes("SET l[5] = :v", singleValueOf("L5"), "UPDATED_NEW"));
    }

    private ObjectNode singleValueOf(String value) {
        return (ObjectNode) mapper.createObjectNode().set(":v", attributeValue("S", value));
    }

    @Test
    void transactGetItemsRejectsAnOversizedProjectionBeforeTheTableLookup() {
        ObjectNode get = mapper.createObjectNode();
        get.put("TableName", "Missing");
        get.set("Key", item("userId", "u1"));
        get.put("ProjectionExpression", nameOfBytes(4097));
        ObjectNode request = mapper.createObjectNode();
        request.set("TransactItems", mapper.createArrayNode().add(mapper.createObjectNode().set("Get", get)));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactGetItems", request, "eu-west-1"));
        assertEquals("Invalid ProjectionExpression: Expression size has exceeded the maximum allowed size;",
                ex.getMessage());
    }

    @Test
    void transactGetItemsKeepsOnlyTheProjectedAttributes() throws Exception {
        seedTransactGetItem();
        ObjectNode get = mapper.createObjectNode();
        get.put("TableName", "Users");
        get.set("Key", item("userId", "u1"));
        get.put("ProjectionExpression", "#k");
        get.set("ExpressionAttributeNames", mapper.createObjectNode().put("#k", "keep"));
        ObjectNode request = mapper.createObjectNode();
        request.set("TransactItems", mapper.createArrayNode().add(mapper.createObjectNode().set("Get", get)));

        Response response = handler.handle("TransactGetItems", request, "eu-west-1");

        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        JsonNode returned = body.get("Responses").get(0).get("Item");
        assertEquals(1, returned.size());
        assertEquals("stay", returned.get("keep").get("S").asString());
    }

    @Test
    void transactGetItemsLeavesAMissingKeyWithoutAnItemUnderAProjection() throws Exception {
        seedTransactGetItem();
        ObjectNode get = mapper.createObjectNode();
        get.put("TableName", "Users");
        get.set("Key", item("userId", "absent"));
        get.put("ProjectionExpression", "keep");
        ObjectNode request = mapper.createObjectNode();
        request.set("TransactItems", mapper.createArrayNode().add(mapper.createObjectNode().set("Get", get)));

        Response response = handler.handle("TransactGetItems", request, "eu-west-1");

        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        assertEquals(200, response.getStatus());
        assertFalse(body.get("Responses").get(0).has("Item"));
    }

    @Test
    void transactGetItemsOmitsItemWhenTheProjectionMatchesNothing() throws Exception {
        seedTransactGetItem();
        ObjectNode get = mapper.createObjectNode();
        get.put("TableName", "Users");
        get.set("Key", item("userId", "u1"));
        get.put("ProjectionExpression", "#x");
        get.set("ExpressionAttributeNames", mapper.createObjectNode().put("#x", "doesNotExist"));
        ObjectNode request = mapper.createObjectNode();
        request.set("TransactItems", mapper.createArrayNode().add(mapper.createObjectNode().set("Get", get)));

        Response response = handler.handle("TransactGetItems", request, "eu-west-1");

        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        assertFalse(body.get("Responses").get(0).has("Item"));
    }

    private void seedTransactGetItem() throws Exception {
        createUsersTable("eu-west-1");
        ObjectNode putRequest = mapper.createObjectNode();
        putRequest.put("TableName", "Users");
        putRequest.set("Item", item("userId", "u1", "keep", "stay"));
        handler.handle("PutItem", putRequest, "eu-west-1");
    }

    @Test
    void executeStatementRejectsATooDeepParameter() {
        createUsersTable("eu-west-1");
        ObjectNode request = mapper.createObjectNode();
        request.put("Statement", "UPDATE \"Users\" SET deep=? WHERE userId=?");
        request.set("Parameters", mapper.createArrayNode().add(nestedMaps(33)).add(attributeValue("S", "u1")));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("ExecuteStatement", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("Nesting Levels have exceeded supported limits: "
                + "Attributes in the item have nested levels beyond supported limit", ex.getMessage());
    }

    @Test
    void executeStatementReadsAParameterWithALeafAtLevel33() throws Exception {
        createUsersTable("eu-west-1");
        ObjectNode request = mapper.createObjectNode();
        request.put("Statement", "SELECT * FROM \"Users\" WHERE userId=? AND deep=?");
        request.set("Parameters", mapper.createArrayNode().add(attributeValue("S", "u1")).add(nestedMaps(32)));

        Response response = handler.handle("ExecuteStatement", request, "eu-west-1");
        assertEquals(200, response.getStatus());
    }

    @Test
    void executeTransactionEvaluatesAConditionOnAParameterWithALeafAtLevel33() throws Exception {
        createUsersTable("eu-west-1");
        service.putItem("Users", item("userId", "u1"), "eu-west-1");
        ObjectNode statement = mapper.createObjectNode();
        statement.put("Statement", "UPDATE \"Users\" SET touched=? WHERE userId=? AND deep=?");
        statement.set("Parameters", mapper.createArrayNode()
                .add(attributeValue("S", "y")).add(attributeValue("S", "u1")).add(nestedMaps(32)));
        ObjectNode request = mapper.createObjectNode();
        request.set("TransactStatements", mapper.createArrayNode().add(statement));

        Response response = handler.handle("ExecuteTransaction", request, "eu-west-1");
        assertEquals(400, response.getStatus());
        JsonNode reason = mapper.convertValue(response.getEntity(), JsonNode.class).get("CancellationReasons").get(0);
        assertEquals("ConditionalCheckFailed", reason.get("Code").asString());
    }

    @Test
    void executeTransactionReportsAFailedConditionBeforeATooDeepSetParameter() throws Exception {
        createUsersTable("eu-west-1");
        service.putItem("Users", item("userId", "u1"), "eu-west-1");
        ObjectNode statement = mapper.createObjectNode();
        statement.put("Statement", "UPDATE \"Users\" SET deep=? WHERE userId=? AND marker=?");
        statement.set("Parameters", mapper.createArrayNode()
                .add(nestedMaps(32)).add(attributeValue("S", "u1")).add(attributeValue("S", "x")));
        ObjectNode request = mapper.createObjectNode();
        request.set("TransactStatements", mapper.createArrayNode().add(statement));

        Response response = handler.handle("ExecuteTransaction", request, "eu-west-1");
        JsonNode reasons = mapper.convertValue(response.getEntity(), JsonNode.class).get("CancellationReasons");
        assertEquals(1, reasons.size());
        assertEquals("ConditionalCheckFailed", reasons.get(0).get("Code").asString());
    }

    @Test
    void executeTransactionReportsATooDeepResultAlongsideAnotherStatementsFailedCondition() throws Exception {
        createUsersTable("eu-west-1");
        service.putItem("Users", item("userId", "u1"), "eu-west-1");
        service.putItem("Users", item("userId", "u2"), "eu-west-1");
        ObjectNode failing = mapper.createObjectNode();
        failing.put("Statement", "UPDATE \"Users\" SET touched=? WHERE userId=? AND marker=?");
        failing.set("Parameters", mapper.createArrayNode()
                .add(attributeValue("S", "y")).add(attributeValue("S", "u1")).add(attributeValue("S", "x")));
        ObjectNode deep = mapper.createObjectNode();
        deep.put("Statement", "UPDATE \"Users\" SET deep=? WHERE userId=?");
        deep.set("Parameters", mapper.createArrayNode().add(nestedMaps(32)).add(attributeValue("S", "u2")));
        ObjectNode request = mapper.createObjectNode();
        request.set("TransactStatements", mapper.createArrayNode().add(failing).add(deep));

        Response response = handler.handle("ExecuteTransaction", request, "eu-west-1");
        JsonNode reasons = mapper.convertValue(response.getEntity(), JsonNode.class).get("CancellationReasons");
        assertEquals("ConditionalCheckFailed", reasons.get(0).get("Code").asString());
        assertEquals("ValidationError", reasons.get(1).get("Code").asString());
        assertEquals("Nesting Levels have exceeded supported limits", reasons.get(1).get("Message").asString());
    }

    @Test
    void transactWriteItemsReportsATooDeepResultOnEveryMember() throws Exception {
        createUsersTable("eu-west-1");
        service.putItem("Users", item("userId", "u1"), "eu-west-1");
        for (String userId : List.of("u2", "u3")) {
            ObjectNode stored = item("userId", userId);
            stored.set("a", nestedMaps(30));
            service.putItem("Users", stored, "eu-west-1");
        }
        ObjectNode failing = transactMember("ConditionCheck", "Users", "Key", item("userId", "u1"));
        ((ObjectNode) failing.get("ConditionCheck")).put("ConditionExpression", "attribute_exists(marker)");

        Response response = handler.handle("TransactWriteItems",
                transactWriteOf(deepeningUpdate("u2"), failing, deepeningUpdate("u3")), "eu-west-1");
        assertEquals(400, response.getStatus());
        JsonNode reasons = mapper.convertValue(response.getEntity(), JsonNode.class).get("CancellationReasons");
        assertEquals("ValidationError", reasons.get(0).get("Code").asString());
        assertEquals("ConditionalCheckFailed", reasons.get(1).get("Code").asString());
        assertEquals("ValidationError", reasons.get(2).get("Code").asString());
    }

    private ObjectNode deepeningUpdate(String userId) {
        ObjectNode member = transactMember("Update", "Users", "Key", item("userId", userId));
        ObjectNode update = (ObjectNode) member.get("Update");
        update.put("UpdateExpression", "SET a" + ".n".repeat(30) + " = :v");
        update.set("ExpressionAttributeValues", mapper.createObjectNode().set(":v", nestedMaps(2)));
        return member;
    }

    @Test
    void executeTransactionCancelsOnAnItemLeftTooDeepWithThatStatementsReason() throws Exception {
        createUsersTable("eu-west-1");
        service.putItem("Users", item("userId", "u1"), "eu-west-1");
        ObjectNode fine = mapper.createObjectNode();
        fine.put("Statement", "UPDATE \"Users\" SET x=? WHERE userId=?");
        fine.set("Parameters", mapper.createArrayNode().add(attributeValue("S", "x")).add(attributeValue("S", "u1")));
        ObjectNode deep = mapper.createObjectNode();
        deep.put("Statement", "INSERT INTO \"Users\" VALUE {'userId': ?, 'deep': ?}");
        deep.set("Parameters", mapper.createArrayNode().add(attributeValue("S", "u2")).add(nestedMaps(32)));
        ObjectNode request = mapper.createObjectNode();
        request.set("TransactStatements", mapper.createArrayNode().add(fine).add(deep));

        Response response = handler.handle("ExecuteTransaction", request, "eu-west-1");
        assertEquals(400, response.getStatus());
        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        assertEquals("TransactionCanceledException", body.get("__type").asString());
        JsonNode reasons = body.get("CancellationReasons");
        assertEquals("None", reasons.get(0).get("Code").asString());
        assertEquals("ValidationError", reasons.get(1).get("Code").asString());
        assertEquals("Nesting Levels have exceeded supported limits", reasons.get(1).get("Message").asString());
        assertNull(service.getItem("Users", item("userId", "u2"), "eu-west-1"));
    }

    private ObjectNode transactMember(String action, String tableName, String field, ObjectNode value) {
        ObjectNode op = mapper.createObjectNode();
        op.put("TableName", tableName);
        op.set(field, value);
        ObjectNode member = mapper.createObjectNode();
        member.set(action, op);
        return member;
    }

    private ObjectNode transactWriteOf(ObjectNode... members) {
        ArrayNode items = mapper.createArrayNode();
        for (ObjectNode member : members) {
            items.add(member);
        }
        ObjectNode request = mapper.createObjectNode();
        request.set("TransactItems", items);
        return request;
    }

    private String onlyValidationErrorMessage(Response response) {
        assertEquals(400, response.getStatus());
        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        assertEquals("TransactionCanceledException", body.get("__type").asString());
        assertEquals("Transaction cancelled, please refer cancellation reasons for specific reasons [ValidationError]",
                body.get("message").asString());
        JsonNode reason = body.get("CancellationReasons").get(0);
        assertEquals("ValidationError", reason.get("Code").asString());
        return reason.get("Message").asString();
    }

    @Test
    void transactWriteItemsCancelsOnAPutKeyOfTheWrongType() throws Exception {
        createUsersTable("eu-west-1");
        ObjectNode item = mapper.createObjectNode();
        item.set("userId", attributeValue("N", "5"));

        Response response = handler.handle("TransactWriteItems",
                transactWriteOf(transactMember("Put", "Users", "Item", item)), "eu-west-1");

        assertEquals("One or more parameter values were invalid: Type mismatch for key userId expected: S actual: N",
                onlyValidationErrorMessage(response));
    }

    @Test
    void transactWriteItemsCancelsOnAPutItemMissingItsKey() throws Exception {
        createUsersTable("eu-west-1");

        Response response = handler.handle("TransactWriteItems",
                transactWriteOf(transactMember("Put", "Users", "Item", item("name", "x"))), "eu-west-1");

        assertEquals("One or more parameter values were invalid: Missing the key userId in the item",
                onlyValidationErrorMessage(response));
    }

    @Test
    void transactWriteItemsCancelsOnADeleteKeyOfTheWrongTypeWithTheSchemaMessage() throws Exception {
        createUsersTable("eu-west-1");
        ObjectNode key = mapper.createObjectNode();
        key.set("userId", attributeValue("N", "5"));

        Response response = handler.handle("TransactWriteItems",
                transactWriteOf(transactMember("Delete", "Users", "Key", key)), "eu-west-1");

        assertEquals("The provided key element does not match the schema", onlyValidationErrorMessage(response));
    }

    @Test
    void transactWriteItemsCancelsOnAConditionCheckKeyMissingItsAttribute() throws Exception {
        createUsersTable("eu-west-1");

        ObjectNode check = transactMember("ConditionCheck", "Users", "Key", mapper.createObjectNode());
        ((ObjectNode) check.get("ConditionCheck")).put("ConditionExpression", "attribute_exists(userId)");

        Response response = handler.handle("TransactWriteItems", transactWriteOf(check), "eu-west-1");

        assertEquals("The provided key element does not match the schema", onlyValidationErrorMessage(response));
    }

    // Checked against DynamoDB in eu-west-2: the failing condition and the duplicate pair report None.
    @Test
    void transactWriteItemsCancelsAtTheFirstKeyMismatchBeforeConditionsAndDuplicates() throws Exception {
        createUsersTable("eu-west-1");
        ObjectNode check = transactMember("ConditionCheck", "Users", "Key", item("userId", "u9"));
        ((ObjectNode) check.get("ConditionCheck")).put("ConditionExpression", "attribute_exists(userId)");
        ObjectNode firstWrong = mapper.createObjectNode();
        firstWrong.set("userId", attributeValue("N", "5"));
        ObjectNode secondWrong = mapper.createObjectNode();
        secondWrong.set("userId", attributeValue("N", "6"));

        Response response = handler.handle("TransactWriteItems", transactWriteOf(check,
                transactMember("Put", "Users", "Item", item("userId", "u1")),
                transactMember("Put", "Users", "Item", item("userId", "u1")),
                transactMember("Put", "Users", "Item", firstWrong),
                transactMember("Put", "Users", "Item", secondWrong)), "eu-west-1");

        assertEquals(400, response.getStatus());
        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        assertEquals("Transaction cancelled, please refer cancellation reasons for specific reasons "
                + "[None, None, None, ValidationError, None]", body.get("message").asString());
        assertEquals("One or more parameter values were invalid: Type mismatch for key userId expected: S actual: N",
                body.get("CancellationReasons").get(3).get("Message").asString());
        assertNull(service.getItem("Users", item("userId", "u1"), "eu-west-1"));
    }

    // Checked against DynamoDB in eu-west-2: a CREATING table is not found before any key is checked.
    @Test
    void transactWriteItemsAnswersResourceNotFoundForACreatingTableBeforeTheKeyCheck() {
        createUsersTable("eu-west-1").setTableStatus("CREATING");
        ObjectNode wrong = mapper.createObjectNode();
        wrong.set("userId", attributeValue("N", "5"));
        ObjectNode request = transactWriteOf(transactMember("Put", "Users", "Item", wrong));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", request, "eu-west-1"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
        assertEquals("Requested resource not found", ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM \"Users\".\"TitleIndex\" WHERE userId = 'u1'",
            "INSERT INTO \"Users\" VALUE {'userId': 1}",
            "UPDATE \"Users\" SET a = 1 WHERE userId = 1",
            "DELETE FROM \"Users\" WHERE nope = 'u1'"})
    void executeStatementAnswersResourceNotFoundForACreatingTableBeforeTheKeyCheck(String statement) {
        createUsersTable("eu-west-1").setTableStatus("CREATING");
        ObjectNode request = mapper.createObjectNode();
        request.put("Statement", statement);

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("ExecuteStatement", request, "eu-west-1"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
        assertEquals("Requested resource not found", ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM \"Users\" WHERE userId = 'u1'",
            "UPDATE \"Users\" SET a = 1 WHERE userId = 'u1'"})
    void executeTransactionCancelsOnACreatingTable(String statement) throws Exception {
        createUsersTable("eu-west-1").setTableStatus("CREATING");
        ObjectNode request = mapper.createObjectNode();
        request.putArray("TransactStatements").addObject().put("Statement", statement);

        Response response = handler.handle("ExecuteTransaction", request, "eu-west-1");
        assertEquals(400, response.getStatus());
        JsonNode reason = mapper.convertValue(response.getEntity(), JsonNode.class).get("CancellationReasons").get(0);
        assertEquals("ResourceNotFound", reason.get("Code").asString());
        assertEquals("Requested resource not found", reason.get("Message").asString());
    }

    @Test
    void transactWriteItemsFailsTheRequestOnAnEmptyKeyAheadOfAKeyMismatch() {
        createUsersTable("eu-west-1");
        ObjectNode wrong = mapper.createObjectNode();
        wrong.set("userId", attributeValue("N", "5"));
        ObjectNode request = transactWriteOf(
                transactMember("Put", "Users", "Item", item("userId", "")),
                transactMember("Put", "Users", "Item", wrong));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("One or more parameter values are not valid. The AttributeValue for a key attribute "
                + "cannot contain an empty string value. Key: userId", ex.getMessage());
    }

    private static final String UPDATE_SIZE_MESSAGE = "Item size to update has exceeded the maximum allowed size";
    private static final String PUT_SIZE_MESSAGE = "Item size has exceeded the maximum allowed size";
    private static final int ITEM_LIMIT = 400 * 1024;

    private ObjectNode transactStatementUpdate(String table, String userId, int valueLength) {
        ObjectNode member = transactMember("Update", table, "Key", item("userId", userId));
        ObjectNode update = (ObjectNode) member.get("Update");
        update.put("UpdateExpression", "SET c = if_not_exists(c, :v)");
        update.set("ExpressionAttributeValues",
                mapper.createObjectNode().set(":v", attributeValue("S", "v".repeat(valueLength))));
        return member;
    }

    private ObjectNode transactOversizedPut(String userId) {
        return transactMember("Put", "Users", "Item", item("userId", userId, "b", "b".repeat(ITEM_LIMIT)));
    }

    private ObjectNode transactWrongTypeDelete() {
        ObjectNode key = mapper.createObjectNode();
        key.set("userId", attributeValue("N", "5"));
        return transactMember("Delete", "Users", "Key", key);
    }

    private void seedUserWithC(String userId) {
        service.putItem("Users", item("userId", userId, "c", "x"), "eu-west-1");
    }

    private void assertTransactWriteRefused(String code, String message, ObjectNode... members) {
        ObjectNode request = transactWriteOf(members);
        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("TransactWriteItems", request, "eu-west-1"));
        assertEquals(code, ex.getErrorCode());
        assertEquals(message, ex.getMessage());
    }

    @Test
    void transactWriteItemsRefusesAnOversizedStatementBeforeAFailingConditionAndLeavesItemsAlone() {
        createUsersTable("eu-west-1");
        seedUserWithC("u1");
        ObjectNode check = transactMember("ConditionCheck", "Users", "Key", item("userId", "u9"));
        ((ObjectNode) check.get("ConditionCheck")).put("ConditionExpression", "attribute_exists(userId)");

        assertTransactWriteRefused("ValidationException", UPDATE_SIZE_MESSAGE,
                check, transactStatementUpdate("Users", "u1", ITEM_LIMIT));
        assertEquals(item("userId", "u1", "c", "x"), service.getItem("Users", item("userId", "u1"), "eu-west-1"));
    }

    @Test
    void transactWriteItemsAcceptsAStatementOfExactlyTheLimit() throws Exception {
        createUsersTable("eu-west-1");
        seedUserWithC("u1");

        Response response = handler.handle("TransactWriteItems",
                transactWriteOf(transactStatementUpdate("Users", "u1", ITEM_LIMIT - 1)), "eu-west-1");

        assertEquals(200, response.getStatus());
    }

    @Test
    void transactWriteItemsAnswersResourceNotFoundForALaterMissingTableBeforeAnOversizedStatement() {
        createUsersTable("eu-west-1");
        seedUserWithC("u1");

        assertTransactWriteRefused("ResourceNotFoundException", "Requested resource not found",
                transactStatementUpdate("Users", "u1", ITEM_LIMIT), transactStatementUpdate("Nope", "u1", 1));
    }

    @Test
    void transactWriteItemsAnswersResourceNotFoundForALaterMissingTableBeforeAKeyMismatch() {
        createUsersTable("eu-west-1");

        assertTransactWriteRefused("ResourceNotFoundException", "Requested resource not found",
                transactWrongTypeDelete(), transactStatementUpdate("Nope", "u1", 1));
    }

    @Test
    void transactWriteItemsCancelsOnAKeyMismatchBeforeALaterOversizedStatement() throws Exception {
        createUsersTable("eu-west-1");
        seedUserWithC("u1");

        Response response = handler.handle("TransactWriteItems",
                transactWriteOf(transactWrongTypeDelete(), transactStatementUpdate("Users", "u1", ITEM_LIMIT)),
                "eu-west-1");

        assertEquals(400, response.getStatus());
        JsonNode body = mapper.convertValue(response.getEntity(), JsonNode.class);
        assertEquals("Transaction cancelled, please refer cancellation reasons for specific reasons "
                + "[ValidationError, None]", body.get("message").asString());
    }

    @Test
    void transactWriteItemsRefusesAnOversizedStatementBeforeALaterKeyMismatch() {
        createUsersTable("eu-west-1");
        seedUserWithC("u1");

        assertTransactWriteRefused("ValidationException", UPDATE_SIZE_MESSAGE,
                transactStatementUpdate("Users", "u1", ITEM_LIMIT), transactWrongTypeDelete());
    }

    @Test
    void transactWriteItemsReportsTheFirstOversizedMemberWhenAPutAndAnUpdateBothOverflow() {
        createUsersTable("eu-west-1");
        seedUserWithC("u1");

        assertTransactWriteRefused("ValidationException", PUT_SIZE_MESSAGE,
                transactOversizedPut("u2"), transactStatementUpdate("Users", "u1", ITEM_LIMIT));
        assertTransactWriteRefused("ValidationException", UPDATE_SIZE_MESSAGE,
                transactStatementUpdate("Users", "u1", ITEM_LIMIT), transactOversizedPut("u2"));
    }

    @Test
    void transactWriteItemsRefusesAnOversizedPutBeforeItsFailingCondition() {
        createUsersTable("eu-west-1");
        ObjectNode put = transactOversizedPut("u1");
        ((ObjectNode) put.get("Put")).put("ConditionExpression", "attribute_exists(userId)");

        assertTransactWriteRefused("ValidationException", PUT_SIZE_MESSAGE, put);
    }

    @Test
    void transactWriteItemsRefusesAnOversizedPutBeforeItsMissingKey() {
        createUsersTable("eu-west-1");

        assertTransactWriteRefused("ValidationException", PUT_SIZE_MESSAGE,
                transactMember("Put", "Users", "Item", item("b", "b".repeat(ITEM_LIMIT))));
    }

    @Test
    void transactWriteItemsRefusesAnOversizedMemberBeforeTheDuplicateItemCheck() {
        createUsersTable("eu-west-1");
        seedUserWithC("u1");
        ObjectNode check = transactMember("ConditionCheck", "Users", "Key", item("userId", "u1"));
        ((ObjectNode) check.get("ConditionCheck")).put("ConditionExpression", "attribute_exists(userId)");
        ObjectNode update = transactMember("Update", "Users", "Key", item("userId", "u1"));
        ((ObjectNode) update.get("Update")).put("UpdateExpression", "SET c = :v");
        ((ObjectNode) update.get("Update")).set("ExpressionAttributeValues",
                mapper.createObjectNode().set(":v", attributeValue("S", "v")));

        assertTransactWriteRefused("ValidationException", PUT_SIZE_MESSAGE,
                transactOversizedPut("u1"), update, check);
        assertTransactWriteRefused("ValidationException", UPDATE_SIZE_MESSAGE,
                transactStatementUpdate("Users", "u1", ITEM_LIMIT), check);
    }

    @Test
    void transactWriteItemsCancelsOnAPutIndexKeyOfTheWrongType() throws Exception {
        createProvisionedTableWithGsi("Movies", "eu-west-1");
        ObjectNode item = item("id", "m1");
        item.set("title", attributeValue("N", "1"));

        Response response = handler.handle("TransactWriteItems",
                transactWriteOf(transactMember("Put", "Movies", "Item", item)), "eu-west-1");

        assertEquals("One or more parameter values were invalid: Type mismatch for Index Key title "
                + "Expected: S Actual: N IndexName: TitleIndex", onlyValidationErrorMessage(response));
    }

    @Test
    void transactWriteItemsCancelsOnAnUpdateSettingAnIndexKeyOfTheWrongType() throws Exception {
        createProvisionedTableWithGsi("Movies", "eu-west-1");
        ObjectNode update = transactMember("Update", "Movies", "Key", item("id", "m1"));
        ((ObjectNode) update.get("Update")).put("UpdateExpression", "SET title = :t");
        ((ObjectNode) update.get("Update")).set("ExpressionAttributeValues",
                mapper.createObjectNode().set(":t", attributeValue("N", "1")));

        Response response = handler.handle("TransactWriteItems", transactWriteOf(update), "eu-west-1");

        assertEquals("One or more parameter values were invalid: Type mismatch for Index Key title "
                + "Expected: S Actual: N IndexName: TitleIndex", onlyValidationErrorMessage(response));
        assertNull(service.getItem("Movies", item("id", "m1"), "eu-west-1"));
    }

    @Test
    void executeTransactionCancelsOnAnUpdateSettingAnIndexKeyOfTheWrongType() throws Exception {
        createProvisionedTableWithGsi("Movies", "eu-west-1");
        ObjectNode putRequest = mapper.createObjectNode();
        putRequest.put("TableName", "Movies");
        putRequest.set("Item", item("id", "m1", "title", "Old"));
        handler.handle("PutItem", putRequest, "eu-west-1");
        ObjectNode statement = mapper.createObjectNode();
        statement.put("Statement", "UPDATE \"Movies\" SET title = ? WHERE id = ?");
        statement.set("Parameters", mapper.createArrayNode()
                .add(attributeValue("N", "1")).add(attributeValue("S", "m1")));
        ObjectNode request = mapper.createObjectNode();
        request.set("TransactStatements", mapper.createArrayNode().add(statement));

        Response response = handler.handle("ExecuteTransaction", request, "eu-west-1");

        assertEquals("One or more parameter values were invalid: Type mismatch for Index Key title "
                + "Expected: S Actual: N IndexName: TitleIndex", onlyValidationErrorMessage(response));
        assertEquals("Old", service.getItem("Movies", item("id", "m1"), "eu-west-1").get("title").get("S").asString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"TableName":"t","SearchVector":[{"N":"1"}],"TopK":1} | ValidationException | missing field `IndexName` at line 1 column 53
            {"TableName":"t","IndexName":"vix","SearchVector":[{"N":"1"}]} | ValidationException | missing field `TopK` at line 1 column 62
            {"TableName":"t","IndexName":"vix","SearchVector":[{"N":"1"}],"TopK":null} | SerializationException | invalid type: null, expected i32 at line 1 column 73
            """)
    void searchVectorsWithoutAJsonBodyStillRefusesANullOrOmittedRequiredMember(String body, String type,
                                                                                 String message) {
        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("SearchVectors", json(body), "eu-west-1"));
        assertEquals(type, ex.getErrorCode());
        assertEquals(message, ex.getMessage());
    }

    @Test
    void getItem_keyWithNonKeyAttribute_rejected() {
        createUsersTable("eu-west-1");
        ObjectNode request = mapper.createObjectNode();
        request.put("TableName", "Users");
        request.set("Key", item("userId", "u1", "name", "Alice"));

        AwsException ex = assertThrows(AwsException.class, () -> handler.handle("GetItem", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("The provided key element does not match the schema", ex.getMessage());
    }

    @Test
    void batchGetItem_keyWithNonKeyAttribute_rejected() {
        createUsersTable("eu-west-1");
        ObjectNode request = mapper.createObjectNode();
        request.set("RequestItems", mapper.createObjectNode().set("Users", mapper.createObjectNode()
                .set("Keys", mapper.createArrayNode().add(item("userId", "u1", "name", "Alice")))));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("BatchGetItem", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("The provided key element does not match the schema", ex.getMessage());
    }

    @Test
    void batchWriteItem_deleteRequestKeyWithNonKeyAttribute_rejected() {
        createUsersTable("eu-west-1");
        ObjectNode deleteRequest = mapper.createObjectNode();
        deleteRequest.set("DeleteRequest", mapper.createObjectNode().set("Key", item("userId", "u1", "name", "Alice")));
        ObjectNode request = mapper.createObjectNode();
        request.set("RequestItems", mapper.createObjectNode().set("Users", mapper.createArrayNode().add(deleteRequest)));

        AwsException ex = assertThrows(AwsException.class,
                () -> handler.handle("BatchWriteItem", request, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("The provided key element does not match the schema", ex.getMessage());
    }

    @Test
    void batchWriteItem_putRequestFullItem_stillAccepted() {
        createUsersTable("eu-west-1");
        ObjectNode putRequest = mapper.createObjectNode();
        putRequest.set("PutRequest", mapper.createObjectNode().set("Item", item("userId", "u1", "name", "Alice")));
        ObjectNode request = mapper.createObjectNode();
        request.set("RequestItems", mapper.createObjectNode().set("Users", mapper.createArrayNode().add(putRequest)));

        assertDoesNotThrow(() -> handler.handle("BatchWriteItem", request, "eu-west-1"));
    }
}
