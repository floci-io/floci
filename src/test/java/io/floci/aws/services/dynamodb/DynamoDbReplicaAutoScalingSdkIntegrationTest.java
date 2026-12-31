package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AutoScalingSettingsDescription;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ReplicaAutoScalingDescription;
import software.amazon.awssdk.services.dynamodb.model.ReplicaStatus;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TableAutoScalingDescription;
import software.amazon.awssdk.services.dynamodb.model.TableStatus;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Replica auto scaling through the AWS SDK for Java, which parses every response member strictly. */
@QuarkusTest
class DynamoDbReplicaAutoScalingSdkIntegrationTest {

    @Test
    void sdkUpdatesAndDescribesReplicaAutoScaling() {
        // Unique per run, so a run that stops early leaves nothing the next one trips over.
        String table = "ReplicaAutoScalingSdk-" + Long.toString(System.nanoTime(), 36);
        try (DynamoDbClient client = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1)) {
            client.createTable(r -> r.tableName(table)
                    .keySchema(KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build())
                    .attributeDefinitions(AttributeDefinition.builder()
                            .attributeName("pk").attributeType(ScalarAttributeType.S).build())
                    .provisionedThroughput(t -> t.readCapacityUnits(5L).writeCapacityUnits(5L))
                    .streamSpecification(s -> s.streamEnabled(true).streamViewType("NEW_AND_OLD_IMAGES")));
            client.updateTable(r -> r.tableName(table)
                    .replicaUpdates(u -> u.create(c -> c.regionName("eu-west-1"))));

            TableAutoScalingDescription updated = client.updateTableReplicaAutoScaling(r -> r.tableName(table)
                    .provisionedWriteCapacityAutoScalingUpdate(w -> w.minimumUnits(10L).maximumUnits(100L)
                            .scalingPolicyUpdate(p -> p.targetTrackingScalingPolicyConfiguration(
                                    c -> c.targetValue(80.0).scaleOutCooldown(30))))
                    .replicaUpdates(u -> u.regionName("eu-west-1")
                            .replicaProvisionedReadCapacityAutoScalingUpdate(rd -> rd.minimumUnits(5L)
                                    .maximumUnits(40L).scalingPolicyUpdate(
                                            p -> p.targetTrackingScalingPolicyConfiguration(c -> c.targetValue(70.0))))))
                    .tableAutoScalingDescription();
            assertEquals(TableStatus.ACTIVE, updated.tableStatus());

            TableAutoScalingDescription described = client.describeTableReplicaAutoScaling(r -> r.tableName(table))
                    .tableAutoScalingDescription();
            assertEquals(updated, described);
            List<ReplicaAutoScalingDescription> replicas = described.replicas();
            assertEquals(List.of("eu-west-1", "us-east-1"),
                    replicas.stream().map(ReplicaAutoScalingDescription::regionName).toList());
            for (ReplicaAutoScalingDescription replica : replicas) {
                assertEquals(ReplicaStatus.ACTIVE, replica.replicaStatus());
                AutoScalingSettingsDescription write = replica.replicaProvisionedWriteCapacityAutoScalingSettings();
                assertEquals(10L, write.minimumUnits());
                assertEquals(100L, write.maximumUnits());
                assertEquals("DynamoDBWriteCapacityUtilization:table/" + table,
                        write.scalingPolicies().getFirst().policyName());
                assertEquals(80.0, write.scalingPolicies().getFirst().targetTrackingScalingPolicyConfiguration()
                        .targetValue());
                assertEquals(30, write.scalingPolicies().getFirst().targetTrackingScalingPolicyConfiguration()
                        .scaleOutCooldown());
            }
            assertEquals(5L, replicas.getFirst().replicaProvisionedReadCapacityAutoScalingSettings().minimumUnits());
            assertNull(replicas.get(1).replicaProvisionedReadCapacityAutoScalingSettings());

            assertThrows(ResourceNotFoundException.class,
                    () -> client.describeTableReplicaAutoScaling(r -> r.tableName("NoSuchReplicaAutoScalingTable")));
        }
    }
}
