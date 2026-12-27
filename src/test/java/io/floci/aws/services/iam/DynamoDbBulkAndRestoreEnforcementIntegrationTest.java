package io.floci.aws.services.iam;

import io.floci.aws.services.dynamodb.DynamoDbBulkOperationService;
import io.floci.aws.services.dynamodb.DynamoDbBulkWorkersTestAccess;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DynamoDbEnforcementFixtures;
import io.floci.aws.testing.DynamoDbEnforcementFixtures.User;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3TestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationDescription;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationStatus;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.SSEType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.Tag;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.DynamoDbEnforcementFixtures.admin;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.assertDenied;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.tableArn;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.throughDynamoDb;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A StartBulkPutItems needs each action the bulk put items page's table lists, on its scope: StartBulkOperation on
 * {@code bulk-operation/*} and BulkPutItems on the target table, and no action of its own name; the start call
 * evaluates the target table's tags and resource-based policy through that table's check. A restore needs the
 * read and write actions the backup page's example policies allow beside it on its target table ("DynamoDB read and
 * write permissions on the target table are necessary for restore functionality"). The operation then reads its input
 * and writes its output as its caller ("DynamoDB uses the caller's credentials to access Amazon S3"), each request
 * needing what the bulk put items page lists for it, and fails with S3AccessDenied for one the caller may not make.
 * "DynamoDB checks the caller's permissions again while the operation runs": a caller that has lost what it started
 * with has the operation fail with the code the page gives.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbBulkAndRestoreEnforcementIntegrationTest {

    private static final String ANY_BULK_OPERATION = "arn:aws:dynamodb:us-east-1:000000000000:bulk-operation/*";
    private static final List<String> READ_AND_WRITE = List.of("dynamodb:PutItem", "dynamodb:UpdateItem",
            "dynamodb:DeleteItem", "dynamodb:GetItem", "dynamodb:Query", "dynamodb:Scan", "dynamodb:BatchWriteItem");
    private static final List<String> INPUT_READS = List.of("s3:ListBucket", "s3:GetObject");
    private static final List<String> OUTPUT_WRITES = List.of("s3:PutObject", "s3:AbortMultipartUpload");
    private static final String THROUGH_S3 = "s3.us-east-1.amazonaws.com";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    DynamoDbBulkOperationService bulkOperations;

    /** Workers a test holds back, so an operation it starts runs only once it has changed the caller's policies. */
    private final List<Runnable> heldWorkers = new ArrayList<>();

    @AfterEach
    void releaseWorkers() {
        DynamoDbBulkWorkersTestAccess.release(bulkOperations, heldWorkers);
    }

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

    /**
     * A caller allowed the page's reads of the input ("s3:ListBucket on the bucket and s3:GetObject on the input
     * prefix") and writes of the output ("s3:PutObject and s3:AbortMultipartUpload on the output prefix") has its items
     * written and its manifest delivered.
     */
    @Test
    void aBulkOperationReadsItsInputAndWritesItsOutputAsItsCaller() {
        String table = tableName();
        User user = userWith(bulkStart(table) + "," + inputReads(table, INPUT_READS) + ","
                + outputWrites(table, OUTPUT_WRITES));

        BulkOperationDescription done = runBulkPutItems(user, table);

        assertEquals(BulkOperationStatus.COMPLETED, done.bulkOperationStatus(), done.failureMessage());
        try (DynamoDbClient admin = admin(baseUri); S3Client s3 = adminS3()) {
            assertEquals("a", admin.getItem(r -> r.tableName(table).key(Map.of("pk", AttributeValue.fromS("a"))))
                    .item().get("pk").s());
            assertTrue(s3.listObjectsV2(r -> r.bucket(table + "-output").prefix("out/")).contents().stream()
                    .anyMatch(object -> object.key().endsWith("/manifest-files.json")));
        }
    }

    /** A read of the input the caller may not make fails the operation: "the operation fails with S3AccessDenied". */
    @ParameterizedTest
    @ValueSource(strings = {"s3:ListBucket", "s3:GetObject"})
    void aCallerNotAllowedAReadOfTheInputHasTheOperationFailWithS3AccessDenied(String missing) {
        String table = tableName();
        User user = userWith(bulkStart(table) + "," + inputReads(table, allBut(INPUT_READS, missing)) + ","
                + outputWrites(table, OUTPUT_WRITES));

        BulkOperationDescription done = runBulkPutItems(user, table);

        assertEquals(BulkOperationStatus.FAILED, done.bulkOperationStatus());
        assertEquals("S3AccessDenied", done.failureCode());
        assertTrue(done.failureMessage().startsWith("User: arn:aws:iam::000000000000:user/" + user.name()
                + " is not authorized to perform: " + missing + " on resource: arn:aws:s3:::" + table + "-input"),
                done.failureMessage());
    }

    /** A write of the output the caller may not make fails the operation once its items are written. */
    @ParameterizedTest
    @ValueSource(strings = {"s3:PutObject", "s3:AbortMultipartUpload"})
    void aCallerNotAllowedAWriteOfTheOutputHasTheOperationFailWithS3AccessDenied(String missing) {
        String table = tableName();
        User user = userWith(bulkStart(table) + "," + inputReads(table, INPUT_READS) + ","
                + outputWrites(table, allBut(OUTPUT_WRITES, missing)));

        BulkOperationDescription done = runBulkPutItems(user, table);

        assertEquals(BulkOperationStatus.FAILED, done.bulkOperationStatus());
        assertEquals("S3AccessDenied", done.failureCode());
        assertTrue(done.failureMessage().startsWith("Manifest is not available. User: arn:aws:iam::000000000000:user/"
                + user.name() + " is not authorized to perform: " + missing + " on resource: arn:aws:s3:::" + table
                + "-output/out/"), done.failureMessage());
        assertEquals(1L, done.processedItemCount());
    }

    /**
     * "If another account owns a bucket, the caller's identity policy and the bucket policy must both allow the
     * access": the bucket's own policy decides beside the caller's, and its Deny refuses the read.
     */
    @Test
    void theInputBucketsPolicyDenyingTheCallerHasTheOperationFail() {
        String table = tableName();
        User user = userWith(bulkStart(table) + "," + inputReads(table, INPUT_READS) + ","
                + outputWrites(table, OUTPUT_WRITES));
        try (S3Client s3 = adminS3()) {
            createBuckets(s3, table);
            s3.putBucketPolicy(r -> r.bucket(table + "-input").policy("{\"Version\":\"2012-10-17\",\"Statement\":["
                    + "{\"Effect\":\"Deny\",\"Principal\":{\"AWS\":\"arn:aws:iam::000000000000:user/" + user.name()
                    + "\"},\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::" + table + "-input/*\"}]}"));
        }

        BulkOperationDescription done = runBulkPutItemsOnBuckets(user, table);

        assertEquals(BulkOperationStatus.FAILED, done.bulkOperationStatus());
        assertEquals("S3AccessDenied", done.failureCode());
        assertTrue(done.failureMessage().contains("is not authorized to perform: s3:GetObject on resource: "
                + "arn:aws:s3:::" + table + "-input/in/data.json"), done.failureMessage());
    }

    /**
     * An input object under a customer managed key has S3 ask AWS KMS for {@code kms:Decrypt} on the key as the
     * caller, through S3, as the page's {@code AllowKMSAccess} grants "If you use AWS KMS encryption on the Amazon S3
     * objects": a caller without it has the operation fail with the code the running page's table of failure codes
     * gives "an AWS KMS key for the table or the Amazon S3 objects", one with it has its items written.
     */
    @Test
    void anInputObjectUnderACustomerManagedKeyNeedsTheCallersDecryptOnTheKeyThroughS3() {
        String key = DynamoDbEnforcementFixtures.customerManagedKey(baseUri);
        String table = tableName();
        User user = userWith(bulkStart(table) + "," + inputReads(table, INPUT_READS) + ","
                + outputWrites(table, OUTPUT_WRITES));

        BulkOperationDescription refused = runBulkPutItems(user, table, key, null);

        assertEquals(BulkOperationStatus.FAILED, refused.bulkOperationStatus());
        assertEquals("KmsAccessDeniedException", refused.failureCode());
        assertTrue(refused.failureMessage().startsWith("User: arn:aws:iam::000000000000:user/" + user.name()
                + " is not authorized to perform: kms:Decrypt on resource: " + key), refused.failureMessage());

        String decrypting = tableName();
        User allowed = userWith(bulkStart(decrypting) + "," + inputReads(decrypting, INPUT_READS) + ","
                + outputWrites(decrypting, OUTPUT_WRITES) + ","
                + DynamoDbEnforcementFixtures.through(THROUGH_S3, key, "kms:Decrypt"));

        BulkOperationDescription done = runBulkPutItems(allowed, decrypting, key, null);

        assertEquals(BulkOperationStatus.COMPLETED, done.bulkOperationStatus(), done.failureMessage());
    }

    /**
     * Reports written under a customer managed key have S3 ask AWS KMS for {@code kms:GenerateDataKey} on it as the
     * caller, through S3: a caller without it has the operation fail with KmsAccessDeniedException once its items are
     * written, one with it has its manifest delivered.
     */
    @Test
    void reportsUnderACustomerManagedKeyNeedTheCallersGenerateDataKeyOnTheKeyThroughS3() {
        String key = DynamoDbEnforcementFixtures.customerManagedKey(baseUri);
        String table = tableName();
        User user = userWith(bulkStart(table) + "," + inputReads(table, INPUT_READS) + ","
                + outputWrites(table, OUTPUT_WRITES));

        BulkOperationDescription refused = runBulkPutItems(user, table, null, key);

        assertEquals(BulkOperationStatus.FAILED, refused.bulkOperationStatus());
        assertEquals("KmsAccessDeniedException", refused.failureCode());
        assertTrue(refused.failureMessage().startsWith("Manifest is not available. User: arn:aws:iam::000000000000:"
                + "user/" + user.name() + " is not authorized to perform: kms:GenerateDataKey on resource: " + key),
                refused.failureMessage());
        assertEquals(1L, refused.processedItemCount());

        String encrypting = tableName();
        User allowed = userWith(bulkStart(encrypting) + "," + inputReads(encrypting, INPUT_READS) + ","
                + outputWrites(encrypting, OUTPUT_WRITES) + ","
                + DynamoDbEnforcementFixtures.through(THROUGH_S3, key, "kms:GenerateDataKey"));

        BulkOperationDescription done = runBulkPutItems(allowed, encrypting, null, key);

        assertEquals(BulkOperationStatus.COMPLETED, done.bulkOperationStatus(), done.failureMessage());
        try (S3Client s3 = adminS3()) {
            assertTrue(s3.listObjectsV2(r -> r.bucket(encrypting + "-output").prefix("out/")).contents().stream()
                    .anyMatch(object -> object.key().endsWith("/manifest-files.json")));
        }
    }

    /**
     * Reports written under the output bucket's default key, with the S3 Bucket Key its default enables, have S3 ask
     * for {@code kms:GenerateDataKey} on that key as the caller, with the bucket's ARN as the encryption context, as
     * the write sends it under a Bucket Key: a caller without it has the operation fail with
     * KmsAccessDeniedException, one allowed it for that context alone has its manifest delivered.
     */
    @Test
    void reportsUnderTheOutputBucketsDefaultKeyNeedTheCallersGenerateDataKeyForTheBucketUnderABucketKey() {
        String key = DynamoDbEnforcementFixtures.customerManagedKey(baseUri);
        String table = tableName();
        User user = userWith(bulkStart(table) + "," + inputReads(table, INPUT_READS) + ","
                + outputWrites(table, OUTPUT_WRITES));

        BulkOperationDescription refused = runBulkPutItemsUnderOutputDefault(user, table, key);

        assertEquals(BulkOperationStatus.FAILED, refused.bulkOperationStatus());
        assertEquals("KmsAccessDeniedException", refused.failureCode());
        assertTrue(refused.failureMessage().startsWith("Manifest is not available. User: arn:aws:iam::000000000000:"
                + "user/" + user.name() + " is not authorized to perform: kms:GenerateDataKey on resource: " + key),
                refused.failureMessage());

        String encrypting = tableName();
        User allowed = userWith(bulkStart(encrypting) + "," + inputReads(encrypting, INPUT_READS) + ","
                + outputWrites(encrypting, OUTPUT_WRITES) + ",{\"Effect\":\"Allow\",\"Action\":\"kms:GenerateDataKey\","
                + "\"Resource\":\"" + key + "\",\"Condition\":{\"StringEquals\":{\"kms:ViaService\":\"" + THROUGH_S3
                + "\",\"kms:EncryptionContext:aws:s3:arn\":\"arn:aws:s3:::" + encrypting + "-output\"}}}");

        BulkOperationDescription done = runBulkPutItemsUnderOutputDefault(allowed, encrypting, key);

        assertEquals(BulkOperationStatus.COMPLETED, done.bulkOperationStatus(), done.failureMessage());
    }

    /**
     * {@link #runBulkPutItems(User, String)}, the output bucket encrypting by default under the KMS key {@code key}
     * with an S3 Bucket Key.
     */
    private BulkOperationDescription runBulkPutItemsUnderOutputDefault(User user, String table, String key) {
        try (S3Client s3 = adminS3()) {
            createBuckets(s3, table);
            s3.putBucketEncryption(r -> r.bucket(table + "-output").serverSideEncryptionConfiguration(
                    config -> config.rules(rule -> rule.bucketKeyEnabled(true).applyServerSideEncryptionByDefault(
                            byDefault -> byDefault.sseAlgorithm(ServerSideEncryption.AWS_KMS).kmsMasterKeyID(key)))));
        }
        return runBulkPutItemsOnBuckets(user, table);
    }

    /**
     * "If the caller loses dynamodb:BulkPutItems on the table ... the operation ends FAILED with
     * DynamoDBAccessDeniedException": denied it after the start, before the operation reads its input, the caller has
     * the operation fail with that code, writing nothing.
     */
    @Test
    void aCallerLosingBulkPutItemsOnTheTableWhileTheOperationRunsHasItFailWithDynamoDbAccessDenied() {
        String table = tableName();
        User user = userWith(bulkStart(table) + "," + inputReads(table, INPUT_READS) + ","
                + outputWrites(table, OUTPUT_WRITES));

        BulkOperationDescription done = runBulkPutItemsLosing(user, table, null,
                statement("Deny", "dynamodb:BulkPutItems", tableArn(table)));

        assertEquals(BulkOperationStatus.FAILED, done.bulkOperationStatus());
        assertEquals("DynamoDBAccessDeniedException", done.failureCode());
        assertTrue(done.failureMessage().startsWith("User: arn:aws:iam::000000000000:user/" + user.name()
                + " is not authorized to perform: dynamodb:BulkPutItems on resource: " + tableArn(table)),
                done.failureMessage());
        assertEquals(0L, done.processedItemCount());
    }

    /**
     * "... or AWS KMS access to the table's customer managed key, the operation ends FAILED with ...
     * KmsAccessDeniedException": a caller that started with kms:Decrypt on the table's key through DynamoDB, as the
     * start needs, and is denied it before the operation reads its input, has the operation fail with that code.
     */
    @Test
    void aCallerLosingTheTablesKeyWhileTheOperationRunsHasItFailWithKmsAccessDenied() {
        String key = DynamoDbEnforcementFixtures.customerManagedKey(baseUri);
        String table = tableName();
        User user = userWith(bulkStart(table) + "," + inputReads(table, INPUT_READS) + ","
                + outputWrites(table, OUTPUT_WRITES) + "," + throughDynamoDb(key, "kms:Decrypt"));

        BulkOperationDescription done = runBulkPutItemsLosing(user, table, key, statement("Deny", "kms:Decrypt", key));

        assertEquals(BulkOperationStatus.FAILED, done.bulkOperationStatus());
        assertEquals("KmsAccessDeniedException", done.failureCode());
        assertTrue(done.failureMessage().startsWith("User: arn:aws:iam::000000000000:user/" + user.name()
                + " is not authorized to perform: kms:Decrypt on resource: " + key), done.failureMessage());
        assertEquals(0L, done.processedItemCount());
    }

    /**
     * Starts a bulk put items operation as {@code user} on a new table, under the customer managed key
     * {@code tableKey} where it is given, and its buckets; gives {@code user} a policy holding {@code denied} before
     * the operation's worker runs, then runs it and gives the operation as it ended.
     */
    private BulkOperationDescription runBulkPutItemsLosing(User user, String table, String tableKey, String denied) {
        try (S3Client s3 = adminS3()) {
            createBuckets(s3, table);
        }
        try (DynamoDbClient admin = admin(baseUri)) {
            createUnderKey(admin, table, tableKey);
            DynamoDbBulkWorkersTestAccess.hold(bulkOperations, heldWorkers);
            String arn = DynamoDbEnforcementFixtures.startBulkPutItems(user.client(), table, table).bulkOperationArn();
            DynamoDbEnforcementFixtures.addPolicy(baseUri, user, "lost", denied);
            DynamoDbBulkWorkersTestAccess.release(bulkOperations, heldWorkers);
            return admin.describeBulkOperation(r -> r.bulkOperationArn(arn)).bulkOperationDescription();
        }
    }

    /** Starts a bulk put items operation as {@code user} on a new table and its buckets, and waits for it to end. */
    private BulkOperationDescription runBulkPutItems(User user, String table) {
        return runBulkPutItems(user, table, null, null);
    }

    /**
     * {@link #runBulkPutItems(User, String)} with its input object under the KMS key {@code inputKey} and its reports
     * under {@code outputKey}, where they are given.
     */
    private BulkOperationDescription runBulkPutItems(User user, String table, String inputKey, String outputKey) {
        try (S3Client s3 = adminS3()) {
            createBuckets(s3, table, inputKey);
        }
        return runBulkPutItemsOnBuckets(user, table, outputKey);
    }

    private BulkOperationDescription runBulkPutItemsOnBuckets(User user, String table) {
        return runBulkPutItemsOnBuckets(user, table, null);
    }

    private BulkOperationDescription runBulkPutItemsOnBuckets(User user, String table, String outputKey) {
        try (DynamoDbClient admin = admin(baseUri)) {
            create(admin, table);
            String arn = DynamoDbEnforcementFixtures.startBulkPutItems(user.client(), table, table, outputKey)
                    .bulkOperationArn();
            return await().alias("DescribeBulkOperation for " + arn)
                    .pollDelay(Duration.ZERO).atMost(Duration.ofSeconds(10))
                    .until(() -> admin.describeBulkOperation(r -> r.bulkOperationArn(arn)).bulkOperationDescription(),
                            done -> done.bulkOperationStatus() != BulkOperationStatus.IN_PROGRESS
                                    && done.bulkOperationStatus() != BulkOperationStatus.CANCELLING);
        }
    }

    /** The input and output buckets of {@code table}'s operation, the input holding one record. */
    private void createBuckets(S3Client s3, String table) {
        createBuckets(s3, table, null);
    }

    /** {@link #createBuckets(S3Client, String)}, the record encrypted under the KMS key {@code inputKey} if given. */
    private void createBuckets(S3Client s3, String table, String inputKey) {
        for (String bucket : List.of(table + "-input", table + "-output")) {
            s3.createBucket(r -> r.bucket(bucket));
            cleanup.register(() -> {
                try (S3Client cleaning = adminS3()) {
                    S3TestClients.deleteBucket(cleaning, bucket);
                }
            });
        }
        s3.putObject(r -> {
            r.bucket(table + "-input").key("in/data.json");
            if (inputKey != null) {
                r.serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(inputKey);
            }
        }, RequestBody.fromString("{\"Item\":{\"pk\":{\"S\":\"a\"}}}\n"));
    }

    /** What starting a bulk put items operation on {@code table} needs, as the page's table lists it. */
    private static String bulkStart(String table) {
        return allow(List.of("dynamodb:StartBulkOperation"), ANY_BULK_OPERATION) + ","
                + allow(List.of("dynamodb:BulkPutItems"), tableArn(table));
    }

    /** {@code actions} on the input bucket of {@code table}'s operation and on its objects. */
    private static String inputReads(String table, List<String> actions) {
        return allow(actions, "arn:aws:s3:::" + table + "-input") + "," + allow(actions, "arn:aws:s3:::" + table
                + "-input/*");
    }

    /** {@code actions} on the objects of the output bucket of {@code table}'s operation. */
    private static String outputWrites(String table, List<String> actions) {
        return allow(actions, "arn:aws:s3:::" + table + "-output/*");
    }

    private static List<String> allBut(List<String> actions, String missing) {
        return actions.stream().filter(action -> !action.equals(missing)).toList();
    }

    /** An S3 client signing as the account's root, which no policy refuses. */
    private static S3Client adminS3() {
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true), DynamoDbEnforcementFixtures.ACCOUNT_ID,
                Region.US_EAST_1, baseUri);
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

    /** {@code table}, encrypted under the customer managed key {@code key} where it is given. */
    private void createUnderKey(DynamoDbClient admin, String table, String key) {
        if (key == null) {
            create(admin, table);
            return;
        }
        admin.createTable(r -> r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH))
                .sseSpecification(sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(key)));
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
