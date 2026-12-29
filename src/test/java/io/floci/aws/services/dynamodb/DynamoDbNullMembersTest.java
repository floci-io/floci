package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Answers of DynamoDB in us-east-1. */
class DynamoDbNullMembersTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            PutItem | {"TableName":"Missing","Item":{"pk":A},"Expected":null,"ConditionExpression":"a = :p","ExpressionAttributeValues":{":p":A}} | Requested resource not found
            PutItem | {"TableName":"Missing","Item":{"pk":A},"Expected":{"a":{"Exists":false}},"ConditionExpression":null} | Requested resource not found
            DeleteItem | {"TableName":"Missing","Key":{"pk":A},"Expected":null,"ConditionExpression":"a = :p","ExpressionAttributeValues":{":p":A}} | Requested resource not found
            UpdateItem | {"TableName":"Missing","Key":{"pk":A},"AttributeUpdates":null,"UpdateExpression":"SET b = :p","ExpressionAttributeValues":{":p":A}} | Requested resource not found
            UpdateItem | {"TableName":"Missing","Key":{"pk":A},"UpdateExpression":null,"AttributeUpdates":{"b":{"Value":A}}} | Requested resource not found
            GetItem | {"TableName":"Missing","Key":{"pk":A},"AttributesToGet":null,"ProjectionExpression":"a"} | Requested resource not found
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[A]}},"FilterExpression":null,"QueryFilter":{"a":{"ComparisonOperator":"NULL"}}} | Requested resource not found
            Query | {"TableName":"Missing","KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[A]}},"KeyConditionExpression":null} | Requested resource not found
            Scan | {"TableName":"Missing","FilterExpression":null,"ScanFilter":{"a":{"ComparisonOperator":"NULL"}}} | Requested resource not found
            Scan | {"TableName":"Missing","ExpressionAttributeNames":null,"ExpressionAttributeValues":null} | Requested resource not found
            Scan | {"TableName":"Missing","ExclusiveStartKey":null} | Requested resource not found
            Scan | {"TableName":"Missing","Limit":null,"Segment":null,"TotalSegments":null,"Select":null,"IndexName":null,"ReturnConsumedCapacity":null,"ConsistentRead":null} | Requested resource not found
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":A}],"ProjectionExpression":null,"AttributesToGet":null,"ConsistentRead":null,"ExpressionAttributeNames":null}},"ReturnConsumedCapacity":null} | Requested resource not found
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":null}}} | 1 validation error detected: Value null at 'requestItems.Missing.member.keys' failed to satisfy constraint: Member must not be null
            BatchGetItem | {"RequestItems":{"Missing":null}} | The list of keys in RequestItems for BatchGetItem is required: Missing has empty list
            BatchWriteItem | {"RequestItems":{"Missing":[{"PutRequest":{"Item":{"pk":A}},"DeleteRequest":null}]}} | Requested resource not found
            BatchWriteItem | {"RequestItems":{"Missing":[{"PutRequest":null,"DeleteRequest":null}]}} | Supplied AttributeValue has more than one datatypes set, must contain exactly one of the supported datatypes
            BatchWriteItem | {"RequestItems":{"Missing":[{"PutRequest":{"Item":null}}]}} | 1 validation error detected: Value null at 'requestItems.Missing.member.1.member.putRequest.item' failed to satisfy constraint: Member must not be null
            BatchWriteItem | {"RequestItems":{"Missing":[null]}} | The batch write request list for a table cannot be null or empty
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"pk":A},"ConditionExpression":null}}]} | Requested resource not found
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"pk":A}},"Update":null,"Delete":null,"ConditionCheck":null}],"ClientRequestToken":null,"ReturnConsumedCapacity":null,"ReturnItemCollectionMetrics":null} | Requested resource not found
            TransactWriteItems | {"TransactItems":[{"Put":null}]} | 1 validation error detected: Value '' at 'transactItems' failed to satisfy constraint: TransactWriteRequest should contain Delete or Put or Update or ConditionCheck
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":null}}]} | 1 validation error detected: Value null at 'transactItems.1.member.put.item' failed to satisfy constraint: Member must not be null
            TransactWriteItems | {"TransactItems":[{"Update":{"TableName":"Missing","Key":{"pk":A},"UpdateExpression":null}}]} | 1 validation error detected: Value null at 'transactItems.1.member.update.updateExpression' failed to satisfy constraint: Member must not be null
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":A},"ProjectionExpression":null,"ExpressionAttributeNames":null}}],"ReturnConsumedCapacity":null} | Requested resource not found
            TransactGetItems | {"TransactItems":[{"Get":null}]} | 1 validation error detected: Value null at 'transactItems.1.member.get' failed to satisfy constraint: Member must not be null
            PutItem | {"TableName":"Missing","Item":{"pk":A},"ReturnValues":null,"ReturnConsumedCapacity":null,"ReturnItemCollectionMetrics":null,"ReturnValuesOnConditionCheckFailure":null,"ExpressionAttributeNames":null,"ExpressionAttributeValues":null,"ConditionalOperator":null} | Requested resource not found
            UpdateItem | {"TableName":"Missing","Key":{"pk":A},"UpdateExpression":null,"ConditionExpression":null,"ExpressionAttributeNames":null,"ExpressionAttributeValues":null,"AttributeUpdates":null,"Expected":null,"ReturnValues":null} | Requested resource not found
            PutItem | {"TableName":"Missing","Item":null} | 1 validation error detected: Value null at 'item' failed to satisfy constraint: Member must not be null
            PutItem | {"TableName":null,"Item":{"pk":A}} | 1 validation error detected: Value null at 'tableName' failed to satisfy constraint: Member must not be null
            GetItem | {"TableName":"Missing","Key":null} | 1 validation error detected: Value null at 'key' failed to satisfy constraint: Member must not be null
            ExecuteStatement | {"Statement":"SELECT * FROM \\"Missing\\" WHERE pk = 'a'","Parameters":null,"NextToken":null,"Limit":null,"ConsistentRead":null,"ReturnConsumedCapacity":null,"ReturnValuesOnConditionCheckFailure":null} | Requested resource not found
            ExecuteStatement | {"Statement":null} | 1 validation error detected: Value null at 'statement' failed to satisfy constraint: Member must not be null
            CreateTable | {"TableName":"Missing","KeySchema":[{"AttributeName":"zz","KeyType":"HASH"}],"AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}],"BillingMode":"PAY_PER_REQUEST","GlobalSecondaryIndexes":null,"LocalSecondaryIndexes":null,"VectorIndexes":null,"Tags":null} | One or more parameter values were invalid: Some index key attributes are not defined in AttributeDefinitions. Keys: [zz], AttributeDefinitions: [pk]
            CreateTable | {"TableName":"Missing","KeySchema":[{"AttributeName":"zz","KeyType":"HASH"}],"AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}],"BillingMode":"PAY_PER_REQUEST","ProvisionedThroughput":null,"StreamSpecification":null,"SSESpecification":null,"OnDemandThroughput":null,"WarmThroughput":null,"ResourcePolicy":null,"DeletionProtectionEnabled":null,"TableClass":null,"GlobalTableSourceArn":null} | One or more parameter values were invalid: Some index key attributes are not defined in AttributeDefinitions. Keys: [zz], AttributeDefinitions: [pk]
            CreateTable | {"TableName":"Missing","KeySchema":[{"AttributeName":"zz","KeyType":"HASH"}],"AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}],"BillingMode":"PAY_PER_REQUEST","ProvisionedThroughput":{"ReadCapacityUnits":null,"WriteCapacityUnits":null}} | 2 validation errors detected: Value null at 'provisionedThroughput.writeCapacityUnits' failed to satisfy constraint: Member must not be null; Value null at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must not be null
            CreateTable | {"TableName":"Missing","KeySchema":[{"AttributeName":"zz","KeyType":"HASH"}],"AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}],"BillingMode":"PAY_PER_REQUEST","StreamSpecification":{"StreamEnabled":null}} | 1 validation error detected: Value null at 'streamSpecification.streamEnabled' failed to satisfy constraint: Member must not be null
            CreateTable | {"TableName":"Missing","KeySchema":[{"AttributeName":"zz","KeyType":"HASH"}],"AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}],"BillingMode":"PAY_PER_REQUEST","SSESpecification":{"Enabled":null,"SSEType":null,"KMSMasterKeyId":null}} | One or more parameter values were invalid: Some index key attributes are not defined in AttributeDefinitions. Keys: [zz], AttributeDefinitions: [pk]
            CreateTable | {"TableName":"Missing","KeySchema":[{"AttributeName":"zz","KeyType":"HASH"}],"AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}],"BillingMode":null,"ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}} | One or more parameter values were invalid: Some index key attributes are not defined in AttributeDefinitions. Keys: [zz], AttributeDefinitions: [pk]
            CreateTable | {"TableName":"Missing","KeySchema":[{"AttributeName":"zz","KeyType":"HASH"}],"AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}],"BillingMode":"PAY_PER_REQUEST","GlobalSecondaryIndexes":[{"IndexName":"idx","KeySchema":[{"AttributeName":"zz","KeyType":"HASH"}],"Projection":{"ProjectionType":"ALL","NonKeyAttributes":null},"ProvisionedThroughput":null,"OnDemandThroughput":null,"WarmThroughput":null}]} | One or more parameter values were invalid: Some index key attributes are not defined in AttributeDefinitions. Keys: [zz], AttributeDefinitions: [pk]
            CreateTable | {"TableName":"Missing","KeySchema":[{"AttributeName":"zz","KeyType":"HASH"}],"AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}],"BillingMode":"PAY_PER_REQUEST","GlobalSecondaryIndexes":[{"IndexName":"idx","KeySchema":[{"AttributeName":"zz","KeyType":"HASH"}],"Projection":null}]} | 1 validation error detected: Value null at 'globalSecondaryIndexes.1.member.projection' failed to satisfy constraint: Member must not be null
            UpdateTable | {"TableName":"Missing","GlobalSecondaryIndexUpdates":null,"ReplicaUpdates":null,"AttributeDefinitions":null,"VectorIndexUpdates":null} | At least one of ProvisionedThroughput, BillingMode, UpdateStreamEnabled, GlobalSecondaryIndexUpdates, SSESpecification, ReplicaUpdates, MultiAccountReplicaReady, ReplicaTransitRoleArn, MultiRegionConsistency, DeletionProtectionEnabled, OnDemandThroughput, WarmThroughput or TableClass is required
            UpdateTable | {"TableName":"Missing","ProvisionedThroughput":null,"StreamSpecification":null,"SSESpecification":null,"OnDemandThroughput":null,"WarmThroughput":null,"DeletionProtectionEnabled":null,"TableClass":null,"MultiRegionConsistency":null,"GlobalTableWitnessUpdates":null,"GlobalTableSettingsReplicationMode":null,"BillingMode":null} | At least one of ProvisionedThroughput, BillingMode, UpdateStreamEnabled, GlobalSecondaryIndexUpdates, SSESpecification, ReplicaUpdates, MultiAccountReplicaReady, ReplicaTransitRoleArn, MultiRegionConsistency, DeletionProtectionEnabled, OnDemandThroughput, WarmThroughput or TableClass is required
            UpdateTable | {"TableName":"Missing","ProvisionedThroughput":{"ReadCapacityUnits":null}} | 2 validation errors detected: Value null at 'provisionedThroughput.writeCapacityUnits' failed to satisfy constraint: Member must not be null; Value null at 'provisionedThroughput.readCapacityUnits' failed to satisfy constraint: Member must not be null
            UpdateTable | {"TableName":"Missing","StreamSpecification":{"StreamEnabled":null}} | 1 validation error detected: Value null at 'streamSpecification.streamEnabled' failed to satisfy constraint: Member must not be null
            UpdateTable | {"TableName":"Missing","SSESpecification":{"Enabled":null}} | Requested resource not found: Table: Missing not found
            UpdateTable | {"TableName":"Missing","GlobalSecondaryIndexUpdates":[{"Update":null}]} | One or more parameter values were invalid: One of GlobalSecondaryIndexUpdate.Update, GlobalSecondaryIndexUpdate.Create, GlobalSecondaryIndexUpdate.Delete must not be null
            UpdateTable | {"TableName":"Missing","GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"idx"},"Update":null,"Create":null}]} | Requested resource not found: Table: Missing not found
            UpdateTimeToLive | {"TableName":"Missing","TimeToLiveSpecification":null} | 1 validation error detected: Value null at 'timeToLiveSpecification' failed to satisfy constraint: Member must not be null
            UpdateTimeToLive | {"TableName":"Missing","TimeToLiveSpecification":{"Enabled":null,"AttributeName":null}} | 2 validation errors detected: Value null at 'timeToLiveSpecification.attributeName' failed to satisfy constraint: Member must not be null; Value null at 'timeToLiveSpecification.enabled' failed to satisfy constraint: Member must not be null
            UpdateContinuousBackups | {"TableName":"Missing","PointInTimeRecoverySpecification":null} | 1 validation error detected: Value null at 'pointInTimeRecoverySpecification' failed to satisfy constraint: Member must not be null
            UpdateContinuousBackups | {"TableName":"Missing","PointInTimeRecoverySpecification":{"PointInTimeRecoveryEnabled":true,"RecoveryPeriodInDays":null}} | Table not found: Missing
            UpdateContributorInsights | {"TableName":"Missing","ContributorInsightsAction":"ENABLE","IndexName":null,"ContributorInsightsMode":null} | Requested resource not found: Table: Missing not found
            """)
    void aNullMemberCountsAsAbsent(String action, String body, String message) {
        NativeDynamoDbJsonHandler handler = new NativeDynamoDbJsonHandler(
                new DynamoDbService(new InMemoryStorage<>()), null, null, MAPPER);
        JsonNode request = MAPPER.readTree(body.replace(":A", ":{\"S\":\"a\"}").replace("[A]", "[{\"S\":\"a\"}]"));

        AwsException refused = assertThrows(AwsException.class, () -> handler.handle(action, request, "us-east-1"));

        assertEquals(message, refused.getMessage());
    }

    @Test
    void theNullsOfValuesAndMapsStayAndTheGivenRequestIsNotChanged() {
        String body = "{\"TableName\":\"Missing\",\"Item\":{\"pk\":{\"S\":\"a\",\"N\":null},\"b\":null},"
                + "\"Expected\":{\"b\":{\"Exists\":false,\"Value\":null},\"c\":null},\"ReturnValues\":null}";
        JsonNode request = MAPPER.readTree(body);

        assertEquals(MAPPER.readTree("{\"TableName\":\"Missing\",\"Item\":{\"pk\":{\"S\":\"a\",\"N\":null},\"b\":null},"
                + "\"Expected\":{\"b\":{\"Exists\":false},\"c\":null}}"),
                DynamoDbRequestShapes.withoutNullMembers("PutItem", request));
        assertEquals(MAPPER.readTree(body), request);
    }
}
