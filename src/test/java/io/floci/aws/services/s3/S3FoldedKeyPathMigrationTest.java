package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.services.s3.S3DiskLayout.BUCKET;
import static io.floci.aws.services.s3.S3DiskLayout.DATA_SUFFIX;
import static io.floci.aws.services.s3.S3DiskLayout.bodyFiles;
import static io.floci.aws.services.s3.S3DiskLayout.bytes;
import static io.floci.aws.services.s3.S3DiskLayout.objectsDirectory;
import static io.floci.aws.services.s3.S3DiskLayout.versionsDirectory;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Bodies that earlier releases kept at a path several keys folded onto move at startup to the path of
 * the key they belong to. Each test writes its objects with the current mapping, then puts the bodies
 * back where the folding mapping kept them, as an upgrade finds them.
 */
class S3FoldedKeyPathMigrationTest {

    private static final Instant EARLIER = Instant.parse("2026-11-01T10:00:00Z");
    private static final Instant LATER = Instant.parse("2026-11-01T10:00:01Z");
    private static final String MULTIPART_ETAG = "\"0123456789abcdef0123456789abcdef-2\"";

    @TempDir
    Path tempDir;

    private final InMemoryStorage<String, S3Object> objects = new InMemoryStorage<>();
    private S3Service s3Service;
    private Path dataRoot;

    @BeforeEach
    void setUp() {
        dataRoot = tempDir.resolve("s3");
        s3Service = new S3Service(new InMemoryStorage<>(), objects, dataRoot, false);
        s3Service.createBucket(BUCKET, "us-east-1");
    }

    @ParameterizedTest
    @CsvSource({"docs/../a.txt, a.txt", "/a.txt, a.txt", "//a.txt, a.txt", "a//b, a/b", "x/./y, x/y",
            "q.s3data/r, q.s3data/r"})
    void aFoldedKeyAloneMovesToItsOwnPath(String key, String foldedPath) throws IOException {
        Path folded = objects(foldedPath);
        fold(onlyNewBodyFile(() -> put(key, "body of " + key)), folded);

        s3Service.migrateFoldedKeyPaths();

        assertBody(key, "body of " + key);
        assertFalse(Files.exists(folded));
    }

    @Test
    void aKeyOfManySlashesMovesToItsOwnPath() throws IOException {
        String key = "/".repeat(1023) + "k";
        fold(onlyNewBodyFile(() -> put(key, "slashed k")), objects("k"));

        s3Service.migrateFoldedKeyPaths();

        assertBody(key, "slashed k");
    }

    @Test
    void theFileTwoKeysSharedGoesToTheKeyWhoseBodyItHolds() throws IOException {
        put("file.txt", "owner body!");
        Path alias = onlyNewBodyFile(() -> put("docs/../file.txt", "alias body!"));
        written("docs/../file.txt", EARLIER);
        written("file.txt", LATER);
        fold(alias, objects("file.txt"));

        s3Service.migrateFoldedKeyPaths();

        assertBody("docs/../file.txt", "alias body!");
        assertMissing("file.txt");
        assertFalse(Files.exists(objects("file.txt")));
    }

    @Test
    void aKeyWrittenAfterItsAliasKeepsTheFileAndTheAliasIsRemoved() throws IOException {
        Path alias = onlyNewBodyFile(() -> put("docs/../file.txt", "alias body!"));
        put("file.txt", "owner body!");
        Files.delete(alias);

        s3Service.migrateFoldedKeyPaths();

        assertBody("file.txt", "owner body!");
        assertMissing("docs/../file.txt");
    }

    @Test
    void theFileGoesToAKeyWhoseSizeItHasEvenWhenAnotherWasWrittenLater() throws IOException {
        put("file.txt", "owner body!");
        Path alias = onlyNewBodyFile(() -> put("/file.txt", "short"));
        written("file.txt", EARLIER);
        written("/file.txt", LATER);
        Files.delete(alias);

        s3Service.migrateFoldedKeyPaths();

        assertBody("file.txt", "owner body!");
        assertMissing("/file.txt");
    }

    @ParameterizedTest
    @CsvSource({"file.txt, /file.txt", "/file.txt, //file.txt"})
    void aBodyBothKeysWroteIsKeptByBoth(String first, String second) throws IOException {
        Path firstBody = onlyNewBodyFile(() -> put(first, "same body"));
        Path secondBody = onlyNewBodyFile(() -> put(second, "same body"));
        fold(firstBody, objects("file.txt"));
        Files.delete(secondBody);

        s3Service.migrateFoldedKeyPaths();

        assertBody(first, "same body");
        assertBody(second, "same body");
    }

