package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ReplicaDescription;
import software.amazon.awssdk.services.dynamodb.model.ReplicationGroupUpdate;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An UpdateTable adding a replica needs, on the table in the replica's Region, the action botocore says its request
 * invokes there ("This request invokes the CreateTableReplica action in the destination Region") and the others the
 * global tables security page lists beside it ("You must have the following permissions on the table resource in the
 * Regions for the replicas to be added"); one updating a replica needs UpdateTable on the table in its Region.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbReplicaRegionEnforcementIntegrationTest {

    private static final String ACCOUNT_ID = "000000000000";
    private static final List<String> REPLICA_ACTIONS = List.of("dynamodb:CreateTable", "dynamodb:CreateTableReplica",
            "dynamodb:Query", "dynamodb:Scan", "dynamodb:UpdateItem", "dynamodb:PutItem", "dynamodb:GetItem",
            "dynamodb:DeleteItem", "dynamodb:BatchWriteItem");

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private record User(String name, DynamoDbClient client) {
    }

    @Test
    void addingAReplicaNeedsItsActionsOnTheTableInTheReplicasRegion() {
        String table = tableName();
        User user = userWith(table, "eu-west-1", REPLICA_ACTIONS);
        try (DynamoDbClient adding = user.client();
             DynamoDbClient admin = admin()) {
            create(admin, table);
            assertDenied(user, "dynamodb:CreateTableReplica", arn("us-west-2", table),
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
             DynamoDbClient admin = admin()) {
            create(admin, table);
            assertDenied(user, "dynamodb:Query", arn("eu-west-1", table),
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
             DynamoDbClient admin = admin()) {
            create(admin, table);
            assertDenied(user, "dynamodb:CreateTableReplica", arn("us-fake-1", table),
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
        try (DynamoDbClient admin = admin();
             DynamoDbClient updatingHere = local.client();
             DynamoDbClient updating = everywhere.client()) {
            create(admin, table);
            admin.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1")));
            assertDenied(local, "dynamodb:UpdateTable", arn("eu-west-1", table),
                    () -> updatingHere.updateTable(r -> r.tableName(table).replicaUpdates(updated("eu-west-1"))));
            updating.updateTable(r -> r.tableName(table).replicaUpdates(updated("eu-west-1")));
        }
    }

    private static void assertDenied(User user, String action, String resource, Runnable call) {
        DynamoDbException denied = assertThrows(DynamoDbException.class, call::run);
        assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
        assertEquals("User: arn:aws:iam::000000000000:user/" + user.name() + " is not authorized to perform: "
                + action + " on resource: " + resource + " because no identity-based policy allows the " + action
                + " action", denied.awsErrorDetails().errorMessage());
    }

    private static ReplicationGroupUpdate created(String region) {
        return ReplicationGroupUpdate.builder().create(c -> c.regionName(region)).build();
    }

    private static ReplicationGroupUpdate updated(String region) {
        return ReplicationGroupUpdate.builder().update(u -> u.regionName(region)).build();
    }

    private static String tableName() {
        return "replica-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String arn(String region, String table) {
        return "arn:aws:dynamodb:" + region + ":000000000000:table/" + table;
    }

    private void create(DynamoDbClient admin, String table) {
        admin.createTable(r -> r.tableName(table)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH)));
        cleanup.register(() -> {
            try (DynamoDbClient cleaning = admin()) {
                cleaning.deleteTable(r -> r.tableName(table));
            }
        });
    }

    private DynamoDbClient admin() {
        return AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT_ID, Region.US_EAST_1, baseUri);
    }

    /**
     * A user allowed UpdateTable on the table in us-east-1, where the requests are sent, and {@code actions} on the
     * table in {@code region}.
     */
    private User userWith(String table, String region, List<String> actions) {
        String userName = "replica-" + UUID.randomUUID().toString().substring(0, 8);
        UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT_ID, "iam"),
                userName);
        String statements = "{\"Effect\":\"Allow\",\"Action\":\"dynamodb:UpdateTable\",\"Resource\":\""
                + arn("us-east-1", table) + "\"}";
        if (!actions.isEmpty()) {
            statements += ",{\"Effect\":\"Allow\",\"Action\":[" + actions.stream()
                    .map(action -> "\"" + action + "\"").collect(Collectors.joining(",")) + "],\"Resource\":\""
                    + arn(region, table) + "\"}";
        }
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), userName, "only",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
        return new User(userName, AwsTestClients.create(DynamoDbClient.builder(), user.accessKeyId(),
                user.secretAccessKey(), Region.US_EAST_1, baseUri));
    }
}
