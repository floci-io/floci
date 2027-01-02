package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.NotificationConfiguration;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.aws.testing.ThreadStates;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A request that changes a bucket's settings must not store the bucket again once it is deleted. */
class S3BucketSettingsDeletionRaceServiceTest {

    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String BUCKET = "race-bucket";
    private static final String XML = "<Configuration/>";
    private static final String OWNERSHIP = "<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership>"
            + "</Rule></OwnershipControls>";
    private static final String ENCRYPTION = "<ServerSideEncryptionConfiguration><Rule>"
            + "<ApplyServerSideEncryptionByDefault><SSEAlgorithm>AES256</SSEAlgorithm>"
            + "</ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>";
    private static final String REPLICATION = "<ReplicationConfiguration><Role>arn:aws:iam::111111111111:role/r</Role>"
            + "<Rule><Status>Enabled</Status><Destination><Bucket>arn:aws:s3:::replica</Bucket></Destination></Rule>"
            + "</ReplicationConfiguration>";
    private static final String POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
            + "\"Principal\":\"*\",\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::race-bucket/*\"}]}";

    @TempDir
    Path dataRoot;

    private final ThreadLocal<String> caller = new ThreadLocal<>();
    private AccountAwareStorageBackend<Bucket> buckets;

    @BeforeEach
    void callAsTheOwner() {
        caller.set(OWNER);
        buckets = accountStore();
    }

    @ParameterizedTest
    @MethodSource("settingsRequests")
    void aSettingsRequestDoesNotStoreADeletedBucketAgain(Consumer<S3Service> request) throws Exception {
        assertRefusedOnceDeleted(new S3Service(buckets, accountStore(), dataRoot, true), OWNER, request);
    }

    @ParameterizedTest
    @MethodSource("crossAccountRequests")
    void aRequestOfAnotherAccountDoesNotStoreADeletedBucketAgain(Consumer<S3Service> request) throws Exception {
        assertRefusedOnceDeleted(new S3Service(buckets, accountStore(), dataRoot, true, true), OTHER, request);
    }

    /** Deletes and recreates the bucket while {@code request}, which has found it, waits for its monitor. */
    private void assertRefusedOnceDeleted(S3Service s3, String account, Consumer<S3Service> request) throws Exception {
        s3.createBucket(BUCKET, "us-east-1");
        // Without this the bucket takes no ACL.
        s3.putBucketOwnershipControls(BUCKET, OWNERSHIP);
        Bucket deleted = buckets.getForAccount(OWNER, BUCKET).orElseThrow();
        FutureTask<Void> call = new FutureTask<>(() -> {
            caller.set(account);
            request.accept(s3);
        }, null);
        Thread settings = Thread.ofPlatform().name("settings-request").unstarted(call);

        Bucket recreated;
        synchronized (deleted) {
            settings.start();
            ThreadStates.awaitBlockedBehind(() -> settings, Thread.currentThread(), call, Duration.ofSeconds(5));
            s3.deleteBucket(BUCKET);
            s3.createBucket(BUCKET, "us-east-1");
            recreated = buckets.getForAccount(OWNER, BUCKET).orElseThrow();
        }

        ExecutionException failure = assertThrows(ExecutionException.class, () -> call.get(5, TimeUnit.SECONDS));
        AwsException refused = assertInstanceOf(AwsException.class, failure.getCause());
        assertEquals("NoSuchBucket", refused.getErrorCode());
        assertSame(recreated, buckets.getForAccount(OWNER, BUCKET).orElseThrow());
    }

