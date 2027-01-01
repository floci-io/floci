package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.DynamoDbRequests;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Answers of DynamoDB in us-east-1. */
class DynamoDbNumberMembersTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            ListTables | {"Limit":-0.5} | 1 validation error detected: Value '0' at 'limit' failed to satisfy constraint: Member must have value greater than or equal to 1
            ListTables | {"Limit":0.99999999999999999999} | 1 validation error detected: Value '0' at 'limit' failed to satisfy constraint: Member must have value greater than or equal to 1
            ListTables | {"Limit":2147483648} | 1 validation error detected: Value '2147483647' at 'limit' failed to satisfy constraint: Member must have value less than or equal to 100
            ListTables | {"Limit":4294967297} | 1 validation error detected: Value '2147483647' at 'limit' failed to satisfy constraint: Member must have value less than or equal to 100
            ListBackups | {"Limit":1e400} | 1 validation error detected: Value '2147483647' at 'limit' failed to satisfy constraint: Member must have value less than or equal to 100
            ListContributorInsights | {"MaxResults":1e400} | 1 validation error detected: Value '2147483647' at 'maxResults' failed to satisfy constraint: Member must have value less than or equal to 100
            ListGlobalTables | {"Limit":-0.5} | 1 validation error detected: Value '0' at 'limit' failed to satisfy constraint: Member must have value greater than or equal to 1
            UpdateContinuousBackups | {"TableName":"Missing","PointInTimeRecoverySpecification":{"PointInTimeRecoveryEnabled":true,"RecoveryPeriodInDays":9223372036854775808}} | 1 validation error detected: Value '2147483647' at 'pointInTimeRecoverySpecification.recoveryPeriodInDays' failed to satisfy constraint: Member must have value less than or equal to 35
            UpdateContinuousBackups | {"TableName":"Missing","PointInTimeRecoverySpecification":{"PointInTimeRecoveryEnabled":true,"RecoveryPeriodInDays":-0.5}} | 1 validation error detected: Value '0' at 'pointInTimeRecoverySpecification.recoveryPeriodInDays' failed to satisfy constraint: Member must have value greater than or equal to 1
            UpdateTable | {"TableName":"Missing","ProvisionedThroughput":{"ReadCapacityUnits":9007199254740993.5,"WriteCapacityUnits":1}} | Given value 9007199254740993 for ReadCapacityUnits is out of bounds
            UpdateTable | {"TableName":"Missing","ProvisionedThroughput":{"ReadCapacityUnits":1e400,"WriteCapacityUnits":1}} | Given value 9223372036854775807 for ReadCapacityUnits is out of bounds
            UpdateTable | {"TableName":"Missing","ProvisionedThroughput":{"ReadCapacityUnits":-1e400,"WriteCapacityUnits":1}} | 1 validation error detected: Value '-9223372036854775808' at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            ExecuteStatement | {"Statement":"SELECT * FROM \\"Missing\\"","Limit":-1e400} | 1 validation error detected: Value '-2147483648' at 'limit' failed to satisfy constraint: Member must have value greater than or equal to 1
            Scan | {"TableName":"Missing","TotalSegments":4,"Segment":-0.5} | Requested resource not found
            """)
    void aNumberLosesItsFractionAndIsHeldToItsRange(String action, String body, String message) {
        assertEquals(message, DynamoDbRefusals.messageOf(action, body));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            Query | {"TableName":"Missing","KeyConditionExpression":"pk = :p","ExpressionAttributeValues":{":p":A},"Limit":0} | 1 validation error detected: Value at 'Limit' failed to satisfy constraint: Member must have value greater than or equal to 1
            Query | {"TableName":"Missing","KeyConditionExpression":"pk = :p","ExpressionAttributeValues":{":p":A},"Limit":0.0} | 1 validation error detected: Value '0' at 'limit' failed to satisfy constraint: Member must have value greater than or equal to 1
            Query | {"TableName":"Missing","KeyConditionExpression":"pk = :p","ExpressionAttributeValues":{":p":A},"Limit":1.0,"IndexName":"a"} | 1 validation error detected: Value 'a' at 'indexName' failed to satisfy constraint: Member must have length greater than or equal to 3
            Scan | {"TableName":"Missing","Segment":-1,"TotalSegments":4,"Limit":2147483647} | 1 validation error detected: Value at 'Segment' failed to satisfy constraint: Member must have value greater than or equal to 0
            Scan | {"TableName":"Missing","Segment":-1,"TotalSegments":4,"Limit":2147483648} | 1 validation error detected: Value '-1' at 'segment' failed to satisfy constraint: Member must have value greater than or equal to 0
            Scan | {"TableName":"Missing","Segment":0,"TotalSegments":1e400} | 1 validation error detected: Value '2147483647' at 'totalSegments' failed to satisfy constraint: Member must have value less than or equal to 1000000
            """)
    void aReadWithSuchANumberGoesToTheOlderValidator(String action, String body, String message) {
        assertEquals(message, DynamoDbRefusals.messageOf(action, body));
    }

    @Test
    void anOnDemandLimitAboveTheIntRangeDoesNotWrapAround() {
        NativeDynamoDbJsonHandler handler = new NativeDynamoDbJsonHandler(
                new DynamoDbService(new InMemoryStorage<>()), null, null, MAPPER);
        String limits = "{\"MaxReadRequestUnits\":4294967297.0,\"MaxWriteRequestUnits\":1e400}";
        String index = """
                {"IndexName":"%s","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "Projection":{"ProjectionType":"ALL"},"OnDemandThroughput":%s}""";
        DynamoDbRequests.handle(handler, "CreateTable", MAPPER.readTree("""
                {"TableName":"Limits","BillingMode":"PAY_PER_REQUEST","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}],
                 "GlobalSecondaryIndexes":[%s],"OnDemandThroughput":%s}
                """.formatted(index.formatted("first", limits), limits)), "us-east-1");
        JsonNode table = DynamoDbRequests.handle(handler, "UpdateTable", MAPPER.readTree("""
                {"TableName":"Limits","AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}],
                 "GlobalSecondaryIndexUpdates":[{"Create":%s}]}
                """.formatted(index.formatted("second", limits))), "us-east-1").path("TableDescription");

        JsonNode held = MAPPER.readTree(
                "{\"MaxReadRequestUnits\":4294967297,\"MaxWriteRequestUnits\":9223372036854775807}");
        assertEquals(held, table.path("OnDemandThroughput"));
        assertEquals(List.of(held, held),
                table.path("GlobalSecondaryIndexes").valueStream().map(gsi -> gsi.path("OnDemandThroughput")).toList());
    }

    @Test
    void onlyNumbersThatNeedItAreConvertedAndTheGivenRequestIsNotChanged() {
        String body = "{\"TableName\":\"Missing\",\"ProvisionedThroughput\":{\"ReadCapacityUnits\":5.9,\"Other\":5.9}}";
        JsonNode request = MAPPER.readTree(body);
        JsonNode plain = MAPPER.readTree("{\"TableName\":\"Missing\",\"Limit\":5}");

        assertEquals(MAPPER.readTree("{\"TableName\":\"Missing\","
                + "\"ProvisionedThroughput\":{\"ReadCapacityUnits\":5,\"Other\":5.9}}").toString(),
                DynamoDbRequestShapes.withNumbersInRange("UpdateTable", request).toString());
        assertEquals(MAPPER.readTree(body), request);
        assertSame(plain, DynamoDbRequestShapes.withNumbersInRange("Scan", plain));
    }
}
