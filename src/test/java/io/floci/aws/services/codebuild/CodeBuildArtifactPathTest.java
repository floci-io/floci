package io.floci.aws.services.codebuild;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import io.floci.aws.services.codebuild.BuildspecParser.ParsedArtifacts;
import io.floci.aws.services.codebuild.CodeBuildRunner.InvalidArtifactPathException;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codebuild.model.BuildPhase;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.codebuild.model.ProjectArtifacts;
import io.floci.aws.services.s3.S3Service;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.invocation.Invocation;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A buildspec's artifact paths name files of the build's source directory, which Floci copies out of the build
 * container into a workspace of its own: none of them may reach any other file of Floci's file system.
 */
class CodeBuildArtifactPathTest {

    private static final String CONTAINER_ID = "container-1";
    private static final String CONTAINER_SRC_DIR = "/codebuild/output/src/src";
    private static final byte[] CANARY = "floci-side-secret".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path tmp;

    private Path workspace;
    private Path outside;
    private Path canary;
    private DockerClient dockerClient;
    private S3Service s3Service;
    private CodeBuildRunner runner;
    private Build build;

    @BeforeEach
    void setUp() throws IOException {
        workspace = Files.createDirectory(tmp.resolve("workspace"));
        outside = Files.createDirectory(tmp.resolve("outside"));
        canary = Files.write(outside.resolve("canary.txt"), CANARY);
        Files.writeString(workspace.resolve("out.txt"), "out");
        Files.createDirectories(workspace.resolve("dist/sub"));
        Files.writeString(workspace.resolve("dist/app.js"), "app");
        Files.writeString(workspace.resolve("dist/sub/lib.js"), "lib");
        dockerClient = mock(DockerClient.class);
        s3Service = mock(S3Service.class);
        runner = new CodeBuildRunner(dockerClient, null, null, null, null, s3Service, null, null, null, null, null,
                null, null, null);
        build = new Build();
        build.setId("p:1");
        build.setBuildNumber(1L);
        build.setPhases(new ArrayList<>());
    }

    @Test
    void aBaseDirectoryThatClimbsOutOfTheWorkspaceIsRefused() {
        InvalidArtifactPathException e = assertThrows(InvalidArtifactPathException.class, () -> upload("NONE", """
                base-directory: ../outside
                files:
                  - '**/*'
                """));

        assertEquals("Artifact path ../outside is outside the build's source directory", e.getMessage());
        verifyNoInteractions(s3Service);
    }

    @Test
    void anAbsoluteBaseDirectoryIsRefused() {
        InvalidArtifactPathException e = assertThrows(InvalidArtifactPathException.class, () -> upload("NONE", """
                base-directory: '%s'
                files:
                  - canary.txt
                """.formatted(outside)));

        assertEquals("Artifact path " + outside + " is outside the build's source directory", e.getMessage());
        verifyNoInteractions(s3Service);
    }

    @Test
    void anAbsoluteFilesEntryIsRefused() {
        InvalidArtifactPathException e = assertThrows(InvalidArtifactPathException.class, () -> upload("NONE", """
                files:
                  - '%s'
                """.formatted(canary)));

        assertEquals("Artifact path " + canary + " is outside the build's source directory", e.getMessage());
        verifyNoInteractions(s3Service);
    }

    @Test
    void anAbsoluteFilesEntryIsRefusedEvenWhenItNamesAFileOfTheWorkspace() {
        assertThrows(InvalidArtifactPathException.class, () -> upload("NONE", """
                files:
                  - '%s'
                """.formatted(workspace.resolve("out.txt"))));

        verifyNoInteractions(s3Service);
    }

    @Test
    void aFilesEntryThatClimbsOutIsRefused() {
        InvalidArtifactPathException e = assertThrows(InvalidArtifactPathException.class, () -> upload("NONE", """
                discard-paths: yes
                files:
                  - ../outside/canary.txt
                """));

        assertEquals("Artifact path ../outside/canary.txt is outside the build's source directory", e.getMessage());
        verifyNoInteractions(s3Service);
    }