    static Stream<Named<Consumer<S3Service>>> settingsRequests() {
        return Stream.of(
                request("PutBucketAbac", s3 -> s3.putBucketAbac(BUCKET, "Enabled")),
                request("PutBucketAccelerateConfiguration", s3 -> s3.putBucketAccelerateConfiguration(BUCKET,
                        "<AccelerateConfiguration><Status>Enabled</Status></AccelerateConfiguration>")),
                request("PutBucketAcl", s3 -> s3.putBucketAcl(BUCKET, "", "private", null, null, null, null, null)),
                request("PutBucketAnalyticsConfiguration",
                        s3 -> s3.putBucketAnalyticsConfiguration(BUCKET, "id", "<Id>id</Id>")),
                request("DeleteBucketAnalyticsConfiguration",
                        s3 -> s3.deleteBucketAnalyticsConfiguration(BUCKET, "id")),
                request("PutBucketCors", s3 -> s3.putBucketCors(BUCKET, XML)),
                request("DeleteBucketCors", s3 -> s3.deleteBucketCors(BUCKET)),
                request("PutBucketEncryption", s3 -> s3.putBucketEncryption(BUCKET, ENCRYPTION)),
                request("DeleteBucketEncryption", s3 -> s3.deleteBucketEncryption(BUCKET)),
                request("PutBucketIntelligentTieringConfiguration",
                        s3 -> s3.putBucketIntelligentTieringConfiguration(BUCKET, "id", "<Id>id</Id>")),
                request("DeleteBucketIntelligentTieringConfiguration",
                        s3 -> s3.deleteBucketIntelligentTieringConfiguration(BUCKET, "id")),
                request("PutBucketInventoryConfiguration",
                        s3 -> s3.putBucketInventoryConfiguration(BUCKET, "id", "<Id>id</Id>")),
                request("DeleteBucketInventoryConfiguration",
                        s3 -> s3.deleteBucketInventoryConfiguration(BUCKET, "id")),
                request("PutBucketLifecycleConfiguration", s3 -> s3.putBucketLifecycle(BUCKET, XML, null)),
                request("DeleteBucketLifecycle", s3 -> s3.deleteBucketLifecycle(BUCKET)),
                request("PutBucketLogging", s3 -> s3.putBucketLogging(BUCKET, "<BucketLoggingStatus/>")),
                request("PutBucketMetricsConfiguration",
                        s3 -> s3.putBucketMetricsConfiguration(BUCKET, "id", "<Id>id</Id>")),
                request("DeleteBucketMetricsConfiguration", s3 -> s3.deleteBucketMetricsConfiguration(BUCKET, "id")),
                request("PutBucketNotificationConfiguration",
                        s3 -> s3.putBucketNotificationConfiguration(BUCKET, new NotificationConfiguration())),
                request("PutBucketOwnershipControls", s3 -> s3.putBucketOwnershipControls(BUCKET, OWNERSHIP)),
                request("DeleteBucketOwnershipControls", s3 -> s3.deleteBucketOwnershipControls(BUCKET)),
                request("PutBucketPolicy", s3 -> s3.putBucketPolicy("s3:PutBucketPolicy", BUCKET, POLICY)),
                request("DeleteBucketPolicy", s3 -> s3.deleteBucketPolicy(BUCKET)),
                request("PutBucketReplication", s3 -> s3.putBucketReplication(BUCKET, REPLICATION)),
                request("DeleteBucketReplication", s3 -> s3.deleteBucketReplication(BUCKET)),
                request("PutBucketRequestPayment", s3 -> s3.putBucketRequestPayment(BUCKET,
                        "<RequestPaymentConfiguration><Payer>Requester</Payer></RequestPaymentConfiguration>")),
                request("PutBucketTagging", s3 -> s3.putBucketTagging(BUCKET, Map.of("k", "v"))),
                request("DeleteBucketTagging", s3 -> s3.deleteBucketTagging(BUCKET)),
                request("PutBucketVersioning", s3 -> s3.putBucketVersioning(BUCKET, "Enabled")),
                request("PutBucketWebsite",
                        s3 -> s3.putBucketWebsite(BUCKET, new WebsiteConfiguration("index.html", null))),
                request("DeleteBucketWebsite", s3 -> s3.deleteBucketWebsite(BUCKET)),
                request("PutObjectLockConfiguration",
                        s3 -> s3.putObjectLockConfiguration(BUCKET, "GOVERNANCE", "Days", 1)),
                request("PutPublicAccessBlock", s3 -> s3.putPublicAccessBlock(BUCKET, XML)),
                request("DeletePublicAccessBlock", s3 -> s3.deletePublicAccessBlock(BUCKET)),
                request("CreateBucket with Object Lock", s3 -> s3.enableObjectLockOnCreate(BUCKET)),
                request("Object Lock alone", s3 -> s3.setBucketObjectLockEnabled(BUCKET)),
                request("CloudFormation rollback",
                        s3 -> s3.restoreBucketConfiguration(BUCKET, s3.snapshotBucketConfiguration(BUCKET))));
    }

    static Stream<Named<Consumer<S3Service>>> crossAccountRequests() {
        return Stream.of(
                request("DeleteBucketPolicy", s3 -> s3.deleteBucketPolicy(BUCKET)),
                request("TagResource", s3 -> s3.mergeBucketTaggingForAccount(OWNER, BUCKET, Map.of("k", "v"))),
                request("UntagResource", s3 -> s3.removeBucketTagsForAccount(OWNER, BUCKET, List.of("k"))));
    }

    private static Named<Consumer<S3Service>> request(String name, Consumer<S3Service> request) {
        return Named.of(name, request);
    }

    @SuppressWarnings("unchecked")
    private <V> AccountAwareStorageBackend<V> accountStore() {
        // The store keeps the context it first gets, so one context answers with each thread's account.
        RequestContext request = mock(RequestContext.class);
        when(request.getAccountId()).thenAnswer(call -> caller.get());
        Instance<RequestContext> context = mock(Instance.class);
        when(context.get()).thenReturn(request);
        return new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, "000000000000");
    }
}
