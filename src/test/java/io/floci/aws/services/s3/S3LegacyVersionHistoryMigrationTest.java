package io.floci.aws.services.s3;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Version history persisted before it had a namespace of its own, at {@code <bucket>/<key>#v#<versionId>} beside the
 * objects, moves at startup to where the service reads versions now, in the account that owns it.
 */
class S3LegacyVersionHistoryMigrationTest {

    private static final String DEFAULT_ACCT = "000000000000";
    private static final String ACCOUNT_A = "000000000001";

    private final AtomicReference<String> caller = new AtomicReference<>(DEFAULT_ACCT);
    private final StorageBackend<String, S3Object> raw = new InMemoryStorage<>();
    private final AccountAwareStorageBackend<S3Object> objects =
            new AccountAwareStorageBackend<>(raw, context(), DEFAULT_ACCT);

    @TempDir
    Path tempDir;

    @Test
    void eachAccountsLegacyVersionsMoveAndAnObjectNamedLikeAVersionStays() {
        S3Service service = accountAwareService();
        caller.set(ACCOUNT_A);
        service.createBucket("history-bucket", "us-east-1");
        service.putBucketVersioning("history-bucket", "Enabled");
        String first = service.putObject("history-bucket", "doc.txt", body("first"), "text/plain", null)
                .getVersionId();
        String second = service.putObject("history-bucket", "doc.txt", body("second"), "text/plain", null)
                .getVersionId();
        service.createBucket("plain-bucket", "us-east-1");
        service.putObject("plain-bucket", "notes#v#1.txt", body("notes"), "text/plain", null);
        for (String versionId : List.of(first, second)) {
            moveToLegacyLayout(ACCOUNT_A + "/", "history-bucket", "doc.txt", versionId);
        }
        caller.set(DEFAULT_ACCT);
        service.createBucket("legacy-bucket", "us-east-1");
        service.putBucketVersioning("legacy-bucket", "Enabled");
        raw.put("legacy-bucket/old.txt", version("legacy-bucket", "old.txt", "gen0", true));
        raw.put("legacy-bucket/old.txt#v#gen0", version("legacy-bucket", "old.txt", "gen0", true));

        service.migrateLegacyVersionHistory();

        assertEquals(List.of(), legacyLayoutKeys());
        assertTrue(raw.get(ACCOUNT_A + "/plain-bucket/notes#v#1.txt").isPresent());
        assertTrue(raw.get(DEFAULT_ACCT + "/" + S3Service.versionedKey("legacy-bucket", "old.txt", "gen0"))
                .isPresent(), "an entry from before accounts is the default account's");
        assertEquals("gen0", service.headObject("legacy-bucket", "old.txt", "gen0").getVersionId());
        caller.set(ACCOUNT_A);
        assertEquals(List.of("doc.txt/" + second, "doc.txt/" + first),
                service.listObjectVersions("history-bucket", null, 1000, null).versions().stream()
                        .map(v -> v.getKey() + "/" + v.getVersionId()).toList());
        assertEquals(first, service.headObject("history-bucket", "doc.txt", first).getVersionId());
        assertEquals(List.of("notes#v#1.txt"),
                service.listObjectsWithPrefixes("plain-bucket", null, null, 1000).objects().stream()
                        .map(S3Object::getKey).toList());
    }

    /**
     * The state the old layout left after an object named {@code k#v#<marker>} overwrote the history entry of k's
     * delete marker and archived the marker under a key no delete reached: the marker comes back as k's version.
     */
    @Test
    void aVersionDisplacedByAnObjectNamedLikeItBecomesDeletableAgain() {
        S3Service service = accountAwareService();
        service.createBucket("collide-bucket", "us-east-1");
        service.putBucketVersioning("collide-bucket", "Enabled");
        service.putBucketVersioning("collide-bucket", "Suspended");
        S3Object original = version("collide-bucket", "k", "v1", false);
        original.setLastModified(Instant.parse("2026-01-01T00:00:00Z"));
        S3Object marker = version("collide-bucket", "k", "M", true);
        marker.setDeleteMarker(true);
        marker.setLastModified(Instant.parse("2026-01-02T00:00:00Z"));
        raw.put(DEFAULT_ACCT + "/collide-bucket/k", marker);
        raw.put(DEFAULT_ACCT + "/collide-bucket/k#v#v1", original);
        raw.put(DEFAULT_ACCT + "/collide-bucket/k#v#M", version("collide-bucket", "k#v#M", null, true));
        raw.put(DEFAULT_ACCT + "/collide-bucket/k#v#M#v#M", new S3Object(marker));

        service.migrateLegacyVersionHistory();

        List<S3Object> versions = service.listObjectVersions("collide-bucket", null, 1000, null).versions();
        assertEquals(List.of("k/M", "k/v1", "k#v#M/null"),
                versions.stream().map(v -> v.getKey() + "/" + v.getVersionId()).toList());
        for (S3Object listed : versions) {
            service.deleteObject("collide-bucket", listed.getKey(),
                    listed.getVersionId() == null ? "null" : listed.getVersionId());
        }
        assertTrue(service.listObjectVersions("collide-bucket", null, 1000, null).versions().isEmpty());
        service.deleteBucket("collide-bucket");
    }

    /**
     * A version's new store key may already hold an object an older release stored under a key in the version
     * namespace: the version then stays where it is rather than replace that object or be dropped. A copy the move
     * already wrote before a restart is the version, so its old entry goes.
     */
    @Test
    void aLegacyVersionWhoseNewKeyHoldsAnotherEntryStaysAndOneAlreadyCopiedGoes() {
        S3Service service = accountAwareService();
        service.createBucket("taken-bucket", "us-east-1");
        service.putBucketVersioning("taken-bucket", "Enabled");
        String taken = DEFAULT_ACCT + "/" + S3Service.versionedKey("taken-bucket", "k", "M");
        raw.put(DEFAULT_ACCT + "/taken-bucket/k#v#M", version("taken-bucket", "k", "M", false));
        raw.put(taken, version("taken-bucket", "\0version/k#v#M", null, true));
        String copied = DEFAULT_ACCT + "/" + S3Service.versionedKey("taken-bucket", "j", "N");
        raw.put(DEFAULT_ACCT + "/taken-bucket/j#v#N", version("taken-bucket", "j", "N", false));
        raw.put(copied, version("taken-bucket", "j", "N", false));

        service.migrateLegacyVersionHistory();

        assertEquals("k", raw.get(DEFAULT_ACCT + "/taken-bucket/k#v#M").orElseThrow().getKey());
        assertEquals("\0version/k#v#M", raw.get(taken).orElseThrow().getKey());
        assertFalse(raw.get(DEFAULT_ACCT + "/taken-bucket/j#v#N").isPresent());
        assertEquals("N", raw.get(copied).orElseThrow().getVersionId());
    }

    @Test
    void aStoreWithoutAccountsMovesItsLegacyVersionsToo() {
        StorageBackend<String, S3Object> plain = new InMemoryStorage<>();
        S3Service service = new S3Service(new InMemoryStorage<>(), plain, tempDir, true);
        service.createBucket("history-bucket", "us-east-1");
        service.putBucketVersioning("history-bucket", "Enabled");
        String versionId = service.putObject("history-bucket", "doc.txt", body("body"), "text/plain", null)
                .getVersionId();
        String current = S3Service.versionedKey("history-bucket", "doc.txt", versionId);
        String legacy = "history-bucket/doc.txt#v#" + versionId;
        plain.put(legacy, plain.get(current).orElseThrow());
        plain.delete(current);

        service.migrateLegacyVersionHistory();

        assertFalse(plain.get(legacy).isPresent());
        assertTrue(plain.get(current).isPresent());
    }

    private S3Service accountAwareService() {
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context(), DEFAULT_ACCT);
        return new S3Service(buckets, objects, tempDir, true, false);
    }

    private void moveToLegacyLayout(String accountPrefix, String bucketName, String key, String versionId) {
        String current = accountPrefix + S3Service.versionedKey(bucketName, key, versionId);
        raw.put(accountPrefix + bucketName + "/" + key + "#v#" + versionId, raw.get(current).orElseThrow());
        raw.delete(current);
    }

    // Store keys still in the old layout: a version id after "#v#" beside the objects, outside the version namespace.
    private List<String> legacyLayoutKeys() {
        return raw.keys().stream()
                .filter(key -> key.contains("#v#") && !key.contains("\0version/"))
                .filter(key -> !key.endsWith("/plain-bucket/notes#v#1.txt"))
                .sorted()
                .toList();
    }

    private static S3Object version(String bucketName, String key, String versionId, boolean latest) {
        S3Object object = new S3Object(bucketName, key, body(key), "text/plain");
        object.setVersionId(versionId);
        object.setLatest(latest);
        return object;
    }

    private static byte[] body(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private Instance<RequestContext> context() {
        RequestContext requestContext = mock(RequestContext.class);
        when(requestContext.getAccountId()).thenAnswer(call -> caller.get());
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(requestContext);
        return instance;
    }
}