    @Test
    void aFilesEntryThatClimbsOutOfTheBaseDirectoryAndTheWorkspaceIsRefused() {
        assertThrows(InvalidArtifactPathException.class, () -> upload("NONE", """
                base-directory: dist
                files:
                  - ../../outside/canary.txt
                """));

        verifyNoInteractions(s3Service);
    }

    @Test
    void aGlobUnderAnEscapedBaseDirectoryIsRefused() {
        assertThrows(InvalidArtifactPathException.class, () -> upload("ZIP", """
                base-directory: ..
                files:
                  - '**/*.txt'
                """));

        verifyNoInteractions(s3Service);
    }

    @Test
    void anAbsoluteGlobIsRefused() {
        InvalidArtifactPathException e = assertThrows(InvalidArtifactPathException.class, () -> upload("NONE", """
                files:
                  - '/etc/*'
                """));

        assertEquals("Artifact path /etc/* is outside the build's source directory", e.getMessage());
        verifyNoInteractions(s3Service);
    }

    @Test
    void aGlobThatClimbsOutIsRefused() {
        assertThrows(InvalidArtifactPathException.class, () -> upload("NONE", """
                files:
                  - '../outside/*.txt'
                """));

        verifyNoInteractions(s3Service);
    }

    @Test
    void aGlobThatClimbsOutOfTheBaseDirectoryAndTheWorkspaceIsRefused() {
        assertThrows(InvalidArtifactPathException.class, () -> upload("NONE", """
                base-directory: dist
                files:
                  - 'sub/**/../../../*.txt'
                """));

        verifyNoInteractions(s3Service);
    }

    @Test
    void aGlobThatStaysInsideTheWorkspaceIsNotRefused() throws IOException {
        Map<String, String> uploaded = upload("NONE", """
                base-directory: dist
                files:
                  - 'sub/*.js'
                  - 'sub/../*.js'
                """);

        assertEquals(Map.of("sub/lib.js", "lib"), uploaded);
    }

    // Catches: an entry checked only once the base directory is found, so a missing base let an entry outside
    // the source pass as a plain no-match.
    @Test
    void aMissingBaseDirectoryStillRefusesAnEntryOutsideTheSource() {
        assertThrows(InvalidArtifactPathException.class, () -> upload("NONE", """
                base-directory: missing
                files:
                  - ../../outside/canary.txt
                """));
        assertThrows(InvalidArtifactPathException.class, () -> upload("NONE", """
                base-directory: missing
                files:
                  - '/etc/*'
                """));

        verifyNoInteractions(s3Service);
    }

    @Test
    void aLinkToAFileOutsideTheWorkspaceIsRefused() throws IOException {
        assumeLinksCanBeCreated(workspace.resolve("dist/link.txt"), canary);

        InvalidArtifactPathException e = assertThrows(InvalidArtifactPathException.class, () -> upload("NONE", """
                base-directory: dist
                files:
                  - '**/*'
                """));

        assertEquals("Artifact path link.txt is outside the build's source directory", e.getMessage());
        verifyNoInteractions(s3Service);
    }

    @Test
    void aPlainFilesEntryThatIsALinkOutOfTheWorkspaceIsRefused() throws IOException {
        assumeLinksCanBeCreated(workspace.resolve("link.txt"), canary);

        assertThrows(InvalidArtifactPathException.class, () -> upload("NONE", """
                files:
                  - link.txt
                """));

        verifyNoInteractions(s3Service);
    }

    @Test
    void aBaseDirectoryThatIsALinkOutOfTheWorkspaceIsRefused() throws IOException {
        assumeLinksCanBeCreated(workspace.resolve("linked"), outside);

        InvalidArtifactPathException e = assertThrows(InvalidArtifactPathException.class, () -> upload("NONE", """
                base-directory: linked
                files:
                  - canary.txt
                """));

        assertEquals("Artifact path linked is outside the build's source directory", e.getMessage());
        verifyNoInteractions(s3Service);
    }

    @Test
    void inWorkspacePatternsStillUpload() throws IOException {
        Map<String, String> uploaded = upload("NONE", """
                files:
                  - out.txt
                  - 'dist/*.js'
                """);

        assertEquals(Map.of("out.txt", "out", "dist/app.js", "app"), uploaded);
    }

