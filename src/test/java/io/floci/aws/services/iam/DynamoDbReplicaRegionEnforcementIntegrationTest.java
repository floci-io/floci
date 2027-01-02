package io.floci.aws.services.iam;

import io.floci.aws.testing.DynamoDbEnforcementFixtures;
import io.floci.aws.testing.DynamoDbEnforcementFixtures.User;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.DisassociationMode;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ReplicaDescription;
import software.amazon.awssdk.services.dynamodb.model.ReplicationGroupUpdate;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TableClass;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.DynamoDbEnforcementFixtures.REPLICATION;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.REPLICATION_ROLE;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.REPLICA_ACTIONS;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.admin;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.assertDenied;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.createsServiceLinkedRole;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.tableArn;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An UpdateTable adding a replica needs, on the table in the replica's Region, the action botocore says its request
 * invokes there ("This request invokes the CreateTableReplica action in the destination Region") and the others the
 * global tables security page lists beside it ("You must have the following permissions on the table resource in the
 * Regions for the replicas to be added"); one updating a replica needs UpdateTable on the table in its Region, and
 * one disassociating the local replica DisassociateTableReplica on the table it is sent for. Each user here may also
 * create the replication role DynamoDB creates for the account's first replica, so a replica is decided on its
 * Regions whichever test made that role; {@code DynamoDbServiceLinkedRoleCreationIntegrationTest} checks the role
 * itself.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbReplicaRegionEnforcementIntegrationTest {

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void addingAReplicaNeedsItsActionsOnTheTableInTheReplicasRegion() {
        String table = tableName();
        User user = userWith(table, "eu-west-1", REPLICA_ACTIONS);
        try (DynamoDbClient adding = user.client();
             DynamoDbClient admin = admin(baseUri)) {
            create(admin, table);
            assertDenied(user, "dynamodb:CreateTableReplica", tableArn("us-west-2", table),
                    () -> adding.updateTable(r -> r.tableName(table).replicaUpdates(created("us-west-2"))));
            adding.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1")));
            assertEquals(List.of("eu-west-1", "us-east-1"), admin.describeTable(r -> r.tableName(table)).table()
                    .replicas().stream().map(ReplicaDescription::regionName).sorted().toList());
        }
    }

    @Test
    void aReplicaRegionMissingOneOfTheListedActionsIsRefused() {
        String table = tableName();
        User user = userWith(table, "eu-west-1", REPLICA_ACTIONS.stream()
                .filter(action -> !action.equals("dynamodb:Query")).toList());
        try (DynamoDbClient adding = user.client();
             DynamoDbClient admin = admin(baseUri)) {
            create(admin, table);
            assertDenied(user, "dynamodb:Query", tableArn("eu-west-1", table),
                    () -> adding.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1"))));
        }
    }

    /**
     * A Region no partition lists, one newer than the table of them or a name no Region has, is the destination Region
     * the request names all the same, and the replica's actions are checked there.
     */
    @Test
    void aReplicaInARegionNoPartitionListsIsCheckedThereToo() {
        String table = tableName();
        User user = userWith(table, "eu-west-1", REPLICA_ACTIONS);
        try (DynamoDbClient adding = user.client();
             DynamoDbClient admin = admin(baseUri)) {
            create(admin, table);
            assertDenied(user, "dynamodb:CreateTableReplica", tableArn("us-fake-1", table),
                    () -> adding.updateTable(r -> r.tableName(table).replicaUpdates(created("us-fake-1"))));
            assertEquals(List.of(), admin.describeTable(r -> r.tableName(table)).table().replicas()
                    .stream().map(ReplicaDescription::regionName).toList());
        }
    }

    @Test
    void updatingAReplicaNeedsUpdateTableOnTheTableInItsRegion() {
        String table = tableName();
        User local = userWith(table, "us-east-1", List.of());
        User everywhere = userWith(table, "*", List.of("dynamodb:UpdateTable"));
        try (DynamoDbClient admin = admin(baseUri);
             DynamoDbClient updatingHere = local.client();
             DynamoDbClient updating = everywhere.client()) {
            create(admin, table);
            admin.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1")));
            assertDenied(local, "dynamodb:UpdateTable", tableArn("eu-west-1", table),
                    () -> updatingHere.updateTable(r -> r.tableName(table).replicaUpdates(updated("eu-west-1"))));
            updating.updateTable(r -> r.tableName(table).replicaUpdates(updated("eu-west-1")));
        }
    }

    /**
     * botocore's UpdateTable documentation: "To use this operation to disassociate a local replica, you must have the
     * dynamodb:UpdateTable and dynamodb:DisassociateTableReplica IAM permissions on the local replica."
     */
    @Test
    void disassociatingTheLocalReplicaNeedsDisassociateTableReplicaOnItsTable() {
        String table = tableName();
        User updatingOnly = userWith(table, "us-east-1", List.of());
        User user = userWith(table, "us-east-1", List.of("dynamodb:DisassociateTableReplica"));
        try (DynamoDbClient admin = admin(baseUri);
             DynamoDbClient refused = updatingOnly.client();
             DynamoDbClient disassociating = user.client()) {
            create(admin, table);
            admin.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1")));
            admin.updateTable(r -> r.tableName(table).disassociationProtectionEnabled(false));
            assertDenied(updatingOnly, "dynamodb:DisassociateTableReplica", tableArn("us-east-1", table),
                    () -> refused.updateTable(r -> r.tableName(table).replicaUpdates(disassociated("us-east-1"))));
            disassociating.updateTable(r -> r.tableName(table).replicaUpdates(disassociated("us-east-1")));
            assertEquals(List.of(), admin.describeTable(r -> r.tableName(table)).table().replicas());
        }
    }

    private static ReplicationGroupUpdate created(String region) {
        return ReplicationGroupUpdate.builder().create(c -> c.regionName(region)).build();
    }

    private static ReplicationGroupUpdate updated(String region) {
        return ReplicationGroupUpdate.builder().update(u -> u.regionName(region).tableClassOverride(TableClass.STANDARD))
                .build();
    }

    private static ReplicationGroupUpdate disassociated(String region) {
        return ReplicationGroupUpdate.builder().disassociate(d -> d.regionName(region)
                .disassociationMode(DisassociationMode.WAIT_FOR_REPLICATION)).build();
    }

    private static String tableName() {
        return "replica-" + UUID.randomUUID().toString().substring(0, 8);
    }


    private void create(DynamoDbClient admin, String table) {
        admin.createTable(r -> r.tableName(table)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH)));
        cleanup.register(() -> {
            try (DynamoDbClient cleaning = admin(baseUri)) {
                cleaning.deleteTable(r -> r.tableName(table));
            }
        });
    }

    /**
     * A user allowed UpdateTable on the table in us-east-1, where the requests are sent, {@code actions} on the table
     * in {@code region}, and the replication role DynamoDB creates.
     */
    private User userWith(String table, String region, List<String> actions) {
        String statements = "{\"Effect\":\"Allow\",\"Action\":\"dynamodb:UpdateTable\",\"Resource\":\""
                + tableArn("us-east-1", table) + "\"}," + createsServiceLinkedRole(REPLICATION, REPLICATION_ROLE);
        if (!actions.isEmpty()) {
            statements += ",{\"Effect\":\"Allow\",\"Action\":[" + actions.stream()
                    .map(action -> "\"" + action + "\"").collect(Collectors.joining(",")) + "],\"Resource\":\""
                    + tableArn(region, table) + "\"}";
        }
        return DynamoDbEnforcementFixtures.userWith(cleanup, baseUri, "replica", statements);
    }
}
