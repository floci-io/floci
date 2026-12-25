package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.MultipartUpload;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Two accounts each have a bucket of the same name; purging one removes its bytes and uploads only, for good. */
class S3AccountPurgeServiceTest {

    private static final String CLOSED = "111111111111";
    private static final String OPEN = "222222222222";
    private static final String BUCKET = "shared-name";
    private static final String KEY = "folder/object.txt";
    private static final byte[] PART = "part".getBytes(UTF_8);

    @TempDir
    Path dataRoot;

    private final RequestContext caller = new RequestContext();

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyTheAccountsBytesAndUploadsAreRemoved(boolean inMemory) {
        S3Service s3 = new S3Service(accountStore(), accountStore(), dataRoot, inMemory);
        String closedUpload = storeAs(CLOSED, s3);
        String openUpload = storeAs(OPEN, s3);
        // The sweep runs outside any request.
        caller.setAccountId(null);

        s3.purgeAccount(CLOSED);

        if (!inMemory) {
            assertFalse(Files.exists(dataRoot.resolve(".accounts").resolve(CLOSED)));
            assertFalse(Files.exists(dataRoot.resolve(".multipart").resolve(closedUpload)));
        }
        caller.setAccountId(CLOSED);
        AwsException noBucket = assertThrows(AwsException.class, () -> s3.getObject(BUCKET, KEY));
        assertEquals("NoSuchBucket", noBucket.getErrorCode());
        // The records of its objects go with the storage. A bucket of the same name shows whether their bytes are left.
        s3.createBucket(BUCKET, "us-east-1");
        AwsException noAnnotation = assertThrows(AwsException.class, () -> annotationPayload(s3, CLOSED));
        assertEquals("NoSuchAnnotation", noAnnotation.getErrorCode());
        AwsException noUpload = assertThrows(AwsException.class,
                () -> s3.uploadPart(BUCKET, KEY, closedUpload, 2, PART));
        assertEquals("NoSuchUpload", noUpload.getErrorCode());
        if (inMemory) {
            assertNull(s3.getObject(BUCKET, KEY).getData());
        }

        caller.setAccountId(OPEN);
        assertArrayEquals(OPEN.getBytes(UTF_8), s3.getObject(BUCKET, KEY).getData());
        assertArrayEquals(OPEN.getBytes(UTF_8), annotationPayload(s3, OPEN));
        s3.uploadPart(BUCKET, KEY, openUpload, 2, PART);
    }

    @ParameterizedTest
    @MethodSource("writes")
    void aWriteThatFoundItsBucketBeforeThePurgeStoresNothing(boolean inMemory, Consumer<S3Service> write)
            throws Exception {
        AccountAwareStorageBackend<Bucket> buckets = accountStore();
        S3Service s3 = new S3Service(buckets, accountStore(), dataRoot, inMemory);
        storeAs(CLOSED, s3);
        Bucket bucket = buckets.getForAccount(CLOSED, BUCKET).orElseThrow();
        AtomicReference<Exception> refusal = new AtomicReference<>();
        Thread writer = Thread.ofPlatform().unstarted(() -> {
            try {
                write.accept(s3);
            } catch (AwsException e) {
                refusal.set(e);
            }
        });

        Lock lifecycleLock = s3.bucketLifecycleLock(BUCKET);
        lifecycleLock.lock();
        try {
            synchronized (bucket) {
                writer.start();
                await().atMost(Duration.ofSeconds(5)).until(() -> writer.getState() == Thread.State.BLOCKED
                        || writer.getState() == Thread.State.WAITING);
                s3.purgeAccount(CLOSED);
            }
        } finally {
            lifecycleLock.unlock();
        }

        assertTrue(writer.join(Duration.ofSeconds(5)));
        AwsException refused = assertInstanceOf(AwsException.class, refusal.get());
        assertEquals("NoSuchBucket", refused.getErrorCode());
        assertFalse(Files.exists(dataRoot.resolve(".accounts").resolve(CLOSED)));
    }

