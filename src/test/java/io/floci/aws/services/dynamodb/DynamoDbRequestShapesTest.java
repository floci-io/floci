package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DynamoDbRequestShapesTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String UNUSED_BITS = "Invalid last non-pad Base64 character dectected";

    @Test
    void stringMemberNamesTheJsonTokenItGot() {
        assertRejected("Scan", "{\"TableName\":\"t\",\"IndexName\":5}", "NUMBER_VALUE cannot be converted to String");
        assertRejected("Scan", "{\"TableName\":\"t\",\"IndexName\":5.5}", "DECIMAL_VALUE cannot be converted to String");
        assertRejected("Scan", "{\"TableName\":\"t\",\"IndexName\":1e3}", "DECIMAL_VALUE cannot be converted to String");
        assertRejected("Scan", "{\"TableName\":\"t\",\"IndexName\":true}", "TRUE_VALUE cannot be converted to String");
        assertRejected("Scan", "{\"TableName\":\"t\",\"IndexName\":false}", "FALSE_VALUE cannot be converted to String");
        assertRejected("Scan", "{\"TableName\":\"t\",\"IndexName\":{}}", "Start of structure or map found where not expected");
        assertRejected("Scan", "{\"TableName\":\"t\",\"IndexName\":[]}", "UnknownError");
    }

    @Test
    void numericMembersAcceptAnyNumberAndNameTheirJavaType() {
        assertAccepted("Scan", "{\"TableName\":\"t\",\"Limit\":5.5}");
        assertAccepted("Scan", "{\"TableName\":\"t\",\"Limit\":99999999999}");
        assertRejected("Scan", "{\"TableName\":\"t\",\"Limit\":\"5\"}", "STRING_VALUE cannot be converted to Integer");
        assertRejected("Scan", "{\"TableName\":\"t\",\"Limit\":false}", "FALSE_VALUE cannot be converted to Integer");
        assertRejected("UpdateTable",
                "{\"TableName\":\"t\",\"ProvisionedThroughput\":{\"ReadCapacityUnits\":\"5\",\"WriteCapacityUnits\":5}}",
                "STRING_VALUE cannot be converted to Long");
        assertRejected("UpdateTableReplicaAutoScaling", "{\"TableName\":\"t\",\"ProvisionedWriteCapacityAutoScalingUpdate\":"
                + "{\"ScalingPolicyUpdate\":{\"TargetTrackingScalingPolicyConfiguration\":{\"TargetValue\":\"50\"}}}}",
                "STRING_VALUE cannot be converted to Double");
        assertAccepted("ListBackups", "{\"TimeRangeLowerBound\":1577836800}");
        assertRejected("ListBackups", "{\"TimeRangeLowerBound\":\"2020-01-01T00:00:00Z\"}",
                "STRING_VALUE cannot be converted to Date");
    }

    @Test
    void booleanMemberAcceptsItsWordsAsStrings() {
        assertAccepted("Scan", "{\"TableName\":\"t\",\"ConsistentRead\":\"false\"}");
        assertAccepted("Scan", "{\"TableName\":\"t\",\"ConsistentRead\":\"TRUE\"}");
        assertRejected("Scan", "{\"TableName\":\"t\",\"ConsistentRead\":\"abc\"}", "Unexpected token received from parser");
        assertRejected("Scan", "{\"TableName\":\"t\",\"ConsistentRead\":0}", "NUMBER_VALUE cannot be converted to Boolean");
    }

    @Test
    void blobMemberTakesOnlyAString() {
        assertRejected("PutItem", "{\"TableName\":\"t\",\"Item\":{\"a\":{\"B\":5}}}",
                "only base-64-encoded strings are convertible to bytes");
        assertRejected("PutItem", "{\"TableName\":\"t\",\"Item\":{\"a\":{\"BS\":[true]}}}",
                "only base-64-encoded strings are convertible to bytes");
    }

    @Test
    void binaryValueWithUnusedBitsSetIsRefused() {
        for (String spelling : List.of("AR==", "AAB=", "A/==")) {
            assertRejected("PutItem", "{\"TableName\":\"t\",\"Item\":{\"a\":{\"B\":\"" + spelling + "\"}}}", UNUSED_BITS);
        }
        assertAccepted("PutItem", "{\"TableName\":\"t\",\"Item\":{\"a\":{\"B\":\"AQ==\"},\"b\":{\"B\":\"AAE=\"},"
                + "\"c\":{\"B\":\"AQID\"},\"d\":{\"BS\":[\"Ag==\",\"Aw==\"]}}}");
    }

    @Test
    void misplacedBase64PaddingIsRefused() {
        for (String spelling : List.of("A===", "AA=A", "====", "=AAA", "AA==AA==", "AAA=AAA=", "AAAA====")) {
            AwsException error = assertThrows(AwsException.class, () -> DynamoDbRequestShapes.check("PutItem",
                    json("{\"TableName\":\"t\",\"Item\":{\"a\":{\"B\":\"" + spelling + "\"}}}")));
            assertEquals("SerializationException", error.getErrorCode(), spelling);
        }
        assertAccepted("PutItem", "{\"TableName\":\"t\",\"Item\":{\"a\":{\"B\":\"\"},\"b\":{\"B\":\"+/w=\"}}}");
    }

    @Test
    void everyBinaryValueOfARequestIsRead() {
        String bad = "{\"B\":\"AR==\"}";
        String table = "\"TableName\":\"t\"";
        String key = "{\"pk\":" + bad + "}";
        String condition = "\"ConditionExpression\":\"a <> :v\",\"ExpressionAttributeValues\":{\":v\":" + bad + "}";
        String filter = "{\"a\":{\"ComparisonOperator\":\"NE\",\"AttributeValueList\":[" + bad + "]}}";
        String parameters = "\"Statement\":\"SELECT * FROM t WHERE pk = ?\",\"Parameters\":[" + bad + "]";
        assertRejected("PutItem", "{" + table + ",\"Item\":{\"a\":{\"BS\":[\"AQ==\",\"AR==\"]}}}", UNUSED_BITS);
        assertRejected("PutItem", "{" + table + ",\"Item\":{\"a\":{\"L\":[{\"M\":{\"b\":" + bad + "}}]}}}", UNUSED_BITS);
        assertRejected("PutItem", "{" + table + ",\"Item\":{\"a\":{\"S\":\"x\"}}," + condition + "}", UNUSED_BITS);
        assertRejected("PutItem", "{" + table + ",\"Item\":{\"a\":{\"S\":\"x\"}},\"Expected\":{\"a\":{\"Value\":"
                + bad + "}}}", UNUSED_BITS);
        assertRejected("PutItem", "{" + table + ",\"Item\":{\"a\":{\"S\":\"x\"}},\"Expected\":" + filter + "}",
                UNUSED_BITS);
        assertRejected("UpdateItem", "{" + table + ",\"Key\":" + key + "}", UNUSED_BITS);
        assertRejected("UpdateItem", "{" + table + ",\"Key\":{\"pk\":{\"S\":\"p\"}},\"AttributeUpdates\":{\"a\":"
                + "{\"Action\":\"PUT\",\"Value\":" + bad + "}}}", UNUSED_BITS);
        assertRejected("Query", "{" + table + ",\"KeyConditions\":{\"pk\":{\"ComparisonOperator\":\"EQ\","
                + "\"AttributeValueList\":[" + bad + "]}}}", UNUSED_BITS);
        assertRejected("Query", "{" + table + ",\"QueryFilter\":" + filter + "}", UNUSED_BITS);
        assertRejected("Query", "{" + table + ",\"ExclusiveStartKey\":" + key + "}", UNUSED_BITS);
        assertRejected("Scan", "{" + table + ",\"ScanFilter\":" + filter + "}", UNUSED_BITS);
        assertRejected("Scan", "{" + table + ",\"FilterExpression\":\"a <> :v\",\"ExpressionAttributeValues\":{\":v\":"
                + bad + "}}", UNUSED_BITS);
        assertRejected("BatchGetItem", "{\"RequestItems\":{\"t\":{\"Keys\":[" + key + "]}}}", UNUSED_BITS);
        assertRejected("BatchWriteItem", "{\"RequestItems\":{\"t\":[{\"PutRequest\":{\"Item\":{\"a\":{\"L\":[" + bad
                + "]}}}}]}}", UNUSED_BITS);
        assertRejected("TransactWriteItems", "{\"TransactItems\":[{\"ConditionCheck\":{" + table
                + ",\"Key\":{\"pk\":{\"S\":\"p\"}}," + condition + "}}]}", UNUSED_BITS);
        assertRejected("ExecuteStatement", "{" + parameters + "}", UNUSED_BITS);
        assertRejected("BatchExecuteStatement", "{\"Statements\":[{" + parameters + "}]}", UNUSED_BITS);
        assertRejected("ExecuteTransaction", "{\"TransactStatements\":[{" + parameters + "}]}", UNUSED_BITS);
    }

    @Test
    void firstBadBinaryValueInBodyOrderWins() {
        String item = "{\"TableName\":\"t\",\"Item\":{\"a\":{\"B\":\"%s\"},\"b\":{\"B\":\"%s\"}}}";
        assertRejected("PutItem", item.formatted("AR==", "!!!!"), UNUSED_BITS);
        assertRejected("PutItem", item.formatted("!!!!", "AR=="), "Unexpected value type in payload");
        assertRejected("PutItem", item.formatted("YR", "AR=="),
                "Base64 encoded length is expected a multiple of 4 bytes but found: 2");
        assertRejected("PutItem", item.formatted("AR==", "YR"), UNUSED_BITS);
    }

    @Test
    void aValueWithoutItsPaddingIsReadPadded() throws Exception {
        JsonNode put = json("{\"TableName\":\"t\",\"Item\":{\"pk\":{\"B\":\"YQ\"},\"a\":{\"B\":\"YQ=\"},"
                + "\"b\":{\"BS\":[\"Ag==\",\"YWI\"]},\"c\":{\"L\":[{\"M\":{\"d\":{\"B\":\"YWJjZA\"}}}]}},"
                + "\"ConditionExpression\":\"a <> :v\",\"ExpressionAttributeValues\":{\":v\":{\"B\":\"YWJjZGU\"}}}");
        DynamoDbRequestShapes.check("PutItem", put);
        assertEquals(json("{\"TableName\":\"t\",\"Item\":{\"pk\":{\"B\":\"YQ==\"},\"a\":{\"B\":\"YQ==\"},"
                + "\"b\":{\"BS\":[\"Ag==\",\"YWI=\"]},\"c\":{\"L\":[{\"M\":{\"d\":{\"B\":\"YWJjZA==\"}}}]}},"
                + "\"ConditionExpression\":\"a <> :v\",\"ExpressionAttributeValues\":{\":v\":{\"B\":\"YWJjZGU=\"}}}"), put);

        String key = "{\"pk\":{\"B\":\"%s\"}}";
        Map<String, String> requests = Map.of(
                "GetItem", "{\"TableName\":\"t\",\"Key\":" + key + "}",
                "DeleteItem", "{\"TableName\":\"t\",\"Expected\":{\"a\":{\"Value\":{\"B\":\"%1$s\"}}},\"Key\":" + key + "}",
                "UpdateItem", "{\"TableName\":\"t\",\"Key\":" + key + ",\"AttributeUpdates\":{\"a\":"
                        + "{\"Action\":\"PUT\",\"Value\":{\"B\":\"%1$s\"}}}}",
                "Query", "{\"TableName\":\"t\",\"KeyConditions\":{\"pk\":{\"ComparisonOperator\":\"EQ\","
                        + "\"AttributeValueList\":[{\"B\":\"%1$s\"}]}},\"ExclusiveStartKey\":" + key + "}",
                "Scan", "{\"TableName\":\"t\",\"ScanFilter\":{\"a\":{\"ComparisonOperator\":\"EQ\","
                        + "\"AttributeValueList\":[{\"B\":\"%1$s\"}]}}}",
                "BatchGetItem", "{\"RequestItems\":{\"t\":{\"Keys\":[" + key + "]}}}",
                "TransactGetItems", "{\"TransactItems\":[{\"Get\":{\"TableName\":\"t\",\"Key\":" + key + "}}]}",
                "TransactWriteItems", "{\"TransactItems\":[{\"ConditionCheck\":{\"TableName\":\"t\",\"Key\":" + key
                        + ",\"ConditionExpression\":\"a = :v\",\"ExpressionAttributeValues\":{\":v\":{\"B\":\"%1$s\"}}}}]}");
        for (Map.Entry<String, String> request : requests.entrySet()) {
            JsonNode body = json(request.getValue().formatted("YQ"));
            DynamoDbRequestShapes.check(request.getKey(), body);
            assertEquals(json(request.getValue().formatted("YQ==")), body, request.getKey());
        }
    }

    @Test
    void batchWriteItemAndPartiQLRequireThePadding() {
        String length = "Base64 encoded length is expected a multiple of 4 bytes but found: 2";
        String parameters = "\"Statement\":\"SELECT * FROM t WHERE pk = ?\",\"Parameters\":[{\"B\":\"YQ\"}]";
        assertRejected("BatchWriteItem", "{\"RequestItems\":{\"t\":[{\"PutRequest\":{\"Item\":{\"a\":{\"B\":\"YQ\"}}}}]}}",
                length);
        assertRejected("BatchWriteItem", "{\"RequestItems\":{\"t\":[{\"DeleteRequest\":{\"Key\":{\"a\":{\"B\":\"YQ\"}}}}]}}",
                length);
        assertRejected("ExecuteStatement", "{" + parameters + "}", length);
        assertRejected("BatchExecuteStatement", "{\"Statements\":[{" + parameters + "}]}", length);
        assertRejected("ExecuteTransaction", "{\"TransactStatements\":[{" + parameters + "}]}", length);
    }

    @Test
    void paddingThatDoesNotHelpNamesTheLength() {
        for (String spelling : List.of("YR", "Y=", "!!", "YR=", "Y==", "YWJ", "YW!", "YWJjZ", "YWJjZB", "YWJjZGV",
                "YQ===", "YQ==YQ")) {
            assertRejected("PutItem", "{\"TableName\":\"t\",\"Item\":{\"a\":{\"B\":\"" + spelling + "\"}}}",
                    "Base64 encoded length is expected a multiple of 4 bytes but found: " + spelling.length());
        }
    }

    @Test
    void aOneCharacterValueIsTooShortOnEveryCall() {
        for (String spelling : List.of("Y", "A", "=")) {
            assertRejected("PutItem", "{\"TableName\":\"t\",\"Item\":{\"a\":{\"B\":\"" + spelling + "\"}}}",
                    "Buffer is too short for base64 encoding");
            assertRejected("BatchWriteItem", "{\"RequestItems\":{\"t\":[{\"PutRequest\":{\"Item\":{\"a\":{\"B\":\""
                    + spelling + "\"}}}}]}}", "Buffer is too short for base64 encoding");
        }
    }

    @Test
    void whenThePaddedReadFailsTooTheFirstRefusalIsNamed() {
        String item = "{\"TableName\":\"t\",\"Item\":{%s}}";
        String lengthOf2 = "Base64 encoded length is expected a multiple of 4 bytes but found: 2";
        assertRejected("PutItem", item.formatted("\"a\":{\"B\":\"YQ\"},\"b\":{\"S\":5}"), lengthOf2);
        assertRejected("PutItem", item.formatted("\"b\":{\"S\":5},\"a\":{\"B\":\"YQ\"}"),
                "NUMBER_VALUE cannot be converted to String");
        assertRejected("PutItem", item.formatted("\"a\":{\"B\":\"YQ\"},\"b\":{\"B\":\"AR==\"}"), lengthOf2);
        assertRejected("PutItem", item.formatted("\"a\":{\"B\":\"YQ\"},\"b\":{\"B\":\"YR\"}"), lengthOf2);
        assertRejected("PutItem", item.formatted("\"a\":{\"B\":\"YWI\"},\"b\":{\"B\":\"YQ\"},\"c\":{\"B\":\"AR==\"}"),
                "Base64 encoded length is expected a multiple of 4 bytes but found: 3");
        assertRejected("PutItem", item.formatted("\"a\":{\"B\":\"Y\"},\"b\":{\"B\":\"AR==\"}"),
                "Buffer is too short for base64 encoding");
        assertRejected("PutItem", item.formatted("\"a\":{\"B\":\"AR==\"},\"b\":{\"B\":\"Y\"}"), UNUSED_BITS);
        assertRejected("BatchGetItem", "{\"RequestItems\":{\"t\":{\"Keys\":[{\"pk\":{\"B\":\"YQ\"}}],"
                + "\"ConsistentRead\":\"x\"}}}", lengthOf2);
        assertAccepted("PutItem", item.formatted("\"a\":{\"B\":\"YQ\"},\"n\":{\"N\":\"abc\"}"));
    }

    @Test
    void containerMessageDependsOnWhereTheValueSits() {
        assertRejected("UpdateTable", "{\"TableName\":\"t\",\"ProvisionedThroughput\":\"a\"}", "Unexpected field type");
        assertRejected("UpdateTable", "{\"TableName\":\"t\",\"ProvisionedThroughput\":[]}", "UnknownError");
        assertRejected("Scan", "{\"TableName\":\"t\",\"AttributesToGet\":\"a\"}", "Unexpected field type");
        assertRejected("Scan", "{\"TableName\":\"t\",\"AttributesToGet\":{}}", "Start of structure or map found where not expected");
        assertRejected("Scan", "{\"TableName\":\"t\",\"ExpressionAttributeNames\":5}", "Unexpected field type");
        assertRejected("PutItem", "{\"TableName\":\"t\",\"Item\":{\"a\":5}}", "Unexpected value type in payload");
        assertRejected("UpdateTable", "{\"TableName\":\"t\",\"GlobalSecondaryIndexUpdates\":[\"a\"]}",
                "Unexpected value type in payload");
        assertRejected("BatchWriteItem", "{\"RequestItems\":{\"t\":5}}", "UnknownError");
        assertRejected("BatchGetItem", "{\"RequestItems\":{\"t\":{\"Keys\":[5]}}}", "UnknownError");
    }

    @Test
    void nestedMembersAreCheckedToo() {
        assertRejected("UpdateTable", "{\"TableName\":\"t\",\"GlobalSecondaryIndexUpdates\":[{\"Delete\":{\"IndexName\":5}}]}",
                "NUMBER_VALUE cannot be converted to String");
        assertRejected("CreateTable", "{\"TableName\":\"t\",\"BillingMode\":5}", "NUMBER_VALUE cannot be converted to String");
        assertRejected("Scan", "{\"TableName\":\"t\",\"ExclusiveStartKey\":{\"pk\":{\"S\":123}}}",
                "NUMBER_VALUE cannot be converted to String");
    }

    @Test
    void exportFilterSpecificationIsChecked() {
        String prefix = "{\"TableArn\":\"t\",\"S3Bucket\":\"b\",\"FilterSpecification\":";
        assertAccepted("ExportTableToPointInTime", prefix + "{\"FilterExpression\":\"#a = :v\","
                + "\"ExpressionAttributeNames\":{\"#a\":\"a\"},\"ExpressionAttributeValues\":{\":v\":{\"S\":\"x\"}}}}");
        assertRejected("ExportTableToPointInTime", prefix + "\"a\"}", "Unexpected field type");
        assertRejected("ExportTableToPointInTime", prefix + "{\"FilterExpression\":5}}",
                "NUMBER_VALUE cannot be converted to String");
        assertRejected("ExportTableToPointInTime", prefix + "{\"ExpressionAttributeValues\":{\":v\":{\"S\":5}}}}",
                "NUMBER_VALUE cannot be converted to String");
    }

    @Test
    void firstBadMemberInBodyOrderWins() {
        assertRejected("Scan", "{\"TableName\":\"t\",\"Limit\":\"5\",\"IndexName\":5}", "STRING_VALUE cannot be converted to Integer");
        assertRejected("Scan", "{\"TableName\":\"t\",\"IndexName\":5,\"Limit\":\"5\"}", "NUMBER_VALUE cannot be converted to String");
    }

    @Test
    void streamsMembersOfTheWrongTypeAreRefused() {
        assertStreamsRejected("GetShardIterator", "{\"Timestamp\":\"2026-12-18\"}",
                "STRING_VALUE cannot be converted to Date");
        assertStreamsRejected("GetShardIterator", "{\"Timestamp\":true}", "TRUE_VALUE cannot be converted to Date");
        assertStreamsRejected("DescribeStream", "{\"Limit\":\"5\"}", "STRING_VALUE cannot be converted to Integer");
        assertStreamsRejected("GetRecords", "{\"ShardIterator\":5}", "NUMBER_VALUE cannot be converted to String");
        assertStreamsRejected("DescribeStream", "{\"StreamArn\":5}", "NUMBER_VALUE cannot be converted to String");
        assertDoesNotThrow(() -> DynamoDbRequestShapes.checkStreams("GetShardIterator",
                json("{\"Timestamp\":1.7e9,\"ShardId\":null}")));
    }

    @Test
    void nullAndUnknownMembersAreLeftToTheOperation() {
        assertAccepted("Scan", "{\"TableName\":\"t\",\"IndexName\":null,\"Limit\":null,\"Unknown\":5}");
        assertAccepted("Scan", "{\"TableName\":\"t\",\"AttributesToGet\":[null]}");
        assertAccepted("NoSuchOperation", "{\"TableName\":5}");
    }

    @Test
    void searchVectorsNamesTheLineAndByteColumnOfTheBodyAsSent() {
        assertSearchVectorsRejected("{\n  \"TableName\": \"sv-probe-absent-table\",\n  \"IndexName\": null,\n"
                + "  \"SearchVector\": [{\"N\": \"1\"}],\n  \"TopK\": 1\n}",
                "SerializationException", "invalid type: null, expected a string at line 3 column 19");
        assertSearchVectorsRejected("{\"X\":\"\u65e5\u672c\",\"IndexName\":null,\"TableName\":\"sv-probe-absent-table\","
                + "\"SearchVector\":[{\"N\":\"1\"}],\"TopK\":1}",
                "SerializationException", "invalid type: null, expected a string at line 1 column 30");
        assertSearchVectorsRejected("{\"X\":\"\\u65e5\\u672c\",\"IndexName\":null,\"TableName\":\"sv-probe-absent-table\","
                + "\"SearchVector\":[{\"N\":\"1\"}],\"TopK\":1}",
                "SerializationException", "invalid type: null, expected a string at line 1 column 36");
        assertSearchVectorsRejected("{\n  \"IndexName\": \"vix\",\n  \"SearchVector\": [{\"N\": \"1\"}],\n  \"TopK\": 1\n}",
                "ValidationException", "missing field `TableName` at line 5 column 1");
        assertSearchVectorsRejected("\n{\"IndexName\":\"vix\",\"SearchVector\":[{\"N\":\"1\"}],\"TopK\":1}",
                "ValidationException", "missing field `TableName` at line 2 column 55");
        assertSearchVectorsRejected("{\"X\":\"\u65e5\u672c\",\"IndexName\":\"vix\",\"SearchVector\":[{\"N\":\"1\"}],\"TopK\":1}",
                "ValidationException", "missing field `TableName` at line 1 column 68");
        assertSearchVectorsRejected("{\"X\":\"\\u65e5\",\"IndexName\":\"vix\",\"SearchVector\":[{\"N\":\"1\"}],\"TopK\":1}",
                "ValidationException", "missing field `TableName` at line 1 column 68");
    }

    @Test
    void searchVectorsRefusesABlankBodyAtItsEnd() {
        assertSearchVectorsRejected("", "ValidationException", "EOF while parsing a value at line 1 column 0");
        assertSearchVectorsRejected("  ", "ValidationException", "EOF while parsing a value at line 1 column 2");
        assertSearchVectorsRejected("\t", "ValidationException", "EOF while parsing a value at line 1 column 1");
        assertSearchVectorsRejected("\n", "ValidationException", "EOF while parsing a value at line 2 column 0");
        assertSearchVectorsRejected(" \n  ", "ValidationException", "EOF while parsing a value at line 2 column 2");
    }

    @Test
    void searchVectorsWithEveryRequiredMemberIsLeftToTheOperation() {
        String body = "{\"TableName\":\"t\",\"IndexName\":\"vix\",\"SearchVector\":[{\"N\":\"1\"}],\"TopK\":1}";
        assertDoesNotThrow(() -> DynamoDbRequestShapes.check("SearchVectors", json(body), body));
    }

    private static void assertSearchVectorsRejected(String body, String type, String message) {
        AwsException error = assertThrows(AwsException.class, () -> DynamoDbRequestShapes.check("SearchVectors",
                body.isBlank() ? MAPPER.createObjectNode() : json(body), body));
        assertEquals(type, error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals(message, error.getMessage());
    }

    private static void assertRejected(String action, String body, String message) {
        assertSerializationRefused(() -> DynamoDbRequestShapes.check(action, json(body)), message);
    }

    private static void assertStreamsRejected(String action, String body, String message) {
        assertSerializationRefused(() -> DynamoDbRequestShapes.checkStreams(action, json(body)), message);
    }

    private static void assertSerializationRefused(Executable check, String message) {
        AwsException error = assertThrows(AwsException.class, check);
        assertEquals("SerializationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals(message, error.getMessage());
    }

    private static void assertAccepted(String action, String body) {
        assertDoesNotThrow(() -> DynamoDbRequestShapes.check(action, json(body)));
    }

    @Test
    void shardIteratorConstraintsReportEveryViolationInOrder() throws Exception {
        AwsException refused = assertThrows(AwsException.class,
                () -> DynamoDbRequestShapes.checkShardIteratorConstraints(json(
                        "{\"ShardId\":\"short\",\"ShardIteratorType\":\"SOON\",\"SequenceNumber\":\"1\"}")));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("3 validation errors detected: "
                + "Value at 'sequenceNumber' failed to satisfy constraint: Member must have length greater than or "
                + "equal to 21; "
                + "Value at 'shardIteratorType' failed to satisfy constraint: Member must satisfy enum value set: "
                + "[AFTER_SEQUENCE_NUMBER, LATEST, AT_TIMESTAMP, AT_SEQUENCE_NUMBER, TRIM_HORIZON]; "
                + "Value at 'shardId' failed to satisfy constraint: Member must have length greater than or equal "
                + "to 28", refused.getMessage());
    }

    @Test
    void shardIteratorConstraintsRefuseANullTypeAndANullShard() throws Exception {
        AwsException refused = assertThrows(AwsException.class,
                () -> DynamoDbRequestShapes.checkShardIteratorConstraints(json("{}")));

        assertEquals("2 validation errors detected: "
                + "Value at 'shardIteratorType' failed to satisfy constraint: Member must not be null; "
                + "Value at 'shardId' failed to satisfy constraint: Member must not be null", refused.getMessage());
    }

    @Test
    void shardIteratorConstraintsRefuseAShardIdLongerThanSixtyFiveCharacters() throws Exception {
        AwsException refused = assertThrows(AwsException.class,
                () -> DynamoDbRequestShapes.checkShardIteratorConstraints(json(
                        "{\"ShardId\":\"" + "s".repeat(66) + "\",\"ShardIteratorType\":\"LATEST\"}")));

        assertEquals("1 validation error detected: Value at 'shardId' failed to satisfy constraint: "
                + "Member must have length less than or equal to 65", refused.getMessage());
    }

    @Test
    void shardIteratorConstraintsRefuseAShortSequenceNumber() throws Exception {
        AwsException refused = assertThrows(AwsException.class,
                () -> DynamoDbRequestShapes.checkShardIteratorConstraints(json(
                        "{\"ShardId\":\"" + DynamoDbStreamService.SHARD_ID + "\","
                                + "\"ShardIteratorType\":\"AFTER_SEQUENCE_NUMBER\",\"SequenceNumber\":\"  \"}")));

        assertEquals("1 validation error detected: Value at 'sequenceNumber' failed to satisfy "
                + "constraint: Member must have length greater than or equal to 21", refused.getMessage());
    }

    @Test
    void shardIteratorConstraintsPassAValidRequest() {
        assertDoesNotThrow(() -> DynamoDbRequestShapes.checkShardIteratorConstraints(json(
                "{\"StreamArn\":\"arn:aws:dynamodb:us-east-1:000000000000:table/t/stream/2026-01-01T00:00:00.000\","
                        + "\"ShardId\":\"shardId-00000000000000000000-00000000\","
                        + "\"ShardIteratorType\":\"AT_TIMESTAMP\",\"Timestamp\":1.5}")));
    }

    private static JsonNode json(String body) throws Exception {
        return MAPPER.readTree(body);
    }
}
