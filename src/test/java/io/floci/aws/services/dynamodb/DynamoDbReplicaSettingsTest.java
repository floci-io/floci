package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static io.floci.aws.testing.DynamoDbRequests.handle;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DynamoDbReplicaSettingsTest {

    private static final String HOME = """
            {"RegionName":"eu-west-1","ReplicaStatus":"ACTIVE"}""";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final NativeDynamoDbJsonHandler handler = new NativeDynamoDbJsonHandler(
            new DynamoDbService(new InMemoryStorage<>()), null, null, mapper);

    @Test
    void describeTableShowsTheSettingsOfAReplica() {
        createProvisionedTable();
        encryptWithCustomerKey();
        updateReplica("Create", "us-east-1", """
                "TableClassOverride":"STANDARD_INFREQUENT_ACCESS","KMSMasterKeyId":"alias/mine",
                "ProvisionedThroughputOverride":{"ReadCapacityUnits":7},
                "GlobalSecondaryIndexes":[{"IndexName":"byA","ProvisionedThroughputOverride":{"ReadCapacityUnits":8}}]""");

        assertReplicas("""
                {"RegionName":"us-east-1","ReplicaStatus":"ACTIVE","KMSMasterKeyId":"alias/mine",
                 "ProvisionedThroughputOverride":{"ReadCapacityUnits":7},
                 "GlobalSecondaryIndexes":[{"IndexName":"byA","ProvisionedThroughputOverride":{"ReadCapacityUnits":8}}],
                 "ReplicaTableClassSummary":{"TableClass":"STANDARD_INFREQUENT_ACCESS"}}""");
    }

    @Test
    void anUpdateKeepsTheSettingsItDoesNotName() {
        createOnDemandTable();
        updateReplica("Create", "us-east-1", """
                "TableClassOverride":"STANDARD_INFREQUENT_ACCESS","OnDemandThroughputOverride":{"MaxReadRequestUnits":7}""");
        updateReplica("Update", "us-east-1", """
                "OnDemandThroughputOverride":{"MaxReadRequestUnits":9},
                "GlobalSecondaryIndexes":[{"IndexName":"byA","OnDemandThroughputOverride":{"MaxReadRequestUnits":3}}]""");

        assertReplicas("""
                {"RegionName":"us-east-1","ReplicaStatus":"ACTIVE","OnDemandThroughputOverride":{"MaxReadRequestUnits":9},
                 "GlobalSecondaryIndexes":[{"IndexName":"byA","OnDemandThroughputOverride":{"MaxReadRequestUnits":3}}],
                 "ReplicaTableClassSummary":{"TableClass":"STANDARD_INFREQUENT_ACCESS"}}""");
    }

    @Test
    void aReadLimitAboveTheIntRangeDoesNotWrapAround() {
        createOnDemandTable();
        updateReplica("Create", "us-east-1", """
                "OnDemandThroughputOverride":{"MaxReadRequestUnits":4294967297},
                "GlobalSecondaryIndexes":[{"IndexName":"byA","OnDemandThroughputOverride":{"MaxReadRequestUnits":1e400}}]""");

        assertReplicas("""
                {"RegionName":"us-east-1","ReplicaStatus":"ACTIVE",
                 "OnDemandThroughputOverride":{"MaxReadRequestUnits":4294967297},
                 "GlobalSecondaryIndexes":[{"IndexName":"byA",
                     "OnDemandThroughputOverride":{"MaxReadRequestUnits":9223372036854775807}}]}""");
    }

    @Test
    void aChangeOfTheTableReplacesTheSettingOfAReplica() {
        createProvisionedTable();
        updateReplica("Create", "us-east-1", """
                "TableClassOverride":"STANDARD",
                "ProvisionedThroughputOverride":{"ReadCapacityUnits":7},
                "GlobalSecondaryIndexes":[{"IndexName":"byA","ProvisionedThroughputOverride":{"ReadCapacityUnits":8}}]""");
        updateTable("""
                "ProvisionedThroughput":{"ReadCapacityUnits":5,"WriteCapacityUnits":5}""");

        assertReplicas("""
                {"RegionName":"us-east-1","ReplicaStatus":"ACTIVE",
                 "GlobalSecondaryIndexes":[{"IndexName":"byA","ProvisionedThroughputOverride":{"ReadCapacityUnits":8}}],
                 "ReplicaTableClassSummary":{"TableClass":"STANDARD"}}""");

        updateTable("\"TableClass\":\"STANDARD_INFREQUENT_ACCESS\"");
        updateTable("""
                "GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"byA",
                    "ProvisionedThroughput":{"ReadCapacityUnits":4,"WriteCapacityUnits":4}}}]""");

        assertReplicas("""
                {"RegionName":"us-east-1","ReplicaStatus":"ACTIVE"}""");
    }

    @Test
    void aChangeOfTheWriteCapacityKeepsTheReadCapacityOfAReplica() {
        createProvisionedTable();
        updateReplica("Create", "us-east-1", "\"ProvisionedThroughputOverride\":{\"ReadCapacityUnits\":7}");
        updateTable("""
                "ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":5}""");

        assertReplicas("""
                {"RegionName":"us-east-1","ReplicaStatus":"ACTIVE",
                 "ProvisionedThroughputOverride":{"ReadCapacityUnits":7}}""");
    }

    @Test
    void aTableTurnedOnDemandDropsTheReadCapacityOfAReplica() {
        createProvisionedTable();
        updateReplica("Create", "us-east-1", """
                "TableClassOverride":"STANDARD","ProvisionedThroughputOverride":{"ReadCapacityUnits":7},
                "GlobalSecondaryIndexes":[{"IndexName":"byA","ProvisionedThroughputOverride":{"ReadCapacityUnits":8}}]""");
        updateTable("\"BillingMode\":\"PAY_PER_REQUEST\"");

        assertReplicas("""
                {"RegionName":"us-east-1","ReplicaStatus":"ACTIVE","ReplicaTableClassSummary":{"TableClass":"STANDARD"}}""");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"Enabled\":false}", "{\"Enabled\":true}"})
    void aTableWithoutACustomerKeyDropsTheKeyOfAReplica(String withoutCustomerKey) {
        createProvisionedTable();
        encryptWithCustomerKey();
        updateReplica("Create", "us-east-1", "\"KMSMasterKeyId\":\"alias/mine\"");
        updateTable("\"SSESpecification\":" + withoutCustomerKey);

        assertReplicas("""
                {"RegionName":"us-east-1","ReplicaStatus":"ACTIVE"}""");
    }

    @Test
    void aReplicaWithAnotherTypeOfKeyIsNotAdded() {
        String message = "All replicas in a global table must be configured with the same type of KMS key "
                + "(AWS owned key, AWS managed key, or Customer managed key).";
        createProvisionedTable();
        assertAddsNoReplica("\"KMSMasterKeyId\":\"alias/mine\"", message);
        updateTable("\"SSESpecification\":{\"Enabled\":true}");
        assertAddsNoReplica("\"KMSMasterKeyId\":\"alias/mine\"", message);
        encryptWithCustomerKey();
        assertAddsNoReplica("\"TableClassOverride\":\"STANDARD\"", message);
    }

    @Test
    void anUpdateWithoutAKeyKeepsTheCustomerKeyOfAReplica() {
        createProvisionedTable();
        encryptWithCustomerKey();
        updateReplica("Create", "us-east-1", "\"KMSMasterKeyId\":\"alias/mine\"");
        updateReplica("Update", "us-east-1", "\"TableClassOverride\":\"STANDARD\"");

        assertReplicas("""
                {"RegionName":"us-east-1","ReplicaStatus":"ACTIVE","KMSMasterKeyId":"alias/mine",
                 "ReplicaTableClassSummary":{"TableClass":"STANDARD"}}""");
    }

    @Test
    void aReadCapacityBeyondLongIsRefusedAsOverTheQuota() {
        createProvisionedTable();

        AwsException refused = assertThrows(AwsException.class, () -> updateReplica("Create", "us-east-1",
                "\"ProvisionedThroughputOverride\":{\"ReadCapacityUnits\":99999999999999999999}"));

        assertEquals("LimitExceededException", refused.getErrorCode());
    }

    @Test
    void anUpdateOfTheHomeRegionLeavesTheOtherReplicas() {
        createProvisionedTable();
        encryptWithCustomerKey();
        updateReplica("Create", "us-east-1", "\"KMSMasterKeyId\":\"alias/mine\"");
        updateReplica("Update", "eu-west-1", """
                "TableClassOverride":"STANDARD_INFREQUENT_ACCESS","KMSMasterKeyId":"alias/home",
                "ProvisionedThroughputOverride":{"ReadCapacityUnits":7},
                "GlobalSecondaryIndexes":[{"IndexName":"byA","ProvisionedThroughputOverride":{"ReadCapacityUnits":8}}]""");

        assertReplicas("""
                {"RegionName":"us-east-1","ReplicaStatus":"ACTIVE","KMSMasterKeyId":"alias/mine",
                 "ProvisionedThroughputOverride":{"ReadCapacityUnits":1},
                 "GlobalSecondaryIndexes":[{"IndexName":"byA","ProvisionedThroughputOverride":{"ReadCapacityUnits":1}}],
                 "ReplicaTableClassSummary":{"TableClass":"STANDARD"}}""");
        JsonNode table = describedTable();
        assertEquals(7, table.get("ProvisionedThroughput").get("ReadCapacityUnits").asInt());
        assertEquals(1, table.get("ProvisionedThroughput").get("WriteCapacityUnits").asInt());
        assertEquals(8, table.get("GlobalSecondaryIndexes").get(0).get("ProvisionedThroughput")
                .get("ReadCapacityUnits").asInt());
        assertEquals("STANDARD_INFREQUENT_ACCESS", table.get("TableClassSummary").get("TableClass").asString());
        assertEquals("alias/home", table.get("SSEDescription").get("KMSMasterKeyArn").asString());
    }

    @Test
    void anUpdateOfTheHomeRegionKeepsToTheAccountQuota() {
        createProvisionedTable();
        updateTable("""
                "AttributeDefinitions":[{"AttributeName":"a","AttributeType":"S"}],
                "GlobalSecondaryIndexUpdates":[{"Create":{"IndexName":"second","Projection":{"ProjectionType":"ALL"},
                    "KeySchema":[{"AttributeName":"a","KeyType":"HASH"}],
                    "ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}}]""");
        updateReplica("Create", "us-east-1", "\"TableClassOverride\":\"STANDARD\"");

        AwsException refused = assertThrows(AwsException.class, () -> updateReplica("Update", "eu-west-1", """
                "ProvisionedThroughputOverride":{"ReadCapacityUnits":40000},
                "GlobalSecondaryIndexes":[{"IndexName":"byA","ProvisionedThroughputOverride":{"ReadCapacityUnits":40000}}]"""));

        assertEquals("LimitExceededException", refused.getErrorCode());
        assertEquals(1, describedTable().get("ProvisionedThroughput").get("ReadCapacityUnits").asInt());
    }

    @Test
    void aTableTurnedProvisionedDropsTheReadLimitsOfAReplica() {
        createOnDemandTable();
        updateReplica("Create", "us-east-1", """
                "OnDemandThroughputOverride":{"MaxReadRequestUnits":7},
                "GlobalSecondaryIndexes":[{"IndexName":"byA","OnDemandThroughputOverride":{"MaxReadRequestUnits":3}}]""");
        updateTable("""
                "BillingMode":"PROVISIONED","ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1},
                "GlobalSecondaryIndexUpdates":[{"Update":{"IndexName":"byA",
                    "ProvisionedThroughput":{"ReadCapacityUnits":1,"WriteCapacityUnits":1}}}]""");

        assertReplicas("""
                {"RegionName":"us-east-1","ReplicaStatus":"ACTIVE"}""");
    }

    @Test
    void aReplicaAddedAgainStartsWithoutSettings() {
        createProvisionedTable();
        encryptWithCustomerKey();
        updateReplica("Create", "us-east-1", """
                "TableClassOverride":"STANDARD_INFREQUENT_ACCESS","KMSMasterKeyId":"alias/mine",
                "GlobalSecondaryIndexes":[{"IndexName":"byA","ProvisionedThroughputOverride":{"ReadCapacityUnits":8}}]""");
        updateReplica("Create", "us-west-2", "\"KMSMasterKeyId\":\"alias/other\"");
        updateTable("\"ReplicaUpdates\":[{\"Delete\":{\"RegionName\":\"us-east-1\"}}]");
        updateReplica("Create", "us-east-1", "\"KMSMasterKeyId\":\"alias/again\"");

        assertReplicas("""
                {"RegionName":"us-west-2","ReplicaStatus":"ACTIVE","KMSMasterKeyId":"alias/other"},
                {"RegionName":"us-east-1","ReplicaStatus":"ACTIVE","KMSMasterKeyId":"alias/again"}""");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            "OnDemandThroughputOverride":{"MaxReadRequestUnits":1},"GlobalSecondaryIndexes":[{"IndexName":"other","OnDemandThroughputOverride":{"MaxReadRequestUnits":1}}] | Requested resource not found: Index other for table Tbl
            "ProvisionedThroughputOverride":{"ReadCapacityUnits":1} | One or more parameter values were invalid: Neither ReadCapacityUnits nor WriteCapacityUnits can be specified when BillingMode is PAY_PER_REQUEST
            "GlobalSecondaryIndexes":[{"IndexName":"byA","ProvisionedThroughputOverride":{"ReadCapacityUnits":1}}] | One or more parameter values were invalid: The only Updates for index: byA when TableThroughputMode is PAY_PER_REQUEST can be to OnDemandThroughput, WarmThroughput
            """)
    void aSettingAnOnDemandTableCannotHaveAddsNoReplica(String settings, String message) {
        createOnDemandTable();

        assertAddsNoReplica(settings, message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            "OnDemandThroughputOverride":{"MaxReadRequestUnits":1} | One or more parameter values were invalid: MaxReadRequestUnits for OnDemandThroughput cannot be specified when the table BillingMode is PROVISIONED
            "GlobalSecondaryIndexes":[{"IndexName":"byA","OnDemandThroughputOverride":{"MaxReadRequestUnits":1}}] | One or more parameter values were invalid: MaxReadRequestUnits for OnDemandThroughput for index : byA cannot be specified when table BillingMode is PROVISIONED
            """)
    void aReadLimitOfAProvisionedTableAddsNoReplica(String settings, String message) {
        createProvisionedTable();

        assertAddsNoReplica(settings, message);
    }

    private void assertAddsNoReplica(String settings, String message) {
        AwsException refused = assertThrows(AwsException.class,
                () -> updateReplica("Create", "us-east-1", settings));

        assertEquals(message, refused.getMessage());
        assertEquals(false, describedTable().has("Replicas"));
    }

    private void encryptWithCustomerKey() {
        updateTable("\"SSESpecification\":{\"Enabled\":true,\"KMSMasterKeyId\":\"alias/table\"}");
    }

    private void createProvisionedTable() {
        createTable("\"ProvisionedThroughput\":{\"ReadCapacityUnits\":1,\"WriteCapacityUnits\":1}",
                ",\"ProvisionedThroughput\":{\"ReadCapacityUnits\":1,\"WriteCapacityUnits\":1}");
    }

    private void createOnDemandTable() {
        createTable("\"BillingMode\":\"PAY_PER_REQUEST\"", "");
    }

    private void createTable(String billing, String indexThroughput) {
        call("CreateTable", """
                "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],"AttributeDefinitions":[
                    {"AttributeName":"pk","AttributeType":"S"},{"AttributeName":"a","AttributeType":"S"}],
                "GlobalSecondaryIndexes":[{"IndexName":"byA","Projection":{"ProjectionType":"ALL"},
                    "KeySchema":[{"AttributeName":"a","KeyType":"HASH"}]%s}],%s""".formatted(indexThroughput, billing));
    }

    private void updateReplica(String action, String region, String settings) {
        updateTable("\"ReplicaUpdates\":[{\"%s\":{\"RegionName\":\"%s\",%s}}]".formatted(action, region, settings));
    }

    private void updateTable(String members) {
        call("UpdateTable", members);
    }

    private JsonNode describedTable() {
        return call("DescribeTable", null).get("Table");
    }

    private void assertReplicas(String others) {
        assertEquals(mapper.readTree("[" + others + "," + HOME + "]"), describedTable().get("Replicas"));
    }

    private JsonNode call(String action, String members) {
        String body = "{\"TableName\":\"Tbl\"" + (members == null ? "" : "," + members) + "}";
        return handle(handler, action, mapper.readTree(body), "eu-west-1");
    }
}