    @ParameterizedTest
    @MethodSource("writes")
    void aPurgedBucketThatASettingsRequestStoresAgainTakesNoWrite(boolean inMemory, Consumer<S3Service> write) {
        AccountAwareStorageBackend<Bucket> buckets = accountStore();
        S3Service s3 = new S3Service(buckets, accountStore(), dataRoot, inMemory);
        storeAs(CLOSED, s3);
        Bucket bucket = buckets.getForAccount(CLOSED, BUCKET).orElseThrow();

        s3.purgeAccount(CLOSED);
        buckets.putForAccount(CLOSED, BUCKET, bucket);

        AwsException refused = assertThrows(AwsException.class, () -> write.accept(s3));
        assertEquals("NoSuchBucket", refused.getErrorCode());
        assertFalse(Files.exists(dataRoot.resolve(".accounts").resolve(CLOSED)));
    }

    @Test
    void aBucketFromBeforeAccountsIsDeletedWithTheDefaultAccount() {
        InMemoryStorage<String, Bucket> records = new InMemoryStorage<>();
        S3Service s3 = new S3Service(new AccountAwareStorageBackend<>(records, null, CLOSED), accountStore(), dataRoot,
                true);
        records.put(BUCKET, new Bucket(BUCKET));

        s3.purgeAccount(CLOSED);

        assertEquals(Set.of(), records.keys());
    }

    static Stream<Arguments> writes() {
        Map<String, Consumer<S3Service>> writes = Map.of(
                "object", s3 -> s3.putObject(BUCKET, "late", PART, "text/plain", Map.of()),
                "annotation", s3 -> s3.putObjectAnnotation(BUCKET, CLOSED, "late", null, PART, null, null),
                "multipart upload", s3 -> s3.initiateMultipartUpload(BUCKET, "late", "text/plain"));
        return writes.entrySet().stream().flatMap(write -> Stream.of(true, false)
                .map(inMemory -> Arguments.of(inMemory, Named.of(write.getKey(), write.getValue()))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void thePurgeWaitsForAWriteUnderWayAndRemovesItsBytes(boolean inMemory) throws Exception {
        AccountAwareStorageBackend<Bucket> buckets = accountStore();
        S3Service s3 = new S3Service(buckets, accountStore(), dataRoot, inMemory);
        storeAs(CLOSED, s3);
        Thread purge = Thread.ofPlatform().unstarted(() -> s3.purgeAccount(CLOSED));

        // A write holds the bucket's monitor from its last check of the bucket until its bytes are stored.
        synchronized (buckets.getForAccount(CLOSED, BUCKET).orElseThrow()) {
            purge.start();
            await().atMost(Duration.ofSeconds(5)).until(() -> purge.getState() == Thread.State.BLOCKED
                    || purge.getState() == Thread.State.TERMINATED);
            assertEquals(Thread.State.BLOCKED, purge.getState(), "the purge must not finish during a write");
            s3.putObject(BUCKET, "late", PART, "text/plain", Map.of());
        }

        assertTrue(purge.join(Duration.ofSeconds(5)));
        assertFalse(Files.exists(dataRoot.resolve(".accounts").resolve(CLOSED)));
        s3.createBucket(BUCKET, "us-east-1");
        if (inMemory) {
            assertNull(s3.getObject(BUCKET, "late").getData());
        }
    }

    /** An object and an annotation that hold the account's id, and a multipart upload with one part. */
    private String storeAs(String account, S3Service s3) {
        caller.setAccountId(account);
        s3.createBucket(BUCKET, "us-east-1");
        s3.putObject(BUCKET, KEY, account.getBytes(UTF_8), "text/plain", Map.of());
        // The annotation index of this service is not split by account, so each account annotates a key of its own.
        s3.putObject(BUCKET, account, PART, "text/plain", Map.of());
        s3.putObjectAnnotation(BUCKET, account, "note", null, account.getBytes(UTF_8), null, null);
        MultipartUpload upload = s3.initiateMultipartUpload(BUCKET, KEY, "text/plain");
        s3.uploadPart(BUCKET, KEY, upload.getUploadId(), 1, PART);
        return upload.getUploadId();
    }

    private static byte[] annotationPayload(S3Service s3, String account) {
        return s3.readObjectAnnotationPayload(s3.getObjectAnnotation(BUCKET, account, "note", null));
    }

    @SuppressWarnings("unchecked")
    private <V> AccountAwareStorageBackend<V> accountStore() {
        Instance<RequestContext> context = mock(Instance.class);
        when(context.get()).thenReturn(caller);
        return new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, "000000000000");
    }
}
