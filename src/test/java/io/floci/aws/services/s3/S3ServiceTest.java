package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.ChecksumType;
import io.floci.aws.services.s3.model.CopyObjectOptions;
import io.floci.aws.services.s3.model.FilterRule;
import io.floci.aws.services.s3.model.GetObjectAttributesResult;
import io.floci.aws.services.s3.model.LambdaNotification;
import io.floci.aws.services.s3.model.MultipartUpload;
import io.floci.aws.services.s3.model.NotificationConfiguration;
import io.floci.aws.services.s3.model.ObjectAttributeName;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.RedirectAllRequestsTo;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.aws.services.s3.model.WebsiteRoutingRule;
import io.floci.core.storage.HybridStorage;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.HttpMethod;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class S3ServiceTest {

    @TempDir
    Path tempDir;

    private S3Service s3Service;

    @BeforeEach
    void setUp() {
        Path dataRoot = tempDir.resolve("s3");
        s3Service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), dataRoot, false);
    }

    @Test
    void restoringAnOlderBucketSnapshotPreservesItsLoggingConfiguration() {
        s3Service.createBucket("bucket", "us-east-1");
        s3Service.createBucket("logs", "us-east-1");
        String configuration = s3Service.snapshotBucketConfiguration("bucket");
        ObjectNode snapshot = (ObjectNode) JacksonConfig.jsonMapper().readTree(configuration);
        snapshot.remove("loggingConfiguration");
        String logging = "<BucketLoggingStatus><LoggingEnabled><TargetBucket>logs</TargetBucket>"
                + "<TargetPrefix>access/</TargetPrefix></LoggingEnabled></BucketLoggingStatus>";
        s3Service.putBucketLogging("bucket", logging);

        s3Service.restoreBucketConfiguration("bucket", snapshot.toString());

        assertEquals(logging, s3Service.getBucketLogging("bucket"));
    }

    @Test
    void restoringABucketSnapshotFromBeforeWebsitesWereInItKeepsTheWebsite() {
        s3Service.createBucket("bucket", "us-east-1");
        ObjectNode snapshot = (ObjectNode) JacksonConfig.jsonMapper()
                .readTree(s3Service.snapshotBucketConfiguration("bucket"));
        snapshot.remove("websiteConfiguration");
        s3Service.putBucketWebsite("bucket", new WebsiteConfiguration("index.html", null));

        s3Service.restoreBucketConfiguration("bucket", snapshot.toString());

        assertEquals("index.html", s3Service.getBucketWebsite("bucket").getIndexDocument());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            <LoggingEnabled/> | MalformedXML | The XML you provided was not well-formed or did not validate against our published schema
            <LoggingEnabled><TargetBucket/></LoggingEnabled> | InvalidTargetBucketForLogging | The target bucket for logging does not exist
            """)
    void enablingLoggingRequiresATargetBucket(String enabled, String expectedCode, String expectedMessage) {
        s3Service.createBucket("source", "us-east-1");
        String original = "<BucketLoggingStatus><LoggingEnabled><TargetBucket>source</TargetBucket>"
                + "<TargetPrefix/></LoggingEnabled></BucketLoggingStatus>";
        s3Service.putBucketLogging("source", original);

        AwsException error = assertThrows(AwsException.class, () -> s3Service.putBucketLogging("source",
                "<BucketLoggingStatus>" + enabled + "</BucketLoggingStatus>"));
        assertEquals(expectedCode, error.getErrorCode());
        assertEquals(expectedMessage, error.getMessage());
        assertEquals(400, error.getHttpStatus());
        assertEquals(original, s3Service.getBucketLogging("source"));
    }

    @Test
    void crossRegionLoggingPreservesThePriorConfiguration() {
        s3Service.createBucket("source", "us-east-1");
        s3Service.createBucket("other-region", "eu-west-1");
        String configuration = "<BucketLoggingStatus><LoggingEnabled><TargetBucket>%s</TargetBucket>"
                + "<TargetPrefix>logs/</TargetPrefix></LoggingEnabled></BucketLoggingStatus>";
        String original = configuration.formatted("source");
        s3Service.putBucketLogging("source", original);

        AwsException error = assertThrows(AwsException.class,
                () -> s3Service.putBucketLogging("source", configuration.formatted("other-region")));
        assertEquals("CrossLocationLoggingProhibited", error.getErrorCode());
        assertEquals("Cross-location logging not allowed. Buckets in one geographic location cannot log information "
                + "to a bucket in another location.", error.getMessage());
        assertEquals(403, error.getHttpStatus());
        assertEquals(original, s3Service.getBucketLogging("source"));
    }

    /**
     * The keys S3 offers a principal's request on a bucket to a check made outside S3: the owner's account, the
     * request time and that the principal is not a service, but no {@code aws:SourceIp}, which AWS redacts from a
     * call a service makes.
     */
    @Test
    void aPrincipalsRequestContextNamesTheBucketOwnerAndNoAddress() {
        s3Service.createBucket("context-bucket", "us-east-1");

        Map<String, List<String>> context =
                s3Service.principalRequestContext("s3:GetObject", "arn:aws:s3:::context-bucket/key");

        assertEquals(List.of("000000000000"), context.get("aws:ResourceAccount"));
        assertEquals(List.of("false"), context.get("aws:PrincipalIsAWSService"));
        assertTrue(context.containsKey("aws:CurrentTime"));
        assertFalse(context.containsKey("aws:SourceIp"));
        assertFalse(s3Service.principalRequestContext("s3:GetObject", "arn:aws:s3:::no-such-bucket/key")
                .containsKey("aws:ResourceAccount"));
    }

    /**
     * The keys of an object's request are those its action takes, as the Service Reference gives them: a read
     * offers {@code s3:ResourceAccount} and the tags of the object's current version, and a write, which takes no
     * {@code s3:ExistingObjectTag/<key>}, offers no tags of the object it would replace.
     */
    @Test
    void aPrincipalsRequestContextOffersTheKeysItsActionTakes() {
        s3Service.createBucket("tagged-bucket", "eu-west-2");
        s3Service.putObject("tagged-bucket", "key", "data".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
        s3Service.putObjectTagging("tagged-bucket", "key", Map.of("classification", "private"));

        Map<String, List<String>> read =
                s3Service.principalRequestContext("s3:GetObject", "arn:aws:s3:::tagged-bucket/key");
        // S3 serves a bucket only at its own Region's endpoint, so that is the Region the request was called in.
        assertTrue(IamGlobalConditionKeys.calledInResourceRegion("s3"));
        assertFalse(IamGlobalConditionKeys.regionCalledKeys().isEmpty());
        IamGlobalConditionKeys.regionCalledKeys().forEach(key -> assertEquals(List.of("eu-west-2"), read.get(key)));
        assertEquals(List.of("000000000000"), read.get("s3:ResourceAccount"));
        assertEquals(List.of("private"), read.get("s3:ExistingObjectTag/classification"));
        assertFalse(s3Service.principalRequestContext("s3:PutObject", "arn:aws:s3:::tagged-bucket/key")
                .containsKey("s3:ExistingObjectTag/classification"));
    }

    @Test
    void deletingTheLatestVersionPromotesThePreviousVersionsFile() throws IOException {
        s3Service.createBucket("promotion-bucket", "us-east-1");
        s3Service.putBucketVersioning("promotion-bucket", "Enabled");
        S3Object first = s3Service.putObject("promotion-bucket", "key",
                "first".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
        S3Object second = s3Service.putObject("promotion-bucket", "key",
                "second".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());

        s3Service.deleteObject("promotion-bucket", "key", second.getVersionId());

        S3Object current = s3Service.getObject("promotion-bucket", "key");
        assertEquals(first.getVersionId(), current.getVersionId());
        assertArrayEquals("first".getBytes(StandardCharsets.UTF_8), current.getData());
        List<Path> objectFiles;
        try (Stream<Path> files = Files.walk(tempDir.resolve("s3"))) {
            objectFiles = files.filter(path -> path.getFileName().toString().endsWith(".s3data")).toList();
        }
        assertEquals(2, objectFiles.size(), "the promoted version's file and the current file: " + objectFiles);
        // Without hard links the promotion copies the file instead, which is still correct.
        if (hardLinksSupported(tempDir)) {
            assertTrue(Files.isSameFile(objectFiles.get(0), objectFiles.get(1)),
                    "the current file should be the promoted version's file, linked rather than read and copied");
        }
    }

    private static boolean hardLinksSupported(Path dir) throws IOException {
        Path probe = Files.createTempFile(dir, "link-probe", null);
        Path link = probe.resolveSibling(probe.getFileName() + ".link");
        try {
            Files.createLink(link, probe);
            return true;
        } catch (UnsupportedOperationException | IOException unsupported) {
            return false;
        } finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(probe);
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void constructorThrowsWhenDataRootUncreatable() throws Exception {
        Assumptions.assumeFalse("root".equals(System.getProperty("user.name")),
                "root ignores directory write permissions");
        Path readOnlyParent = tempDir.resolve("ro");
        Files.createDirectories(readOnlyParent);
        assertTrue(readOnlyParent.toFile().setWritable(false));
        try {
            Path dataRoot = readOnlyParent.resolve("s3");
            assertThrows(UncheckedIOException.class,
                    () -> new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), dataRoot, false));
        } finally {
            assertTrue(readOnlyParent.toFile().setWritable(true));
        }
    }

    @Test
    void createBucket() {
        Bucket bucket = s3Service.createBucket("test-bucket", "us-east-1");
        assertEquals("test-bucket", bucket.getName());
        assertNotNull(bucket.getCreationDate());
    }

    @Test
    void createBucketStoresRegion() {
        s3Service.createBucket("eu-bucket", "eu-central-1");
        assertEquals("eu-central-1", s3Service.getBucketRegion("eu-bucket"));
    }

    @Test
    void createBucketNullRegionWhenNotProvided() {
        s3Service.createBucket("default-bucket", null);
        assertNull(s3Service.getBucketRegion("default-bucket"));
    }

    @Test
    void objectExistsReturnsFalseForMissingKey() {
        s3Service.createBucket("exists-bucket", "us-east-1");
        assertFalse(s3Service.objectExists("exists-bucket", "no-such-key"));
    }

    @Test
    void objectExistsRethrowsWhenBucketMissing() {
        // A missing key returns false, but a non-"not found" storage error (here NoSuchBucket) must
        // surface rather than be masked as "object absent".
        AwsException e = assertThrows(AwsException.class,
                () -> s3Service.objectExists("no-such-bucket", "any-key"));
        assertEquals("NoSuchBucket", e.getErrorCode());
    }

    @Test
    void createDuplicateBucketInUsEast1IsIdempotent() {
        Bucket first = s3Service.createBucket("test-bucket", "us-east-1");
        Bucket duplicate = s3Service.createBucket("test-bucket", "us-east-1");
        assertSame(first, duplicate);
    }

    @Test
    void createDuplicateBucketOutsideUsEast1Throws() {
        s3Service.createBucket("eu-bucket", "eu-central-1");
        assertThrows(AwsException.class, () -> s3Service.createBucket("eu-bucket", "eu-central-1"));
    }

    @Test
    void deleteBucket() {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.deleteBucket("test-bucket");
        assertThrows(AwsException.class, () -> s3Service.deleteBucket("test-bucket"));
    }

    @Test
    void deleteNonEmptyBucketThrows() {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.putObject("test-bucket", "file.txt", "hello".getBytes(), "text/plain", null);
        assertThrows(AwsException.class, () -> s3Service.deleteBucket("test-bucket"));
    }

    @Test
    void deleteNonExistentBucketThrows() {
        assertThrows(AwsException.class, () -> s3Service.deleteBucket("nonexistent"));
    }

    @Test
    void listBuckets() {
        s3Service.createBucket("bucket-a", "us-east-1");
        s3Service.createBucket("bucket-b", "us-east-1");

        List<Bucket> buckets = s3Service.listBuckets();
        assertEquals(2, buckets.size());
    }

    @Test
    void serviceOwnedBucketsStayHiddenWithoutHidingCustomerNames() throws Exception {
        s3Service.createBucket("awslambda-eu-west-1-tasks", "eu-west-1");
        Bucket internal = s3Service.createServiceOwnedBucket("awslambda-us-east-1-tasks", "us-east-1");
        assertTrue(internal.isServiceOwned());
        assertEquals(List.of("awslambda-eu-west-1-tasks"),
                s3Service.listBuckets().stream().map(Bucket::getName).toList());

        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        Bucket restored = mapper.readValue(mapper.writeValueAsBytes(internal), Bucket.class);
        assertTrue(restored.isServiceOwned());
        assertFalse(mapper.readValue("{\"name\":\"legacy-customer\"}", Bucket.class).isServiceOwned());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"us-east-1", "eu-west-1"})
    void customerCreateCannotClaimServiceOwnedBucket(String region) {
        String name = "service-owned-bucket";
        Bucket bucket = s3Service.createServiceOwnedBucket(name, region);

        AwsException conflict = assertThrows(AwsException.class,
                () -> s3Service.createBucket(name, region));

        assertEquals("BucketAlreadyExists", conflict.getErrorCode());
        assertEquals(409, conflict.getHttpStatus());
        assertTrue(bucket.isServiceOwned());
        assertTrue(s3Service.listBuckets().isEmpty());
    }

    @Test
    void listBucketsHidesScratchBucketsButKeepsOtherInternalPrefixBuckets() {
        s3Service.createBucket("bucket-a", "us-east-1");
        s3Service.createBucket(S3Service.REDSHIFT_SPECTRUM_SCRATCH_BUCKET, "us-east-1");
        s3Service.putBucketTagging(S3Service.REDSHIFT_SPECTRUM_SCRATCH_BUCKET, Map.of(
                S3Service.INTERNAL_BUCKET_TAG_KEY, S3Service.REDSHIFT_SPECTRUM_SCRATCH_TAG_VALUE));
        s3Service.createBucket(S3Service.REDSHIFT_UNLOAD_STAGING_BUCKET, "us-east-1");
        s3Service.putBucketTagging(S3Service.REDSHIFT_UNLOAD_STAGING_BUCKET, Map.of(
                S3Service.INTERNAL_BUCKET_TAG_KEY, S3Service.REDSHIFT_UNLOAD_STAGING_TAG_VALUE));
        String userBucket = S3Service.INTERNAL_BUCKET_PREFIX + "customer-data";
        s3Service.createBucket(userBucket, "us-east-1");

        List<Bucket> buckets = s3Service.listBuckets();

        assertEquals(2, buckets.size());
        assertTrue(buckets.stream().anyMatch(bucket -> "bucket-a".equals(bucket.getName())));
        assertTrue(buckets.stream().anyMatch(bucket -> userBucket.equals(bucket.getName())));
        assertFalse(buckets.stream().anyMatch(bucket ->
                S3Service.REDSHIFT_SPECTRUM_SCRATCH_BUCKET.equals(bucket.getName())));
    }

    @Test
    void scratchSetupRejectsUserBucketsAndReusesInternalBuckets() throws Exception {
        for (S3ScratchSpace space : S3ScratchSpace.values()) {
            s3Service.createBucket(space.bucketName(), "us-east-1");
            assertThrows(IOException.class, () -> space.ensureBucket(s3Service, "us-east-1"));
            assertFalse(s3Service.isScratchBucket(space.bucketName()));
            assertTrue(s3Service.getBucketTagging(space.bucketName()).isEmpty());
            assertTrue(s3Service.listBuckets().stream().anyMatch(bucket -> space.bucketName().equals(bucket.getName())));
            s3Service.deleteBucket(space.bucketName());
            space.ensureBucket(s3Service, "us-east-1");
            space.ensureBucket(s3Service, "us-east-1");
            assertTrue(s3Service.isScratchBucket(space.bucketName()));
            assertTrue(s3Service.listBuckets().stream().noneMatch(bucket -> space.bucketName().equals(bucket.getName())));
        }
    }

    @Test
    void putObjectLastModifiedHasMillisecondPrecision() {
        s3Service.createBucket("test-bucket", null);
        S3Object obj = s3Service.putObject("test-bucket", "file.txt", "data".getBytes(), null, null);
        assertEquals(0, obj.getLastModified().getNano() % 1_000_000);
    }

    @Test
    void putAndGetObject() {
        s3Service.createBucket("test-bucket", "us-east-1");
        byte[] data = "Hello World".getBytes(StandardCharsets.UTF_8);
        S3Object put = s3Service.putObject("test-bucket", "greeting.txt", data, "text/plain", null);

        assertNotNull(put.getETag());
        assertEquals(11, put.getSize());

        S3Object got = s3Service.getObject("test-bucket", "greeting.txt");
        assertArrayEquals(data, got.getData());
        assertEquals("text/plain", got.getContentType());
    }

    @Test
    void putObjectTreatsBlankServerSideEncryptionAsAbsentAndAppliesTheBucketDefault() {
        s3Service.createBucket("test-bucket", "us-east-1");

        S3Object put = s3Service.putObject(
                "test-bucket",
                "blank-sse.txt",
                "data".getBytes(StandardCharsets.UTF_8),
                "text/plain",
                null,
                new PutObjectOptions().withServerSideEncryption("   ")
        );

        assertEquals("AES256", put.getServerSideEncryption());
    }

    @Test
    void putObjectRejectsUnsupportedServerSideEncryption() {
        s3Service.createBucket("test-bucket", "us-east-1");

        AwsException exception = assertThrows(AwsException.class, () ->
                s3Service.putObject(
                        "test-bucket",
                        "invalid-sse.txt",
                        "data".getBytes(StandardCharsets.UTF_8),
                        "text/plain",
                        null,
                        new PutObjectOptions().withServerSideEncryption("totally-unsupported")
                )
        );

        assertEquals("InvalidArgument", exception.getErrorCode());
        assertTrue(exception.getMessage().contains("Unsupported x-amz-server-side-encryption value"));
    }

    @Test
    void putObjectRefusesKmsKeyIdWithoutServerSideEncryption() {
        s3Service.createBucket("test-bucket", "us-east-1");

        AwsException exception = assertThrows(AwsException.class, () ->
                s3Service.putObject(
                        "test-bucket",
                        "kms-id-without-algorithm.txt",
                        "data".getBytes(StandardCharsets.UTF_8),
                        "text/plain",
                        null,
                        new PutObjectOptions()
                                .withSseKmsKeyId("arn:aws:kms:us-east-1:000000000000:key/test-key")
                )
        );

        assertEquals("InvalidArgument", exception.getErrorCode());
        assertEquals("Server Side Encryption with AWS KMS managed key requires HTTP header x-amz-server-side-encryption : aws:kms",
                exception.getMessage());
        assertThrows(AwsException.class, () -> s3Service.getObject("test-bucket", "kms-id-without-algorithm.txt"));
    }

    @Test
    void putObjectRefusesKmsKeyIdWithAes256() {
        s3Service.createBucket("test-bucket", "us-east-1");

        AwsException exception = assertThrows(AwsException.class, () ->
                s3Service.putObject(
                        "test-bucket",
                        "kms-id-with-aes256.txt",
                        "data".getBytes(StandardCharsets.UTF_8),
                        "text/plain",
                        null,
                        new PutObjectOptions()
                                .withServerSideEncryption("AES256")
                                .withSseKmsKeyId("arn:aws:kms:us-east-1:000000000000:key/test-key")
                )
        );

        assertEquals("InvalidArgument", exception.getErrorCode());
        assertEquals("Server Side Encryption with AWS KMS managed key requires HTTP header x-amz-server-side-encryption : aws:kms",
                exception.getMessage());
    }

    @Test
    void putObjectRefusesAnEmptyKmsKeyIdWithoutServerSideEncryption() {
        s3Service.createBucket("test-bucket", "us-east-1");

        AwsException exception = assertThrows(AwsException.class, () ->
                s3Service.putObject(
                        "test-bucket",
                        "empty-kms-id.txt",
                        "data".getBytes(StandardCharsets.UTF_8),
                        "text/plain",
                        null,
                        new PutObjectOptions().withSseKmsKeyId("")
                )
        );

        assertEquals("InvalidArgument", exception.getErrorCode());
        assertEquals("Server Side Encryption with AWS KMS managed key requires HTTP header x-amz-server-side-encryption : aws:kms",
                exception.getMessage());
    }

    @Test
    void putObjectWithKmsKeepsTheKeyId() {
        s3Service.createBucket("test-bucket", "us-east-1");
        String kmsKeyId = "arn:aws:kms:us-east-1:000000000000:key/test-key";

        S3Object put = s3Service.putObject(
                "test-bucket",
                "kms-with-key-id.txt",
                "data".getBytes(StandardCharsets.UTF_8),
                "text/plain",
                null,
                new PutObjectOptions()
                        .withServerSideEncryption("aws:kms")
                        .withSseKmsKeyId(kmsKeyId)
        );

        assertEquals("aws:kms", put.getServerSideEncryption());
        assertEquals(kmsKeyId, put.getSseKmsKeyId());
    }

    @Test
    void putObjectWithDsseKeepsTheKeyId() {
        s3Service.createBucket("test-bucket", "us-east-1");
        String kmsKeyId = "arn:aws:kms:us-east-1:000000000000:key/test-key";

        S3Object put = s3Service.putObject(
                "test-bucket",
                "dsse-with-key-id.txt",
                "data".getBytes(StandardCharsets.UTF_8),
                "text/plain",
                null,
                new PutObjectOptions()
                        .withServerSideEncryption("aws:kms:dsse")
                        .withSseKmsKeyId(kmsKeyId)
        );

        assertEquals("aws:kms:dsse", put.getServerSideEncryption());
        assertEquals(kmsKeyId, put.getSseKmsKeyId());
    }

    @Test
    void streamedPutObjectRefusesKmsKeyIdWithoutReadingTheBody() {
        s3Service.createBucket("test-bucket", "us-east-1");
        InputStream body = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("the body must not be read");
            }
        };

        AwsException exception = assertThrows(AwsException.class, () ->
                s3Service.putObject("test-bucket", "streamed-kms-id.txt", body, UploadChecksums.NONE,
                        "text/plain", null,
                        new PutObjectOptions()
                                .withSseKmsKeyId("arn:aws:kms:us-east-1:000000000000:key/test-key"))
        );

        assertEquals("InvalidArgument", exception.getErrorCode());
        assertEquals("Server Side Encryption with AWS KMS managed key requires HTTP header x-amz-server-side-encryption : aws:kms",
                exception.getMessage());
    }

    @Test
    void putObjectWritesFileToDisk() {
        s3Service.createBucket("test-bucket", "us-east-1");
        byte[] data = "file content".getBytes(StandardCharsets.UTF_8);
        s3Service.putObject("test-bucket", "docs/readme.txt", data, "text/plain", null);

        Path filePath = tempDir.resolve("s3/.accounts/000000000000/test-bucket/docs/readme.txt.s3data");
        assertTrue(Files.exists(filePath));
        assertArrayEquals(data, assertDoesNotThrow(() -> Files.readAllBytes(filePath)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "..", ".", "../", "a/b", "../victim", ".accounts", ".versions", ".annotations", "a\\b", "   "
    })
    void createBucketRejectsANameThatWouldNotStayInsideTheAccountDirectory(String bucketName) {
        AwsException ex = assertThrows(AwsException.class,
                () -> s3Service.createBucket(bucketName, "us-east-1"), bucketName);
        assertEquals("InvalidBucketName", ex.getErrorCode());
    }

    @Test
    void bucketStoredWithoutARegionIsInTheDefaultRegion() {
        // A bucket persisted before buckets recorded their Region is in the default one, as
        // ListBuckets reports it, so the region redirect still applies to it.
        InMemoryStorage<String, Bucket> bucketStore = new InMemoryStorage<>();
        S3Service service = new S3Service(bucketStore, new InMemoryStorage<>(), tempDir.resolve("legacy-region"),
                false, (LambdaService) null, new RegionResolver("eu-west-2", "000000000000"));
        Bucket unrecorded = new Bucket("legacy-null-region");
        unrecorded.setRegion(null);
        bucketStore.put(unrecorded.getName(), unrecorded);
        Bucket blank = new Bucket("legacy-blank-region");
        blank.setRegion("");
        bucketStore.put(blank.getName(), blank);
        Bucket recorded = new Bucket("recorded-region");
        recorded.setRegion("ap-south-1");
        bucketStore.put(recorded.getName(), recorded);

        assertEquals(Optional.of("eu-west-2"), service.findBucketRegion("legacy-null-region"));
        assertEquals(Optional.of("eu-west-2"), service.findBucketRegion("legacy-blank-region"));
        assertEquals(Optional.of("ap-south-1"), service.findBucketRegion("recorded-region"));
        assertEquals(Optional.empty(), service.findBucketRegion("no-such-bucket"));
    }

    @Test
    void listBucketsWithoutPaginationParametersReturnsMoreThanTenThousandBucketsOnOnePage() {
        InMemoryStorage<String, Bucket> bucketStore = new InMemoryStorage<>();
        S3Service service = new S3Service(bucketStore, new InMemoryStorage<>(), tempDir.resolve("many-s3"), false);
        for (int i = 0; i <= 10000; i++) {
            String name = "bucket-" + i;
            bucketStore.put(name, new Bucket(name));
        }

        PaginatedResult<Bucket> page = service.listBuckets(null, null, null, null);

        assertEquals(10001, page.items().size());
        assertNull(page.nextToken());
    }

    @Test
    void objectPathsRefuseABucketNameThatEscapesTheAccountDirectory() {
        InMemoryStorage<String, Bucket> bucketStore = new InMemoryStorage<>();
        InMemoryStorage<String, S3Object> objectStore = new InMemoryStorage<>();
        Path dataRoot = tempDir.resolve("escape-s3");
        S3Service service = new S3Service(bucketStore, objectStore, dataRoot, false);
        // Straight into the store, as a bucket persisted before the name was refused would be.
        bucketStore.put("..", new Bucket(".."));

        AwsException put = assertThrows(AwsException.class, () -> service.putObject(
                "..", "000000000002/victim-bucket/secret.txt", "stolen".getBytes(StandardCharsets.UTF_8),
                "text/plain", null));

        assertEquals("InvalidBucketName", put.getErrorCode());
    }

    @Test
    void persistedReservedBucketCannotOverwriteAnotherBucketsVersion() {
        InMemoryStorage<String, Bucket> bucketStore = new InMemoryStorage<>();
        InMemoryStorage<String, S3Object> objectStore = new InMemoryStorage<>();
        Path dataRoot = tempDir.resolve("reserved-s3");
        S3Service service = new S3Service(bucketStore, objectStore, dataRoot, false);
        byte[] original = "original".getBytes(StandardCharsets.UTF_8);

        service.createBucket("victim-bucket", "us-east-1");
        service.putBucketVersioning("victim-bucket", "Enabled");
        S3Object version = service.putObject(
                "victim-bucket", "document.txt", original, "text/plain", null);

        // Simulate a bucket record persisted before reserved names were rejected.
        bucketStore.put(".versions", new Bucket(".versions"));
        String collidingKey = "victim-bucket/document.txt/" + version.getVersionId();

        AwsException put = assertThrows(AwsException.class, () -> service.putObject(
                ".versions", collidingKey, "tampered".getBytes(StandardCharsets.UTF_8), "text/plain", null));

        assertEquals("InvalidBucketName", put.getErrorCode());
        assertArrayEquals(original,
                service.getObject("victim-bucket", "document.txt", version.getVersionId()).getData());
    }

    @Test
    void aBucketNamedLikeADotDirectoryStillResolvesInsideTheAccount() {
        // ".hidden" normalises to a real child, unlike "..".
        s3Service.createBucket(".hidden", "us-east-1");
        s3Service.putObject(".hidden", "k.txt", "v".getBytes(StandardCharsets.UTF_8), "text/plain", null);

        assertTrue(Files.exists(tempDir.resolve("s3/.accounts/000000000000/.hidden/k.txt.s3data")));
    }

    @Test
    void putObjectDoesNotRetainBytesInObjectStore() {
        InMemoryStorage<String, Bucket> bucketStore = new InMemoryStorage<>();
        InMemoryStorage<String, S3Object> objectStore = new InMemoryStorage<>();
        Path dataRoot = tempDir.resolve("leak-test-s3");
        S3Service service = new S3Service(bucketStore, objectStore, dataRoot, false);

        service.createBucket("leak-bucket", "us-east-1");
        byte[] payload = new byte[64 * 1024];
        service.putObject("leak-bucket", "big.bin", payload, "application/octet-stream", null);

        S3Object cached = objectStore.get("leak-bucket/big.bin").orElseThrow();
        assertNull(cached.getData(),
                "S3Object cached in objectStore must not retain byte[] payload after disk persistence");
    }

    @Test
    void putObjectVersionedDoesNotRetainBytesInObjectStore() {
        InMemoryStorage<String, Bucket> bucketStore = new InMemoryStorage<>();
        InMemoryStorage<String, S3Object> objectStore = new InMemoryStorage<>();
        Path dataRoot = tempDir.resolve("leak-test-versioned-s3");
        S3Service service = new S3Service(bucketStore, objectStore, dataRoot, false);

        service.createBucket("versioned-leak-bucket", "us-east-1");
        service.putBucketVersioning("versioned-leak-bucket", "Enabled");
        byte[] payload = new byte[64 * 1024];
        S3Object put = service.putObject("versioned-leak-bucket", "big.bin", payload,
                "application/octet-stream", null);

        S3Object latest = objectStore.get("versioned-leak-bucket/big.bin").orElseThrow();
        S3Object versioned = objectStore.get(
                S3Service.versionedKey("versioned-leak-bucket", "big.bin", put.getVersionId())).orElseThrow();
        assertNull(latest.getData(),
                "Latest S3Object cached in objectStore must not retain byte[] after disk persistence");
        assertNull(versioned.getData(),
                "Versioned S3Object cached in objectStore must not retain byte[] after disk persistence");
    }

    @Test
    void deleteObjectRemovesFileFromDisk() {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.putObject("test-bucket", "file.txt", "data".getBytes(), null, null);

        Path filePath = tempDir.resolve("s3/.accounts/000000000000/test-bucket/file.txt.s3data");
        assertTrue(Files.exists(filePath));

        s3Service.deleteObject("test-bucket", "file.txt");
        assertFalse(Files.exists(filePath));
    }

    @Test
    void deleteBucketRemovesDirectory() {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.putObject("test-bucket", "file.txt", "data".getBytes(), null, null);
        s3Service.deleteObject("test-bucket", "file.txt");
        s3Service.deleteBucket("test-bucket");

        assertFalse(Files.exists(tempDir.resolve("s3/test-bucket")));
    }

    @Test
    void refusedDeletePreservesVersionBytesAndPurgeRemovesThem() throws IOException {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.putBucketVersioning("test-bucket", "Enabled");
        S3Object version = s3Service.putObject("test-bucket", "file.txt",
                "version data".getBytes(StandardCharsets.UTF_8), "text/plain", null);
        S3Object marker = s3Service.deleteObject("test-bucket", "file.txt");
        Path versionDirectory = tempDir.resolve("s3/.accounts/000000000000/.versions/test-bucket");

        AwsException error = assertThrows(AwsException.class, () -> s3Service.deleteBucket("test-bucket"));
        assertEquals("BucketNotEmpty", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
        assertArrayEquals("version data".getBytes(StandardCharsets.UTF_8),
                s3Service.getObject("test-bucket", "file.txt", version.getVersionId()).getData());
        assertTrue(Files.exists(versionDirectory));

        s3Service.deleteObject("test-bucket", "file.txt", marker.getVersionId());
        s3Service.deleteObject("test-bucket", "file.txt", version.getVersionId());
        s3Service.deleteBucket("test-bucket");
        try (Stream<Path> paths = Files.walk(versionDirectory)) {
            assertTrue(paths.noneMatch(Files::isRegularFile));
        }
    }

    @Test
    void getObjectNotFoundThrows() {
        s3Service.createBucket("test-bucket", "us-east-1");
        AwsException ex = assertThrows(AwsException.class, () ->
                s3Service.getObject("test-bucket", "missing.txt"));
        assertEquals("NoSuchKey", ex.getErrorCode());
    }

    @Test
    void putObjectToNonExistentBucketThrows() {
        assertThrows(AwsException.class, () ->
                s3Service.putObject("nonexistent", "file.txt", "data".getBytes(), null, null));
    }

    @Test
    void deleteObject() {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.putObject("test-bucket", "file.txt", "data".getBytes(), null, null);
        s3Service.deleteObject("test-bucket", "file.txt");

        assertThrows(AwsException.class, () ->
                s3Service.getObject("test-bucket", "file.txt"));
    }

    @Test
    void listObjects() {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.putObject("test-bucket", "docs/a.txt", "a".getBytes(), null, null);
        s3Service.putObject("test-bucket", "docs/b.txt", "b".getBytes(), null, null);
        s3Service.putObject("test-bucket", "images/pic.jpg", "img".getBytes(), null, null);

        List<S3Object> all = s3Service.listObjects("test-bucket", null, null, 1000);
        assertEquals(3, all.size());

        List<S3Object> docs = s3Service.listObjects("test-bucket", "docs/", null, 1000);
        assertEquals(2, docs.size());
    }

    @Test
    void listObjectsWithDelimiterReturnsCommonPrefixes() {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.putObject("test-bucket", "docs/a.txt", "a".getBytes(), null, null);
        s3Service.putObject("test-bucket", "docs/sub/deep.txt", "d".getBytes(), null, null);
        s3Service.putObject("test-bucket", "images/pic.jpg", "img".getBytes(), null, null);
        s3Service.putObject("test-bucket", "root.txt", "r".getBytes(), null, null);

        S3Service.ListObjectsResult result = s3Service.listObjectsWithPrefixes("test-bucket", null, "/", 1000);
        List<String> rootKeys = result.objects().stream().map(S3Object::getKey).toList();
        assertEquals(List.of("root.txt"), rootKeys);
        assertEquals(List.of("docs/", "images/"), result.commonPrefixes());
        assertFalse(result.isTruncated());

        S3Service.ListObjectsResult docsResult = s3Service.listObjectsWithPrefixes("test-bucket", "docs/", "/", 1000);
        List<String> docKeys = docsResult.objects().stream().map(S3Object::getKey).toList();
        assertEquals(List.of("docs/a.txt"), docKeys);
        assertEquals(List.of("docs/sub/"), docsResult.commonPrefixes());
        assertFalse(docsResult.isTruncated());
    }

    @Test
    void listObjectsWithDelimiterRespectsMaxKeysAcrossObjectsAndPrefixes() {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.putObject("test-bucket", "a.txt", "a".getBytes(), null, null);
        s3Service.putObject("test-bucket", "b.txt", "b".getBytes(), null, null);
        s3Service.putObject("test-bucket", "dir1/file.txt", "f1".getBytes(), null, null);
        s3Service.putObject("test-bucket", "dir2/file.txt", "f2".getBytes(), null, null);
        s3Service.putObject("test-bucket", "dir3/file.txt", "f3".getBytes(), null, null);

        S3Service.ListObjectsResult result = s3Service.listObjectsWithPrefixes("test-bucket", null, "/", 3);

        int totalReturned = result.objects().size() + result.commonPrefixes().size();
        assertEquals(3, totalReturned, "combined objects + commonPrefixes must not exceed maxKeys");
        assertTrue(result.isTruncated(), "result should be truncated when maxKeys < total entries");
    }

    @Test
    void listObjectsInNonExistentBucketThrows() {
        assertThrows(AwsException.class, () ->
                s3Service.listObjects("nonexistent", null, null, 100));
    }

    @Test
    void copyObject() {
        s3Service.createBucket("source-bucket", "us-east-1");
        s3Service.createBucket("dest-bucket", "us-east-1");
        s3Service.putObject("source-bucket", "original.txt", "content".getBytes(), "text/plain", null);

        S3Object copy = s3Service.copyObject("source-bucket", "original.txt", "dest-bucket", "copy.txt");
        assertNotNull(copy.getETag());

        S3Object retrieved = s3Service.getObject("dest-bucket", "copy.txt");
        assertArrayEquals("content".getBytes(), retrieved.getData());

        assertTrue(Files.exists(tempDir.resolve("s3/.accounts/000000000000/dest-bucket/copy.txt.s3data")));
    }

    @Test
    void copyObjectSameBucket() {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.putObject("test-bucket", "original.txt", "data".getBytes(), null, null);
        s3Service.copyObject("test-bucket", "original.txt", "test-bucket", "copy.txt");

        assertNotNull(s3Service.getObject("test-bucket", "copy.txt"));
    }

    @Test
    void headObject() {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.putObject("test-bucket", "file.txt", "hello".getBytes(), "text/plain", null);

        S3Object head = s3Service.headObject("test-bucket", "file.txt");
        assertEquals(5, head.getSize());
        assertEquals("text/plain", head.getContentType());
        assertNull(head.getData());
    }

    @Test
    void putObjectOverwrites() {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.putObject("test-bucket", "file.txt", "v1".getBytes(), null, null);
        s3Service.putObject("test-bucket", "file.txt", "v2".getBytes(), null, null);

        S3Object obj = s3Service.getObject("test-bucket", "file.txt");
        assertArrayEquals("v2".getBytes(), obj.getData());
    }

    @Test
    void putObjectPersistsMetadataStorageClassAndChecksum() {
        s3Service.createBucket("test-bucket", "us-east-1");

        S3Object stored = s3Service.putObject("test-bucket", "docs/file.txt", "payload".getBytes(StandardCharsets.UTF_8),
                "text/plain", Map.of("owner", "team-a"), "STANDARD_IA", null, null, null);

        S3Object head = s3Service.headObject("test-bucket", "docs/file.txt");
        assertEquals("STANDARD_IA", head.getStorageClass());
        assertEquals("team-a", head.getMetadata().get("owner"));
        assertNotNull(head.getChecksum());
        assertNotNull(head.getChecksum().getChecksumCRC64NVME());
        assertEquals(ChecksumType.FULL_OBJECT, head.getChecksum().getChecksumType());
        assertEquals(stored.getETag(), head.getETag());
    }

    @Test
    void putObjectFromStreamStoresWhatAByteArrayPutStores() {
        s3Service.createBucket("test-bucket", "us-east-1");
        byte[] body = "payload".getBytes(StandardCharsets.UTF_8);

        S3Object bytes = s3Service.putObject("test-bucket", "bytes", body, "application/zip", Map.of());
        s3Service.putObjectFromStream("test-bucket", "streamed", new ByteArrayInputStream(body), "application/zip",
                Map.of());

        S3Object head = s3Service.headObject("test-bucket", "streamed");
        assertEquals(bytes.getETag(), head.getETag());
        assertEquals(bytes.getSize(), head.getSize());
        assertEquals("application/zip", head.getContentType());
        assertEquals(Map.of(), head.getMetadata());
        assertEquals(bytes.getStorageClass(), head.getStorageClass());
        assertEquals(bytes.getChecksum().getChecksumCRC64NVME(), head.getChecksum().getChecksumCRC64NVME());
        assertEquals(ChecksumType.FULL_OBJECT, head.getChecksum().getChecksumType());
        assertArrayEquals(body, s3Service.getObject("test-bucket", "streamed").getData());
    }

    @Test
    void getObjectAttributesReturnsRequestedFields() {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.putObject("test-bucket", "report.txt", "payload".getBytes(StandardCharsets.UTF_8),
                "text/plain", Map.of("env", "dev"), "GLACIER", null, null, null);

        GetObjectAttributesResult attributes = s3Service.getObjectAttributes("test-bucket", "report.txt", null,
                Set.of(ObjectAttributeName.E_TAG, ObjectAttributeName.OBJECT_SIZE,
                        ObjectAttributeName.STORAGE_CLASS, ObjectAttributeName.CHECKSUM),
                null, null);

        assertNotNull(attributes.getETag());
        assertEquals(7L, attributes.getObjectSize());
        assertEquals("GLACIER", attributes.getStorageClass());
        assertNotNull(attributes.getChecksum());
        assertNotNull(attributes.getChecksum().getChecksumCRC64NVME());
        assertNull(attributes.getObjectParts());
    }

    @Test
    void putObjectKeyOverlappingWithPrefixDoesNotConflict() {
        s3Service.createBucket("test-bucket", "us-east-1");

        byte[] childData = "parquet-partition".getBytes(StandardCharsets.UTF_8);
        s3Service.putObject("test-bucket", "output.parquet/part-0001.parquet", childData, "application/octet-stream", null);

        byte[] markerData = new byte[0];
        assertDoesNotThrow(() ->
                s3Service.putObject("test-bucket", "output.parquet", markerData, "application/x-directory", null));

        S3Object child = s3Service.getObject("test-bucket", "output.parquet/part-0001.parquet");
        assertArrayEquals(childData, child.getData());

        S3Object marker = s3Service.getObject("test-bucket", "output.parquet");
        assertArrayEquals(markerData, marker.getData());

        Path bucketDir = tempDir.resolve("s3/.accounts/000000000000/test-bucket");
        assertTrue(Files.isDirectory(bucketDir.resolve("output.parquet")));
        assertTrue(Files.isRegularFile(bucketDir.resolve("output.parquet.s3data")));
        assertTrue(Files.isRegularFile(bucketDir.resolve("output.parquet/part-0001.parquet.s3data")));
    }

    @Test
    void putObjectMarkerFirstThenChildDoesNotConflict() {
        s3Service.createBucket("test-bucket", "us-east-1");

        byte[] markerData = new byte[0];
        s3Service.putObject("test-bucket", "output.parquet", markerData, "application/x-directory", null);

        byte[] childData = "parquet-partition".getBytes(StandardCharsets.UTF_8);
        assertDoesNotThrow(() ->
                s3Service.putObject("test-bucket", "output.parquet/part-0001.parquet", childData, "application/octet-stream", null));

        S3Object marker = s3Service.getObject("test-bucket", "output.parquet");
        assertArrayEquals(markerData, marker.getData());

        S3Object child = s3Service.getObject("test-bucket", "output.parquet/part-0001.parquet");
        assertArrayEquals(childData, child.getData());

        Path bucketDir = tempDir.resolve("s3/.accounts/000000000000/test-bucket");
        assertTrue(Files.isRegularFile(bucketDir.resolve("output.parquet.s3data")));
        assertTrue(Files.isDirectory(bucketDir.resolve("output.parquet")));
        assertTrue(Files.isRegularFile(bucketDir.resolve("output.parquet/part-0001.parquet.s3data")));
    }

    @Test
    void copyObjectCanReplaceMetadata() {
        s3Service.createBucket("source-bucket", "us-east-1");
        s3Service.createBucket("dest-bucket", "us-east-1");
        s3Service.putObject("source-bucket", "original.txt", "content".getBytes(StandardCharsets.UTF_8),
                "text/plain", Map.of("owner", "source"), "STANDARD", null, null, null);

        S3Object copy = s3Service.copyObject("source-bucket", "original.txt", "dest-bucket", "copy.txt",
                "REPLACE", Map.of("owner", "dest"), "STANDARD_IA", "application/json");

        assertEquals("application/json", copy.getContentType());
        assertEquals("STANDARD_IA", copy.getStorageClass());
        assertEquals("dest", copy.getMetadata().get("owner"));
    }

    @Test
    void copyOfMultipartObjectGetsTheEtagOfTheWholeContent() throws NoSuchAlgorithmException {
        s3Service.createBucket("test-bucket", "us-east-1");
        byte[] part1 = new byte[5 * 1024 * 1024];
        byte[] part2 = "Part2Data-World".getBytes(StandardCharsets.UTF_8);
        MultipartUpload upload = s3Service.initiateMultipartUpload("test-bucket", "multipart.bin", "application/octet-stream");
        s3Service.uploadPart("test-bucket", "multipart.bin", upload.getUploadId(), 1, part1);
        s3Service.uploadPart("test-bucket", "multipart.bin", upload.getUploadId(), 2, part2);
        S3Object source = s3Service.completeMultipartUpload("test-bucket", "multipart.bin", upload.getUploadId(),
                List.of(1, 2), null, null);
        assertTrue(source.getETag().endsWith("-2\""), source.getETag());

        S3Object copy = s3Service.copyObject("test-bucket", "multipart.bin", "test-bucket", "multipart-copy.bin");

        byte[] whole = new byte[part1.length + part2.length];
        System.arraycopy(part1, 0, whole, 0, part1.length);
        System.arraycopy(part2, 0, whole, part1.length, part2.length);
        String expected = "\"" + HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(whole)) + "\"";
        assertEquals(expected, copy.getETag());
        assertNotEquals(source.getETag(), copy.getETag());
        assertEquals(expected, s3Service.getObject("test-bucket", "multipart-copy.bin").getETag());
    }

    @Test
    void copyObjectWithNonASCIIKey() {
        s3Service.createBucket("test-bucket", "us-east-1");
        String nonASCIIKey = "src/テスト画像.png";
        s3Service.putObject("test-bucket", nonASCIIKey, "image-data".getBytes(), "image/png", null);

        String destKey = "dst/テスト画像.png";
        S3Object copy = s3Service.copyObject("test-bucket", nonASCIIKey, "test-bucket", destKey);
        assertNotNull(copy.getETag());

        S3Object retrieved = s3Service.getObject("test-bucket", destKey);
        assertArrayEquals("image-data".getBytes(), retrieved.getData());
    }

    @Test
    void putObjectTriggersLambdaNotificationWhenKeyMatches() {
        RecordingLambdaInvoker lambdaInvoker = new RecordingLambdaInvoker();
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");

        S3Service service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir.resolve("notif-s3"),
                false, lambdaInvoker, regionResolver);
        service.createBucket("test-bucket", "ap-northeast-1");
        service.putBucketNotificationConfiguration("test-bucket", lambdaNotificationConfig("uploads/", ".json"), true);

        service.putObject("test-bucket", "uploads/test.json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8),
                "application/json", null);

        assertEquals("ap-northeast-1", lambdaInvoker.region);
        assertEquals("arn:aws:lambda:ap-northeast-1:000000000000:function:s3-notif-test",
                lambdaInvoker.functionName);
        assertEquals(InvocationType.Event, lambdaInvoker.type);
        assertNotNull(lambdaInvoker.payload);
    }

    @Test
    void putObjectDoesNotTriggerLambdaNotificationWhenKeyDoesNotMatch() {
        RecordingLambdaInvoker lambdaInvoker = new RecordingLambdaInvoker();
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");

        S3Service service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir.resolve("notif-s3-no-match"),
                false, lambdaInvoker, regionResolver);
        service.createBucket("test-bucket", "ap-northeast-1");
        service.putBucketNotificationConfiguration("test-bucket", lambdaNotificationConfig("uploads/", ".json"), true);

        service.putObject("test-bucket", "incoming/test.txt", "ignored".getBytes(StandardCharsets.UTF_8),
                "text/plain", null);

        assertNull(lambdaInvoker.functionName);
    }

    @Test
    void putObjectKeepsTheQualifierOfTheNotificationFunctionArn() {
        RecordingLambdaInvoker lambdaInvoker = new RecordingLambdaInvoker();
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");

        S3Service service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir.resolve("notif-s3-alias"),
                false, lambdaInvoker, regionResolver);
        service.createBucket("test-bucket", "ap-northeast-1");
        NotificationConfiguration config = new NotificationConfiguration();
        config.getLambdaFunctionConfigurations().add(new LambdaNotification(
                "lambda-notif",
                "arn:aws:lambda:ap-northeast-1:000000000000:function:s3-notif-test:PROD",
                List.of("s3:ObjectCreated:Put"),
                List.of()));
        service.putBucketNotificationConfiguration("test-bucket", config, true);

        service.putObject("test-bucket", "a.json", "{}".getBytes(StandardCharsets.UTF_8), "application/json", null);

        assertEquals("arn:aws:lambda:ap-northeast-1:000000000000:function:s3-notif-test:PROD",
                lambdaInvoker.functionName);
    }

    @Test
    void foreignLambdaArnDoesNotResolveToSameNamedLocalFunction() {
        LambdaService lambdaService = mock(LambdaService.class);
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        String localArn = "arn:aws:lambda:us-east-1:000000000000:function:shared-name";
        String foreignArn = "arn:aws:lambda:us-east-1:111111111111:function:shared-name";
        LambdaFunction localFunction = new LambdaFunction();
        localFunction.setFunctionArn(localArn);
        when(lambdaService.getFunction("us-east-1", localArn, null)).thenReturn(localFunction);
        when(lambdaService.getFunction("us-east-1", foreignArn, null)).thenReturn(localFunction);

        S3Service service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(),
                tempDir.resolve("lambda-account-validation"), false, lambdaService, regionResolver);
        service.createBucket("test-bucket", "us-east-1");
        NotificationConfiguration local = new NotificationConfiguration();
        local.getLambdaFunctionConfigurations().add(new LambdaNotification(
                "local", localArn, List.of("s3:ObjectCreated:*"), List.of()));
        service.putBucketNotificationConfiguration("test-bucket", local);

        NotificationConfiguration foreign = new NotificationConfiguration();
        foreign.getLambdaFunctionConfigurations().add(new LambdaNotification(
                "foreign", foreignArn, List.of("s3:ObjectCreated:*"), List.of()));
        AwsException error = assertThrows(AwsException.class,
                () -> service.putBucketNotificationConfiguration("test-bucket", foreign));
        assertEquals("InvalidArgument", error.getErrorCode());
        assertEquals(foreignArn + ", null", error.getExtendedData().get("ArgumentName1"));
        assertEquals(localArn, service.getBucketNotificationConfiguration("test-bucket")
                .getLambdaFunctionConfigurations().getFirst().functionArn());
    }

    @Test
    void notificationValidationCannotRestoreADeletedBucket() {
        LambdaService lambdaService = mock(LambdaService.class);
        RegionResolver regionResolver = new RegionResolver("ap-northeast-1", "000000000000");
        String arn = "arn:aws:lambda:ap-northeast-1:000000000000:function:s3-notif-test";
        LambdaFunction function = new LambdaFunction();
        function.setFunctionArn(arn);
        S3Service service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(),
                tempDir.resolve("notification-deleted-bucket"), false, lambdaService, regionResolver);
        service.createBucket("test-bucket", "ap-northeast-1");
        when(lambdaService.getFunction("ap-northeast-1", arn, null)).thenAnswer(ignored -> {
            service.deleteBucket("test-bucket");
            return function;
        });

        AwsException error = assertThrows(AwsException.class,
                () -> service.putBucketNotificationConfiguration("test-bucket",
                        lambdaNotificationConfig("", "")));
        assertEquals("NoSuchBucket", error.getErrorCode());
        assertEquals("NoSuchBucket", assertThrows(AwsException.class,
                () -> service.getBucketNotificationConfiguration("test-bucket")).getErrorCode());
    }

    @Test
    void notificationValidationCannotOverwriteARecreatedBucket() {
        LambdaService lambdaService = mock(LambdaService.class);
        RegionResolver regionResolver = new RegionResolver("ap-northeast-1", "000000000000");
        String arn = "arn:aws:lambda:ap-northeast-1:000000000000:function:s3-notif-test";
        LambdaFunction function = new LambdaFunction();
        function.setFunctionArn(arn);
        S3Service service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(),
                tempDir.resolve("notification-recreated-bucket"), false, lambdaService, regionResolver);
        service.createBucket("test-bucket", "ap-northeast-1");
        when(lambdaService.getFunction("ap-northeast-1", arn, null)).thenAnswer(ignored -> {
            service.deleteBucket("test-bucket");
            service.createBucket("test-bucket", "ap-northeast-1");
            return function;
        });

        AwsException error = assertThrows(AwsException.class,
                () -> service.putBucketNotificationConfiguration("test-bucket",
                        lambdaNotificationConfig("", "")));
        assertEquals("NoSuchBucket", error.getErrorCode());
        assertTrue(service.getBucketNotificationConfiguration("test-bucket")
                .getLambdaFunctionConfigurations().isEmpty());
    }

    @Test
    void deleteObjectVersionFiresObjectRemovedDeleteWithTheDeletedVersionId() throws IOException {
        RecordingLambdaInvoker lambdaInvoker = new RecordingLambdaInvoker();
        S3Service service = versionedBucketNotifyingOnRemoval(lambdaInvoker, "notif-s3-delete-version");
        S3Object older = service.putObject("test-bucket", "k.txt", "v1".getBytes(StandardCharsets.UTF_8),
                "text/plain", null);
        service.putObject("test-bucket", "k.txt", "v2".getBytes(StandardCharsets.UTF_8), "text/plain", null);

        service.deleteObject("test-bucket", "k.txt", older.getVersionId());

        JsonNode record = onlyRecordedS3Event(lambdaInvoker);
        assertEquals("ObjectRemoved:Delete", record.path("eventName").asString());
        assertEquals("k.txt", record.path("s3").path("object").path("key").asString());
        assertEquals(older.getVersionId(), record.path("s3").path("object").path("versionId").asString());
    }

    @Test
    void deleteObjectVersionOfADeleteMarkerFiresObjectRemovedDelete() throws IOException {
        RecordingLambdaInvoker lambdaInvoker = new RecordingLambdaInvoker();
        S3Service service = versionedBucketNotifyingOnRemoval(lambdaInvoker, "notif-s3-delete-marker-version");
        service.putObject("test-bucket", "k.txt", "v1".getBytes(StandardCharsets.UTF_8), "text/plain", null);
        S3Object marker = service.deleteObject("test-bucket", "k.txt");

        service.deleteObject("test-bucket", "k.txt", marker.getVersionId());

        JsonNode record = onlyRecordedS3Event(lambdaInvoker);
        assertEquals("ObjectRemoved:Delete", record.path("eventName").asString());
        assertEquals(marker.getVersionId(), record.path("s3").path("object").path("versionId").asString());
    }

    @Test
    void aSuspendedDeleteFiresDeleteMarkerCreatedWithoutAVersionId() throws IOException {
        RecordingLambdaInvoker lambdaInvoker = new RecordingLambdaInvoker();
        S3Service service = versionedBucketNotifyingOnRemoval(lambdaInvoker, "notif-s3-suspended-delete");
        service.putBucketVersioning("test-bucket", "Suspended");

        service.deleteObject("test-bucket", "k.txt");

        JsonNode record = onlyRecordedS3Event(lambdaInvoker);
        assertEquals("ObjectRemoved:DeleteMarkerCreated", record.path("eventName").asString());
        assertTrue(record.path("s3").path("object").path("versionId").isMissingNode());
    }

    @Test
    void deleteObjectVersionThatDoesNotExistFiresNoNotification() {
        RecordingLambdaInvoker lambdaInvoker = new RecordingLambdaInvoker();
        S3Service service = versionedBucketNotifyingOnRemoval(lambdaInvoker, "notif-s3-delete-missing-version");
        service.putObject("test-bucket", "k.txt", "v1".getBytes(StandardCharsets.UTF_8), "text/plain", null);

        service.deleteObject("test-bucket", "k.txt", "no-such-version");

        assertNull(lambdaInvoker.payload);
    }

    @Test
    void formEncodedKeyIsFormUrlEncodedLikeS3() throws IOException {
        RecordingLambdaInvoker lambdaInvoker = new RecordingLambdaInvoker();
        S3Service service = bucketNotifyingOnCreation(lambdaInvoker, "notif-s3-encoded-key");

        service.putObject("test-bucket", "my folder/a+b=c (1).txt", "v1".getBytes(StandardCharsets.UTF_8),
                "text/plain", null);

        JsonNode record = onlyRecordedS3Event(lambdaInvoker);
        assertEquals("my+folder/a%2Bb%3Dc+%281%29.txt", record.path("s3").path("object").path("key").asString());
        assertEquals("my folder/a+b=c (1).txt", URLDecoder.decode(
                record.path("s3").path("object").path("key").asString(), StandardCharsets.UTF_8));
    }

    @Test
    void successiveEventsForOneKeyCarryIncreasingSequencers() throws IOException {
        RecordingLambdaInvoker lambdaInvoker = new RecordingLambdaInvoker();
        S3Service service = bucketNotifyingOnCreation(lambdaInvoker, "notif-s3-sequencer");

        service.putObject("test-bucket", "k.txt", "v1".getBytes(StandardCharsets.UTF_8), "text/plain", null);
        String first = onlyRecordedS3Event(lambdaInvoker).path("s3").path("object").path("sequencer").asString();
        service.putObject("test-bucket", "k.txt", "v2".getBytes(StandardCharsets.UTF_8), "text/plain", null);
        String second = onlyRecordedS3Event(lambdaInvoker).path("s3").path("object").path("sequencer").asString();

        assertTrue(first.matches("[0-9A-F]{18}"), first);
        assertTrue(second.matches("[0-9A-F]{18}"), second);
        assertTrue(second.compareTo(first) > 0, first + " then " + second);
    }

    @Test
    void createdEventCarriesTheSequencerAssignedWhenTheObjectWasStored() throws IOException {
        RecordingLambdaInvoker lambdaInvoker = new RecordingLambdaInvoker();
        S3Service service = bucketNotifyingOnCreation(lambdaInvoker, "notif-s3-sequencer-stored");

        S3Object stored = service.putObject("test-bucket", "k.txt", "v1".getBytes(StandardCharsets.UTF_8),
                "text/plain", null);

        assertNotNull(stored.getEventSequencer());
        assertEquals(stored.getEventSequencer(),
                onlyRecordedS3Event(lambdaInvoker).path("s3").path("object").path("sequencer").asString());
    }

    @Test
    void removalOfAStoredVersionGetsANewerSequencerThanItsCreation() throws IOException {
        RecordingLambdaInvoker lambdaInvoker = new RecordingLambdaInvoker();
        S3Service service = versionedBucketNotifyingOnRemoval(lambdaInvoker, "notif-s3-sequencer-removal");

        S3Object stored = service.putObject("test-bucket", "k.txt", "v1".getBytes(StandardCharsets.UTF_8),
                "text/plain", null);
        service.deleteObject("test-bucket", "k.txt", stored.getVersionId());
        String removed = onlyRecordedS3Event(lambdaInvoker).path("s3").path("object").path("sequencer").asString();

        assertTrue(removed.compareTo(stored.getEventSequencer()) > 0,
                stored.getEventSequencer() + " then " + removed);
    }

    @Test
    void annotationEventsCarrySequencersAfterTheObjectTheyAnnotate() throws IOException {
        RecordingLambdaInvoker lambdaInvoker = new RecordingLambdaInvoker();
        S3Service service = bucketNotifyingOn(lambdaInvoker, "notif-s3-sequencer-annotation",
                "s3:ObjectAnnotation:*");

        S3Object stored = service.putObject("test-bucket", "k.txt", "v1".getBytes(StandardCharsets.UTF_8),
                "text/plain", null);
        service.putObjectAnnotation("test-bucket", "k.txt", "note", null,
                "{}".getBytes(StandardCharsets.UTF_8), null, null);
        String put = onlyRecordedS3Event(lambdaInvoker).path("s3").path("object").path("sequencer").asString();
        service.deleteObjectAnnotation("test-bucket", "k.txt", "note", null, null, false);
        String deleted = onlyRecordedS3Event(lambdaInvoker).path("s3").path("object").path("sequencer").asString();

        assertTrue(put.compareTo(stored.getEventSequencer()) > 0, stored.getEventSequencer() + " then " + put);
        assertTrue(deleted.compareTo(put) > 0, put + " then " + deleted);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" "})
    void notificationUsesDefaultRegionAndPartitionForLegacyBucket(String storedRegion) throws IOException {
        JsonNode event = notificationForBucketRegion("us-gov-west-1", storedRegion);
        assertEquals("arn:aws-us-gov:s3:::legacy-bucket", event.path("s3").path("bucket").path("arn").asString());
        assertEquals("us-gov-west-1", event.path("awsRegion").asString());
    }

    @ParameterizedTest
    @CsvSource({"cn-north-1,aws-cn", "us-gov-west-1,aws-us-gov"})
    void notificationKeepsDeploymentPartitionForLocalRegion(String defaultRegion, String partition) throws IOException {
        JsonNode event = notificationForBucketRegion(defaultRegion, "local-west-9");
        assertEquals("arn:" + partition + ":s3:::legacy-bucket", event.path("s3").path("bucket").path("arn").asString());
        assertEquals("local-west-9", event.path("awsRegion").asString());
    }

    private JsonNode notificationForBucketRegion(String defaultRegion, String storedRegion) throws IOException {
        RecordingLambdaInvoker invoker = new RecordingLambdaInvoker();
        S3Service service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir,
                true, invoker, new RegionResolver(defaultRegion, "000000000000"));
        service.createBucket("legacy-bucket", storedRegion);
        service.putBucketNotificationConfiguration("legacy-bucket", lambdaNotificationConfig("", ""), true);

        service.putObject("legacy-bucket", "key", new byte[0], "text/plain", null);

        return onlyRecordedS3Event(invoker);
    }

    @Test
    void notificationCarriesDocumentedEventFieldsAndConfiguredId() throws IOException {
        RecordingLambdaInvoker invoker = new RecordingLambdaInvoker();
        S3Service service = bucketNotifyingOnCreation(invoker, "notification-consumer-fields");
        service.putObject("test-bucket", "original/a b+c.txt",
                "payload".getBytes(StandardCharsets.UTF_8), "text/plain", null);

        JsonNode event = onlyRecordedS3Event(invoker);
        assertFalse(event.path("responseElements").path("x-amz-id-2").asString().isBlank());
        assertFalse(event.path("responseElements").path("x-amz-request-id").asString().isBlank());
        assertEquals("000000000000", event.path("s3").path("bucket")
                .path("ownerIdentity").path("principalId").asString());
        assertEquals("lambda-notif", event.path("s3").path("configurationId").asString());
        assertEquals("original/a+b%2Bc.txt", event.path("s3").path("object").path("key").asString());
        assertEquals(7, event.path("s3").path("object").path("size").asInt());
    }

    @Test
    void eachMatchingNotificationCarriesItsOwnConfigurationId() throws IOException {
        RecordingLambdaInvoker invoker = new RecordingLambdaInvoker();
        S3Service service = bucketNotifyingOnCreation(invoker, "notification-rule-identity");
        NotificationConfiguration config = service.getBucketNotificationConfiguration("test-bucket");
        config.getLambdaFunctionConfigurations().add(new LambdaNotification(
                "second-rule", "arn:aws:lambda:us-east-1:000000000000:function:second",
                List.of("s3:ObjectCreated:*"), List.of()));
        service.putBucketNotificationConfiguration("test-bucket", config, true);
        service.putBucketVersioning("test-bucket", "Enabled");
        invoker.afterDelivery = () -> service.putBucketVersioning("test-bucket", "Suspended");
        S3Object stored = service.putObject("test-bucket", "original.txt", new byte[]{1}, "text/plain", null);

        assertEquals(2, invoker.payloads.size());
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        assertEquals("lambda-notif", mapper.readTree(invoker.payloads.get(0))
                .path("Records").get(0).path("s3").path("configurationId").asString());
        assertEquals("second-rule", mapper.readTree(invoker.payloads.get(1))
                .path("Records").get(0).path("s3").path("configurationId").asString());
        JsonNode first = mapper.readTree(invoker.payloads.get(0)).path("Records").get(0);
        JsonNode second = mapper.readTree(invoker.payloads.get(1)).path("Records").get(0);
        assertFalse(first.path("s3").path("object").path("versionId").asString().isBlank());
        assertEquals(stored.getVersionId(), first.path("s3").path("object").path("versionId").asString());
        assertEquals(first.path("eventTime"), second.path("eventTime"));
        assertEquals(first.path("responseElements"), second.path("responseElements"));
        assertEquals(first.path("s3").path("object"), second.path("s3").path("object"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t "})
    void missingLambdaNotificationRuleIdUsesEmulator(String id) throws IOException {
        RecordingLambdaInvoker invoker = new RecordingLambdaInvoker();
        S3Service service = bucketNotifyingOnCreation(invoker, "notification-missing-rule-id");
        NotificationConfiguration config = new NotificationConfiguration();
        config.getLambdaFunctionConfigurations().add(new LambdaNotification(
                id, "arn:aws:lambda:us-east-1:000000000000:function:s3-notif-test",
                List.of("s3:ObjectCreated:*"), List.of()));
        service.putBucketNotificationConfiguration("test-bucket", config, true);

        service.putObject("test-bucket", "original.txt", new byte[]{1}, "text/plain", null);

        assertEquals("emulator", onlyRecordedS3Event(invoker).path("s3").path("configurationId").asString());
    }

    private S3Service bucketNotifyingOnCreation(RecordingLambdaInvoker lambdaInvoker, String dataDir) {
        return bucketNotifyingOn(lambdaInvoker, dataDir, "s3:ObjectCreated:*");
    }

    private S3Service bucketNotifyingOn(RecordingLambdaInvoker lambdaInvoker, String dataDir, String event) {
        S3Service service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir.resolve(dataDir),
                false, lambdaInvoker, new RegionResolver("us-east-1", "000000000000"));
        service.createBucket("test-bucket", "us-east-1");
        NotificationConfiguration config = new NotificationConfiguration();
        config.getLambdaFunctionConfigurations().add(new LambdaNotification(
                "lambda-notif",
                "arn:aws:lambda:us-east-1:000000000000:function:s3-notif-test",
                List.of(event),
                List.of()));
        service.putBucketNotificationConfiguration("test-bucket", config, true);
        return service;
    }

    private S3Service versionedBucketNotifyingOnRemoval(RecordingLambdaInvoker lambdaInvoker, String dataDir) {
        S3Service service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir.resolve(dataDir),
                false, lambdaInvoker, new RegionResolver("us-east-1", "000000000000"));
        service.createBucket("test-bucket", "us-east-1");
        service.putBucketVersioning("test-bucket", "Enabled");
        NotificationConfiguration config = new NotificationConfiguration();
        config.getLambdaFunctionConfigurations().add(new LambdaNotification(
                "lambda-notif",
                "arn:aws:lambda:us-east-1:000000000000:function:s3-notif-test",
                List.of("s3:ObjectRemoved:*"),
                List.of()));
        service.putBucketNotificationConfiguration("test-bucket", config, true);
        return service;
    }

    private static JsonNode onlyRecordedS3Event(RecordingLambdaInvoker lambdaInvoker) throws IOException {
        assertNotNull(lambdaInvoker.payload, "no S3 event reached the notification target");
        JsonNode records = JacksonConfig.jsonMapper().readTree(lambdaInvoker.payload).path("Records");
        assertEquals(1, records.size());
        return records.get(0);
    }

    private static NotificationConfiguration lambdaNotificationConfig(String prefix, String suffix) {
        NotificationConfiguration config = new NotificationConfiguration();
        config.getLambdaFunctionConfigurations().add(new LambdaNotification(
                "lambda-notif",
                "arn:aws:lambda:ap-northeast-1:000000000000:function:s3-notif-test",
                List.of("s3:ObjectCreated:Put"),
                List.of(
                        new FilterRule("prefix", prefix),
                        new FilterRule("suffix", suffix)
                )));
        return config;
    }

    private static final class RecordingLambdaInvoker implements S3Service.LambdaInvoker {
        private String region;
        private String functionName;
        private byte[] payload;
        private final List<byte[]> payloads = new ArrayList<>();
        private Runnable afterDelivery;
        private InvocationType type;

        @Override
        public void invoke(String region, String functionName, byte[] payload, InvocationType type) {
            this.region = region;
            this.functionName = functionName;
            this.payload = payload;
            this.payloads.add(payload);
            this.type = type;
            if (afterDelivery != null) {
                afterDelivery.run();
            }
        }
    }

    @Test
    void listObjectsWithStartAfterFiltersResults() {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.putObject("test-bucket", "a.txt", "a".getBytes(), null, null);
        s3Service.putObject("test-bucket", "b.txt", "b".getBytes(), null, null);
        s3Service.putObject("test-bucket", "c.txt", "c".getBytes(), null, null);

        S3Service.ListObjectsResult result = s3Service.listObjectsWithPrefixes(
                "test-bucket", null, null, 1000, null, "a.txt");
        List<String> keys = result.objects().stream().map(S3Object::getKey).toList();
        assertEquals(List.of("b.txt", "c.txt"), keys);
        assertFalse(result.isTruncated());
    }

    @Test
    void listObjectsWithContinuationTokenPaginates() {
        s3Service.createBucket("test-bucket", "us-east-1");
        s3Service.putObject("test-bucket", "a.txt", "a".getBytes(), null, null);
        s3Service.putObject("test-bucket", "b.txt", "b".getBytes(), null, null);
        s3Service.putObject("test-bucket", "c.txt", "c".getBytes(), null, null);

        // First page
        S3Service.ListObjectsResult page1 = s3Service.listObjectsWithPrefixes(
                "test-bucket", null, null, 2, null, null);
        assertEquals(2, page1.objects().size());
        assertTrue(page1.isTruncated());
        assertNotNull(page1.nextContinuationToken());

        // Second page using the token
        S3Service.ListObjectsResult page2 = s3Service.listObjectsWithPrefixes(
                "test-bucket", null, null, 2, page1.nextContinuationToken(), null);
        assertEquals(1, page2.objects().size());
        assertFalse(page2.isTruncated());
        assertEquals("c.txt", page2.objects().get(0).getKey());
    }

    @Test
    void resolvePathWithTraversalThrows() {
        s3Service.createBucket("test-bucket", "us-east-1");

        // Blocked: going above the bucket root
        AwsException ex = assertThrows(AwsException.class, () ->
                s3Service.putObject("test-bucket", "../outside.txt", "data".getBytes(), null, null));
        assertEquals("InvalidKey", ex.getErrorCode());

        // Blocked: deeper traversal
        assertThrows(AwsException.class, () ->
                s3Service.getObject("test-bucket", "dir/../../../etc/passwd"));
    }

    @Test
    void putObjectWithInternalTraversalStaysWithinBucket() {
        s3Service.createBucket("test-bucket", "us-east-1");
        byte[] data = "safe-content".getBytes();

        // Allowed: traversal that normalizes to a path still inside the bucket
        assertDoesNotThrow(() ->
                s3Service.putObject("test-bucket", "docs/../file.txt", data, null, null));

        // Retrieve using the same literal key (S3 keys are opaque strings)
        S3Object got = s3Service.getObject("test-bucket", "docs/../file.txt");
        assertArrayEquals(data, got.getData());
    }

    // =========================================================================
    // Website request resolution
    //
    // The HTTP rendering of these outcomes is covered end-to-end by
    // S3WebsiteIntegrationTest; these pin the policy itself, with no HTTP layer.
    // =========================================================================

    /** A website visitor's request, a GET of the page. */
    private static final String GET = HttpMethod.GET;
    private static final S3Service.RequestAuthorization UNSIGNED =
            new S3Service.RequestAuthorization(false, null, null);

    private void websiteBucket(String index, String errorDoc) {
        s3Service.createBucket("site", "us-east-1");
        s3Service.putBucketWebsite("site", new WebsiteConfiguration(index, errorDoc));
    }

    @Test
    void resolveWebsiteRequestServesIndexForDirectoryRequest() {
        websiteBucket("index.html", null);
        s3Service.putObject("site", "docs/index.html", "hi".getBytes(), "text/html", null);

        S3Service.WebsiteResolution resolution = s3Service.resolveWebsiteRequest(GET, "site", "docs", true, UNSIGNED);

        S3Service.WebsiteResolution.ServeObject serve = assertInstanceOf(S3Service.WebsiteResolution.ServeObject.class, resolution);
        assertEquals("docs/index.html", serve.key());
    }

    @Test
    void resolveWebsiteRequestServesRootIndexWhenKeyIsEmpty() {
        websiteBucket("index.html", null);
        s3Service.putObject("site", "index.html", "root".getBytes(), "text/html", null);

        // The site root is a directory request even though the caller saw no trailing slash.
        S3Service.WebsiteResolution resolution = s3Service.resolveWebsiteRequest(GET, "site", "", false, UNSIGNED);

        assertEquals("index.html",
                assertInstanceOf(S3Service.WebsiteResolution.ServeObject.class, resolution).key());
    }

    @Test
    void resolveWebsiteRequestRedirectsFolderWithoutTrailingSlash() {
        websiteBucket("index.html", null);
        s3Service.putObject("site", "docs/index.html", "hi".getBytes(), "text/html", null);

        // No trailing slash, no object at "docs", but an index lives beneath it.
        S3Service.WebsiteResolution resolution = s3Service.resolveWebsiteRequest(GET, "site", "docs", false, UNSIGNED);

        assertInstanceOf(S3Service.WebsiteResolution.RedirectToDirectory.class, resolution);
    }

    @Test
    void resolveWebsiteRequestPrefersExactObjectOverFolderRedirect() {
        websiteBucket("index.html", null);
        s3Service.putObject("site", "docs", "exact".getBytes(), "text/plain", null);
        s3Service.putObject("site", "docs/index.html", "hi".getBytes(), "text/html", null);

        // An exact object hit is served by the normal object path, not redirected.
        S3Service.WebsiteResolution resolution = s3Service.resolveWebsiteRequest(GET, "site", "docs", false, UNSIGNED);

        assertInstanceOf(S3Service.WebsiteResolution.NotAWebsite.class, resolution);
    }

    @Test
    void resolveWebsiteRequestRedirectsObjectCarryingWebsiteRedirectLocation() {
        websiteBucket("index.html", null);
        s3Service.putObject("site", "old.html", "moved".getBytes(), "text/html", null,
                new PutObjectOptions().withWebsiteRedirectLocation("/new.html"));

        S3Service.WebsiteResolution resolution = s3Service.resolveWebsiteRequest(GET,
                "site", "old.html", false, UNSIGNED);

        assertEquals("/new.html",
                assertInstanceOf(S3Service.WebsiteResolution.RedirectToObjectLocation.class, resolution).location());
    }

    @Test
    void resolveWebsiteRequestRedirectsEveryRequestWhenRedirectAllIsConfigured() {
        s3Service.createBucket("site", "us-east-1");
        s3Service.putObject("site", "index.html", "hi".getBytes(), "text/html", null);
        s3Service.putBucketWebsite("site",
                new WebsiteConfiguration(new RedirectAllRequestsTo("example.com", "https")));

        S3Service.WebsiteResolution root = s3Service.resolveWebsiteRequest(GET, "site", "", false, UNSIGNED);
        S3Service.WebsiteResolution page = s3Service.resolveWebsiteRequest(GET, "site", "index.html", false, UNSIGNED);

        assertEquals(new S3Service.WebsiteResolution.RedirectToHost("example.com", "https"), root);
        assertEquals(new S3Service.WebsiteResolution.RedirectToHost("example.com", "https"), page);
    }

    @Test
    void putObjectRejectsWebsiteRedirectLocationWithoutSupportedPrefix() {
        s3Service.createBucket("site", "us-east-1");

        AwsException e = assertThrows(AwsException.class, () -> s3Service.putObject("site", "page.html",
                "x".getBytes(), "text/html", null,
                new PutObjectOptions().withWebsiteRedirectLocation("example.com/page")));

        assertEquals("InvalidRedirectLocation", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("The website redirect location must have a prefix of '/', 'http://' or 'https://'.",
                e.getMessage());
    }

    @Test
    void completedMultipartUploadKeepsWebsiteRedirectLocation() {
        s3Service.createBucket("site", "us-east-1");
        MultipartUpload upload = s3Service.initiateMultipartUpload("site", "moved.bin", "application/octet-stream",
                Map.of(), null, new PutObjectOptions().withWebsiteRedirectLocation("https://example.com/moved"));
        s3Service.uploadPart("site", "moved.bin", upload.getUploadId(), 1, "data".getBytes(StandardCharsets.UTF_8));

        S3Object object = s3Service.completeMultipartUpload("site", "moved.bin", upload.getUploadId(),
                List.of(1), null, null);

        assertEquals("https://example.com/moved", object.getWebsiteRedirectLocation());
    }

    @Test
    void copyObjectSetsWebsiteRedirectLocationFromRequestOnly() {
        s3Service.createBucket("site", "us-east-1");
        s3Service.putObject("site", "source.html", "x".getBytes(), "text/html", null);

        S3Object copy = s3Service.copyObject("site", "source.html", "site", "alias.html",
                new CopyObjectOptions().withWebsiteRedirectLocation("/source.html"));

        assertEquals("/source.html", copy.getWebsiteRedirectLocation());
        assertNull(s3Service.getObject("site", "source.html").getWebsiteRedirectLocation());
    }

    @Test
    void resolveWebsiteRequestRedirectsIndexDocumentCarryingWebsiteRedirectLocation() {
        websiteBucket("index.html", null);
        s3Service.putObject("site", "index.html", "root".getBytes(), "text/html", null,
                new PutObjectOptions().withWebsiteRedirectLocation("/root-moved.html"));
        s3Service.putObject("site", "docs/index.html", "docs".getBytes(), "text/html", null,
                new PutObjectOptions().withWebsiteRedirectLocation("https://example.com/docs"));

        S3Service.WebsiteResolution root = s3Service.resolveWebsiteRequest(GET, "site", "", false, UNSIGNED);
        S3Service.WebsiteResolution docs = s3Service.resolveWebsiteRequest(GET, "site", "docs", true, UNSIGNED);

        assertEquals("/root-moved.html",
                assertInstanceOf(S3Service.WebsiteResolution.RedirectToObjectLocation.class, root).location());
        assertEquals("https://example.com/docs",
                assertInstanceOf(S3Service.WebsiteResolution.RedirectToObjectLocation.class, docs).location());
    }

    @Test
    void copyObjectRejectsInvalidWebsiteRedirectLocationBeforeStoringCopy() {
        s3Service.createBucket("site", "us-east-1");
        s3Service.putObject("site", "source.html", "x".getBytes(), "text/html", null);

        AwsException e = assertThrows(AwsException.class, () -> s3Service.copyObject("site", "source.html",
                "site", "alias.html", new CopyObjectOptions().withWebsiteRedirectLocation("ftp://example.com/page")));

        assertEquals("InvalidRedirectLocation", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertThrows(AwsException.class, () -> s3Service.getObject("site", "alias.html"));
    }

    @Test
    void putObjectAcceptsWebsiteRedirectLocationUpToTwoKilobytesOnly() {
        s3Service.createBucket("site", "us-east-1");
        String atLimit = "/" + "a".repeat(2047);
        String aboveLimit = "/" + "a".repeat(2048);

        s3Service.putObject("site", "at-limit.html", "x".getBytes(), "text/html", null,
                new PutObjectOptions().withWebsiteRedirectLocation(atLimit));
        AwsException e = assertThrows(AwsException.class, () -> s3Service.putObject("site", "above-limit.html",
                "x".getBytes(), "text/html", null, new PutObjectOptions().withWebsiteRedirectLocation(aboveLimit)));

        assertEquals(atLimit, s3Service.getObject("site", "at-limit.html").getWebsiteRedirectLocation());
        assertEquals("InvalidRedirectLocation", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("The website redirect location must be at most 2048 bytes.", e.getMessage());
    }

    @Test
    void resolveWebsiteRequestFallsBackToErrorDocumentWhenIndexMissing() {
        websiteBucket("index.html", "error.html");
        s3Service.putObject("site", "error.html", "oops".getBytes(), "text/html", null);

        S3Service.WebsiteResolution resolution = s3Service.resolveWebsiteRequest(GET,
                "site", "missing", true, UNSIGNED);

        S3Service.WebsiteResolution.ErrorDocument err = assertInstanceOf(S3Service.WebsiteResolution.ErrorDocument.class, resolution);
        assertEquals(404, err.status());
        assertArrayEquals("oops".getBytes(), err.object().getData());
    }

    @Test
    void resolveWebsiteRequestFallsBackToDefaultErrorWhenNoErrorDocumentConfigured() {
        websiteBucket("index.html", null);

        S3Service.WebsiteResolution resolution = s3Service.resolveWebsiteRequest(GET,
                "site", "missing", true, UNSIGNED);

        assertEquals(404,
                assertInstanceOf(S3Service.WebsiteResolution.DefaultError.class, resolution).status());
    }

    @Test
    void resolveWebsiteRequestFallsBackToDefaultErrorWhenErrorDocumentItselfMissing() {
        // Configured but never uploaded: S3 serves its built-in page rather than 500-ing.
        websiteBucket("index.html", "error.html");

        S3Service.WebsiteResolution resolution = s3Service.resolveWebsiteRequest(GET,
                "site", "missing", true, UNSIGNED);

        assertEquals(404,
                assertInstanceOf(S3Service.WebsiteResolution.DefaultError.class, resolution).status());
    }

    @Test
    void resolveWebsiteRequestIsNotAWebsiteWithoutConfiguration() {
        s3Service.createBucket("plain", "us-east-1");

        S3Service.WebsiteResolution resolution = s3Service.resolveWebsiteRequest(GET, "plain", "any", true, UNSIGNED);

        assertInstanceOf(S3Service.WebsiteResolution.NotAWebsite.class, resolution);
    }

    @Test
    void resolveWebsiteRequestPropagatesRealBucketErrors() {
        // A missing bucket must surface as NoSuchBucket, not be masked as "not a website".
        AwsException error = assertThrows(AwsException.class,
                () -> s3Service.resolveWebsiteRequest(GET, "no-such-bucket", "any", true, UNSIGNED));
        assertEquals("NoSuchBucket", error.getErrorCode());
    }

    @Test
    void resolveWebsiteErrorReturnsNotAWebsiteWithoutConfiguration() {
        s3Service.createBucket("plain", "us-east-1");

        assertInstanceOf(S3Service.WebsiteResolution.NotAWebsite.class,
                s3Service.resolveWebsiteError(GET, "plain", "missing", UNSIGNED, 404));
    }

    @Test
    void resolveWebsiteErrorMapsForbiddenToItsOwnStatus() {
        websiteBucket("index.html", "error.html");
        s3Service.putObject("site", "error.html", "denied".getBytes(), "text/html", null);

        // 403 keeps its status; everything else collapses to 404, matching S3.
        assertEquals(403,
                assertInstanceOf(S3Service.WebsiteResolution.ErrorDocument.class,
                        s3Service.resolveWebsiteError(GET, "site", "missing", UNSIGNED, 403)).status());
        assertEquals(404,
                assertInstanceOf(S3Service.WebsiteResolution.ErrorDocument.class,
                        s3Service.resolveWebsiteError(GET, "site", "missing", UNSIGNED, 500)).status());
    }

    @Test
    void routingRuleWinsOverTheRedirectLocationOfTheObject() {
        s3Service.createBucket("site", "us-east-1");
        s3Service.putObject("site", "old/page.html", "x".getBytes(), "text/html", null,
                new PutObjectOptions().withWebsiteRedirectLocation("/elsewhere.html"));
        WebsiteRoutingRule rule = new WebsiteRoutingRule(new WebsiteRoutingRule.Condition("old/", null),
                new WebsiteRoutingRule.Redirect(null, null, "new/", null, null));
        WebsiteConfiguration configuration = new WebsiteConfiguration("index.html", null);
        configuration.setRoutingRules(List.of(rule));
        s3Service.putBucketWebsite("site", configuration);

        assertEquals(new S3Service.WebsiteResolution.RedirectByRule(rule),
                s3Service.resolveWebsiteRequest(GET, "site", "old/page.html", false, UNSIGNED));
    }

    @Test
    void metricsConfigurationsOnABucketWithoutAnyBehaveAsEmpty() {
        // A bucket persisted before this field existed deserializes with a null map, which is the
        // same shape a freshly created bucket has, so neither may fault.
        s3Service.createBucket("no-metrics", "us-east-1");

        assertTrue(s3Service.listBucketMetricsConfigurations("no-metrics")
                .contains("<IsTruncated>false</IsTruncated>"));
        assertEquals("NoSuchConfiguration", assertThrows(AwsException.class,
                () -> s3Service.getBucketMetricsConfiguration("no-metrics", "any")).getErrorCode());
        assertEquals("NoSuchConfiguration", assertThrows(AwsException.class,
                () -> s3Service.deleteBucketMetricsConfiguration("no-metrics", "any")).getErrorCode());

        // And the first put still lands on it.
        s3Service.putBucketMetricsConfiguration("no-metrics", "first", "<Id>first</Id>");
        assertTrue(s3Service.getBucketMetricsConfiguration("no-metrics", "first")
                .contains("<Id>first</Id>"));
    }

    @Test
    void metricsConfigurationsDoNotOutliveTheirBucket() {
        s3Service.createBucket("recycled", "us-east-1");
        s3Service.putBucketMetricsConfiguration("recycled", "old", "<Id>old</Id>");
        s3Service.deleteBucket("recycled");

        s3Service.createBucket("recycled", "us-east-1");

        assertEquals("NoSuchConfiguration", assertThrows(AwsException.class,
                () -> s3Service.getBucketMetricsConfiguration("recycled", "old")).getErrorCode());
    }

    @Test
    void metricsConfigurationsSurviveARestart() {
        // Through the real storage layer rather than Jackson alone: written, flushed to disk, and
        // read back by a second service over the same file, the way a restart does it.
        Path bucketsFile = tempDir.resolve("s3-buckets.json");
        HybridStorage<String, Bucket> beforeRestart = new HybridStorage<String, Bucket>(
                bucketsFile, new TypeReference<Map<String, Bucket>>() {}, 60000);
        S3Service before = new S3Service(beforeRestart, new InMemoryStorage<>(), tempDir.resolve("s3a"), false);
        before.createBucket("persisted-metrics", "us-east-1");
        before.putBucketMetricsConfiguration("persisted-metrics", "EntireBucket", "<Id>EntireBucket</Id>");
        beforeRestart.flush();
        beforeRestart.shutdown();

        HybridStorage<String, Bucket> afterRestart = new HybridStorage<String, Bucket>(
                bucketsFile, new TypeReference<Map<String, Bucket>>() {}, 60000);
        afterRestart.load();
        try {
            S3Service after = new S3Service(afterRestart, new InMemoryStorage<>(), tempDir.resolve("s3a"), false);
            assertTrue(after.getBucketMetricsConfiguration("persisted-metrics", "EntireBucket")
                    .contains("<Id>EntireBucket</Id>"));
        } finally {
            afterRestart.shutdown();
        }
    }

    @Test
    void analyticsAndInventoryConfigurationsOnABucketWithoutAnyBehaveAsEmpty() {
        // A bucket persisted before these fields existed deserializes with null maps, which is
        // the same shape a freshly created bucket has, so neither may fault.
        s3Service.createBucket("no-configs", "us-east-1");

        assertTrue(s3Service.listBucketAnalyticsConfigurations("no-configs")
                .contains("<IsTruncated>false</IsTruncated>"));
        assertTrue(s3Service.listBucketInventoryConfigurations("no-configs")
                .contains("<IsTruncated>false</IsTruncated>"));
        assertEquals("NoSuchConfiguration", assertThrows(AwsException.class,
                () -> s3Service.getBucketAnalyticsConfiguration("no-configs", "any")).getErrorCode());
        assertEquals("NoSuchConfiguration", assertThrows(AwsException.class,
                () -> s3Service.deleteBucketInventoryConfiguration("no-configs", "any")).getErrorCode());

        // And the first put still lands on it, in its own map.
        s3Service.putBucketAnalyticsConfiguration("no-configs", "first", "<Id>first</Id>");
        s3Service.putBucketInventoryConfiguration("no-configs", "first", "<Id>first</Id>");
        assertTrue(s3Service.getBucketAnalyticsConfiguration("no-configs", "first")
                .contains("<AnalyticsConfiguration"));
        assertTrue(s3Service.getBucketInventoryConfiguration("no-configs", "first")
                .contains("<InventoryConfiguration"));
        assertEquals("NoSuchConfiguration", assertThrows(AwsException.class,
                () -> s3Service.getBucketMetricsConfiguration("no-configs", "first")).getErrorCode());
    }

    @Test
    void analyticsAndInventoryConfigurationsDoNotOutliveTheirBucket() {
        s3Service.createBucket("recycled-configs", "us-east-1");
        s3Service.putBucketAnalyticsConfiguration("recycled-configs", "old", "<Id>old</Id>");
        s3Service.putBucketInventoryConfiguration("recycled-configs", "old", "<Id>old</Id>");
        s3Service.deleteBucket("recycled-configs");

        s3Service.createBucket("recycled-configs", "us-east-1");

        assertEquals("NoSuchConfiguration", assertThrows(AwsException.class,
                () -> s3Service.getBucketAnalyticsConfiguration("recycled-configs", "old")).getErrorCode());
        assertEquals("NoSuchConfiguration", assertThrows(AwsException.class,
                () -> s3Service.getBucketInventoryConfiguration("recycled-configs", "old")).getErrorCode());
    }

    @Test
    void analyticsAndInventoryConfigurationsSurviveAJacksonRoundTrip() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        Bucket bucket = new Bucket("persisted-configs");
        bucket.setAnalyticsConfigurations(new LinkedHashMap<>(Map.of("a", "<Id>a</Id>")));
        bucket.setInventoryConfigurations(new LinkedHashMap<>(Map.of("i", "<Id>i</Id>")));

        Bucket reloaded = mapper.readValue(mapper.writeValueAsString(bucket), Bucket.class);
        assertEquals("<Id>a</Id>", reloaded.getAnalyticsConfigurations().get("a"));
        assertEquals("<Id>i</Id>", reloaded.getInventoryConfigurations().get("i"));
    }

    @Test
    void websiteRoutingRulesSurviveAJacksonRoundTrip() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        WebsiteConfiguration configuration = new WebsiteConfiguration("index.html", null);
        configuration.setRoutingRules(List.of(
                new WebsiteRoutingRule(new WebsiteRoutingRule.Condition("docs/", "404"),
                        new WebsiteRoutingRule.Redirect("https", "example.com", "documents/", null, "302")),
                new WebsiteRoutingRule(null, new WebsiteRoutingRule.Redirect(null, null, null, "a.html", null))));
        Bucket bucket = new Bucket("persisted-website");
        bucket.setWebsiteConfiguration(configuration);

        Bucket reloaded = mapper.readValue(mapper.writeValueAsString(bucket), Bucket.class);

        assertEquals(configuration.getRoutingRules(), reloaded.getWebsiteConfiguration().getRoutingRules());
    }

    @Test
    void metricsConfigurationsSurviveAJacksonRoundTrip() throws Exception {
        // Bucket records are persisted as JSON, so the configurations have to come back after a
        // restart, and a record written before the field existed has to still load.
        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        Bucket bucket = new Bucket("persisted");
        bucket.setMetricsConfigurations(new LinkedHashMap<>(
                Map.of("EntireBucket", "<Id>EntireBucket</Id>")));

        Bucket reloaded = mapper.readValue(mapper.writeValueAsString(bucket), Bucket.class);
        assertEquals("<Id>EntireBucket</Id>", reloaded.getMetricsConfigurations().get("EntireBucket"));

        Bucket legacy = mapper.readValue("{\"name\":\"legacy\"}", Bucket.class);
        assertNull(legacy.getMetricsConfigurations());
    }

    /**
     * Waits for the thread to reach the bucket monitor. The store is a ConcurrentHashMap, so
     * nothing else blocks it: this observes the interleaving rather than sleeping long enough to
     * hope for it, which keeps the test both instant and immune to a slow machine.
     */
    private static void awaitBlockedOnMonitor(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.BLOCKED) {
            if (System.nanoTime() > deadline) {
                fail("thread never reached the bucket monitor");
            }
            Thread.onSpinWait();
        }
    }

    @Test
    void deleteBucketTakesTheBucketMonitor() throws Exception {
        // Re-reading the record narrows the window but cannot close it: a delete landing between a
        // mutation's re-read and its write would still be undone. That interleaving is too narrow
        // to force from a test, so what is asserted here is the property that closes it — the
        // delete waits for whoever holds the record's monitor.
        InMemoryStorage<String, Bucket> buckets = new InMemoryStorage<String, Bucket>();
        S3Service service = new S3Service(buckets, new InMemoryStorage<>(), tempDir.resolve("s3-monitor"), false);
        service.createBucket("monitor-bucket", "us-east-1");
        Bucket record = buckets.get("monitor-bucket").orElseThrow();

        Thread delete = new Thread(() -> service.deleteBucket("monitor-bucket"));
        synchronized (record) {
            delete.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (delete.getState() != Thread.State.BLOCKED) {
                assertTrue(buckets.get("monitor-bucket").isPresent(),
                        "DeleteBucket removed the record without waiting for the bucket monitor");
                if (System.nanoTime() > deadline) {
                    fail("DeleteBucket never reached the bucket monitor");
                }
                Thread.onSpinWait();
            }
        }
        delete.join(30_000);

        assertTrue(buckets.get("monitor-bucket").isEmpty());
    }

    @Test
    void aMetricsPutRacingABucketDeleteCannotRestoreTheBucket() throws Exception {
        // A put resolves the bucket record before it writes it back, so a delete landing in between
        // would be undone by the write. The interleaving is forced rather than raced for: the test
        // holds the bucket monitor, lets the put resolve the record and block on it, deletes the
        // bucket from the same thread, and only then releases.
        InMemoryStorage<String, Bucket> buckets = new InMemoryStorage<String, Bucket>();
        S3Service service = new S3Service(buckets, new InMemoryStorage<>(), tempDir.resolve("s3-race"), false);
        service.createBucket("race-bucket", "us-east-1");
        Bucket record = buckets.get("race-bucket").orElseThrow();

        CountDownLatch putStarted = new CountDownLatch(1);
        AtomicReference<Exception> thrownByPut = new AtomicReference<Exception>();
        Thread put = new Thread(() -> {
            putStarted.countDown();
            try {
                service.putBucketMetricsConfiguration("race-bucket", "id", "<Id>id</Id>");
            } catch (Exception e) {
                thrownByPut.set(e);
            }
        });

        synchronized (record) {
            put.start();
            putStarted.await();
            awaitBlockedOnMonitor(put);
            service.deleteBucket("race-bucket");
        }
        put.join(30_000);

        assertTrue(buckets.get("race-bucket").isEmpty(),
                "the deleted bucket was restored by the concurrent metrics put");
        assertEquals("NoSuchBucket",
                assertInstanceOf(AwsException.class, thrownByPut.get()).getErrorCode());
    }

    @Test
    void aMetricsPutCannotOverwriteABucketRecreatedWhileItWaited() throws Exception {
        // Presence is not enough: deleted and recreated under the same name, the store holds a
        // different record, and writing the resolved one back would replace the new bucket with
        // the old one's state.
        InMemoryStorage<String, Bucket> buckets = new InMemoryStorage<String, Bucket>();
        S3Service service = new S3Service(buckets, new InMemoryStorage<>(), tempDir.resolve("s3-recreate"), false);
        service.createBucket("recreated-bucket", "us-east-1");
        Bucket original = buckets.get("recreated-bucket").orElseThrow();

        CountDownLatch putStarted = new CountDownLatch(1);
        AtomicReference<Exception> thrownByPut = new AtomicReference<Exception>();
        Thread put = new Thread(() -> {
            putStarted.countDown();
            try {
                service.putBucketMetricsConfiguration("recreated-bucket", "stale", "<Id>stale</Id>");
            } catch (Exception e) {
                thrownByPut.set(e);
            }
        });

        synchronized (original) {
            put.start();
            putStarted.await();
            awaitBlockedOnMonitor(put);
            service.deleteBucket("recreated-bucket");
            service.createBucket("recreated-bucket", "us-east-1");
        }
        put.join(30_000);

        assertEquals("NoSuchBucket",
                assertInstanceOf(AwsException.class, thrownByPut.get()).getErrorCode());
        assertNotSame(original, buckets.get("recreated-bucket").orElseThrow(),
                "the recreated bucket was replaced by the record the put had resolved");
        assertNull(buckets.get("recreated-bucket").orElseThrow().getMetricsConfigurations(),
                "the recreated bucket inherited a configuration written against the old record");
    }

    @Test
    void concurrentMetricsConfigurationPutsAllSurvive() throws Exception {
        // Each put reads the configuration map, adds to it and writes it back, so without a shared
        // monitor concurrent puts of different ids overwrite each other's work.
        s3Service.createBucket("metrics-race", "us-east-1");
        int count = 24;
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        try {
            ArrayList<Future<?>> submitted = new ArrayList<Future<?>>();
            for (int i = 0; i < count; i++) {
                String id = "config-" + i;
                submitted.add(pool.submit(() -> {
                    start.await();
                    s3Service.putBucketMetricsConfiguration("metrics-race", id, "<Id>" + id + "</Id>");
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : submitted) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        String listed = s3Service.listBucketMetricsConfigurations("metrics-race");
        for (int i = 0; i < count; i++) {
            assertTrue(listed.contains("<Id>config-" + i + "</Id>"),
                    "configuration config-" + i + " was lost by a concurrent put");
        }
    }

    @Test
    void intelligentTieringConfigurationsOnABucketWithoutAnyBehaveAsEmpty() {
        // A bucket persisted before this field existed deserializes with a null map, which is the
        // same shape a freshly created bucket has, so neither may fault.
        s3Service.createBucket("no-tiering", "us-east-1");

        assertTrue(s3Service.listBucketIntelligentTieringConfigurations("no-tiering")
                .contains("<IsTruncated>false</IsTruncated>"));
        assertEquals("NoSuchConfiguration", assertThrows(AwsException.class,
                () -> s3Service.getBucketIntelligentTieringConfiguration("no-tiering", "any")).getErrorCode());
        assertEquals("NoSuchConfiguration", assertThrows(AwsException.class,
                () -> s3Service.deleteBucketIntelligentTieringConfiguration("no-tiering", "any")).getErrorCode());

        // And the first put still lands on it.
        s3Service.putBucketIntelligentTieringConfiguration("no-tiering", "first", "<Id>first</Id>");
        assertTrue(s3Service.getBucketIntelligentTieringConfiguration("no-tiering", "first")
                .contains("<Id>first</Id>"));
    }

    @Test
    void intelligentTieringPutReplacesTheConfigurationStoredUnderTheSameId() {
        s3Service.createBucket("tiering-replace", "us-east-1");
        s3Service.putBucketIntelligentTieringConfiguration("tiering-replace", "id",
                "<Id>id</Id><Status>Enabled</Status>");
        s3Service.putBucketIntelligentTieringConfiguration("tiering-replace", "id",
                "<Id>id</Id><Status>Disabled</Status>");

        String stored = s3Service.getBucketIntelligentTieringConfiguration("tiering-replace", "id");
        assertTrue(stored.contains("<Status>Disabled</Status>"));
        assertTrue(s3Service.listBucketIntelligentTieringConfigurations("tiering-replace")
                .indexOf("<Id>id</Id>") == s3Service
                        .listBucketIntelligentTieringConfigurations("tiering-replace")
                        .lastIndexOf("<Id>id</Id>"));
    }

    @Test
    void intelligentTieringConfigurationsAreIsolatedPerBucket() {
        s3Service.createBucket("tiering-a", "us-east-1");
        s3Service.createBucket("tiering-b", "us-east-1");
        s3Service.putBucketIntelligentTieringConfiguration("tiering-a", "shared",
                "<Id>shared</Id><Status>Enabled</Status>");
        s3Service.putBucketIntelligentTieringConfiguration("tiering-b", "shared",
                "<Id>shared</Id><Status>Disabled</Status>");

        assertTrue(s3Service.getBucketIntelligentTieringConfiguration("tiering-a", "shared")
                .contains("<Status>Enabled</Status>"));
        assertTrue(s3Service.getBucketIntelligentTieringConfiguration("tiering-b", "shared")
                .contains("<Status>Disabled</Status>"));

        s3Service.deleteBucketIntelligentTieringConfiguration("tiering-a", "shared");

        assertEquals("NoSuchConfiguration", assertThrows(AwsException.class,
                () -> s3Service.getBucketIntelligentTieringConfiguration("tiering-a", "shared")).getErrorCode());
        assertTrue(s3Service.getBucketIntelligentTieringConfiguration("tiering-b", "shared")
                .contains("<Status>Disabled</Status>"));
    }

    @Test
    void intelligentTieringConfigurationsDoNotOutliveTheirBucket() {
        s3Service.createBucket("recycled-tiering", "us-east-1");
        s3Service.putBucketIntelligentTieringConfiguration("recycled-tiering", "old", "<Id>old</Id>");
        s3Service.deleteBucket("recycled-tiering");

        s3Service.createBucket("recycled-tiering", "us-east-1");

        assertEquals("NoSuchConfiguration", assertThrows(AwsException.class,
                () -> s3Service.getBucketIntelligentTieringConfiguration("recycled-tiering", "old")).getErrorCode());
    }

    @Test
    void intelligentTieringConfigurationsSurviveARestart() {
        // Through the real storage layer rather than Jackson alone: written, flushed to disk, and
        // read back by a second service over the same file, the way a restart does it.
        Path bucketsFile = tempDir.resolve("s3-buckets-tiering.json");
        HybridStorage<String, Bucket> beforeRestart = new HybridStorage<String, Bucket>(
                bucketsFile, new TypeReference<Map<String, Bucket>>() {}, 60000);
        S3Service before = new S3Service(beforeRestart, new InMemoryStorage<>(), tempDir.resolve("s3b"), false);
        before.createBucket("persisted-tiering", "us-east-1");
        before.putBucketIntelligentTieringConfiguration("persisted-tiering", "EntireBucket",
                "<Id>EntireBucket</Id>");
        beforeRestart.flush();
        beforeRestart.shutdown();

        HybridStorage<String, Bucket> afterRestart = new HybridStorage<String, Bucket>(
                bucketsFile, new TypeReference<Map<String, Bucket>>() {}, 60000);
        afterRestart.load();
        try {
            S3Service after = new S3Service(afterRestart, new InMemoryStorage<>(), tempDir.resolve("s3b"), false);
            assertTrue(after.getBucketIntelligentTieringConfiguration("persisted-tiering", "EntireBucket")
                    .contains("<Id>EntireBucket</Id>"));
        } finally {
            afterRestart.shutdown();
        }
    }

    @Test
    void intelligentTieringConfigurationsSurviveAJacksonRoundTrip() throws Exception {
        // Bucket records are persisted as JSON, so the configurations have to come back after a
        // restart, and a record written before the field existed has to still load.
        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        Bucket bucket = new Bucket("persisted");
        bucket.setIntelligentTieringConfigurations(new LinkedHashMap<>(
                Map.of("EntireBucket", "<Id>EntireBucket</Id>")));

        Bucket reloaded = mapper.readValue(mapper.writeValueAsString(bucket), Bucket.class);
        assertEquals("<Id>EntireBucket</Id>",
                reloaded.getIntelligentTieringConfigurations().get("EntireBucket"));

        Bucket legacy = mapper.readValue("{\"name\":\"legacy\"}", Bucket.class);
        assertNull(legacy.getIntelligentTieringConfigurations());
    }

    @Test
    void concurrentIntelligentTieringConfigurationPutsAllSurvive() throws Exception {
        // Each put reads the configuration map, adds to it and writes it back, so without a shared
        // monitor concurrent puts of different ids overwrite each other's work.
        s3Service.createBucket("tiering-race", "us-east-1");
        int count = 24;
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        try {
            ArrayList<Future<?>> submitted = new ArrayList<Future<?>>();
            for (int i = 0; i < count; i++) {
                String id = "config-" + i;
                submitted.add(pool.submit(() -> {
                    start.await();
                    s3Service.putBucketIntelligentTieringConfiguration("tiering-race", id,
                            "<Id>" + id + "</Id>");
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : submitted) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        String listed = s3Service.listBucketIntelligentTieringConfigurations("tiering-race");
        for (int i = 0; i < count; i++) {
            assertTrue(listed.contains("<Id>config-" + i + "</Id>"),
                    "configuration config-" + i + " was lost by a concurrent put");
        }
    }

    @Test
    void bucketExists_reportsPresenceWithoutThrowing() {
        s3Service.createBucket("exists-bucket", "us-east-1");
        assertTrue(s3Service.bucketExists("exists-bucket"));
        assertFalse(s3Service.bucketExists("ghost-bucket"));
    }

    @Test
    void authorizeAnonymousPutObjectIsANoOpWhenEnforceAuthIsOff() {
        // Default test config has FLOCI_SERVICES_S3_ENFORCE_AUTH unset/false.
        s3Service.createBucket("anon-put-bucket", "us-east-1");
        assertDoesNotThrow(() -> s3Service.authorizeAnonymousPutObject("anon-put-bucket", "some/key"));
    }

    @Test
    void authorizeAnonymousDeleteObjectIsANoOpWhenEnforceAuthIsOff() {
        s3Service.createBucket("anon-del-bucket", "us-east-1");
        assertDoesNotThrow(() -> s3Service.authorizeAnonymousDeleteObject("anon-del-bucket", "some/key"));
    }

    @Test
    void authorizeSignedGetObjectIsANoOpWhenEnforceAuthIsOff() {
        assertDoesNotThrow(() -> s3Service.authorizeSignedGetObject("ASIAFAKEKEY00000001", "sessiontoken", "signed-get-bucket", "some/key"));
    }

    @Test
    void authorizeSignedPutObjectIsANoOpWhenEnforceAuthIsOff() {
        assertDoesNotThrow(() -> s3Service.authorizeSignedPutObject("ASIAFAKEKEY00000001", "sessiontoken", "signed-put-bucket", "some/key"));
    }

    @Test
    void authorizeSignedListBucketIsANoOpWhenEnforceAuthIsOff() {
        assertDoesNotThrow(() -> s3Service.authorizeSignedListBucket("ASIAFAKEKEY00000001", "sessiontoken", "signed-list-bucket"));
    }

    @Test
    void authorizeSignedDeleteObjectIsANoOpWhenEnforceAuthIsOff() {
        assertDoesNotThrow(() -> s3Service.authorizeSignedDeleteObject("ASIAFAKEKEY00000001", "sessiontoken", "signed-del-bucket", "some/key"));
    }

    @Test
    void deleteObjectsWithPrefixRemovesOnlyTheMatchingKeys() {
        s3Service.createBucket("prefix-del", "us-east-1");
        s3Service.putObject("prefix-del", "out/a", new byte[]{1}, "text/plain", Map.of());
        s3Service.putObject("prefix-del", "out/b", new byte[]{2}, "text/plain", Map.of());
        s3Service.putObject("prefix-del", "keep/c", new byte[]{3}, "text/plain", Map.of());

        int deleted = s3Service.deleteObjectsWithPrefix("prefix-del", "out/", key -> { });

        assertEquals(2, deleted);
        assertFalse(s3Service.objectExists("prefix-del", "out/a"));
        assertFalse(s3Service.objectExists("prefix-del", "out/b"));
        assertTrue(s3Service.objectExists("prefix-del", "keep/c"));
    }

    @Test
    void deleteObjectsWithPrefixRemovesNothingWhenAnyKeyIsDenied() {
        s3Service.createBucket("prefix-deny", "us-east-1");
        s3Service.putObject("prefix-deny", "out/a", new byte[]{1}, "text/plain", Map.of());
        s3Service.putObject("prefix-deny", "out/b", new byte[]{2}, "text/plain", Map.of());

        assertThrows(AwsException.class, () -> s3Service.deleteObjectsWithPrefix("prefix-deny", "out/", key -> {
            if (key.equals("out/b")) {
                throw new AwsException("AccessDenied", "denied", 403);
            }
        }));

        assertTrue(s3Service.objectExists("prefix-deny", "out/a"));
        assertTrue(s3Service.objectExists("prefix-deny", "out/b"));
    }

    @Test
    void deleteObjectsWithPrefixHoldsOffAConcurrentPutUntilItIsDone() throws Exception {
        s3Service.createBucket("prefix-lock", "us-east-1");
        s3Service.putObject("prefix-lock", "out/old", new byte[]{1}, "text/plain", Map.of());
        CountDownLatch authorizing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        CompletableFuture<Integer> delete = CompletableFuture.supplyAsync(() ->
                s3Service.deleteObjectsWithPrefix("prefix-lock", "out/", key -> {
                    authorizing.countDown();
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }));
        assertTrue(authorizing.await(10, TimeUnit.SECONDS));

        FutureTask<S3Object> put = new FutureTask<>(() ->
                s3Service.putObject("prefix-lock", "out/late", new byte[]{2}, "text/plain", Map.of()));
        Thread putThread = new Thread(put);
        putThread.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (putThread.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(Thread.State.BLOCKED, putThread.getState());
        assertFalse(put.isDone());

        release.countDown();
        assertEquals(1, delete.get(10, TimeUnit.SECONDS));
        put.get(10, TimeUnit.SECONDS);
        assertFalse(s3Service.objectExists("prefix-lock", "out/old"));
        assertTrue(s3Service.objectExists("prefix-lock", "out/late"));
    }

    /**
     * A write's SSE-C headers ask for a customer-provided key as the write reads them, so the KMS check reads them the
     * same way: a blank one asks for none, and the write goes under the bucket's default.
     */
    @Test
    void aBlankSseCustomerHeaderAsksForNoCustomerKey() {
        assertFalse(S3Service.namesCustomerKey("", " ", null));
        assertNull(S3Service.validateSseCustomerKey("", " ", null));
        assertTrue(S3Service.namesCustomerKey("AES256", null, null));
        assertTrue(S3Service.namesCustomerKey(null, null, "md5"));
    }
}