    @Test
    void aKeyThatSharedItsFileWithNoOtherKeepsItWhateverItsETag() throws IOException {
        fold(onlyNewBodyFile(() -> put("/a.txt", "body of a")), objects("a.txt"));
        S3Object stored = objects.get(BUCKET + "//a.txt").orElseThrow();
        stored.setETag("\"00000000000000000000000000000000\"");
        objects.put(BUCKET + "//a.txt", stored);

        s3Service.migrateFoldedKeyPaths();

        assertBody("/a.txt", "body of a");
    }

    @Test
    void withoutAnETagToCheckTheFileGoesToTheKeyWrittenLast() throws IOException {
        put("file.txt", "owner body!");
        Path alias = onlyNewBodyFile(() -> put("docs/../file.txt", "alias body!"));
        multipart("file.txt", EARLIER);
        multipart("docs/../file.txt", LATER);
        fold(alias, objects("file.txt"));

        s3Service.migrateFoldedKeyPaths();

        assertBody("docs/../file.txt", "alias body!");
        assertMissing("file.txt");
    }

    @Test
    void aCurrentVersionGetsItsBodyBackFromItsOwnVersionFile() throws IOException {
        s3Service.putBucketVersioning(BUCKET, "Enabled");
        String ownerVersion = put("file.txt", "owner body!").getVersionId();
        AtomicReference<String> aliasVersion = new AtomicReference<>();
        for (Path file : newBodyFiles(() -> aliasVersion.set(put("docs/../file.txt", "alias body!").getVersionId()))) {
            fold(file, file.startsWith(versionsDirectory(dataRoot))
                    ? versionsDirectory(dataRoot).resolve("file.txt").resolve(aliasVersion.get() + DATA_SUFFIX)
                    : objects("file.txt"));
        }

        s3Service.migrateFoldedKeyPaths();

        assertBody("file.txt", "owner body!");
        assertBody("docs/../file.txt", "alias body!");
        assertArrayEquals(bytes("owner body!"), s3Service.getObject(BUCKET, "file.txt", ownerVersion).getData());
        assertArrayEquals(bytes("alias body!"),
                s3Service.getObject(BUCKET, "docs/../file.txt", aliasVersion.get()).getData());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anOlderAliasDoesNotTakeTheBodyOfALaterVersionedWrite(boolean multipartAlias) throws IOException {
        Path alias = onlyNewBodyFile(() -> put("/file.txt", "alias body!"));
        s3Service.putBucketVersioning(BUCKET, "Enabled");
        put("file.txt", "owner body!");
        if (multipartAlias) {
            multipart("/file.txt", LATER);
        } else {
            written("/file.txt", LATER);
        }
        Files.delete(alias);

        s3Service.migrateFoldedKeyPaths();

        assertBody("file.txt", "owner body!");
        assertMissing("/file.txt");
    }

    @Test
    void aCurrentNullVersionGetsItsBodyBackFromItsNullVersionFile() throws IOException {
        put("file.txt", "null body!");
        s3Service.putBucketVersioning(BUCKET, "Enabled");
        String latest = put("file.txt", "v1 body!!!").getVersionId();
        s3Service.deleteObject(BUCKET, "file.txt", latest);
        s3Service.putBucketVersioning(BUCKET, "Suspended");
        fold(onlyNewBodyFile(() -> put("/file.txt", "alias!!!!!")), objects("file.txt"));

        s3Service.migrateFoldedKeyPaths();

        assertBody("file.txt", "null body!");
        assertBody("/file.txt", "alias!!!!!");
    }

    @Test
    void aDirectoryMarkersNullVersionMovesToItsOwnPath() throws IOException {
        put("photos/", "marker");
        s3Service.putBucketVersioning(BUCKET, "Enabled");
        List<Path> archived = newBodyFiles(() -> put("photos/", "marker, versioned")).stream()
                .filter(path -> path.getFileName().toString().equals("null" + DATA_SUFFIX))
                .toList();
        fold(archived.get(0), versionsDirectory(dataRoot).resolve("photos").resolve("null" + DATA_SUFFIX));

        s3Service.migrateFoldedKeyPaths();

        assertArrayEquals(bytes("marker"), s3Service.getObject(BUCKET, "photos/", "null").getData());
        assertBody("photos/", "marker, versioned");
    }

    @Test
    void aFoldedFileNoKeyKeepsIsRemovedOnceEveryKeyHasItsBodyFromItsVersion() throws IOException {
        s3Service.putBucketVersioning(BUCKET, "Enabled");
        AtomicReference<String> version = new AtomicReference<>();
        for (Path file : newBodyFiles(() -> version.set(put("/a.txt", "versioned body").getVersionId()))) {
            fold(file, file.startsWith(versionsDirectory(dataRoot))
                    ? versionsDirectory(dataRoot).resolve("a.txt").resolve(version.get() + DATA_SUFFIX)
                    : objects("a.txt"));
        }

        s3Service.migrateFoldedKeyPaths();

        assertBody("/a.txt", "versioned body");
        assertArrayEquals(bytes("versioned body"), s3Service.getObject(BUCKET, "/a.txt", version.get()).getData());
        assertFalse(Files.exists(objects("a.txt")));
        assertFalse(Files.exists(versionsDirectory(dataRoot).resolve("a.txt")));
    }

    @Test
    void aKeyWhoseBodyIsAlreadyGoneIsLeftAsItIs() throws IOException {
        Files.delete(onlyNewBodyFile(() -> put("/k", "lost body")));

        s3Service.migrateFoldedKeyPaths();

        assertTrue(objects.get(BUCKET + "//k").isPresent());
    }

    @Test
    void aDirectoryAtTheFoldedPathIsNoKeysBody() throws IOException {
        Files.delete(onlyNewBodyFile(() -> put("/k", "lost body")));
        fold(onlyNewBodyFile(() -> put("k.s3data/x", "below")), objects("k.s3data/x"));

        s3Service.migrateFoldedKeyPaths();

        assertBody("k.s3data/x", "below");
        assertTrue(objects.get(BUCKET + "//k").isPresent());
        assertTrue(bodyFiles(objectsDirectory(dataRoot)).stream().noneMatch(path -> path.toString().contains("k.s3data")));
    }

    @Test
    void aLegacyLayoutBodyOfAFoldedKeyIsCopiedInAndMoved() throws IOException {
        Path legacy = dataRoot.resolve(BUCKET).resolve("a.txt" + DATA_SUFFIX);
        fold(onlyNewBodyFile(() -> put("/a.txt", "legacy body")), legacy);

        s3Service.migrateFoldedKeyPaths();

        assertBody("/a.txt", "legacy body");
        assertTrue(Files.exists(legacy), "the legacy file is copied, as a read copies it, never moved");
    }

    @Test
    void aLegacyLayoutFileIsNotGivenToAKeyWhoseBodyItIsNot() throws IOException {
        Path legacy = dataRoot.resolve(BUCKET).resolve("a.txt" + DATA_SUFFIX);
        Files.delete(onlyNewBodyFile(() -> put("/a.txt", "mine!")));
        Files.createDirectories(legacy.getParent());
        Files.write(legacy, bytes("other"));

        s3Service.migrateFoldedKeyPaths();

        assertTrue(objects.get(BUCKET + "//a.txt").isPresent());
        assertTrue(bodyFiles(objectsDirectory(dataRoot)).isEmpty());
        assertArrayEquals(bytes("other"), Files.readAllBytes(legacy));
    }

    @Test
    void aDirectoryAFoldedKeyNeededNoLongerBlocksTheKeyItNames() throws IOException {
        fold(onlyNewBodyFile(() -> put("q.s3data/r", "below")), objects("q.s3data/r"));

        s3Service.migrateFoldedKeyPaths();

        assertFalse(Files.exists(objectsDirectory(dataRoot).resolve("q.s3data")));
        put("q", "file");
        assertBody("q", "file");
        assertBody("q.s3data/r", "below");
    }

    @Test
    void aFoldedPathThatCannotBeSettledLeavesTheOthersToMove() throws IOException {
        Path blocked = onlyNewBodyFile(() -> put("/a", "body of a"));
        fold(blocked, objects("a"));
        Files.createDirectories(blocked.resolve("in-the-way"));
        fold(onlyNewBodyFile(() -> put("/b", "body of b")), objects("b"));

        s3Service.migrateFoldedKeyPaths();

        assertBody("/b", "body of b");
        assertArrayEquals(bytes("body of a"), Files.readAllBytes(objects("a")));
    }

    @Test
    void aSecondStartChangesNothing() throws IOException {
        put("file.txt", "owner body!");
        fold(onlyNewBodyFile(() -> put("docs/../file.txt", "alias body!")), objects("file.txt"));
        s3Service.migrateFoldedKeyPaths();
        put("file.txt", "owner again");
        Map<String, String> files = filesAndBodies();
        Set<String> keys = new HashSet<>(objects.keys());

        s3Service.migrateFoldedKeyPaths();

        assertEquals(files, filesAndBodies());
        assertEquals(keys, new HashSet<>(objects.keys()));
    }

    @Test
    void aBucketWithoutFoldingKeysIsLeftAlone() throws IOException {
        put("logs/2026/a.json", "log");
        put("folder/", "");
        put("..", "dots");
        Map<String, String> files = filesAndBodies();

        s3Service.migrateFoldedKeyPaths();

        assertEquals(files, filesAndBodies());
        assertBody("logs/2026/a.json", "log");
    }

    @Test
    void aKeyWithAnUnmigratedCopyOfItsRecordKeepsItsBody() throws IOException {
        StorageBackend<String, S3Object> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<S3Object> accountObjects =
                new AccountAwareStorageBackend<>(raw, context(), "000000000000");
        S3Service service = new S3Service(new InMemoryStorage<>(), accountObjects, dataRoot, false);
        service.createBucket(BUCKET, "us-east-1");
        Set<Path> before = new HashSet<>(bodyFiles(dataRoot));
        S3DiskLayout.put(service, "/a.txt", "body of a");
        Path body = bodyFiles(dataRoot).stream().filter(path -> !before.contains(path)).findFirst().orElseThrow();
        S3Object stored = accountObjects.get(BUCKET + "//a.txt").orElseThrow();
        stored.setETag(MULTIPART_ETAG);
        accountObjects.put(BUCKET + "//a.txt", stored);
        raw.put(BUCKET + "//a.txt", new S3Object(stored));
        fold(body, objects("a.txt"));

        service.migrateFoldedKeyPaths();

        S3DiskLayout.assertBody(service, "/a.txt", "body of a");
    }

    private S3Object put(String key, String body) {
        return S3DiskLayout.put(s3Service, key, body);
    }

    private void assertBody(String key, String body) {
        S3DiskLayout.assertBody(s3Service, key, body);
    }

    private void assertMissing(String key) {
        AwsException missing = assertThrows(AwsException.class, () -> s3Service.getObject(BUCKET, key));
        assertEquals("NoSuchKey", missing.getErrorCode(), key);
    }

    private Path objects(String foldedPath) {
        return objectsDirectory(dataRoot).resolve(foldedPath + DATA_SUFFIX);
    }

    /** The body files {@code write} adds. */
    private List<Path> newBodyFiles(Runnable write) throws IOException {
        Set<Path> before = new HashSet<>(bodyFiles(dataRoot));
        write.run();
        return bodyFiles(dataRoot).stream().filter(path -> !before.contains(path)).toList();
    }

    /** The one body file {@code write} adds. */
    private Path onlyNewBodyFile(Runnable write) throws IOException {
        List<Path> added = newBodyFiles(write);
        assertEquals(1, added.size(), added.toString());
        return added.get(0);
    }

    /** Puts a body back at the path an earlier release kept it at. */
    private static void fold(Path body, Path folded) throws IOException {
        Files.createDirectories(folded.getParent());
        Files.move(body, folded, StandardCopyOption.REPLACE_EXISTING);
    }

    private void written(String key, Instant when) {
        S3Object stored = objects.get(BUCKET + "/" + key).orElseThrow();
        stored.setLastModified(when);
        objects.put(BUCKET + "/" + key, stored);
    }

    /** Gives {@code key} an ETag of the multipart form, which its body cannot be checked against. */
    private void multipart(String key, Instant when) {
        S3Object stored = objects.get(BUCKET + "/" + key).orElseThrow();
        stored.setETag(MULTIPART_ETAG);
        stored.setLastModified(when);
        objects.put(BUCKET + "/" + key, stored);
    }

    private Map<String, String> filesAndBodies() throws IOException {
        Map<String, String> files = new TreeMap<>();
        for (Path file : bodyFiles(dataRoot)) {
            files.put(dataRoot.relativize(file).toString(), Files.readString(file));
        }
        return files;
    }

    @SuppressWarnings("unchecked")
    private static Instance<RequestContext> context() {
        RequestContext requestContext = mock(RequestContext.class);
        when(requestContext.getAccountId()).thenReturn("000000000000");
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(requestContext);
        return instance;
    }
}
