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
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbCreateTableResourcePolicyEnforcementIntegrationTest {

    private static final String ACCOUNT_ID = "000000000000";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private record User(String name, DynamoDbClient client) {
    }

    @Test
    void aCreateWithAResourcePolicyNeedsPutResourcePolicyOnTheTable() {
        String table = tableName();
        String other = tableName();
        User user = userAllowed("dynamodb:CreateTable");
        try (DynamoDbClient creating = user.client();
             DynamoDbClient admin = admin()) {
            DynamoDbException denied = assertThrows(DynamoDbException.class,
                    () -> create(creating, table, policyFor(table)));
            assertEquals(400, denied.statusCode());
            assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
            assertEquals("User: arn:aws:iam::000000000000:user/" + user.name()
                    + " is not authorized to perform: dynamodb:PutResourcePolicy on resource: " + arn(table)
                    + " because no identity-based policy allows the dynamodb:PutResourcePolicy action",
                    denied.awsErrorDetails().errorMessage());
            assertFalse(admin.listTables().tableNames().contains(table));
            create(creating, other, null);
            deleteLater(other);
        }
    }

    @Test
    void aCreateWithAResourcePolicyPassesWithPutResourcePolicy() {
        String table = tableName();
        User user = userAllowed("dynamodb:CreateTable", "dynamodb:PutResourcePolicy");
        try (DynamoDbClient creating = user.client();
             DynamoDbClient admin = admin()) {
            create(creating, table, policyFor(table));
            deleteLater(table);
            assertTrue(admin.getResourcePolicy(r -> r.resourceArn(arn(table))).policy().contains("dynamodb:GetItem"));
        }
    }

    private static String tableName() {
        return "policy-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String arn(String table) {
        return "arn:aws:dynamodb:us-east-1:000000000000:table/" + table;
    }

    private static String policyFor(String table) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":"
                + "\"arn:aws:iam::000000000000:root\"},\"Action\":\"dynamodb:GetItem\",\"Resource\":\"" + arn(table)
                + "\"}]}";
    }

    private static void create(DynamoDbClient client, String table, String policy) {
        client.createTable(r -> {
            r.tableName(table)
                    .billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                    .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH));
            if (policy != null) {
                r.resourcePolicy(policy);
            }
        });
    }

    private DynamoDbClient admin() {
        return AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT_ID, Region.US_EAST_1, baseUri);
    }

    private void deleteLater(String table) {
        cleanup.register(() -> {
            try (DynamoDbClient admin = admin()) {
                admin.deleteTable(r -> r.tableName(table));
            }
        });
    }

    private User userAllowed(String... actions) {
        String userName = "policy-" + UUID.randomUUID().toString().substring(0, 8);
        UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT_ID, "iam"),
                userName);
        String listed = Arrays.stream(actions).map(action -> "\"" + action + "\"").collect(Collectors.joining(","));
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), userName, "only",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":[" + listed
                        + "],\"Resource\":\"*\"}]}");
        return new User(userName, AwsTestClients.create(DynamoDbClient.builder(), user.accessKeyId(),
                user.secretAccessKey(), Region.US_EAST_1, baseUri));
    }
}
