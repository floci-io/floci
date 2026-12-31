package io.floci.aws.services.lambda.zip;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CodeStoreTest {

    private static final String ACCOUNT_A = "111111111111";
    private static final String ACCOUNT_B = "222222222222";
    private static final String REGION = "us-east-1";

    @Test
    void sameFunctionNameInTwoAccountsResolvesToDistinctDirectories(@TempDir Path baseDir) {
        CodeStore store = new CodeStore(baseDir);

        Path a = store.getCodePath(ACCOUNT_A, REGION, "shared-name");
        Path b = store.getCodePath(ACCOUNT_B, REGION, "shared-name");

        assertNotEquals(a, b, "two accounts must not share one on-disk extraction directory");
        assertTrue(a.startsWith(baseDir.resolve(ACCOUNT_A)));
        assertTrue(b.startsWith(baseDir.resolve(ACCOUNT_B)));
    }

    @Test
    void newRegionLayoutCannotNestInsideAlegacyRegionNamedFunction(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir);
        Path legacyFunction = baseDir.resolve(ACCOUNT_A).resolve(REGION);
        Path newFunction = store.getCodePath(ACCOUNT_A, REGION, REGION);

        writeHandler(legacyFunction, "legacy");
        writeHandler(newFunction, "new");

        assertFalse(newFunction.normalize().startsWith(legacyFunction.normalize()),
                "new extraction paths must not be children of a legacy region-named function");
        assertEquals("legacy", Files.readString(legacyFunction.resolve("index.js")));
        assertEquals("new", Files.readString(newFunction.resolve("index.js")));
    }

    @Test
    void deleteRemovesOnlyTheOwningAccountsCode(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir);
        writeHandler(store.getCodePath(ACCOUNT_A, REGION, "shared-name"), "a");
        writeHandler(store.getCodePath(ACCOUNT_B, REGION, "shared-name"), "b");

        store.delete(ACCOUNT_B, REGION, "shared-name");

        assertTrue(store.exists(ACCOUNT_A, REGION, "shared-name"), "deleting B's code must not touch A's");
        assertFalse(store.exists(ACCOUNT_B, REGION, "shared-name"));
        assertEquals("a", Files.readString(store.getCodePath(ACCOUNT_A, REGION, "shared-name").resolve("index.js")));
    }

    // Catches: a run in memory that writes over or deletes the code of the functions another run kept.
    @Test
    void aRunInMemoryLeavesTheCodeAnotherRunKept(@TempDir Path baseDir) throws IOException {
        Path kept = new CodeStore(baseDir).getCodePath(ACCOUNT_A, REGION, "shared-name");
        writeHandler(kept, "kept");
        CodeStore memory = new CodeStore(baseDir, true);
        Path code = memory.getCodePath(ACCOUNT_A, REGION, "shared-name");

        writeHandler(code, "memory");
        assertTrue(memory.exists(ACCOUNT_A, REGION, "shared-name"));
        memory.delete(ACCOUNT_A, REGION, "shared-name");
        memory.deleteLegacy(ACCOUNT_A);

        assertFalse(Files.exists(code));
        assertEquals("kept", Files.readString(kept.resolve("index.js")));
    }

    // A run in memory can start from the kept records, whose functions have their code where it was.
    @Test
    void aRunInMemoryPublishesTheCodeAnotherRunKept(@TempDir Path baseDir) throws IOException {
        Path kept = new CodeStore(baseDir).getCodePath(ACCOUNT_A, REGION, "seeded");
        writeHandler(kept, "kept");

        Path version = new CodeStore(baseDir, true).copyForVersion(ACCOUNT_A, REGION, "seeded", "1", kept);

        assertTrue(version.startsWith(baseDir.resolve("@memory")));
        assertEquals("kept", Files.readString(version.resolve("index.js")));
    }

    @Test
    void accountSegmentIsSanitizedLikeTheFunctionName(@TempDir Path baseDir) {
        CodeStore store = new CodeStore(baseDir);

        Path traversal = store.getCodePath("../../etc", REGION, "fn");

        assertTrue(traversal.normalize().startsWith(baseDir.normalize()),
                "a hostile account segment must not escape the base directory");
    }

    @Test
    void bareDotDotAccountSegmentCannotEscapeTheBaseDirectory(@TempDir Path baseDir) {
        // "../../etc" contains "/", which sanitizeName replaces with "_", neutralizing it as a
        // single segment. A segment that is EXACTLY ".." consists entirely of otherwise-allowed
        // characters (dots), so it survives that replacement untouched and still resolves to the
        // parent directory once handed to Path.resolve.
        CodeStore store = new CodeStore(baseDir);

        Path traversal = store.getCodePath("..", REGION, "fn");

        assertTrue(traversal.normalize().startsWith(baseDir.normalize()),
                "a bare '..' account segment must not escape the base directory");
    }

    @Test
    void bareDotFunctionSegmentCannotResolveToTheAccountDirectoryItself(@TempDir Path baseDir) {
        CodeStore store = new CodeStore(baseDir);

        Path traversal = store.getCodePath(ACCOUNT_A, REGION, ".");

        assertTrue(traversal.normalize().startsWith(baseDir.normalize()));
        assertNotEquals(baseDir.resolve(ACCOUNT_A).normalize(), traversal.normalize(),
                "a bare '.' function segment must not collapse to the account directory itself");
    }

    @Test
    void deleteDoesNotTouchAPreAccountScopedLegacyDirectory(@TempDir Path baseDir) throws IOException {
        // The pre-account-scoped layout gave every account's same-named function the exact same
        // directory, so CodeStore itself cannot safely know whether another account's function
        // still depends on it. That decision belongs to the caller (LambdaService, which can
        // check every account's persisted functions) via the separate deleteLegacy() below -
        // delete() must only ever touch its own account-scoped path.
        CodeStore store = new CodeStore(baseDir);
        Path legacyPath = baseDir.resolve("legacy-fn");
        writeHandler(legacyPath, "legacy");
        writeHandler(store.getCodePath(ACCOUNT_A, REGION, "legacy-fn"), "current");

        store.delete(ACCOUNT_A, REGION, "legacy-fn");

        assertTrue(Files.exists(legacyPath), "delete() must not unilaterally remove the legacy directory");
        assertFalse(store.exists(ACCOUNT_A, REGION, "legacy-fn"));
    }

    @Test
    void deleteLegacyRemovesThePreAccountScopedDirectory(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir);
        Path legacyPath = store.getLegacyCodePath("legacy-fn");
        writeHandler(legacyPath, "legacy");

        store.deleteLegacy("legacy-fn");

        assertFalse(Files.exists(legacyPath));
    }

    @Test
    void aVersionDirectoryCannotCollideWithAnotherFunctionsOwnDirectory(@TempDir Path baseDir)
            throws IOException {
        // A dot is an accepted character in a function name: LambdaArnUtils validates against
        // [a-zA-Z0-9-_.]+, which is wider than the live service (issue #3238), so "foo.v1" is a
        // function a user can genuinely create. A "<name>.v<n>" sibling naming scheme handed it the
        // exact directory version 1 of "foo" would claim, so deleting either function silently
        // corrupted the other. The suffix used instead is outside the character set sanitizeName
        // can emit, which makes the two namespaces disjoint by construction rather than by a prefix
        // match that has to guess where the name ends.
        CodeStore store = new CodeStore(baseDir);
        writeHandler(store.getVersionCodePath(ACCOUNT_A, REGION, "foo", "1"), "foo-v1");
        writeHandler(store.getCodePath(ACCOUNT_A, REGION, "foo.v1"), "other-function");
        writeHandler(store.getVersionCodePath(ACCOUNT_A, REGION, "foo.v1", "1"), "other-function-v1");

        store.delete(ACCOUNT_A, REGION, "foo");

        assertTrue(store.exists(ACCOUNT_A, REGION, "foo.v1"),
                "deleting foo must not remove a function literally named foo.v1");
        assertEquals("other-function",
                Files.readString(store.getCodePath(ACCOUNT_A, REGION, "foo.v1").resolve("index.js")));
        assertEquals("other-function-v1",
                Files.readString(store.getVersionCodePath(ACCOUNT_A, REGION, "foo.v1", "1").resolve("index.js")),
                "another function's published version code must survive too");
        assertFalse(Files.exists(store.getVersionCodePath(ACCOUNT_A, REGION, "foo", "1")),
                "foo's own version code must still be reclaimed");
    }

    @Test
    void deleteVersionRemovesOneVersionAndLeavesTheRestInPlace(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir);
        writeHandler(store.getCodePath(ACCOUNT_A, REGION, "fn"), "latest");
        writeHandler(store.getVersionCodePath(ACCOUNT_A, REGION, "fn", "1"), "one");
        writeHandler(store.getVersionCodePath(ACCOUNT_A, REGION, "fn", "2"), "two");

        store.deleteVersion(ACCOUNT_A, REGION, "fn", "1");

        assertFalse(Files.exists(store.getVersionCodePath(ACCOUNT_A, REGION, "fn", "1")));
        assertEquals("two",
                Files.readString(store.getVersionCodePath(ACCOUNT_A, REGION, "fn", "2").resolve("index.js")));
        assertTrue(store.exists(ACCOUNT_A, REGION, "fn"), "$LATEST's code must be untouched");
    }

    @Test
    void versionCodeLivesOutsideTheDirectoryExtractionReplaces(@TempDir Path baseDir) {
        CodeStore store = new CodeStore(baseDir);

        Path latest = store.getCodePath(ACCOUNT_A, REGION, "fn");
        Path version = store.getVersionCodePath(ACCOUNT_A, REGION, "fn", "1");

        assertFalse(version.normalize().startsWith(latest.normalize()),
                "extraction replaces $LATEST's directory wholesale, taking any nested version with it");
        assertTrue(version.normalize().startsWith(baseDir.normalize()));
    }

    @Test
    void versionFilesRemainIndependentAfterInPlaceHostEdits(@TempDir Path baseDir)
            throws IOException {
        CodeStore store = new CodeStore(baseDir);
        Path latest = store.getCodePath(ACCOUNT_A, REGION, "fn");
        writeHandler(latest.resolve("lib"), "handler");
        Files.createSymbolicLink(latest.resolve("index.js"), Path.of("lib/index.js"));

        Path version = store.copyForVersion(ACCOUNT_A, REGION, "fn", "1", latest);

        assertFalse(Files.isSameFile(latest.resolve("lib/index.js"), version.resolve("lib/index.js")));
        Files.writeString(latest.resolve("lib/index.js"), "changed in place");
        assertEquals("handler", Files.readString(version.resolve("lib/index.js")));
        assertFalse(Files.isSymbolicLink(version.resolve("index.js")));
        assertFalse(Files.isSameFile(latest.resolve("index.js"), version.resolve("index.js")));
        assertEquals("handler", Files.readString(version.resolve("index.js")));
    }

    @ParameterizedTest
    @CsvSource({"true, false", "false, true", "true, true"})
    void versionCopiesWorkAcrossFilesystemProviders(boolean zipSource, boolean zipTarget, @TempDir Path baseDir)
            throws IOException {
        try (FileSystem zip = FileSystems.newFileSystem(baseDir.resolve("code.zip"), Map.of("create", "true"))) {
            CodeStore store = new CodeStore(zipTarget ? zip.getPath("/code") : baseDir.resolve("code"));
            Path source = zipSource ? zip.getPath("/source") : baseDir.resolve("source");
            writeHandler(source.resolve("lib"), "original");

            Path version = store.copyForVersion(ACCOUNT_A, REGION, "fn", "1", source);
            writeHandler(source.resolve("lib"), "changed");

            assertEquals("original", Files.readString(version.resolve("lib/index.js")));
            store.deleteVersion(ACCOUNT_A, REGION, "fn", "1");
            assertEquals("changed", Files.readString(source.resolve("lib/index.js")));
        }
    }

    private void writeHandler(Path codePath, String content) throws IOException {
        Files.createDirectories(codePath);
        Files.writeString(codePath.resolve("index.js"), content);
    }
}
