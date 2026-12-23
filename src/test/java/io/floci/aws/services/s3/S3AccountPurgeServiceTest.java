package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.model.MultipartUpload;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Two accounts each have a bucket of the same name; purging one removes its bytes and uploads only. */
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

        caller.setAccountId(CLOSED);
        AwsException noAnnotation = assertThrows(AwsException.class, () -> annotationPayload(s3, CLOSED));
        assertEquals("NoSuchAnnotation", noAnnotation.getErrorCode());
        AwsException noUpload = assertThrows(AwsException.class,
                () -> s3.uploadPart(BUCKET, KEY, closedUpload, 2, PART));
        assertEquals("NoSuchUpload", noUpload.getErrorCode());
        if (inMemory) {
            assertNull(s3.getObject(BUCKET, KEY).getData());
        } else {
            assertFalse(Files.exists(dataRoot.resolve(".accounts").resolve(CLOSED)));
            assertFalse(Files.exists(dataRoot.resolve(".multipart").resolve(closedUpload)));
        }

        caller.setAccountId(OPEN);
        assertArrayEquals(OPEN.getBytes(UTF_8), s3.getObject(BUCKET, KEY).getData());
        assertArrayEquals(OPEN.getBytes(UTF_8), annotationPayload(s3, OPEN));
        s3.uploadPart(BUCKET, KEY, openUpload, 2, PART);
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
