package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbConditionKeysTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private TableDefinition table;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "SELECT payload FROM FgacTable | payload",
            "SELECT PK FROM FgacTable WHERE payload = 'secret' | PK,payload",
            "SELECT document.child FROM FgacTable WHERE NOT (hidden[0] = 1 OR PK = 'x') | document,hidden,PK",
            "SELECT PK FROM FgacTable WHERE size(payload) > 1 | PK,payload",
            "SELECT PK FROM FgacTable ORDER BY sortKey | PK,sortKey",
            "SELECT PK FROM FgacTable WHERE PK = ? | PK",
            "SELECT PK FROM FgacTable WHERE PK = hidden | PK,hidden",
            "SELECT PK FROM FgacTable WHERE PK <> document.child | PK,document",
            "SELECT PK FROM FgacTable WHERE PK IN ['a', hidden] | PK,hidden",
            "SELECT PK FROM FgacTable WHERE PK BETWEEN payload AND hidden | PK,payload,hidden",
            "SELECT PK FROM FgacTable WHERE begins_with(PK, hidden) | PK,hidden"
    })
    void partiqlAttributesIncludeSelectedAndPredicatePaths(String statement, String expected) {
        JsonNode body = mapper.createObjectNode().put("Statement", statement)
                .set("Parameters", statement.contains("?") ? json("[{\"S\":\"one\"}]") : json("[]"));
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract("dynamodb:PartiQLSelect", body, table);
        assertEquals(List.of(expected.split(",")), result.attributes());
        assertNull(result.select());
    }

    /** AWS's emulator authorizes a PartiQL statement with no selection, whatever it projects. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"SELECT * FROM FgacTable", "SELECT PK FROM FgacTable",
            "SELECT * FROM \"FgacTable\".\"by-value\""})
    void aPartiqlStatementGivesNoSelection(String statement) {
        assertNull(DynamoDbConditionKeys.extract("dynamodb:PartiQLSelect",
                mapper.createObjectNode().put("Statement", statement), table).select());
    }

    @Test
    void partiqlAttributesTakeAParameterMemberSetToNullAsAbsent() {
        JsonNode body = mapper.createObjectNode().put("Statement", "SELECT payload FROM FgacTable WHERE PK = ?")
                .set("Parameters", json("[{\"S\":\"one\",\"N\":null}]"));

        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract("dynamodb:PartiQLSelect", body, table);

        assertEquals(List.of("payload", "PK"), result.attributes());
        assertTrue(body.at("/Parameters/0").has("N"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "GetItem | {} | ALL_ATTRIBUTES",
            "GetItem | {\"ProjectionExpression\":\"PK\"} | SPECIFIC_ATTRIBUTES",
            "BatchGetItem | {\"RequestItems\":{\"FgacTable\":{\"Keys\":[]}}} | ALL_ATTRIBUTES",
            "BatchGetItem | {\"RequestItems\":{\"FgacTable\":{\"Keys\":[],\"AttributesToGet\":[\"PK\"]}}} | SPECIFIC_ATTRIBUTES",
            "Query | {} | ALL_ATTRIBUTES",
            "Scan | {} | ALL_ATTRIBUTES",
            "Query | {\"IndexName\":\"by-value\"} | ALL_PROJECTED_ATTRIBUTES",
            "Scan | {\"IndexName\":\"by-value\"} | ALL_PROJECTED_ATTRIBUTES",
            "Query | {\"ProjectionExpression\":\"PK\"} | SPECIFIC_ATTRIBUTES",
            "Scan | {\"ProjectionExpression\":\"PK\"} | SPECIFIC_ATTRIBUTES",
            "Query | {\"AttributesToGet\":[\"PK\"]} | SPECIFIC_ATTRIBUTES",
            "Scan | {\"AttributesToGet\":[\"PK\"]} | SPECIFIC_ATTRIBUTES",
            "Query | {\"Select\":\"COUNT\",\"ProjectionExpression\":\"PK\"} | COUNT",
            "Scan | {\"Select\":\"ALL_ATTRIBUTES\",\"IndexName\":\"by-value\"} | ALL_ATTRIBUTES",
            "Query | {\"Select\":\"invalid\"} | invalid"
    })
    void selectionDefaultsMatchTheReadShape(String action, String body, String expected) {
        assertEquals(expected, DynamoDbConditionKeys.extract("dynamodb:" + action, json(body), table).select());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Query | {\"ProjectionExpression\":\"\"} | ALL_ATTRIBUTES",
            "Scan | {\"ProjectionExpression\":\"   \"} | ALL_ATTRIBUTES",
            "Query | {\"AttributesToGet\":[]} | ALL_ATTRIBUTES",
            "Scan | {\"AttributesToGet\":[]} | ALL_ATTRIBUTES",
            "Query | {\"ProjectionExpression\":null} | ALL_ATTRIBUTES",
            "Scan | {\"AttributesToGet\":null} | ALL_ATTRIBUTES",
            "Query | {\"IndexName\":\"by-value\",\"ProjectionExpression\":\"\"} | ALL_PROJECTED_ATTRIBUTES",
            "Scan | {\"IndexName\":\"by-value\",\"AttributesToGet\":[]} | ALL_PROJECTED_ATTRIBUTES",
            "Query | {\"ProjectionExpression\":\"PK\"} | SPECIFIC_ATTRIBUTES",
            "Scan | {\"AttributesToGet\":[\"PK\"]} | SPECIFIC_ATTRIBUTES",
            "Query | {\"Select\":\"COUNT\",\"AttributesToGet\":[]} | COUNT"
    })
    void emptyProjectionMembersRetainTheDefaultSelection(String action, String body, String expected) {
        assertEquals(expected, DynamoDbConditionKeys.extract("dynamodb:" + action, json(body), table).select());
    }

    @BeforeEach
    void setUp() {
        table = new TableDefinition();
        table.setTableName("FgacTable");
        table.setKeySchema(List.of(
                new KeySchemaElement("PK", "HASH"),
                new KeySchemaElement("SK", "RANGE")));
    }

    private JsonNode json(String raw) {
        try {
            return mapper.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A 2011-12-05 request gives no keys: no generated table reads its members, so a policy's {@code Null} guard holds
     * it out where a 2012-08-10 request carrying the same members is read.
     */
    @Test
    void aLegacyRequestGivesNoKeys() {
        assertTrue(DynamoDbConditionKeys.legacy().conditionKeys().isEmpty());
        String query = "{\"TableName\":\"missing\",\"ReturnConsumedCapacity\":\"INDEXES\"}";
        assertEquals(List.of("INDEXES"), DynamoDbConditionKeys.extract("dynamodb:Query", json(query), null)
                .conditionKeys().get("dynamodb:ReturnConsumedCapacity"));
    }

    @Test
    void getItemExposesTheKeyValueAndTheKeyAttributeNames() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:GetItem",
                json("""
                    {"TableName":"FgacTable",
                     "Key":{"PK":{"S":"USER_alice"},"SK":{"S":"profile"}}}"""),
                table);

        assertEquals(List.of("USER_alice"), result.leadingKeys());
        assertEquals(List.of("PK", "SK"), result.attributes());
        assertEquals("ALL_ATTRIBUTES", result.select());
    }

    @Test
    void putItemExposesTheItemPartitionKeyAndEveryItemAttribute() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:PutItem",
                json("""
                    {"TableName":"FgacTable",
                     "Item":{"PK":{"S":"USER_alice"},"SK":{"S":"profile"},"email":{"S":"a@b.c"}}}"""),
                table);

        assertEquals(List.of("USER_alice"), result.leadingKeys());
        assertEquals(List.of("PK", "SK", "email"), result.attributes());
    }

    @Test
    void updateItemExposesTheKeyValueAndTheUpdateExpressionTargets() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:UpdateItem",
                json("""
                    {"TableName":"FgacTable",
                      "Key":{"PK":{"S":"USER_alice"},"SK":{"S":"profile"}},
                     "UpdateExpression":"SET #e = :e REMOVE nickname",
                     "ExpressionAttributeNames":{"#e":"email"},
                     "ExpressionAttributeValues":{":e":{"S":"a@b.c"}}}"""),
                table);

        assertEquals(List.of("USER_alice"), result.leadingKeys());
        assertTrue(result.attributes().contains("PK"), result.attributes().toString());
        assertTrue(result.attributes().contains("email"), result.attributes().toString());
        assertTrue(result.attributes().contains("nickname"), result.attributes().toString());
    }

    @Test
    void deleteItemExposesTheKeyValue() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:DeleteItem",
                json("""
                    {"TableName":"FgacTable","Key":{"PK":{"S":"USER_bob"},"SK":{"S":"profile"}}}"""),
                table);

        assertEquals(List.of("USER_bob"), result.leadingKeys());
    }

    @Test
    void queryResolvesTheLeadingKeyFromTheKeyConditionExpressionAndCarriesSelect() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:Query",
                json("""
                    {"TableName":"FgacTable",
                     "KeyConditionExpression":"PK = :v AND SK > :s",
                     "ExpressionAttributeValues":{":v":{"S":"USER_alice"},":s":{"S":"2020"}},
                     "ProjectionExpression":"email, #n",
                     "ExpressionAttributeNames":{"#n":"nickname"},
                     "Select":"SPECIFIC_ATTRIBUTES"}"""),
                table);

        assertEquals(List.of("USER_alice"), result.leadingKeys());
        assertEquals("SPECIFIC_ATTRIBUTES", result.select());
        assertTrue(result.attributes().contains("email"), result.attributes().toString());
        assertTrue(result.attributes().contains("nickname"), result.attributes().toString());
    }

    @Test
    void queryResolvesAnAliasedPartitionKey() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:Query",
                json("""
                    {"TableName":"FgacTable",
                     "KeyConditionExpression":"#p = :v",
                     "ExpressionAttributeNames":{"#p":"PK"},
                     "ExpressionAttributeValues":{":v":{"S":"USER_alice"}}}"""),
                table);

        assertEquals(List.of("USER_alice"), result.leadingKeys());
    }

    @Test
    void batchGetItemExposesEveryRequestedKey() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:BatchGetItem",
                json("""
                    {"RequestItems":{"FgacTable":{"Keys":[
                       {"PK":{"S":"USER_alice"},"SK":{"S":"a"}},
                       {"PK":{"S":"USER_alice_2"},"SK":{"S":"b"}},
                       {"PK":{"S":"USER_bob"},"SK":{"S":"c"}}]}}}"""),
                table);

        assertEquals(List.of("USER_alice", "USER_alice_2", "USER_bob"), result.leadingKeys());
    }

    @Test
    void batchWriteItemExposesPutAndDeleteKeys() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:BatchWriteItem",
                json("""
                    {"RequestItems":{"FgacTable":[
                       {"PutRequest":{"Item":{"PK":{"S":"USER_alice"},"SK":{"S":"a"}}}},
                       {"DeleteRequest":{"Key":{"PK":{"S":"USER_bob"},"SK":{"S":"b"}}}}]}}"""),
                table);

        assertEquals(List.of("USER_alice", "USER_bob"), result.leadingKeys());
    }

    @Test
    void nullTableYieldsNoLeadingKeysAndDoesNotThrow() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:GetItem",
                json("""
                    {"TableName":"FgacTable","Key":{"PK":{"S":"USER_alice"}}}"""),
                null);

        assertTrue(result.leadingKeys().isEmpty());
        assertEquals(List.of("PK"), result.attributes());
    }

    @Test
    void aKeyMissingThePartitionAttributeYieldsNoLeadingKeys() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:GetItem",
                json("""
                    {"TableName":"FgacTable","Key":{"SK":{"S":"profile"}}}"""),
                table);

        assertTrue(result.leadingKeys().isEmpty());
    }

    @Test
    void nullBodyYieldsAnEmptyResult() {
        DynamoDbConditionKeys.Result result =
                DynamoDbConditionKeys.extract("dynamodb:GetItem", null, table);

        assertTrue(result.leadingKeys().isEmpty());
        assertTrue(result.attributes().isEmpty());
        assertNull(result.select());
    }

    @Test
    void queryCollectsLiteralAttributeNamesFromAFilterExpression() {
        // A projection of only allowed attributes must not hide a filter on a forbidden one.
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:Query",
                json("""
                    {"TableName":"FgacTable",
                     "KeyConditionExpression":"PK = :v",
                     "ExpressionAttributeValues":{":v":{"S":"USER_alice"},":x":{"S":"y"}},
                     "FilterExpression":"ssn = :x",
                     "ProjectionExpression":"email"}"""),
                table);

        assertTrue(result.attributes().contains("ssn"), result.attributes().toString());
        assertTrue(result.attributes().contains("email"), result.attributes().toString());
        assertTrue(result.attributes().contains("PK"), result.attributes().toString());
    }

    @Test
    void getItemLeavesAProjectionWithAListIndexRootUnresolved() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:GetItem",
                json("""
                    {"TableName":"FgacTable",
                     "Key":{"PK":{"S":"USER_alice"},"SK":{"S":"profile"}},
                     "ProjectionExpression":"email, [0]"}"""),
                table);

        assertEquals(List.of("PK", "SK"), result.attributes());
    }

    @Test
    void putItemCollectsLiteralAttributeNamesFromAConditionExpression() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:PutItem",
                json("""
                    {"TableName":"FgacTable",
                     "Item":{"PK":{"S":"USER_alice"},"SK":{"S":"profile"}},
                     "ConditionExpression":"attribute_not_exists(locked)"}"""),
                table);

        assertTrue(result.attributes().contains("locked"), result.attributes().toString());
    }

    @Test
    void queryResolvesTheLeadingKeyFromALegacyKeyConditionsMap() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:Query",
                json("""
                    {"TableName":"FgacTable",
                     "KeyConditions":{"PK":{"ComparisonOperator":"EQ",
                        "AttributeValueList":[{"S":"USER_alice"}]}}}"""),
                table);

        assertEquals(List.of("USER_alice"), result.leadingKeys());
        assertTrue(result.attributes().contains("PK"), result.attributes().toString());
    }

    /**
     * A legacy key condition map pins the partition as AWS's emulator reads an entry of it: by the partition key's
     * entry whose comparison is the one comparing equal, to its first operand.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"PK\":{\"ComparisonOperator\":\"EQ\",\"AttributeValueList\":[{\"S\":\"me\"},{\"S\":\"x\"}]}} | me",
            "{\"PK\":{\"ComparisonOperator\":\"BEGINS_WITH\",\"AttributeValueList\":[{\"S\":\"mine\"}]}} | ''",
            "{\"PK\":{\"ComparisonOperator\":\"EQ\",\"AttributeValueList\":[]}} | ''",
            "{\"PK\":{\"ComparisonOperator\":\"EQ\"}} | ''",
            "{\"SK\":{\"ComparisonOperator\":\"EQ\",\"AttributeValueList\":[{\"S\":\"a\"}]}} | ''"
    })
    void aLegacyKeyConditionPinsThePartitionByItsEqualEntry(String conditions, String expected) {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract("dynamodb:Query",
                mapper.createObjectNode().put("TableName", "FgacTable").set("KeyConditions", json(conditions)), table);

        assertEquals(expected.isEmpty() ? List.of() : List.of(expected), result.leadingKeys());
    }

    @Test
    void attributesToGetAreExposed() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:GetItem",
                json("""
                    {"TableName":"FgacTable","Key":{"PK":{"S":"USER_alice"}},
                     "AttributesToGet":["email","nickname"]}"""),
                table);

        assertTrue(result.attributes().contains("email"), result.attributes().toString());
        assertTrue(result.attributes().contains("nickname"), result.attributes().toString());
    }

    @Test
    void queryAgainstGsiResolvesGsiPartitionKeyAsLeadingKey() {
        GlobalSecondaryIndex gsi = new GlobalSecondaryIndex();
        gsi.setIndexName("EmailGSI");
        gsi.setKeySchema(List.of(
                new KeySchemaElement("GSI_PK", "HASH"),
                new KeySchemaElement("GSI_SK", "RANGE")));
        table.setGlobalSecondaryIndexes(List.of(gsi));

        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:Query",
                json("""
                    {"TableName":"FgacTable",
                     "IndexName":"EmailGSI",
                     "KeyConditionExpression":"GSI_PK = :email",
                     "ExpressionAttributeValues":{":email":{"S":"alice@example.com"}}}"""),
                table);

        assertEquals(List.of("alice@example.com"), result.leadingKeys());
        assertTrue(result.attributes().contains("GSI_PK"), result.attributes().toString());
    }

    /** A legacy key condition on an index pins that index's partition key, as a key condition expression does. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "GSI_PK | alice@example.com",
            "PK | ''"
    })
    void aLegacyKeyConditionOnAGsiPinsTheIndexPartitionKey(String attribute, String expected) {
        GlobalSecondaryIndex gsi = new GlobalSecondaryIndex();
        gsi.setIndexName("EmailGSI");
        gsi.setKeySchema(List.of(
                new KeySchemaElement("GSI_PK", "HASH"),
                new KeySchemaElement("GSI_SK", "RANGE")));
        table.setGlobalSecondaryIndexes(List.of(gsi));

        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:Query",
                json("""
                    {"TableName":"FgacTable",
                     "IndexName":"EmailGSI",
                     "KeyConditions":{"%s":{"ComparisonOperator":"EQ",
                        "AttributeValueList":[{"S":"alice@example.com"}]}}}""".formatted(attribute)),
                table);

        assertEquals(expected.isEmpty() ? List.of() : List.of(expected), result.leadingKeys());
    }

    @Test
    void queryAgainstLsiResolvesTablePartitionKeyAsLeadingKey() {
        LocalSecondaryIndex lsi = new LocalSecondaryIndex();
        lsi.setIndexName("CreatedLSI");
        lsi.setKeySchema(List.of(
                new KeySchemaElement("PK", "HASH"),
                new KeySchemaElement("CreatedAt", "RANGE")));
        table.setLocalSecondaryIndexes(List.of(lsi));

        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:Query",
                json("""
                    {"TableName":"FgacTable",
                     "IndexName":"CreatedLSI",
                     "KeyConditionExpression":"PK = :pk",
                     "ExpressionAttributeValues":{":pk":{"S":"USER_alice"}}}"""),
                table);

        assertEquals(List.of("USER_alice"), result.leadingKeys());
        assertTrue(result.attributes().contains("PK"), result.attributes().toString());
    }

    @Test
    void updateItemExposesReadOperandsAndTargetsFromUpdateExpression() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:UpdateItem",
                json("""
                    {"TableName":"FgacTable",
                     "Key":{"PK":{"S":"USER_alice"},"SK":{"S":"profile"}},
                     "UpdateExpression":"SET total = price + :tax, history = list_append(oldHistory, :entry), city = if_not_exists(fallbackCity, :def) REMOVE oldFlag, tags[0] ADD score :pts DELETE categories :cat",
                     "ExpressionAttributeValues":{":tax":{"N":"5"},":entry":{"S":"login"},":def":{"S":"HN"},":pts":{"N":"1"},":cat":{"SS":["old"]}}}"""),
                table);

        assertEquals(List.of("USER_alice"), result.leadingKeys());
        assertTrue(result.attributes().contains("total"), result.attributes().toString());
        assertTrue(result.attributes().contains("price"), result.attributes().toString());
        assertTrue(result.attributes().contains("history"), result.attributes().toString());
        assertTrue(result.attributes().contains("oldHistory"), result.attributes().toString());
        assertTrue(result.attributes().contains("city"), result.attributes().toString());
        assertTrue(result.attributes().contains("fallbackCity"), result.attributes().toString());
        assertTrue(result.attributes().contains("oldFlag"), result.attributes().toString());
        assertTrue(result.attributes().contains("tags"), result.attributes().toString());
        assertTrue(result.attributes().contains("score"), result.attributes().toString());
        assertTrue(result.attributes().contains("categories"), result.attributes().toString());
    }

    @Test
    void updateItemDoesNotExposeNestedAttributeNamesAsTopLevelAttributes() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:UpdateItem",
                json("""
                    {"TableName":"FgacTable",
                     "Key":{"PK":{"S":"USER_alice"}},
                     "UpdateExpression":"SET #a.subfield = :v, nested[0].detail = :d",
                     "ExpressionAttributeNames":{"#a":"actualTop"},
                     "ExpressionAttributeValues":{":v":{"S":"val"},":d":{"S":"detail"}}}"""),
                table);

        assertTrue(result.attributes().contains("actualTop"), result.attributes().toString());
        assertTrue(result.attributes().contains("nested"), result.attributes().toString());
        assertFalse(result.attributes().contains("subfield"), result.attributes().toString());
        assertFalse(result.attributes().contains("detail"), result.attributes().toString());
    }

    @Test
    void legacyAttributeUpdatesAndExpectedAreExposedAsAttributes() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:UpdateItem",
                json("""
                    {"TableName":"FgacTable",
                     "Key":{"PK":{"S":"USER_alice"}},
                     "AttributeUpdates":{"status":{"Action":"PUT","Value":{"S":"active"}}},
                     "Expected":{"version":{"ComparisonOperator":"EQ","AttributeValueList":[{"N":"1"}]}}}"""),
                table);

        assertTrue(result.attributes().contains("status"), result.attributes().toString());
        assertTrue(result.attributes().contains("version"), result.attributes().toString());
    }

    @Test
    void scanExposesLegacyScanFilterAttributes() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(
                "dynamodb:Scan",
                json("""
                    {"TableName":"FgacTable",
                     "ScanFilter":{"inStock":{"ComparisonOperator":"EQ","AttributeValueList":[{"BOOL":true}]}}}"""),
                table);

        assertTrue(result.attributes().contains("inStock"), result.attributes().toString());
    }

    /** A read continuing from a key names that key's attributes, as botocore types its members as attribute names. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"dynamodb:Query", "dynamodb:Scan"})
    void aReadNamesTheAttributesOfTheKeyItStartsFrom(String action) {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(action, json("""
                {"TableName":"FgacTable","ExclusiveStartKey":{"PK":{"S":"USER_alice"},"lastSeen":{"N":"1"}}}"""),
                table);

        assertEquals(List.of("PK", "lastSeen"), result.attributes());
    }

    /** Every kind of statement names the top-level attributes it reads or writes, not a nested one. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "dynamodb:PartiQLInsert | INSERT INTO FgacTable VALUE {'PK': 'mine', 'payload': 'x'} | PK,payload",
            "dynamodb:PartiQLUpdate | UPDATE FgacTable SET total = price + 1 SET doc.child = 'x' REMOVE oldFlag "
                    + "WHERE PK = 'mine' | total,price,doc,oldFlag,PK",
            "dynamodb:PartiQLUpdate | UPDATE FgacTable SET history = list_append(oldHistory, ['a']) "
                    + "WHERE PK = 'mine' | history,oldHistory,PK",
            "dynamodb:PartiQLDelete | DELETE FROM FgacTable WHERE PK = 'mine' AND hidden = 'x' | PK,hidden",
            "dynamodb:PartiQLSelect | SELECT payload FROM FgacTable WHERE PK = 'mine' ORDER BY SK | payload,PK,SK",
            "dynamodb:PartiQLSelect | EXISTS(SELECT * FROM FgacTable WHERE PK = 'mine' AND hidden = 'x') | PK,hidden"
    })
    void aStatementOfEveryKindNamesTheAttributesItReadsOrWrites(String action, String statement, String expected) {
        assertEquals(List.of(expected.split(",")), DynamoDbConditionKeys.extract(action,
                mapper.createObjectNode().put("Statement", statement), table).attributes());
    }

    /**
     * A transaction's condition check names its key's attributes and those its condition reads, its tokens resolved by
     * the names beside it, as a direct write's would.
     */
    @Test
    void aTransactionsConditionCheckNamesItsKeyAndTheAttributesItsConditionReads() {
        Map<String, List<String>> keys = DynamoDbConditionKeys.partConditionKeys("dynamodb:ConditionCheckItem",
                "TransactWriteItems", json("""
                        {"TableName":"FgacTable","Key":{"PK":{"S":"mine"}},
                         "ConditionExpression":"attribute_exists(#v) AND hidden = :x",
                         "ExpressionAttributeNames":{"#v":"version"},
                         "ExpressionAttributeValues":{":x":{"S":"y"}}}"""), json("{}"), name -> table, "us-east-1");

        assertEquals(List.of("version", "PK", "hidden"), keys.get("dynamodb:Attributes"));
    }

    /**
     * A malformed expression names no attributes, as its parser refuses it the way the handler then refuses the
     * request; the names the request's other members hold are still given.
     */
    @Test
    void aMalformedExpressionNamesNoneAsTheHandlerRefusesIt() {
        assertEquals(List.of("PK"), DynamoDbConditionKeys.extract("dynamodb:GetItem",
                json("{\"Key\":{\"PK\":{\"S\":\"mine\"}},\"ProjectionExpression\":\"a,,b\"}"), table).attributes());
        assertEquals(List.of("PK"), DynamoDbConditionKeys.extract("dynamodb:PutItem",
                json("{\"Item\":{\"PK\":{\"S\":\"mine\"}},\"ConditionExpression\":\"a = \"}"), table).attributes());
        assertEquals(List.of("PK"), DynamoDbConditionKeys.extract("dynamodb:UpdateItem",
                json("{\"Key\":{\"PK\":{\"S\":\"mine\"}},\"UpdateExpression\":\"SET\"}"), table).attributes());
        assertThrows(AwsException.class, () -> ProjectionEvaluator.validateExpression("a,,b", null));
        assertThrows(AwsException.class, () -> ExpressionEvaluator.validateSyntax("a = ", "ConditionExpression"));
        assertThrows(AwsException.class, () -> DynamoDbUpdateExpressionSyntax.actions("SET"));
    }

    /** A batch's table names the attributes its own projection reads, its tokens resolved by that table's names. */
    @Test
    void aBatchTablesProjectionIsReadWithTheNamesBesideIt() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract("dynamodb:BatchGetItem", json("""
                {"RequestItems":{"FgacTable":{"Keys":[{"PK":{"S":"mine"}}],
                 "ProjectionExpression":"#p, doc.child","ExpressionAttributeNames":{"#p":"payload"}}}}"""), table);

        assertEquals(List.of("payload", "PK", "doc"), result.attributes());
    }

    /** A rule reads each form a path holds names in: a name itself, a map's keys, a list's members, a map's values. */
    @Test
    void aRuleReadsTheNamesEachPathHoldsInItsForm() {
        JsonNode rule = json("""
                {"names":[{"path":"Single","form":"name"},{"path":"Map","form":"keys"},
                          {"path":"Parts.*.List","form":"members"},{"path":"Names","form":"values"}],
                 "expressions":{}}""");

        assertEquals(List.of("one", "two", "three", "four", "five"), List.copyOf(DynamoDbConditionKeys.namedAttributes(
                rule, json("""
                        {"Single":"one","Map":{"two":{"S":"x"}},"Parts":[{"List":["three"]},{"List":["four",1]}],
                         "Names":{"#n":"five"}}"""))));
        assertEquals(List.of(), List.copyOf(DynamoDbConditionKeys.namedAttributes(rule, json("""
                {"Single":{"S":"x"},"Map":["a"],"Parts":{"List":"b"},"Names":["c"]}"""))));
    }

    @Test
    void aLoneSurrogateKeyIsAuthorizedAsTheKeyItIsReadAs() {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract("dynamodb:GetItem",
                json("{\"Key\":{\"PK\":{\"S\":\"\\ud800\"}}}"), table);

        assertEquals(List.of("?"), result.leadingKeys());
    }

    /**
     * Each table's request is the batch with that table's entry alone, sharing the batch's other members rather than
     * copying the whole body for every table, and leaving the batch as it was.
     */
    @Test
    void aBatchTablesRequestSharesTheBatchsOtherMembers() throws Exception {
        JsonNode batch = JacksonConfig.jsonMapper().readTree("""
                {"RequestItems":{"orders":{"Keys":[{"pk":{"S":"o-1"}}]},"other":{"Keys":[{"id":{"S":"x"}}]}},
                 "ReturnConsumedCapacity":"TOTAL","Extra":{"nested":true}}""");

        JsonNode orders = DynamoDbConditionKeys.batchTableRequest("dynamodb:BatchGetItem", batch, "orders");

        assertEquals(1, orders.path("RequestItems").size());
        assertTrue(orders.path("RequestItems").has("orders"));
        assertSame(batch.get("Extra"), orders.get("Extra"));
        assertSame(batch.path("RequestItems").get("orders"), orders.path("RequestItems").get("orders"));
        assertEquals(2, batch.path("RequestItems").size());
    }

    /**
     * AWS's emulator addresses a statement's partitions by what it does: the item an INSERT stores, the partition the
     * top-level conjunction of a filter pins, none for a filter pinning none.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE PK = 'mine' | mine",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE PK = ? AND payload = 'x' | given",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE (PK = 'mine' AND SK = 'a') AND payload = 1 | mine",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE PK = 'mine' AND PK = 'other' | mine",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE PK = 'mine' OR PK = 'other' | ''",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE PK = true | ''",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE PK = 1.50 | 1.5",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE PK = 1e999999 | ''",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE PK IN ['mine', 'other'] | ''",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE payload = 'mine' | ''",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable | ''",
            "dynamodb:PartiQLInsert | INSERT INTO FgacTable VALUE {'PK': 'mine', 'SK': 'a'} | mine",
            "dynamodb:PartiQLInsert | INSERT INTO FgacTable VALUE {'PK': ?, 'SK': 'a'} | given",
            "dynamodb:PartiQLInsert | INSERT INTO FgacTable VALUE {'SK': 'a'} | ''",
            "dynamodb:PartiQLUpdate | UPDATE FgacTable SET payload = 'x' WHERE PK = 'mine' AND SK = 'a' | mine",
            "dynamodb:PartiQLDelete | DELETE FROM FgacTable WHERE PK = 'mine' AND SK = 'a' | mine"
    })
    void aStatementAddressesThePartitionsItNames(String action, String statement, String expected) {
        JsonNode body = mapper.createObjectNode().put("Statement", statement)
                .set("Parameters", statement.contains("?") ? json("[{\"S\":\"given\"}]") : json("[]"));

        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract(action, body, table);

        assertEquals(expected.isEmpty() ? List.of() : List.of(expected), result.leadingKeys());
    }

    /** A statement reading an index pins that index's partition, as a query of it does. */
    @Test
    void aStatementOnAnIndexAddressesTheIndexsPartition() {
        GlobalSecondaryIndex gsi = new GlobalSecondaryIndex();
        gsi.setIndexName("EmailGSI");
        gsi.setKeySchema(List.of(new KeySchemaElement("GSI_PK", "HASH")));
        table.setGlobalSecondaryIndexes(List.of(gsi));

        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract("dynamodb:PartiQLSelect", json("""
                {"Statement":"SELECT * FROM \\"FgacTable\\".\\"EmailGSI\\" WHERE GSI_PK = 'a@b.c' AND PK = 'x'"}"""),
                table);

        assertEquals(List.of("a@b.c"), result.leadingKeys());
    }

    /** A statement's table is the one it names, as DynamoDB executes it, whatever {@code TableName} it carries. */
    @Test
    void aRequestActsOnTheTableItsStatementOrTableNameNames() {
        assertEquals("FgacTable", DynamoDbConditionKeys.requestTable("dynamodb:PartiQLSelect",
                json("{\"Statement\":\"SELECT * FROM FgacTable WHERE PK = 'mine'\"}")));
        assertEquals("FgacTable", DynamoDbConditionKeys.requestTable("dynamodb:PartiQLInsert",
                json("{\"TableName\":\"Other\",\"Statement\":\"INSERT INTO FgacTable VALUE {'PK': 'x'}\"}")));
        assertNull(DynamoDbConditionKeys.requestTable("dynamodb:PartiQLSelect", json("{\"TableName\":\"Other\"}")));
        assertEquals("FgacTable", DynamoDbConditionKeys.requestTable("dynamodb:GetItem",
                json("{\"TableName\":\" FgacTable \",\"Statement\":\"SELECT * FROM Other\"}")));
        assertNull(DynamoDbConditionKeys.requestTable("dynamodb:GetItem", json("{\"TableName\":\" \"}")));
    }

    /** One key whose partition has no text leaves the batch's partitions unknown, so it gives none. */
    @Test
    void aBatchWithAKeyNamingNoPartitionGivesNone() {
        assertEquals(List.of(), DynamoDbConditionKeys.extract("dynamodb:BatchGetItem", json("""
                {"RequestItems":{"FgacTable":{"Keys":[{"PK":{"S":"mine"}},{"SK":{"S":"a"}}]}}}"""), table)
                .leadingKeys());
        assertEquals(List.of(), DynamoDbConditionKeys.extract("dynamodb:BatchWriteItem", json("""
                {"RequestItems":{"FgacTable":[{"PutRequest":{"Item":{"PK":{"S":"mine"}}}},
                 {"DeleteRequest":{"Key":{"PK":{"BOOL":true}}}}]}}"""), table).leadingKeys());
    }

    /** A transaction's {@code EXISTS} check addresses the partition its inner {@code SELECT} pins. */
    @Test
    void aTransactionsExistsCheckAddressesThePartitionItPins() {
        JsonNode statement = json("""
                {"Statement":"EXISTS(SELECT * FROM FgacTable WHERE PK = ? AND SK = 'a')",
                 "Parameters":[{"S":"mine"}]}""");

        assertEquals(List.of("mine"), DynamoDbConditionKeys.partConditionKeys("dynamodb:PartiQLSelect",
                "ExecuteTransaction", statement, json("{}"), name -> table, "us-east-1")
                .get("dynamodb:LeadingKeys"));
    }

    /**
     * A number is given in the canonical form DynamoDB stores it in, so each spelling of one figure addresses its
     * partition alike; a binary as the standard base64 of its bytes; a value of no key type, or no value of its type,
     * names none.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"N\":\"12345.0\"} | 12345",
            "{\"N\":\"0012.500\"} | 12.5",
            "{\"N\":\"1E+2\"} | 100",
            "{\"N\":\"-0.0\"} | 0",
            "{\"N\":\"0.000001\"} | 0.000001",
            "{\"N\":\"not-a-number\"} | ''",
            "{\"N\":\"1E+2147483647\"} | ''",
            "{\"N\":\"1E+126\"} | ''",
            "{\"N\":\"1E-131\"} | ''",
            "{\"N\":\"-1.50E+3\"} | -1500",
            "{\"B\":\"AQID\"} | AQID",
            "{\"B\":\"AQI=\"} | AQI=",
            "{\"B\":\"not base64!\"} | ''",
            "{\"S\":\"text\"} | text",
            "{\"BOOL\":true} | ''"
    })
    void aPartitionValueIsGivenAsTheTextOfItsType(String value, String expected) {
        DynamoDbConditionKeys.Result result = DynamoDbConditionKeys.extract("dynamodb:GetItem",
                json("{\"Key\":{\"PK\":" + value + ",\"SK\":{\"S\":\"a\"}}}"), table);

        assertEquals(expected.isEmpty() ? List.of() : List.of(expected), result.leadingKeys());
    }

    /** A transaction's check is addressed as the request of its own action is, by the key it names. */
    @Test
    void aTransactionsCheckAddressesTheKeyItNames() {
        JsonNode check = json("{\"TableName\":\"FgacTable\",\"Key\":{\"PK\":{\"S\":\"mine\"},\"SK\":{\"S\":\"a\"}},"
                + "\"ConditionExpression\":\"attribute_exists(PK)\"}");

        assertEquals(List.of("mine"), DynamoDbConditionKeys.partConditionKeys("dynamodb:ConditionCheckItem",
                "TransactWriteItems", check, json("{}"), name -> table, "us-east-1").get("dynamodb:LeadingKeys"));
    }

    /**
     * A transaction's write item names the transaction it is performed inside, the developer guide's example giving
     * a check that key too, returns on a failed condition what it asks for, {@code NONE} where it asks for nothing,
     * and reports the capacity the whole transaction asks for.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "dynamodb:ConditionCheckItem | {\"ReturnValuesOnConditionCheckFailure\":\"ALL_OLD\"} | ALL_OLD",
            "dynamodb:PutItem | {} | NONE",
            "dynamodb:PutItem | {\"ReturnValuesOnConditionCheckFailure\":null} | NONE",
            "dynamodb:DeleteItem | {} | NONE",
            "dynamodb:UpdateItem | {\"ReturnValuesOnConditionCheckFailure\":\"ALL_OLD\"} | ALL_OLD"
    })
    void aTransactionsWriteItemCarriesItsTransactionsKeys(String action, String item, String returned) {
        Map<String, List<String>> keys = DynamoDbConditionKeys.partConditionKeys(action, "TransactWriteItems",
                json(item), json("{\"ReturnConsumedCapacity\":\"TOTAL\",\"ReturnValues\":\"ALL_NEW\"}"),
                name -> table, "us-east-1");

        assertEquals(List.of("TransactWriteItems"), keys.get("dynamodb:EnclosingOperation"));
        assertEquals(List.of(returned), keys.get("dynamodb:ReturnValues"));
        assertEquals(List.of("TOTAL"), keys.get("dynamodb:ReturnConsumedCapacity"));
    }

    /** A transaction's read names the transaction, its own selection, and the capacity the transaction asks for. */
    @Test
    void aTransactionsReadCarriesItsSelectionAndItsTransactionsKeys() {
        JsonNode whole = json("{\"TableName\":\"FgacTable\",\"Key\":{\"PK\":{\"S\":\"mine\"}}}");
        JsonNode projected = json("{\"TableName\":\"FgacTable\",\"Key\":{\"PK\":{\"S\":\"mine\"}},"
                + "\"ProjectionExpression\":\"payload\"}");

        Map<String, List<String>> keys = DynamoDbConditionKeys.partConditionKeys("dynamodb:GetItem",
                "TransactGetItems", whole, json("{}"), name -> table, "us-east-1");

        assertEquals(List.of("TransactGetItems"), keys.get("dynamodb:EnclosingOperation"));
        assertEquals(List.of("ALL_ATTRIBUTES"), keys.get("dynamodb:Select"));
        assertEquals(List.of("mine"), keys.get("dynamodb:LeadingKeys"));
        assertFalse(keys.containsKey("dynamodb:ReturnConsumedCapacity"));
        assertEquals(List.of("SPECIFIC_ATTRIBUTES"), DynamoDbConditionKeys.partConditionKeys("dynamodb:GetItem",
                "TransactGetItems", projected, json("{\"ReturnConsumedCapacity\":\"INDEXES\"}"), name -> table,
                "us-east-1").get("dynamodb:Select"));
    }

    /**
     * A batch's statement names the batch, as a transaction's names the transaction, and a write's returns on a failed
     * condition what it asks for; a statement of the request itself names no operation it is performed inside.
     */
    @Test
    void aStatementPartNamesTheOperationItIsPerformedInside() {
        JsonNode delete = json("{\"Statement\":\"DELETE FROM FgacTable WHERE PK = 'mine' AND SK = 'a'\"}");

        Map<String, List<String>> batch = DynamoDbConditionKeys.partConditionKeys("dynamodb:PartiQLDelete",
                "BatchExecuteStatement", delete, json("{}"), name -> table, "us-east-1");
        Map<String, List<String>> direct = DynamoDbConditionKeys.extract("dynamodb:PartiQLDelete", json("""
                {"Statement":"DELETE FROM FgacTable WHERE PK = 'mine' AND SK = 'a'",
                 "ReturnValuesOnConditionCheckFailure":"ALL_OLD"}"""), table).conditionKeys();

        assertEquals(List.of("BatchExecuteStatement"), batch.get("dynamodb:EnclosingOperation"));
        assertEquals(List.of("NONE"), batch.get("dynamodb:ReturnValues"));
        assertEquals(List.of("ExecuteTransaction"), DynamoDbConditionKeys.partConditionKeys("dynamodb:PartiQLDelete",
                "ExecuteTransaction", delete, json("{}"), name -> table, "us-east-1")
                .get("dynamodb:EnclosingOperation"));
        assertFalse(direct.containsKey("dynamodb:EnclosingOperation"));
        assertEquals(List.of("ALL_OLD"), direct.get("dynamodb:ReturnValues"));
    }

    /**
     * A {@code SELECT} reads its whole source unless its filter's top-level conjunction pins the partition key of that
     * source, an index's own where it reads one; the key is given for a select alone, and none for a table not found.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable | true",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE PK = 'mine' | false",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE PK = true AND payload > 1 | false",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE PK = 'mine' OR PK = 'other' | true",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE PK IN ['mine'] | true",
            "dynamodb:PartiQLSelect | SELECT * FROM FgacTable WHERE SK = 'a' | true",
            "dynamodb:PartiQLSelect | SELECT * FROM \"FgacTable\".\"EmailGSI\" WHERE PK = 'mine' | true",
            "dynamodb:PartiQLSelect | SELECT * FROM \"FgacTable\".\"EmailGSI\" WHERE GSI_PK = 'a' | false",
            "dynamodb:PartiQLDelete | DELETE FROM FgacTable WHERE SK = 'a' | ''",
            "dynamodb:PartiQLInsert | INSERT INTO FgacTable VALUE {'PK': 'mine', 'SK': 'a'} | ''"
    })
    void aSelectReadsItsWholeSourceUnlessItPinsItsPartition(String action, String statement, String expected) {
        GlobalSecondaryIndex gsi = new GlobalSecondaryIndex();
        gsi.setIndexName("EmailGSI");
        gsi.setKeySchema(List.of(new KeySchemaElement("GSI_PK", "HASH")));
        table.setGlobalSecondaryIndexes(List.of(gsi));
        JsonNode body = mapper.createObjectNode().put("Statement", statement);

        assertEquals(expected.isEmpty() ? null : List.of(expected), DynamoDbConditionKeys.extract(action, body, table)
                .conditionKeys().get("dynamodb:FullTableScan"));
        assertEquals(expected.isEmpty() ? null : List.of(expected), DynamoDbConditionKeys.partConditionKeys(action,
                "ExecuteTransaction", body, json("{}"), name -> table, "us-east-1").get("dynamodb:FullTableScan"));
        assertNull(DynamoDbConditionKeys.extract(action, body, null).conditionKeys().get("dynamodb:FullTableScan"));
    }

    /** A transaction's {@code EXISTS} check reads its whole source as its inner {@code SELECT} would. */
    @Test
    void aTransactionsExistsCheckReadsItsWholeSourceUnlessItPinsItsPartition() {
        assertEquals(List.of("true"), DynamoDbConditionKeys.partConditionKeys("dynamodb:PartiQLSelect",
                "ExecuteTransaction", json("{\"Statement\":\"EXISTS(SELECT * FROM FgacTable WHERE SK = 'a')\"}"),
                json("{}"), name -> table, "us-east-1").get("dynamodb:FullTableScan"));
        assertEquals(List.of("false"), DynamoDbConditionKeys.partConditionKeys("dynamodb:PartiQLSelect",
                "ExecuteTransaction", json("{\"Statement\":\"EXISTS(SELECT * FROM FgacTable WHERE PK = 'x')\"}"),
                json("{}"), name -> table, "us-east-1").get("dynamodb:FullTableScan"));
    }

    /** A Scan addresses no partition of its own. */
    @Test
    void aScanAddressesNoPartition() {
        assertEquals(List.of(), DynamoDbConditionKeys.extract("dynamodb:Scan",
                json("{\"TableName\":\"FgacTable\",\"ExclusiveStartKey\":{\"PK\":{\"S\":\"x\"}}}"), table)
                .leadingKeys());
    }

}
