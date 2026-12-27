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
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.DynamoDbEnforcementFixtures.admin;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.assertDenied;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.tableArn;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbCreateTableResourcePolicyEnforcementIntegrationTest {

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aCreateWithAResourcePolicyNeedsPutResourcePolicyOnTheTable() {
        String table = tableName();
        String other = tableName();
        User user = userAllowed("dynamodb:CreateTable");
        try (DynamoDbClient creating = user.client();
             DynamoDbClient admin = admin(baseUri)) {
            assertDenied(user, "dynamodb:PutResourcePolicy", tableArn(table),
                    () -> create(creating, table, policyFor(table)));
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
             DynamoDbClient admin = admin(baseUri)) {
            create(creating, table, policyFor(table));
            deleteLater(table);
            assertTrue(admin.getResourcePolicy(r -> r.resourceArn(tableArn(table))).policy()
                    .contains("dynamodb:GetItem"));
        }
    }

    private static String tableName() {
        return "policy-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String policyFor(String table) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":"
                + "\"arn:aws:iam::000000000000:root\"},\"Action\":\"dynamodb:GetItem\",\"Resource\":\""
                + tableArn(table) + "\"}]}";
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

    private void deleteLater(String table) {
        cleanup.register(() -> {
            try (DynamoDbClient admin = admin(baseUri)) {
                admin.deleteTable(r -> r.tableName(table));
            }
        });
    }

    private User userAllowed(String... actions) {
        String listed = Arrays.stream(actions).map(action -> "\"" + action + "\"").collect(Collectors.joining(","));
        return DynamoDbEnforcementFixtures.userWith(cleanup, baseUri, "policy",
                "{\"Effect\":\"Allow\",\"Action\":[" + listed + "],\"Resource\":\"*\"}");
    }
}
