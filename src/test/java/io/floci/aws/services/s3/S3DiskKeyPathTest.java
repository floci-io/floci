package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.s3.S3DiskLayout.BUCKET;
import static io.floci.aws.services.s3.S3DiskLayout.DATA_SUFFIX;
import static io.floci.aws.services.s3.S3DiskLayout.bodyFiles;
import static io.floci.aws.services.s3.S3DiskLayout.bytes;
import static io.floci.aws.services.s3.S3DiskLayout.objectsDirectory;
import static io.floci.aws.services.s3.S3DiskLayout.versionsDirectory;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Keys a filesystem path would fold onto one another, in disk-storage mode: a leading or repeated
 * slash, a "." or ".." segment, and a directory segment ending in the data suffix. S3 keeps such
 * keys apart, so each one gets a body file of its own, while every other key keeps the path it had.
 */
class S3DiskKeyPathTest {

    @TempDir
    Path tempDir;

    private S3Service s3Service;
    private Path dataRoot;

    @BeforeEach
    void setUp() {
        dataRoot = tempDir.resolve("s3");
        s3Service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), dataRoot, false);
        s3Service.createBucket(BUCKET, "us-east-1");
    }

    @ParameterizedTest
    @CsvSource({"file.txt, docs/../file.txt", "file.txt, x/y/../../file.txt", "a/b, a/./b", "a/b, a//b",
            "k, /k", "/k, //k", "a/, a//", "a/, a/./", "x/.., x/y/../..", "x, ./x"})
    void keysThatNormalizeToOnePathKeepSeparateBodies(String first, String second) {
        put(first, "body of " + first);
        put(second, "body of " + second);

        assertBody(first, "body of " + first);
        assertBody(second, "body of " + second);

        s3Service.deleteObject(BUCKET, second);

        assertBody(first, "body of " + first);
    }

    @Test
    void everyFoldingKeyHasAFileOfItsOwn() throws IOException {
        List<String> keys = List.of("file.txt", "docs/../file.txt", "/file.txt", "//file.txt", "./file.txt",
                "a/b", "a//b", "a/./b", "a/x/../b");
        for (String key : keys) {
            put(key, "body of " + key);
        }

        assertEquals(keys.size(), bodyFiles(objectsDirectory(dataRoot)).size());
    }

    @ParameterizedTest
    @ValueSource(ints = {300, 1023})
    void aKeyOfManySlashesIsStoredUnderOneShortName(int slashes) throws IOException {
        String key = "/".repeat(slashes) + "k";
        put("k", "plain k");
        put(key, "slashed k");

        assertBody(key, "slashed k");
        assertBody("k", "plain k");
        for (Path body : bodyFiles(objectsDirectory(dataRoot))) {
            assertTrue(objectsDirectory(dataRoot).relativize(body).toString().length() < 80, body.toString());
        }
    }

    @Test
    void aVersionedKeyOfManyDotSegmentsIsStoredAndRead() {
        String key = "a" + "/.".repeat(500) + "/b";
        s3Service.putBucketVersioning(BUCKET, "Enabled");
        String first = put(key, "first").getVersionId();
        put(key, "second");

        assertBody(key, "second");
        assertArrayEquals(bytes("first"), s3Service.getObject(BUCKET, key, first).getData());
    }

    @ParameterizedTest
    @ValueSource(strings = {"photos/", "photos/."})
    void aVersionedDirectoryMarkerKeepsItsOwnNullVersion(String marker) {
        put("photos", "plain");
        put(marker, "marker");
        s3Service.putBucketVersioning(BUCKET, "Enabled");
        put("photos", "plain, versioned");
        put(marker, "marker, versioned");

        assertArrayEquals(bytes("plain"), s3Service.getObject(BUCKET, "photos", "null").getData());
        assertArrayEquals(bytes("marker"), s3Service.getObject(BUCKET, marker, "null").getData());
        assertBody("photos", "plain, versioned");
        assertBody(marker, "marker, versioned");
    }

    @Test
    void aKeyWhoseSegmentEndsInTheDataSuffixDoesNotBlockAnother() {
        put("a", "file");
        put("a.s3data/x", "below");
        put("b.s3data/x", "below");
        put("b", "file");

        assertBody("a", "file");
        assertBody("a.s3data/x", "below");
        assertBody("b.s3data/x", "below");
        assertBody("b", "file");
    }

    @Test
    void aVersionedKeyNamedLikeAnotherKeysVersionFileDoesNotBlockIt() {
        s3Service.putBucketVersioning(BUCKET, "Enabled");
        String versionId = put("k", "version of k").getVersionId();

        put("k/" + versionId + DATA_SUFFIX, "a key of its own");

        assertArrayEquals(bytes("version of k"), s3Service.getObject(BUCKET, "k", versionId).getData());
        assertBody("k/" + versionId + DATA_SUFFIX, "a key of its own");
    }

    @ParameterizedTest
    @ValueSource(strings = {"../outside.txt", "dir/../../x", "/../x", "a/../../b/c"})
    void keysThatClimbAboveTheBucketAreStillRefused(String key) {
        AwsException refused = assertThrows(AwsException.class,
                () -> s3Service.putObject(BUCKET, key, bytes("data"), "text/plain", Map.of()));
        assertEquals("InvalidKey", refused.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"..", "x/..", "a/b/../.."})
    void aLastSegmentOfDotDotIsAnOrdinaryFileName(String key) {
        put(key, "body of " + key);

        assertBody(key, "body of " + key);
    }

    @Test
    void anOrdinaryKeyKeepsThePathItHad() {
        put("logs/2026/a.json", "log");
        put("folder/", "");

        assertTrue(Files.exists(objectsDirectory(dataRoot).resolve("logs/2026/a.json" + DATA_SUFFIX)));
        assertTrue(Files.exists(objectsDirectory(dataRoot).resolve("folder/" + DATA_SUFFIX)));
    }

    @Test
    void anOrdinaryVersionedKeyKeepsThePathItHad() {
        s3Service.putBucketVersioning(BUCKET, "Enabled");
        String versionId = put("logs/a.json", "log").getVersionId();

        assertTrue(Files.exists(versionsDirectory(dataRoot).resolve("logs/a.json").resolve(versionId + DATA_SUFFIX)));
    }

    @ParameterizedTest
    @CsvSource({"/file.txt, file.txt", "a/./file.txt, a/file.txt", "q.s3data/r, q.s3data/r"})
    void aLegacyFileIsNotReadForAFoldingKey(String key, String legacyPath) throws IOException {
        Path legacy = dataRoot.resolve(BUCKET).resolve(legacyPath + DATA_SUFFIX);
        Files.createDirectories(legacy.getParent());
        Files.write(legacy, bytes("body of another key"));
        put(key, "body of another key");
        for (Path body : bodyFiles(objectsDirectory(dataRoot))) {
            Files.delete(body);
        }

        assertThrows(RuntimeException.class, () -> s3Service.getObject(BUCKET, key).getData());
        assertTrue(bodyFiles(objectsDirectory(dataRoot)).isEmpty(), "the legacy file may be another key's");
    }

    @ParameterizedTest
    @ValueSource(strings = {"a/../b.s3data", "a/./b.s3data", "a//b.s3data", "../b.s3data", "k/x/../../../v.s3data"})
    void aBodyPathThatIsNotNormalIsRefused(String relative) {
        AwsException refused = assertThrows(AwsException.class, () -> S3Service.pathWithin(tempDir, relative));
        assertEquals("InvalidKey", refused.getErrorCode());
    }

    private S3Object put(String key, String body) {
        return S3DiskLayout.put(s3Service, key, body);
    }

    private void assertBody(String key, String body) {
        S3DiskLayout.assertBody(s3Service, key, body);
    }
}
