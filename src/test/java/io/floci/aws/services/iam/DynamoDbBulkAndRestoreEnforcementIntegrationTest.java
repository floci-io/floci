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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationDescription;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationStatus;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.SSEType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.Tag;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.DynamoDbEnforcementFixtures.admin;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.assertDenied;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.tableArn;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.throughDynamoDb;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A StartBulkPutItems needs each action the bulk put items page's table lists, on its scope: StartBulkOperation on
 * {@code bulk-operation/*} and BulkPutItems on the target table, and no action of its own name; the start call
 * evaluates the target table's tags and resource-based policy through that table's check. A restore needs the
 * read and write actions the backup page's example policies allow beside it on its target table ("DynamoDB read and
 * write permissions on the target table are necessary for restore functionality").
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbBulkAndRestoreEnforcementIntegrationTest {

    private static final String ANY_BULK_OPERATION = "arn:aws:dynamodb:us-east-1:000000000000:bulk-operation/*";
    private static final List<String> READ_AND_WRITE = List.of("dynamodb:PutItem", "dynamodb:UpdateItem",
            "dynamodb:DeleteItem", "dynamodb:GetItem", "dynamodb:Query", "dynamodb:Scan", "dynamodb:BatchWriteItem");

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void startingABulkPutItemsNeedsStartBulkOperationOnAnyBulkOperation() {
        String table = tableName();
        User user = userWith(allow(List.of("dynamodb:BulkPutItems"), tableArn(table)));
        try (DynamoDbClient starting = user.client()) {
            assertDenied(user, "dynamodb:StartBulkOperation", ANY_BULK_OPERATION, () -> startBulkPutItems(starting,
                    table));
        }
    }

    @Test
    void startingABulkPutItemsNeedsBulkPutItemsOnTheTargetTable() {
        String table = tableName();
        User user = userWith(allow(List.of("dynamodb:StartBulkOperation"), ANY_BULK_OPERATION) + ","
                + allow(List.of("dynamodb:BulkPutItems"), tableArn(table + "-other")));
        try (DynamoDbClient starting = user.client()) {
            assertDenied(user, "dynamodb:BulkPutItems", tableArn(table), () -> startBulkPutItems(starting, table));
        }
    }

    /** An action named after the operation is none AWS has, and allows nothing. */
    @Test
    void anActionNamedStartBulkPutItemsAllowsNoBulkPutItems() {
        String table = tableName();
        User user = userWith(allow(List.of("dynamodb:StartBulkPutItems"), "*"));
        try (DynamoDbClient starting = user.client()) {
            assertDenied(user, "dynamodb:StartBulkOperation", ANY_BULK_OPERATION, () -> startBulkPutItems(starting,
                    table));
        }
    }

    /** Allowed both, a request for a table that does not exist gets past the authorization to the table's lookup. */
    @Test
    void aBulkPutItemsAllowedBothActionsIsAuthorized() {
        String table = tableName();
        User user = userWith(allow(List.of("dynamodb:StartBulkOperation"), ANY_BULK_OPERATION) + ","
                + allow(List.of("dynamodb:BulkPutItems"), tableArn(table)));
        try (DynamoDbClient starting = user.client()) {
            assertThrows(ResourceNotFoundException.class, () -> startBulkPutItems(starting, table));
        }
    }

    /** "The start call also evaluates the target table's tags": a grant scoped to them decides it. */
    @Test
    void aBulkPutItemsGrantScopedToTheTargetTablesTagsDecidesTheStart() {
        String tagged = tableName();
        String untagged = tableName();
        try (DynamoDbClient admin = admin(baseUri)) {
            create(admin, tagged, Tag.builder().key("team").value("bulk").build());
            create(admin, untagged);
        }
        User user = userWith(allow(List.of("dynamodb:StartBulkOperation"), ANY_BULK_OPERATION) + ","
                + "{\"Effect\":\"Allow\",\"Action\":\"dynamodb:BulkPutItems\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"bulk\"}}}");
        try (DynamoDbClient starting = user.client()) {
            assertEquals(BulkOperationStatus.IN_PROGRESS, startBulkPutItems(starting, tagged).bulkOperationStatus());
            assertDenied(user, "dynamodb:BulkPutItems", tableArn(untagged),
                    () -> startBulkPutItems(starting, untagged));
        }
    }

    /** "The start call also evaluates the target table's ... resource-based policy": its Deny refuses it. */
    @Test
    void theTargetTablesPolicyDenyingBulkPutItemsRefusesTheStart() {
        String table = tableName();
        User user = userWith(allow(List.of("dynamodb:StartBulkOperation"), ANY_BULK_OPERATION) + ","
                + allow(List.of("dynamodb:BulkPutItems"), tableArn(table)));
        try (DynamoDbClient admin = admin(baseUri)) {
            create(admin, table);
            admin.putResourcePolicy(r -> r.resourceArn(tableArn(table)).policy("{\"Version\":\"2012-10-17\","
                    + "\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":{\"AWS\":"
                    + "\"arn:aws:iam::000000000000:user/" + user.name() + "\"},"
                    + "\"Action\":\"dynamodb:BulkPutItems\",\"Resource\":\"" + tableArn(table) + "\"}]}"));
        }
        try (DynamoDbClient starting = user.client()) {
            DynamoDbException denied = assertThrows(DynamoDbException.class,
                    () -> startBulkPutItems(starting, table));
            assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
            assertEquals("User: arn:aws:iam::000000000000:user/" + user.name() + " is not authorized to perform: "
                    + "dynamodb:BulkPutItems on resource: " + tableArn(table) + " with an explicit deny in a "
                    + "resource-based policy", denied.awsErrorDetails().errorMessage());
        }
    }

    @ParameterizedTest
    @MethodSource("readAndWrite")
    void aPointInTimeRestoreMissingAReadOrWriteActionOnItsTargetIsRefused(String missing) {
        String source = tableName();
        String target = source + "-restored";
        try (DynamoDbClient admin = admin(baseUri)) {
            createWithPointInTimeRecovery(admin, source);
            User user = userWith(allow(List.of("dynamodb:RestoreTableToPointInTime"), tableArn(source)) + ","
                    + allow(without(missing), tableArn(target)));
            try (DynamoDbClient restoring = user.client()) {
                assertDenied(user, missing, tableArn(target), () -> restoring.restoreTableToPointInTime(r -> r
                        .sourceTableName(source).targetTableName(target).useLatestRestorableTime(true)));
            }
        }
    }

    @Test
    void aPointInTimeRestoreAllowedItsReadsAndWritesOnItsTargetSucceeds() {
        String source = tableName();
        String target = source + "-restored";
        try (DynamoDbClient admin = admin(baseUri)) {
            createWithPointInTimeRecovery(admin, source);
            User user = userWith(allow(List.of("dynamodb:RestoreTableToPointInTime"), tableArn(source)) + ","
                    + allow(READ_AND_WRITE, tableArn(target)));
            try (DynamoDbClient restoring = user.client()) {
                cleanup.register(() -> deleteTable(target));
                assertEquals(target, restoring.restoreTableToPointInTime(r -> r.sourceTableName(source)
                        .targetTableName(target).useLatestRestorableTime(true)).tableDescription().tableName());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("readAndWrite")
    void aRestoreFromABackupMissingAReadOrWriteActionOnItsTargetIsRefused(String missing) {
        String table = tableName();
        String target = table + "-restored";
        try (DynamoDbClient admin = admin(baseUri)) {
            String backup = createWithBackup(admin, table);
            User user = userWith(restoreFrom(backup, target) + "," + allow(without(missing), tableArn(target)));
            try (DynamoDbClient restoring = user.client()) {
                assertDenied(user, missing, tableArn(target),
                        () -> restoring.restoreTableFromBackup(r -> r.backupArn(backup).targetTableName(target)));
            }
        }
    }

    @Test
    void aRestoreFromABackupAllowedItsReadsAndWritesOnItsTargetSucceeds() {
        String table = tableName();
        String target = table + "-restored";
        try (DynamoDbClient admin = admin(baseUri)) {
            String backup = createWithBackup(admin, table);
            User user = userWith(restoreFrom(backup, target) + "," + allow(READ_AND_WRITE, tableArn(target)));
            try (DynamoDbClient restoring = user.client()) {
                cleanup.register(() -> deleteTable(target));
                assertEquals(target, restoring.restoreTableFromBackup(r -> r.backupArn(backup)
                        .targetTableName(target)).tableDescription().tableName());
            }
        }
    }

    @Test
    void aRestoreFromABackupOntoACustomerManagedKeyNeedsDescribeKeyAndCreateGrantOnTheKeyThroughDynamoDb() {
        String table = tableName();
        String target = table + "-restored";
        String key = DynamoDbEnforcementFixtures.customerManagedKey(baseUri);
        try (DynamoDbClient admin = admin(baseUri)) {
            String backup = createWithBackup(admin, table);
            String restore = restoreFrom(backup, target) + "," + allow(READ_AND_WRITE, tableArn(target));
            User describing = userWith(restore + "," + throughDynamoDb(key, "kms:DescribeKey"));
            try (DynamoDbClient restoring = describing.client()) {
                assertDenied(describing, "kms:CreateGrant", key, () -> restoring.restoreTableFromBackup(r -> r
                        .backupArn(backup).targetTableName(target)
                        .sseSpecificationOverride(sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(key))));
            }
            User user = userWith(restore + "," + throughDynamoDb(key, "kms:DescribeKey", "kms:CreateGrant"));
            try (DynamoDbClient restoring = user.client()) {
                cleanup.register(() -> deleteTable(target));
                assertEquals(key, restoring.restoreTableFromBackup(r -> r.backupArn(backup).targetTableName(target)
                        .sseSpecificationOverride(sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(key)))
                        .tableDescription().sseDescription().kmsMasterKeyArn());
            }
        }
    }

    @Test
    void aPointInTimeRestoreOntoACustomerManagedKeyNeedsDescribeKeyAndCreateGrantOnTheKeyThroughDynamoDb() {
        String source = tableName();
        String target = source + "-restored";
        String key = DynamoDbEnforcementFixtures.customerManagedKey(baseUri);
        try (DynamoDbClient admin = admin(baseUri)) {
            createWithPointInTimeRecovery(admin, source);
            String restore = allow(List.of("dynamodb:RestoreTableToPointInTime"), tableArn(source)) + ","
                    + allow(READ_AND_WRITE, tableArn(target));
            User user = userWith(restore);
            try (DynamoDbClient restoring = user.client()) {
                assertDenied(user, "kms:DescribeKey", key, () -> restoring.restoreTableToPointInTime(r -> r
                        .sourceTableName(source).targetTableName(target).useLatestRestorableTime(true)
                        .sseSpecificationOverride(sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(key))));
            }
            User allowed = userWith(restore + "," + throughDynamoDb(key, "kms:DescribeKey", "kms:CreateGrant"));
            try (DynamoDbClient restoring = allowed.client()) {
                cleanup.register(() -> deleteTable(target));
                assertEquals(key, restoring.restoreTableToPointInTime(r -> r.sourceTableName(source)
                        .targetTableName(target).useLatestRestorableTime(true)
                        .sseSpecificationOverride(sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(key)))
                        .tableDescription().sseDescription().kmsMasterKeyArn());
            }
        }
    }

    static List<String> readAndWrite() {
        return READ_AND_WRITE;
    }

    private static BulkOperationDescription startBulkPutItems(DynamoDbClient client, String table) {
        return DynamoDbEnforcementFixtures.startBulkPutItems(client, table, "bulk-enforcement");
    }

    private static List<String> without(String action) {
        return READ_AND_WRITE.stream().filter(each -> !each.equals(action)).toList();
    }

    private static String allow(List<String> actions, String resource) {
        return statement("Allow", actions, resource);
    }

    /** RestoreTableFromBackup on the backup and on the table it is restored to, both of which it acts on. */
    private static String restoreFrom(String backup, String target) {
        return statement("Allow", "dynamodb:RestoreTableFromBackup", backup) + ","
                + statement("Allow", "dynamodb:RestoreTableFromBackup", tableArn(target));
    }

    private static String tableName() {
        return "bulk-restore-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private void createWithPointInTimeRecovery(DynamoDbClient admin, String table) {
        create(admin, table);
        admin.updateContinuousBackups(r -> r.tableName(table)
                .pointInTimeRecoverySpecification(p -> p.pointInTimeRecoveryEnabled(true)));
    }

    private String createWithBackup(DynamoDbClient admin, String table) {
        create(admin, table);
        String backup = admin.createBackup(r -> r.tableName(table).backupName("before")).backupDetails().backupArn();
        cleanup.register(() -> {
            try (DynamoDbClient cleaning = admin(baseUri)) {
                cleaning.deleteBackup(r -> r.backupArn(backup));
            }
        });
        return backup;
    }

    private void create(DynamoDbClient admin, String table, Tag... tags) {
        admin.createTable(r -> {
            r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                    .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH));
            if (tags.length > 0) {
                r.tags(tags);
            }
        });
        cleanup.register(() -> deleteTable(table));
    }

    private void deleteTable(String table) {
        try (DynamoDbClient cleaning = admin(baseUri)) {
            cleaning.deleteTable(r -> r.tableName(table));
        }
    }

    /** A user whose one policy holds {@code statements}. */
    private User userWith(String statements) {
        return DynamoDbEnforcementFixtures.userWith(cleanup, baseUri, "bulk-restore", statements);
    }
}
