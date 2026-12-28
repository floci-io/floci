package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DynamoDbEnforcementFixtures;
import io.floci.aws.testing.DynamoDbEnforcementFixtures.User;
import io.floci.aws.testing.EnforcementFixtures;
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
import software.amazon.awssdk.services.dynamodb.model.ContributorInsightsAction;
import software.amazon.awssdk.services.dynamodb.model.ContributorInsightsStatus;
import software.amazon.awssdk.services.dynamodb.model.DestinationStatus;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ReplicaDescription;
import software.amazon.awssdk.services.dynamodb.model.ReplicationGroupUpdate;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.kinesis.KinesisClient;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.DynamoDbEnforcementFixtures.ACCOUNT_ID;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.CONTRIBUTOR_INSIGHTS;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.CONTRIBUTOR_INSIGHTS_ROLE;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.REPLICATION;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.REPLICATION_ROLE;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.REPLICA_ACTIONS;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.admin;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.assertDenied;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.createsServiceLinkedRole;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.serviceLinkedRoleArn;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.tableArn;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.query;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The first time Contributor Insights is enabled in an account, DynamoDB creates its service-linked role, and the first
 * time Kinesis streaming is, Kinesis Data Streams for DynamoDB creates its own, each as the caller: the developer
 * guide's example policies allow {@code iam:CreateServiceLinkedRole} on the role beside the operation, and "You must
 * configure permissions to allow an IAM entity (such as a user, group, or role) to create, edit, or delete a
 * service-linked role". A caller IAM does not allow it is refused, and neither the role nor the feature is made; once
 * the account has the role, the operation asks nothing of IAM's. The first replica added in an account has DynamoDB
 * create its replication role the same way.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbServiceLinkedRoleCreationIntegrationTest {

    private static final String KINESIS_STREAMING = "kinesisreplication.dynamodb.amazonaws.com";
    private static final String KINESIS_STREAMING_ROLE = "AWSServiceRoleForDynamoDBKinesisDataStreamsReplication";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void theFirstEnableOfContributorInsightsHasDynamoDbCreateItsRoleAsTheCaller() {
        removeRole(CONTRIBUTOR_INSIGHTS_ROLE);
        String first = table();
        String second = table();
        String missing = EnforcementFixtures.uniqueName("slr-missing");
        String updates = statement("Allow", "dynamodb:UpdateContributorInsights", tableArn(first)) + ","
                + statement("Allow", "dynamodb:UpdateContributorInsights", tableArn(second)) + ","
                + statement("Allow", "dynamodb:UpdateContributorInsights", tableArn(missing));
        User refused = userWith(updates);
        try (DynamoDbClient updating = refused.client()) {
            assertDenied(refused, "iam:CreateServiceLinkedRole",
                    serviceLinkedRoleArn(CONTRIBUTOR_INSIGHTS, CONTRIBUTOR_INSIGHTS_ROLE),
                    () -> enableInsights(updating, first));
            // "When you enable Contributor Insights": a disable creates no role, so it asks for none.
            assertEquals(ContributorInsightsStatus.DISABLING, updating.updateContributorInsights(r -> r
                    .tableName(first).contributorInsightsAction(ContributorInsightsAction.DISABLE))
                    .contributorInsightsStatus());
        }
        assertEquals(404, roleStatus(CONTRIBUTOR_INSIGHTS_ROLE));
        assertEquals(ContributorInsightsStatus.DISABLED, insights(first));

        User allowed = userWith(updates + "," + createsServiceLinkedRole(CONTRIBUTOR_INSIGHTS,
                CONTRIBUTOR_INSIGHTS_ROLE));
        try (DynamoDbClient updating = allowed.client()) {
            // An enable DynamoDB refuses makes no role.
            assertThrows(ResourceNotFoundException.class, () -> enableInsights(updating, missing));
            assertEquals(404, roleStatus(CONTRIBUTOR_INSIGHTS_ROLE));
            assertEquals(ContributorInsightsStatus.ENABLING, enableInsights(updating, first));
        }
        assertEquals("/aws-service-role/" + CONTRIBUTOR_INSIGHTS + "/", rolePath(CONTRIBUTOR_INSIGHTS_ROLE));

        try (DynamoDbClient updating = refused.client()) {
            assertEquals(ContributorInsightsStatus.ENABLING, enableInsights(updating, second));
        }
    }

    /** The statement's condition is decided on the role's service: allowing another service's role allows nothing. */
    @Test
    void anotherServicesRoleAllowsNoContributorInsightsRole() {
        removeRole(CONTRIBUTOR_INSIGHTS_ROLE);
        String table = table();
        User refused = userWith(statement("Allow", "dynamodb:UpdateContributorInsights", tableArn(table)) + ","
                + "{\"Effect\":\"Allow\",\"Action\":\"iam:CreateServiceLinkedRole\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringLike\":{\"iam:AWSServiceName\":\"" + KINESIS_STREAMING + "\"}}}");
        try (DynamoDbClient updating = refused.client()) {
            assertDenied(refused, "iam:CreateServiceLinkedRole",
                    serviceLinkedRoleArn(CONTRIBUTOR_INSIGHTS, CONTRIBUTOR_INSIGHTS_ROLE),
                    () -> enableInsights(updating, table));
        }
        assertEquals(404, roleStatus(CONTRIBUTOR_INSIGHTS_ROLE));
    }

    @Test
    void theFirstEnableOfKinesisStreamingCreatesItsRoleAsTheCaller() {
        removeRole(KINESIS_STREAMING_ROLE);
        String streamArn = stream();
        String first = table();
        String second = table();
        String enables = statement("Allow", "dynamodb:EnableKinesisStreamingDestination", tableArn(first)) + ","
                + statement("Allow", "dynamodb:EnableKinesisStreamingDestination", tableArn(second));
        User refused = userWith(enables);
        try (DynamoDbClient enabling = refused.client()) {
            assertDenied(refused, "iam:CreateServiceLinkedRole",
                    serviceLinkedRoleArn(KINESIS_STREAMING, KINESIS_STREAMING_ROLE),
                    () -> enabling.enableKinesisStreamingDestination(r -> r.tableName(first).streamArn(streamArn)));
        }
        assertEquals(404, roleStatus(KINESIS_STREAMING_ROLE));
        try (DynamoDbClient admin = admin(baseUri)) {
            assertTrue(admin.describeKinesisStreamingDestination(r -> r.tableName(first))
                    .kinesisDataStreamDestinations().isEmpty());
        }

        User allowed = userWith(enables + "," + createsServiceLinkedRole(KINESIS_STREAMING, KINESIS_STREAMING_ROLE));
        try (DynamoDbClient enabling = allowed.client()) {
            assertEquals(DestinationStatus.ACTIVE, enabling.enableKinesisStreamingDestination(
                    r -> r.tableName(first).streamArn(streamArn)).destinationStatus());
        }
        assertEquals("/aws-service-role/" + KINESIS_STREAMING + "/", rolePath(KINESIS_STREAMING_ROLE));

        try (DynamoDbClient enabling = refused.client()) {
            assertEquals(DestinationStatus.ACTIVE, enabling.enableKinesisStreamingDestination(
                    r -> r.tableName(second).streamArn(streamArn)).destinationStatus());
        }
    }

    /**
     * The global tables security page: "The following permission allows DynamoDB to create this role automatically
     * when you create a global table for the first time", the replication role, and an UpdateTable adding a replica is
     * how a table becomes one.
     */
    @Test
    void theFirstReplicaAddedHasDynamoDbCreateTheReplicationRoleAsTheCaller() {
        removeRole(REPLICATION_ROLE);
        String first = table();
        String second = table();
        String adds = replicaAdds(first) + "," + replicaAdds(second);
        User refused = userWith(adds);
        try (DynamoDbClient adding = refused.client()) {
            assertDenied(refused, "iam:CreateServiceLinkedRole", serviceLinkedRoleArn(REPLICATION, REPLICATION_ROLE),
                    () -> addReplica(adding, first));
        }
        assertEquals(404, roleStatus(REPLICATION_ROLE));
        assertEquals(List.of(), replicaRegions(first));

        User allowed = userWith(adds + "," + createsServiceLinkedRole(REPLICATION, REPLICATION_ROLE));
        try (DynamoDbClient adding = allowed.client()) {
            addReplica(adding, first);
        }
        assertEquals("/aws-service-role/" + REPLICATION + "/", rolePath(REPLICATION_ROLE));
        assertEquals(List.of("eu-west-1", "us-east-1"), replicaRegions(first));

        try (DynamoDbClient adding = refused.client()) {
            addReplica(adding, second);
        }
        assertEquals(List.of("eu-west-1", "us-east-1"), replicaRegions(second));
    }

    private static ContributorInsightsStatus enableInsights(DynamoDbClient client, String table) {
        return client.updateContributorInsights(r -> r.tableName(table)
                .contributorInsightsAction(ContributorInsightsAction.ENABLE)).contributorInsightsStatus();
    }

    private static ContributorInsightsStatus insights(String table) {
        try (DynamoDbClient admin = admin(baseUri)) {
            return admin.describeContributorInsights(r -> r.tableName(table)).contributorInsightsStatus();
        }
    }

    /** UpdateTable on {@code table} where the requests are sent, and what adding its replica in eu-west-1 needs. */
    private static String replicaAdds(String table) {
        return statement("Allow", "dynamodb:UpdateTable", tableArn(table)) + ","
                + statement("Allow", REPLICA_ACTIONS, tableArn("eu-west-1", table));
    }

    private static void addReplica(DynamoDbClient client, String table) {
        client.updateTable(r -> r.tableName(table).replicaUpdates(
                ReplicationGroupUpdate.builder().create(c -> c.regionName("eu-west-1")).build()));
    }

    /** The Regions of {@code table}'s replicas, its own among them once it has another, sorted. */
    private static List<String> replicaRegions(String table) {
        try (DynamoDbClient admin = admin(baseUri)) {
            return admin.describeTable(r -> r.tableName(table)).table().replicas().stream()
                    .map(ReplicaDescription::regionName).sorted().toList();
        }
    }

    private static void removeRole(String roleName) {
        DynamoDbEnforcementFixtures.removeServiceLinkedRole(baseUri, roleName);
    }

    private static int roleStatus(String roleName) {
        return DynamoDbEnforcementFixtures.roleStatus(baseUri, roleName);
    }

    private static String rolePath(String roleName) {
        return query(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), "GetRole", "RoleName", roleName)
                .statusCode(200).extract().xmlPath().getString("GetRoleResponse.GetRoleResult.Role.Path");
    }

    private String table() {
        String table = EnforcementFixtures.uniqueName("slr");
        try (DynamoDbClient admin = admin(baseUri)) {
            admin.createTable(r -> r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                    .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH)));
        }
        cleanup.register(() -> {
            try (DynamoDbClient admin = admin(baseUri)) {
                admin.deleteTable(r -> r.tableName(table));
            }
        });
        return table;
    }

    private String stream() {
        String stream = EnforcementFixtures.uniqueName("slr");
        KinesisClient kinesis = AwsTestClients.create(KinesisClient.builder(), ACCOUNT_ID, Region.US_EAST_1, baseUri);
        cleanup.register(kinesis::close);
        kinesis.createStream(r -> r.streamName(stream).shardCount(1));
        cleanup.register(() -> kinesis.deleteStream(r -> r.streamName(stream)));
        return kinesis.describeStreamSummary(r -> r.streamName(stream)).streamDescriptionSummary().streamARN();
    }

    private User userWith(String statements) {
        return DynamoDbEnforcementFixtures.userWith(cleanup, baseUri, "slr", statements);
    }
}
