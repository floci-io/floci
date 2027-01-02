package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.Replica;
import software.amazon.awssdk.services.dynamodb.model.ReplicaSettingsDescription;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.StreamViewType;
import software.amazon.awssdk.services.dynamodb.model.TableClass;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("DynamoDB Global Table Settings")
class DynamoDbGlobalTableSettingsTest {

    private static final String TABLE_NAME = "sdk-global-table-settings";
    private static String replicaRegion;

    private static DynamoDbClient ddb;

    @BeforeAll
    static void setup() {
        replicaRegion = PeerRegions.require().id();
        ddb = TestFixtures.dynamoDbClient();
        ddb.createTable(table -> table.tableName(TABLE_NAME)
                .keySchema(KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build())
                .attributeDefinitions(AttributeDefinition.builder().attributeName("pk")
                        .attributeType(ScalarAttributeType.S).build())
                .provisionedThroughput(capacity -> capacity.readCapacityUnits(5L).writeCapacityUnits(5L))
                .streamSpecification(stream -> stream.streamEnabled(true)
                        .streamViewType(StreamViewType.NEW_AND_OLD_IMAGES)));
        ddb.createGlobalTable(global -> global.globalTableName(TABLE_NAME)
                .replicationGroup(Replica.builder().regionName(replicaRegion).build()));
    }

    @AfterAll
    static void cleanup() {
        if (ddb != null) {
            ddb.updateTable(table -> table.tableName(TABLE_NAME)
                    .replicaUpdates(update -> update.delete(delete -> delete.regionName(replicaRegion))));
            ddb.deleteTable(table -> table.tableName(TABLE_NAME));
            ddb.close();
        }
    }

    @Test
    void theSdkReadsBackTheSettingsItUpdates() {
        ddb.updateGlobalTableSettings(settings -> settings.globalTableName(TABLE_NAME)
                .globalTableProvisionedWriteCapacityUnits(20L)
                .replicaSettingsUpdate(replica -> replica.regionName(replicaRegion)
                        .replicaProvisionedReadCapacityUnits(11L)
                        .replicaTableClass(TableClass.STANDARD_INFREQUENT_ACCESS)));

        List<ReplicaSettingsDescription> replicas = ddb.describeGlobalTableSettings(
                settings -> settings.globalTableName(TABLE_NAME)).replicaSettings();

        assertThat(replicas).filteredOn(replica -> replicaRegion.equals(replica.regionName())).singleElement()
                .satisfies(replica -> {
                    assertThat(replica.replicaProvisionedReadCapacityUnits()).isEqualTo(11L);
                    assertThat(replica.replicaProvisionedWriteCapacityUnits()).isEqualTo(20L);
                    assertThat(replica.replicaTableClassSummary().tableClass())
                            .isEqualTo(TableClass.STANDARD_INFREQUENT_ACCESS);
                });
    }
}
