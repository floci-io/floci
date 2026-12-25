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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationInputFormat;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A StartBulkPutItems needs each action the bulk put items page's table lists, on its scope: StartBulkOperation on
 * {@code bulk-operation/*} and BulkPutItems on the target table, and no action of its own name. A restore needs the
 * read and write actions the backup page's example policies allow beside it on its target table ("DynamoDB read and
 * write permissions on the target table are necessary for restore functionality").
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbBulkAndRestoreEnforcementIntegrationTest {

    private static final String ACCOUNT_ID = "000000000000";
    private static final String ANY_BULK_OPERATION = "arn:aws:dynamodb:us-east-1:000000000000:bulk-operation/*";
    private static final List<String> READ_AND_WRITE = List.of("dynamodb:PutItem", "dynamodb:UpdateItem",
            "dynamodb:DeleteItem", "dynamodb:GetItem", "dynamodb:Query", "dynamodb:Scan", "dynamodb:BatchWriteItem");

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private record User(String name, DynamoDbClient client) {
    }

    @Test
    void startingABulkPutItemsNeedsStartBulkOperationOnAnyBulkOperation() {
        String table = tableName();
        User user = userWith(allow(List.of("dynamodb:BulkPutItems"), arn(table)));
        try (DynamoDbClient starting = user.client()) {
            assertDenied(user, "dynamodb:StartBulkOperation", ANY_BULK_OPERATION, () -> startBulkPutItems(starting,
                    table));
        }
    }

    @Test
    void startingABulkPutItemsNeedsBulkPutItemsOnTheTargetTable() {
        String table = tableName();
        User user = userWith(allow(List.of("dynamodb:StartBulkOperation"), ANY_BULK_OPERATION) + ","
                + allow(List.of("dynamodb:BulkPutItems"), arn(table + "-other")));
        try (DynamoDbClient starting = user.client()) {
            assertDenied(user, "dynamodb:BulkPutItems", arn(table), () -> startBulkPutItems(starting, table));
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
                + allow(List.of("dynamodb:BulkPutItems"), arn(table)));
        try (DynamoDbClient starting = user.client()) {
            assertThrows(ResourceNotFoundException.class, () -> startBulkPutItems(starting, table));
        }
    }

    @ParameterizedTest
    @MethodSource("readAndWrite")
    void aPointInTimeRestoreMissingAReadOrWriteActionOnItsTargetIsRefused(String missing) {
        String source = tableName();
        String target = source + "-restored";
        try (DynamoDbClient admin = admin()) {
            createWithPointInTimeRecovery(admin, source);
            User user = userWith(allow(List.of("dynamodb:RestoreTableToPointInTime"), arn(source)) + ","
                    + allow(without(missing), arn(target)));
            try (DynamoDbClient restoring = user.client()) {
                assertDenied(user, missing, arn(target), () -> restoring.restoreTableToPointInTime(r -> r
                        .sourceTableName(source).targetTableName(target).useLatestRestorableTime(true)));
            }
        }
    }

    @Test
    void aPointInTimeRestoreAllowedItsReadsAndWritesOnItsTargetSucceeds() {
        String source = tableName();
        String target = source + "-restored";
        try (DynamoDbClient admin = admin()) {
            createWithPointInTimeRecovery(admin, source);
            User user = userWith(allow(List.of("dynamodb:RestoreTableToPointInTime"), arn(source)) + ","
                    + allow(READ_AND_WRITE, arn(target)));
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
        try (DynamoDbClient admin = admin()) {
            String backup = createWithBackup(admin, table);
            User user = userWith(restoreFrom(backup, target) + "," + allow(without(missing), arn(target)));
            try (DynamoDbClient restoring = user.client()) {
                assertDenied(user, missing, arn(target),
                        () -> restoring.restoreTableFromBackup(r -> r.backupArn(backup).targetTableName(target)));
            }
        }
    }

    @Test
    void aRestoreFromABackupAllowedItsReadsAndWritesOnItsTargetSucceeds() {
        String table = tableName();
        String target = table + "-restored";
        try (DynamoDbClient admin = admin()) {
            String backup = createWithBackup(admin, table);
            User user = userWith(restoreFrom(backup, target) + "," + allow(READ_AND_WRITE, arn(target)));
            try (DynamoDbClient restoring = user.client()) {
                cleanup.register(() -> deleteTable(target));
                assertEquals(target, restoring.restoreTableFromBackup(r -> r.backupArn(backup)
                        .targetTableName(target)).tableDescription().tableName());
            }
        }
    }

    static List<String> readAndWrite() {
        return READ_AND_WRITE;
    }

    private static void startBulkPutItems(DynamoDbClient client, String table) {
        client.startBulkPutItems(r -> r.tableName(table)
                .inputS3Configuration(in -> in.s3Bucket("bulk-enforcement-input").s3KeyPrefix("in/")
                        .inputFormat(BulkOperationInputFormat.DYNAMODB_JSON))
                .outputS3Configuration(out -> out.s3Bucket("bulk-enforcement-output").s3KeyPrefix("out")
                        .outputTypeWithStrings("ERROR")));
    }

    private static void assertDenied(User user, String action, String resource, Runnable call) {
        DynamoDbException denied = assertThrows(DynamoDbException.class, call::run);
        assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
        assertEquals("User: arn:aws:iam::000000000000:user/" + user.name() + " is not authorized to perform: "
                + action + " on resource: " + resource + " because no identity-based policy allows the " + action
                + " action", denied.awsErrorDetails().errorMessage());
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
                + statement("Allow", "dynamodb:RestoreTableFromBackup", arn(target));
    }

    private static String tableName() {
        return "bulk-restore-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String arn(String table) {
        return "arn:aws:dynamodb:us-east-1:000000000000:table/" + table;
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
            try (DynamoDbClient cleaning = admin()) {
                cleaning.deleteBackup(r -> r.backupArn(backup));
            }
        });
        return backup;
    }

    private void create(DynamoDbClient admin, String table) {
        admin.createTable(r -> r.tableName(table)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH)));
        cleanup.register(() -> deleteTable(table));
    }

    private void deleteTable(String table) {
        try (DynamoDbClient cleaning = admin()) {
            cleaning.deleteTable(r -> r.tableName(table));
        }
    }

    private DynamoDbClient admin() {
        return AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT_ID, Region.US_EAST_1, baseUri);
    }

    /** A user whose one policy holds {@code statements}. */
    private User userWith(String statements) {
        String userName = "bulk-restore-" + UUID.randomUUID().toString().substring(0, 8);
        UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT_ID, "iam"),
                userName);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), userName, "only",
                policyOf(statements));
        return new User(userName, AwsTestClients.create(DynamoDbClient.builder(), user.accessKeyId(),
                user.secretAccessKey(), Region.US_EAST_1, baseUri));
    }
}
