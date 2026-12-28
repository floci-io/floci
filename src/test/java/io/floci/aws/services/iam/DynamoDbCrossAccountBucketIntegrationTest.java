package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DynamoDbEnforcementFixtures;
import io.floci.aws.testing.DynamoDbEnforcementFixtures.User;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3TestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationDescription;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationInputFormat;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationStatus;
import software.amazon.awssdk.services.dynamodb.model.ExportDescription;
import software.amazon.awssdk.services.dynamodb.model.ExportStatus;
import software.amazon.awssdk.services.dynamodb.model.ImportStatus;
import software.amazon.awssdk.services.dynamodb.model.ImportTableDescription;
import software.amazon.awssdk.services.dynamodb.model.InputFormat;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.DynamoDbEnforcementFixtures.ACCOUNT_ID;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.admin;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.tableArn;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A bulk put items operation, an import and an export read and write a bucket another account owns as the developer
 * guide's cross-account steps set them up. The request names the bucket's owner ("For an Amazon S3 bucket in another
 * account, set S3BucketOwner"), which otherwise is the caller's account ("DynamoDB sends x-amz-expected-bucket-owner,
 * which defaults to the caller's account"), and the caller's requests on the bucket are decided across accounts: "If
 * another account owns a bucket, the caller's identity policy and the bucket policy must both allow the access". A
 * bucket without a policy grants the caller nothing, and one whose policy grants the caller's account still refuses a
 * request that does not name its owner, each failing with S3AccessDenied, which the guide's failure codes say "also
 * occurs when S3BucketOwner does not match the bucket owner". Bucket names resolve across accounts here
 * ({@code global-bucket-namespace}), as AWS's do.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class DynamoDbCrossAccountBucketIntegrationTest {

    private static final String OWNER = "555566667777";
    private static final String ANY_BULK_OPERATION = "arn:aws:dynamodb:us-east-1:" + ACCOUNT_ID + ":bulk-operation/*";
    private static final List<String> READS = List.of("s3:ListBucket", "s3:GetObject");
    private static final List<String> EXPORT_WRITES =
            List.of("s3:AbortMultipartUpload", "s3:PutObject", "s3:PutObjectAcl");
    private static final List<String> BULK_WRITES = List.of("s3:PutObject", "s3:AbortMultipartUpload");

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anImportReadsAnotherAccountsBucketItsPolicyGrantsOnceTheRequestNamesItsOwner() {
        String name = name();
        String bucket = name + "-input";
        ownedBucket(bucket);
        putRecord(bucket);
        User user = userWith(statement("Allow", "dynamodb:ImportTable", tableArn(name + "-*")) + ","
                + onBucketAndObjects(READS, bucket));

        assertImportRefused(runImport(user, name + "-ungranted", bucket, OWNER));
        grantCallerAccount(bucket, READS);
        assertImportRefused(runImport(user, name + "-unnamed", bucket, null));
        ImportTableDescription done = runImport(user, name + "-named", bucket, OWNER);

        assertEquals(ImportStatus.COMPLETED, done.importStatus(), done.failureMessage());
        assertItemWritten(name + "-named");
    }

    @Test
    void anExportWritesToAnotherAccountsBucketItsPolicyGrantsOnceTheRequestNamesItsOwner() {
        String table = name();
        String bucket = table + "-output";
        ownedBucket(bucket);
        exportableTable(table);
        User user = userWith(statement("Allow", "dynamodb:ExportTableToPointInTime", tableArn(table)) + ","
                + statement("Allow", EXPORT_WRITES, objects(bucket)));

        assertExportRefused(runExport(user, table, bucket, OWNER));
        grantCallerAccount(bucket, EXPORT_WRITES);
        assertExportRefused(runExport(user, table, bucket, null));
        ExportDescription done = runExport(user, table, bucket, OWNER);

        assertEquals(ExportStatus.COMPLETED, done.exportStatus(), done.failureMessage());
        assertTrue(ownerHolds(bucket, "/manifest-summary.json"));
    }

    @Test
    void aBulkOperationReadsAndWritesAnotherAccountsBucketsTheirPoliciesGrantOnceTheRequestNamesTheirOwner() {
        String table = name();
        String input = table + "-input";
        String output = table + "-output";
        ownedBucket(input);
        putRecord(input);
        ownedBucket(output);
        createTable(table);
        User user = userWith(statement("Allow", "dynamodb:StartBulkOperation", ANY_BULK_OPERATION) + ","
                + statement("Allow", "dynamodb:BulkPutItems", tableArn(table)) + ","
                + onBucketAndObjects(READS, input) + "," + statement("Allow", BULK_WRITES, objects(output)));

        assertBulkRefused(runBulkPutItems(user, table, OWNER));
        grantCallerAccount(input, READS);
        grantCallerAccount(output, BULK_WRITES);
        assertBulkRefused(runBulkPutItems(user, table, null));
        BulkOperationDescription done = runBulkPutItems(user, table, OWNER);

        assertEquals(BulkOperationStatus.COMPLETED, done.bulkOperationStatus(), done.failureMessage());
        assertItemWritten(table);
        assertTrue(ownerHolds(output, "/manifest-files.json"));
    }

    private static void assertImportRefused(ImportTableDescription done) {
        assertEquals(ImportStatus.FAILED, done.importStatus());
        assertEquals("S3AccessDenied", done.failureCode(), done.failureMessage());
    }

    private static void assertExportRefused(ExportDescription done) {
        assertEquals(ExportStatus.FAILED, done.exportStatus());
        assertEquals("S3AccessDenied", done.failureCode(), done.failureMessage());
    }

    private static void assertBulkRefused(BulkOperationDescription done) {
        assertEquals(BulkOperationStatus.FAILED, done.bulkOperationStatus());
        assertEquals("S3AccessDenied", done.failureCode(), done.failureMessage());
    }

    /** Imports {@code bucket}'s record into a new {@code table} as {@code user}, naming {@code owner} if given. */
    private ImportTableDescription runImport(User user, String table, String bucket, String owner) {
        cleanup.register(() -> deleteTable(table));
        try (DynamoDbClient importing = user.client(); DynamoDbClient admin = admin(baseUri)) {
            String arn = importing.importTable(r -> r.s3BucketSource(source -> source.s3Bucket(bucket)
                            .s3KeyPrefix("in/").s3BucketOwner(owner))
                    .inputFormat(InputFormat.DYNAMODB_JSON)
                    .tableCreationParameters(parameters -> parameters.tableName(table)
                            .billingMode(BillingMode.PAY_PER_REQUEST)
                            .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                            .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH))))
                    .importTableDescription().importArn();
            return await().alias("DescribeImport for " + arn)
                    .pollDelay(Duration.ZERO).atMost(Duration.ofSeconds(10))
                    .until(() -> admin.describeImport(r -> r.importArn(arn)).importTableDescription(),
                            done -> done.importStatus() != ImportStatus.IN_PROGRESS);
        }
    }

    /** Exports {@code table} to {@code bucket} as {@code user}, naming {@code owner} if given. */
    private ExportDescription runExport(User user, String table, String bucket, String owner) {
        try (DynamoDbClient exporting = user.client(); DynamoDbClient admin = admin(baseUri)) {
            String arn = exporting.exportTableToPointInTime(r -> r.tableArn(tableArn(table)).s3Bucket(bucket)
                    .s3Prefix("out").s3BucketOwner(owner)).exportDescription().exportArn();
            return await().alias("DescribeExport for " + arn)
                    .pollDelay(Duration.ZERO).atMost(Duration.ofSeconds(10))
                    .until(() -> admin.describeExport(r -> r.exportArn(arn)).exportDescription(),
                            done -> done.exportStatus() != ExportStatus.IN_PROGRESS);
        }
    }

    /**
     * Puts {@code table}'s input bucket's record into it as {@code user}, its error report going to its output bucket,
     * each naming {@code owner} if given.
     */
    private BulkOperationDescription runBulkPutItems(User user, String table, String owner) {
        try (DynamoDbClient starting = user.client(); DynamoDbClient admin = admin(baseUri)) {
            String arn = starting.startBulkPutItems(r -> r.tableName(table)
                    .inputS3Configuration(in -> in.s3Bucket(table + "-input").s3KeyPrefix("in/")
                            .s3BucketOwner(owner).inputFormat(BulkOperationInputFormat.DYNAMODB_JSON))
                    .outputS3Configuration(out -> out.s3Bucket(table + "-output").s3KeyPrefix("out")
                            .s3BucketOwner(owner).outputTypeWithStrings("ERROR")))
                    .bulkOperationDescription().bulkOperationArn();
            return await().alias("DescribeBulkOperation for " + arn)
                    .pollDelay(Duration.ZERO).atMost(Duration.ofSeconds(10))
                    .until(() -> admin.describeBulkOperation(r -> r.bulkOperationArn(arn)).bulkOperationDescription(),
                            done -> done.bulkOperationStatus() != BulkOperationStatus.IN_PROGRESS
                                    && done.bulkOperationStatus() != BulkOperationStatus.CANCELLING);
        }
    }

    /** A bucket {@value #OWNER} owns, with no policy. */
    private void ownedBucket(String bucket) {
        try (S3Client s3 = ownerS3()) {
            s3.createBucket(r -> r.bucket(bucket));
        }
        cleanup.register(() -> {
            try (S3Client cleaning = ownerS3()) {
                S3TestClients.deleteBucket(cleaning, bucket);
            }
        });
    }

    private static void putRecord(String bucket) {
        try (S3Client s3 = ownerS3()) {
            s3.putObject(r -> r.bucket(bucket).key("in/data.json"),
                    RequestBody.fromString("{\"Item\":{\"pk\":{\"S\":\"a\"}}}\n"));
        }
    }

    /** Has the owner's policy of {@code bucket} grant the caller's account {@code actions} on it and its objects. */
    private static void grantCallerAccount(String bucket, List<String> actions) {
        ObjectNode statement = JsonNodeFactory.instance.objectNode().put("Effect", "Allow");
        statement.putObject("Principal").put("AWS", "arn:aws:iam::" + ACCOUNT_ID + ":root");
        actions.forEach(statement.putArray("Action")::add);
        statement.putArray("Resource").add("arn:aws:s3:::" + bucket).add(objects(bucket));
        ObjectNode policy = JsonNodeFactory.instance.objectNode().put("Version", "2012-10-17");
        policy.putArray("Statement").add(statement);
        try (S3Client s3 = ownerS3()) {
            s3.putBucketPolicy(r -> r.bucket(bucket).policy(policy.toString()));
        }
    }

    /** Whether {@code bucket} holds an object whose key ends with {@code suffix}, as its owner lists it. */
    private static boolean ownerHolds(String bucket, String suffix) {
        try (S3Client s3 = ownerS3()) {
            return s3.listObjectsV2(r -> r.bucket(bucket)).contents().stream()
                    .anyMatch(object -> object.key().endsWith(suffix));
        }
    }

    private void createTable(String table) {
        try (DynamoDbClient admin = admin(baseUri)) {
            admin.createTable(r -> r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                    .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH)));
        }
        cleanup.register(() -> deleteTable(table));
    }

    /** A new {@code table} holding one item, with point-in-time recovery on, as an export needs. */
    private void exportableTable(String table) {
        createTable(table);
        try (DynamoDbClient admin = admin(baseUri)) {
            admin.updateContinuousBackups(r -> r.tableName(table)
                    .pointInTimeRecoverySpecification(p -> p.pointInTimeRecoveryEnabled(true)));
            admin.putItem(r -> r.tableName(table).item(Map.of("pk", AttributeValue.fromS("a"))));
        }
    }

    private static void assertItemWritten(String table) {
        try (DynamoDbClient admin = admin(baseUri)) {
            assertEquals("a", admin.getItem(r -> r.tableName(table).key(Map.of("pk", AttributeValue.fromS("a"))))
                    .item().get("pk").s());
        }
    }

    /** {@code actions} on {@code bucket} and on its objects. */
    private static String onBucketAndObjects(List<String> actions, String bucket) {
        return statement("Allow", actions, "arn:aws:s3:::" + bucket) + "," + statement("Allow", actions,
                objects(bucket));
    }

    private static String objects(String bucket) {
        return "arn:aws:s3:::" + bucket + "/*";
    }

    /** An S3 client signing as {@value #OWNER}'s root, which no policy refuses. */
    private static S3Client ownerS3() {
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true), OWNER, Region.US_EAST_1, baseUri);
    }

    private static String name() {
        return "cross-account-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static void deleteTable(String table) {
        try (DynamoDbClient cleaning = admin(baseUri)) {
            cleaning.deleteTable(r -> r.tableName(table));
        }
    }

    /** A user whose one policy holds {@code statements}. */
    private User userWith(String statements) {
        return DynamoDbEnforcementFixtures.userWith(cleanup, baseUri, "cross-account", statements);
    }
}