    @Test
    void aBaseDirectoryInsideTheWorkspaceStillUploadsRelativeToIt() throws IOException {
        Map<String, String> uploaded = upload("NONE", """
                base-directory: dist
                files:
                  - '**/*'
                """);

        assertEquals(Map.of("app.js", "app", "sub/lib.js", "lib"), uploaded);
    }

    @Test
    void discardPathsStillFlattensTheKeys() throws IOException {
        Map<String, String> uploaded = upload("NONE", """
                discard-paths: yes
                files:
                  - dist/sub/lib.js
                """);

        assertEquals(Map.of("lib.js", "lib"), uploaded);
    }

    @Test
    void aBaseDirectoryThatClimbsAndReturnsStaysAllowed() throws IOException {
        Map<String, String> uploaded = upload("NONE", """
                base-directory: dist/../dist
                files:
                  - '**/*'
                """);

        assertEquals(Map.of("app.js", "app", "sub/lib.js", "lib"), uploaded);
    }

    @Test
    void zipPackagingStillHoldsTheMatchedFiles() throws IOException {
        Map<String, String> uploaded = upload("ZIP", """
                base-directory: dist
                files:
                  - '**/*'
                """);

        assertEquals(List.of("p-1.zip"), List.copyOf(uploaded.keySet()));
        assertEquals(Map.of("app.js", "app", "sub/lib.js", "lib"), unzip(lastUpload()));
    }

    @Test
    void noMatchInsideTheWorkspaceStillOnlyWarns() throws IOException {
        Map<String, String> uploaded = upload("NONE", """
                files:
                  - missing.txt
                """);

        assertTrue(uploaded.isEmpty());
    }

    @Test
    void anArtifactPathOutsideTheSourceFailsTheUploadPhaseAndTheBuild() throws IOException {
        stubContainerOutput(tar(List.of(fileEntry("src/built.txt", "built"))));

        boolean failsBuild = runner.uploadArtifactsPhase("us-east-1", build, project("NONE"), artifacts("""
                files:
                  - built.txt
                  - ../outside/canary.txt
                """), CONTAINER_ID, CONTAINER_SRC_DIR, workspace);

        assertTrue(failsBuild);
        BuildPhase phase = uploadPhase();
        assertEquals("FAILED", phase.getPhaseStatus());
        assertEquals(List.of(Map.of("statusCode", "CLIENT_ERROR",
                        "message", "Artifact path ../outside/canary.txt is outside the build's source directory")),
                phase.getContexts());
        verifyNoInteractions(s3Service);
    }

    @Test
    void theBuildOutputIsUploadedFromTheCopiedSourceDirectory() throws IOException {
        stubContainerOutput(tar(List.of(fileEntry("src/built.txt", "built"))));

        boolean failsBuild = runner.uploadArtifactsPhase("us-east-1", build, project("NONE"), artifacts("""
                files:
                  - built.txt
                """), CONTAINER_ID, CONTAINER_SRC_DIR, workspace);

        assertFalse(failsBuild);
        assertEquals("SUCCEEDED", uploadPhase().getPhaseStatus());
        assertEquals(Map.of("built.txt", "built"), uploads());
    }

    @Test
    void aLinkTheBuildLeavesInItsOutputIsNotFollowed() throws IOException {
        TarArchiveEntry link = new TarArchiveEntry("src/link.txt", TarConstants.LF_SYMLINK);
        link.setLinkName(canary.toString());
        stubContainerOutput(tar(List.of(fileEntry("src/built.txt", "built"), new TarEntry(link, new byte[0]))));

        boolean failsBuild = runner.uploadArtifactsPhase("us-east-1", build, project("NONE"), artifacts("""
                files:
                  - '**/*'
                """), CONTAINER_ID, CONTAINER_SRC_DIR, workspace);

        // The copy writes the link as an empty file of the workspace, so the build's own output still uploads.
        assertFalse(failsBuild);
        Map<String, String> uploaded = uploads();
        assertEquals("built", uploaded.get("built.txt"));
        assertEquals("", uploaded.get("link.txt"));
        for (byte[] data : uploadedData()) {
            assertFalse(Arrays.equals(CANARY, data), "the canary outside the workspace was uploaded");
        }
    }

