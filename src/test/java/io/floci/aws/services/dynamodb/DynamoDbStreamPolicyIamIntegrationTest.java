package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.ShardIteratorType;
import software.amazon.awssdk.services.dynamodb.model.StreamViewType;
import software.amazon.awssdk.services.dynamodb.streams.DynamoDbStreamsClient;

import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbStreamPolicyIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void streamPolicyDenyStopsGetRecordsWithAnIteratorTakenBeforeIt() {
        String table = "stream-policy-iam-" + UUID.randomUUID();
        DynamoDbClient root = AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.register(root::close);
        String streamArn = root.createTable(b -> b.tableName(table)
                        .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH))
                        .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                        .billingMode(BillingMode.PAY_PER_REQUEST)
                        .streamSpecification(s -> s.streamEnabled(true).streamViewType(StreamViewType.KEYS_ONLY)))
                .tableDescription().latestStreamArn();
        cleanup.register(() -> root.deleteTable(b -> b.tableName(table)));
        root.putItem(b -> b.tableName(table).item(Map.of("pk", AttributeValue.fromS("a"))));
        String name = "stream-reader-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(ACCOUNT, "iam"), name);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), name, "read-streams", """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "dynamodb:*", "Resource": "*"}]}
                """);
        try (DynamoDbStreamsClient streams = AwsTestClients.create(DynamoDbStreamsClient.builder(),
                credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String shard = streams.describeStream(b -> b.streamArn(streamArn))
                    .streamDescription().shards().getFirst().shardId();
            String iterator = streams.getShardIterator(b -> b.streamArn(streamArn).shardId(shard)
                    .shardIteratorType(ShardIteratorType.TRIM_HORIZON)).shardIterator();
            assertEquals(1, streams.getRecords(b -> b.shardIterator(iterator)).records().size());

            root.putResourcePolicy(b -> b.resourceArn(streamArn).policy("""
                    {"Version": "2012-10-17", "Statement": [{"Effect": "Deny", "Principal": {"AWS": "*"},
                     "Action": "dynamodb:GetRecords", "Resource": "%s"}]}
                    """.formatted(streamArn)));

            DynamoDbException denied = assertThrows(DynamoDbException.class,
                    () -> streams.getRecords(b -> b.shardIterator(iterator)));
            assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
            assertTrue(denied.awsErrorDetails().errorMessage().endsWith("is not authorized to perform: "
                    + "dynamodb:GetRecords on resource: " + streamArn
                    + " with an explicit deny in a resource-based policy"), denied.awsErrorDetails().errorMessage());
            assertEquals(shard, streams.describeStream(b -> b.streamArn(streamArn))
                    .streamDescription().shards().getFirst().shardId());
            DynamoDbException invalid = assertThrows(DynamoDbException.class,
                    () -> streams.getRecords(b -> b.shardIterator("x".repeat(40))));
            assertEquals("ValidationException", invalid.awsErrorDetails().errorCode());

            root.deleteResourcePolicy(b -> b.resourceArn(streamArn));
            assertEquals(1, streams.getRecords(b -> b.shardIterator(iterator)).records().size());
        }
    }
}
