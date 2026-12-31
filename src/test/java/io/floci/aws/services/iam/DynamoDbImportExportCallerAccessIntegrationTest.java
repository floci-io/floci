package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DynamoDbEnforcementFixtures;
import io.floci.aws.testing.DynamoDbEnforcementFixtures.User;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3TestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.ExportDescription;
import software.amazon.awssdk.services.dynamodb.model.ExportStatus;
import software.amazon.awssdk.services.dynamodb.model.ImportStatus;
import software.amazon.awssdk.services.dynamodb.model.ImportTableDescription;
import software.amazon.awssdk.services.dynamodb.model.InputFormat;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.DynamoDbEnforcementFixtures.admin;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.tableArn;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An import reads its bucket and an export writes its files as the caller that started it. The import page: "You can
 * import data from any Amazon S3 bucket you have permission to read from", its policy of a caller giving s3:ListBucket
 * and s3:GetObject beside dynamodb:ImportTable, and the guide's troubleshooting: "If there are issues calling any of
 * the required dependencies like Amazon S3 or CloudWatch the process marks the import status as FAILED". The export
 * page: "perform S3 actions (s3:AbortMultipartUpload, s3:PutObject, and s3:PutObjectAcl)", and "Revoking these
 * permissions while an export is in progress will result in partial files."
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbImportExportCallerAccessIntegrationTest {

    private static final List<String> IMPORT_READS = List.of("s3:ListBucket", "s3:GetObject");
    private static final List<String> EXPORT_WRITES =
            List.of("s3:AbortMultipartUpload", "s3:PutObject", "s3:PutObjectAcl");
    private static final String THROUGH_S3 = "s3.us-east-1.amazonaws.com";
    private static final String DYNAMODB = "dynamodb.amazonaws.com";
    private static final String S3 = "s3.amazonaws.com";
    /** The address the test's requests arrive from, the loopback whichever way it is reached. */
    private static final List<String> LOOPBACK = List.of("127.0.0.0/8", "::1/128");

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anImportAllowedTheReadsOfItsBucketLoadsItsItems() {
        String table = tableName();
        User user = userWith(statement("Allow", "dynamodb:ImportTable", tableArn(table)) + ","
                + importReads(table, IMPORT_READS));

        ImportTableDescription done = runImport(user, table, null);

        assertEquals(ImportStatus.COMPLETED, done.importStatus(), done.failureMessage());
        try (DynamoDbClient admin = admin(baseUri)) {
            assertEquals("a", admin.getItem(r -> r.tableName(table).key(Map.of("pk", AttributeValue.fromS("a"))))
                    .item().get("pk").s());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3:ListBucket", "s3:GetObject"})
    void anImportWhoseCallerMayNotReadItsBucketFailsWithS3AccessDenied(String missing) {
        String table = tableName();
        User user = userWith(statement("Allow", "dynamodb:ImportTable", tableArn(table)) + ","
                + importReads(table, IMPORT_READS.stream().filter(action -> !action.equals(missing)).toList()));

        ImportTableDescription done = runImport(user, table, null);

        assertEquals(ImportStatus.FAILED, done.importStatus());
        assertEquals("S3AccessDenied", done.failureCode());
        assertTrue(done.failureMessage().startsWith("User: arn:aws:iam::000000000000:user/" + user.name()
                + " is not authorized to perform: " + missing + " on resource: arn:aws:s3:::" + table + "-input"),
                done.failureMessage());
    }

    /**
     * "Make sure that the role or user initiating the import has access to decrypt using the AWS KMS key": S3 asks AWS
     * KMS for kms:Decrypt on an object's key as the caller, through S3, so a caller without it has the import fail, and
     * one with it has the items loaded.
     */
    @Test
    void anImportOfAnObjectUnderACustomerManagedKeyNeedsTheCallersDecryptOnTheKeyThroughS3() {
        String key = DynamoDbEnforcementFixtures.customerManagedKey(baseUri);
        String table = tableName();
        User user = userWith(statement("Allow", "dynamodb:ImportTable", tableArn(table)) + ","
                + importReads(table, IMPORT_READS));

        ImportTableDescription refused = runImport(user, table, key);

        assertEquals(ImportStatus.FAILED, refused.importStatus());
        assertEquals("S3AccessDenied", refused.failureCode());
        assertTrue(refused.failureMessage().startsWith("User: arn:aws:iam::000000000000:user/" + user.name()
                + " is not authorized to perform: kms:Decrypt on resource: " + key), refused.failureMessage());

        String decrypting = tableName();
        User allowed = userWith(statement("Allow", "dynamodb:ImportTable", tableArn(decrypting)) + ","
                + importReads(decrypting, IMPORT_READS) + ","
                + DynamoDbEnforcementFixtures.through(THROUGH_S3, key, "kms:Decrypt"));

        ImportTableDescription done = runImport(allowed, decrypting, key);

        assertEquals(ImportStatus.COMPLETED, done.importStatus(), done.failureMessage());
        try (DynamoDbClient admin = admin(baseUri)) {
            assertEquals("a", admin.getItem(r -> r.tableName(decrypting)
                    .key(Map.of("pk", AttributeValue.fromS("a")))).item().get("pk").s());
        }
    }

    /**
     * The IAM user guide: "When FAS requests are made, aws:CalledVia, aws:CalledViaFirst, and aws:CalledViaLast
     * condition keys are populated with the service principal of the service that initiated the FAS call", and its
     * aws:CalledVia example of a chain: "the aws:CalledVia key in the request context includes
     * cloudformation.amazonaws.com and dynamodb.amazonaws.com, in that order". An import's reads of its bucket are
     * called via DynamoDB, and S3's kms:Decrypt for them via DynamoDB first and S3 last: a caller allowed them only so
     * has its items loaded, and one allowed the key only with the chain the other way round has the import fail.
     */
    @Test
    void anImportsReadsAreCalledViaDynamoDbAndItsKeyViaDynamoDbThenS3() {
        String key = DynamoDbEnforcementFixtures.customerManagedKey(baseUri);
        String table = tableName();
        User user = userWith(statement("Allow", "dynamodb:ImportTable", tableArn(table)) + ","
                + readsCalledViaDynamoDb(table) + ","
                + allowedWhen(List.of("kms:Decrypt"), key, Map.of("aws:CalledViaFirst", DYNAMODB,
                        "aws:CalledViaLast", S3)));

        ImportTableDescription done = runImport(user, table, key);

        assertEquals(ImportStatus.COMPLETED, done.importStatus(), done.failureMessage());

        String reversed = tableName();
        User refused = userWith(statement("Allow", "dynamodb:ImportTable", tableArn(reversed)) + ","
                + readsCalledViaDynamoDb(reversed) + ","
                + allowedWhen(List.of("kms:Decrypt"), key, Map.of("aws:CalledViaFirst", S3,
                        "aws:CalledViaLast", DYNAMODB)));

        ImportTableDescription failed = runImport(refused, reversed, key);

        assertEquals(ImportStatus.FAILED, failed.importStatus());
        assertEquals("S3AccessDenied", failed.failureCode());
        assertTrue(failed.failureMessage().startsWith("User: arn:aws:iam::000000000000:user/" + refused.name()
                + " is not authorized to perform: kms:Decrypt on resource: " + key), failed.failureMessage());
    }

    /**
     * The forward access sessions page: "A FAS request can occur after an initial request reaches a public AWS service
     * endpoint. In this case, subsequent FAS requests use the same aws:SourceIP condition key value". The reads an
     * import makes as its caller carry the address its ImportTable came from, so a caller allowed them from that
     * address has the items loaded, and one allowed them from another alone has the import fail.
     */
    @Test
    void anImportsReadsCarryTheAddressItsRequestCameFrom() {
        String table = tableName();
        User user = userWith(statement("Allow", "dynamodb:ImportTable", tableArn(table)) + ","
                + readsFrom(table, LOOPBACK));

        ImportTableDescription done = runImport(user, table, null);

        assertEquals(ImportStatus.COMPLETED, done.importStatus(), done.failureMessage());

        String elsewhere = tableName();
        User refused = userWith(statement("Allow", "dynamodb:ImportTable", tableArn(elsewhere)) + ","
                + readsFrom(elsewhere, List.of("203.0.113.0/24")));

        ImportTableDescription failed = runImport(refused, elsewhere, null);

        assertEquals(ImportStatus.FAILED, failed.importStatus());
        assertEquals("S3AccessDenied", failed.failureCode());
        assertTrue(failed.failureMessage().startsWith("User: arn:aws:iam::000000000000:user/" + refused.name()
                + " is not authorized to perform: s3:"), failed.failureMessage());
    }

    @Test
    void anExportAllowedTheWritesOfItsFilesDeliversItsManifest() {
        String table = tableName();
        User user = userWith(statement("Allow", "dynamodb:ExportTableToPointInTime", tableArn(table)) + ","
                + exportWrites(table, EXPORT_WRITES));

        ExportDescription done = runExport(user, table);

        assertEquals(ExportStatus.COMPLETED, done.exportStatus(), done.failureMessage());
        try (S3Client s3 = adminS3()) {
            assertTrue(s3.listObjectsV2(r -> r.bucket(table + "-output")).contents().stream()
                    .anyMatch(object -> object.key().endsWith("/manifest-summary.json")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3:AbortMultipartUpload", "s3:PutObject", "s3:PutObjectAcl"})
    void anExportWhoseCallerMayNotWriteItsFilesFails(String missing) {
        String table = tableName();
        User user = userWith(statement("Allow", "dynamodb:ExportTableToPointInTime", tableArn(table)) + ","
                + exportWrites(table, EXPORT_WRITES.stream().filter(action -> !action.equals(missing)).toList()));

        ExportDescription done = runExport(user, table);

        assertEquals(ExportStatus.FAILED, done.exportStatus());
        assertEquals("S3AccessDenied", done.failureCode());
        assertTrue(done.failureMessage().startsWith("User: arn:aws:iam::000000000000:user/" + user.name()
                + " is not authorized to perform: " + missing + " on resource: arn:aws:s3:::" + table + "-output/"),
                done.failureMessage());
    }

    /**
     * Starts an import of {@code table} as {@code user} from a new bucket holding one item, under the KMS key
     * {@code key} if given, and waits for it to end.
     */
    private ImportTableDescription runImport(User user, String table, String key) {
        String bucket = table + "-input";
        try (S3Client s3 = adminS3()) {
            createBucket(s3, bucket);
            s3.putObject(r -> {
                r.bucket(bucket).key("in/data.json");
                if (key != null) {
                    r.serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(key);
                }
            }, RequestBody.fromString("{\"Item\":{\"pk\":{\"S\":\"a\"}}}\n"));
        }
        cleanup.register(() -> deleteTable(table));
        try (DynamoDbClient importing = user.client(); DynamoDbClient admin = admin(baseUri)) {
            String arn = importing.importTable(r -> r.s3BucketSource(source -> source.s3Bucket(bucket)
                            .s3KeyPrefix("in/"))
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

    /**
     * Starts an export of a new {@code table}, holding one item, to a new bucket as {@code user}, and waits for it to
     * end.
     */
    private ExportDescription runExport(User user, String table) {
        try (S3Client s3 = adminS3()) {
            createBucket(s3, table + "-output");
        }
        try (DynamoDbClient exporting = user.client(); DynamoDbClient admin = admin(baseUri)) {
            admin.createTable(r -> r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                    .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH)));
            cleanup.register(() -> deleteTable(table));
            admin.updateContinuousBackups(r -> r.tableName(table)
                    .pointInTimeRecoverySpecification(p -> p.pointInTimeRecoveryEnabled(true)));
            admin.putItem(r -> r.tableName(table).item(Map.of("pk", AttributeValue.fromS("a"))));
            String arn = exporting.exportTableToPointInTime(r -> r.tableArn(tableArn(table))
                    .s3Bucket(table + "-output").s3Prefix("out")).exportDescription().exportArn();
            return await().alias("DescribeExport for " + arn)
                    .pollDelay(Duration.ZERO).atMost(Duration.ofSeconds(10))
                    .until(() -> admin.describeExport(r -> r.exportArn(arn)).exportDescription(),
                            done -> done.exportStatus() != ExportStatus.IN_PROGRESS);
        }
    }

    private void createBucket(S3Client s3, String bucket) {
        s3.createBucket(r -> r.bucket(bucket));
        cleanup.register(() -> {
            try (S3Client cleaning = adminS3()) {
                S3TestClients.deleteBucket(cleaning, bucket);
            }
        });
    }

    /** {@code actions} on the input bucket of {@code table}'s import and on its objects. */
    private static String importReads(String table, List<String> actions) {
        return statement("Allow", actions, "arn:aws:s3:::" + table + "-input") + ","
                + statement("Allow", actions, "arn:aws:s3:::" + table + "-input/*");
    }

    /** The reads of the input bucket of {@code table}'s import and of its objects, when called via DynamoDB. */
    private static String readsCalledViaDynamoDb(String table) {
        Map<String, String> viaDynamoDb = Map.of("aws:CalledVia", DYNAMODB);
        return allowedWhen(IMPORT_READS, "arn:aws:s3:::" + table + "-input", viaDynamoDb) + ","
                + allowedWhen(IMPORT_READS, "arn:aws:s3:::" + table + "-input/*", viaDynamoDb);
    }

    /** The reads of the input bucket of {@code table}'s import and of its objects, from an address in a range. */
    private static String readsFrom(String table, List<String> ranges) {
        StringBuilder statements = new StringBuilder();
        for (String resource : List.of("arn:aws:s3:::" + table + "-input", "arn:aws:s3:::" + table + "-input/*")) {
            ObjectNode statement = JsonNodeFactory.instance.objectNode().put("Effect", "Allow");
            IMPORT_READS.forEach(statement.putArray("Action")::add);
            ArrayNode from = statement.put("Resource", resource).putObject("Condition").putObject("IpAddress")
                    .putArray("aws:SourceIp");
            ranges.forEach(from::add);
            statements.append(statements.isEmpty() ? "" : ",").append(statement.toPrettyString());
        }
        return statements.toString();
    }

    /** {@code actions} on {@code resource}, allowed where each of {@code keys} holds its value. */
    private static String allowedWhen(List<String> actions, String resource, Map<String, String> keys) {
        ObjectNode statement = JsonNodeFactory.instance.objectNode().put("Effect", "Allow");
        actions.forEach(statement.putArray("Action")::add);
        ObjectNode equal = statement.put("Resource", resource).putObject("Condition")
                .putObject("ForAnyValue:StringEquals");
        keys.forEach(equal::put);
        return statement.toPrettyString();
    }

    /** {@code actions} on the objects of the output bucket of {@code table}'s export. */
    private static String exportWrites(String table, List<String> actions) {
        return statement("Allow", actions, "arn:aws:s3:::" + table + "-output/*");
    }

    /** An S3 client signing as the account's root, which no policy refuses. */
    private static S3Client adminS3() {
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true), DynamoDbEnforcementFixtures.ACCOUNT_ID,
                Region.US_EAST_1, baseUri);
    }

    private static String tableName() {
        return "import-export-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private void deleteTable(String table) {
        try (DynamoDbClient cleaning = admin(baseUri)) {
            cleaning.deleteTable(r -> r.tableName(table));
        }
    }

    /** A user whose one policy holds {@code statements}. */
    private User userWith(String statements) {
        return DynamoDbEnforcementFixtures.userWith(cleanup, baseUri, "import-export", statements);
    }
}