    @Test
    void aRefusedGlobFailsTheUploadPhaseAndTheBuild() throws IOException {
        stubContainerOutput(tar(List.of(fileEntry("src/built.txt", "built"))));

        boolean failsBuild = runner.uploadArtifactsPhase("us-east-1", build, project("ZIP"), artifacts("""
                files:
                  - '/proc/self/*'
                """), CONTAINER_ID, CONTAINER_SRC_DIR, workspace);

        assertTrue(failsBuild);
        assertEquals(List.of(Map.of("statusCode", "CLIENT_ERROR",
                        "message", "Artifact path /proc/self/* is outside the build's source directory")),
                uploadPhase().getContexts());
        verifyNoInteractions(s3Service);
    }

    private Map<String, String> upload(String packaging, String artifactsYaml) throws IOException {
        runner.uploadArtifacts("us-east-1", build, project(packaging), artifacts(artifactsYaml), workspace);
        return uploads();
    }

    private static ParsedArtifacts artifacts(String artifactsYaml) {
        return BuildspecParser.parse("version: 0.2\nartifacts:\n" + artifactsYaml.indent(2)).artifacts();
    }

    private static Project project(String packaging) {
        ProjectArtifacts artifacts = new ProjectArtifacts();
        artifacts.setType("S3");
        artifacts.setLocation("artifacts");
        artifacts.setPackaging(packaging);
        Project project = new Project();
        project.setName("p");
        project.setArtifacts(artifacts);
        return project;
    }

    private BuildPhase uploadPhase() {
        return build.getPhases().stream()
                .filter(p -> "UPLOAD_ARTIFACTS".equals(p.getPhaseType()))
                .findFirst()
                .orElseThrow();
    }

    /** The objects put in the artifact bucket, by key. */
    private Map<String, String> uploads() {
        Map<String, String> uploaded = new HashMap<>();
        for (Invocation put : puts()) {
            uploaded.put(put.getArgument(1), new String((byte[]) put.getArgument(2), StandardCharsets.UTF_8));
        }
        return uploaded;
    }

    private List<byte[]> uploadedData() {
        return puts().stream().map(put -> (byte[]) put.getArgument(2)).toList();
    }

    private byte[] lastUpload() {
        List<byte[]> data = uploadedData();
        return data.get(data.size() - 1);
    }

    private List<Invocation> puts() {
        return mockingDetails(s3Service).getInvocations().stream()
                .filter(invocation -> "putObject".equals(invocation.getMethod().getName()))
                .toList();
    }

    private static Map<String, String> unzip(byte[] zip) throws IOException {
        Map<String, String> entries = new HashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                entries.put(entry.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }

    private void stubContainerOutput(byte[] tar) {
        CopyArchiveFromContainerCmd copy = mock(CopyArchiveFromContainerCmd.class);
        when(copy.exec()).thenReturn(new ByteArrayInputStream(tar));
        when(dockerClient.copyArchiveFromContainerCmd(CONTAINER_ID, CONTAINER_SRC_DIR)).thenReturn(copy);
    }

    private record TarEntry(TarArchiveEntry entry, byte[] data) {}

    private static TarEntry fileEntry(String name, String content) {
        byte[] data = content.getBytes(StandardCharsets.UTF_8);
        TarArchiveEntry entry = new TarArchiveEntry(name);
        entry.setSize(data.length);
        return new TarEntry(entry, data);
    }

    /** A tar as {@code docker cp} gives the source directory: its own name first, then its contents. */
    private static byte[] tar(List<TarEntry> entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (TarArchiveOutputStream out = new TarArchiveOutputStream(bytes)) {
            out.putArchiveEntry(new TarArchiveEntry("src/"));
            out.closeArchiveEntry();
            for (TarEntry entry : entries) {
                out.putArchiveEntry(entry.entry());
                out.write(entry.data());
                out.closeArchiveEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static void assumeLinksCanBeCreated(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "symbolic links cannot be created here: " + e.getMessage());
        }
    }
}
