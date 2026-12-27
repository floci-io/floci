package io.floci.aws.services.amplify;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.amplify.AmplifyBuilder.Request;
import io.floci.aws.services.amplify.model.Job;
import io.floci.aws.testing.ParallelLocks;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AmplifyBuilderTest {

    @TempDir
    Path folder;

    @Test
    void phasesShareOneShellAndTheOutputIsTakenBeforePostBuild() throws Exception {
        Files.createDirectories(folder.resolve("app"));

        String log = run(0, """
                frontend:
                  phases:
                    preBuild:
                      commands: ["cd app", "export NAME=\\"it's\\""]
                    build:
                      commands: ["mkdir -p dist/css", "echo \\"$NAME\\" > dist/index.html", "touch dist/css/a.css"]
                    postBuild:
                      commands: ["echo late > dist/late.html", "echo done"]
                  artifacts: {baseDirectory: app/dist}
                """);

        assertTrue(log.contains("## frontend preBuild\n# cd app\n# export NAME=\"it's\"\n## frontend build\n"), log);
        assertTrue(log.endsWith("# echo done\ndone\n"), log);
        assertEquals("it's\n", Files.readString(folder.resolve("out/index.html")));
        assertTrue(Files.exists(folder.resolve("out/css/a.css")));
        assertFalse(Files.exists(folder.resolve("out/late.html")));
    }

    @Test
    void failedCommandAndMissingBaseDirectoryEndTheBuild() throws Exception {
        String failed = run(3, """
                frontend:
                  phases: {build: {commands: ["(exit 3)", "echo unreached"]}}
                  artifacts: {baseDirectory: dist}
                """);
        assertFalse(failed.contains("unreached"), failed);

        assertTrue(run(1, "frontend: {artifacts: {baseDirectory: dist}}")
                .contains("The baseDirectory dist does not exist."));
    }

    @Test
    void outputInTheDeploymentFolderIsFoundWithoutItsName() throws Exception {
        run(0, """
                frontend:
                  phases: {build: {commands: ["mkdir .amplify-hosting", "touch .amplify-hosting/deploy-manifest.json"]}}
                  artifacts: {baseDirectory: dist}
                """);

        assertTrue(Files.exists(folder.resolve("out/deploy-manifest.json")));
    }

    @Test
    void onlyTheFilesThePatternsNameAreTaken() throws IOException {
        Path site = Files.createDirectories(folder.resolve("site"));
        AmplifyBuilder.extract(tar("output/index.html", "output/css/a.css", "output/notes.txt"), site,
                AmplifyBuilder.deployed(List.of("**/*.css", "index.html")));

        assertTrue(Files.exists(site.resolve("index.html")));
        assertTrue(Files.exists(site.resolve("css/a.css")));
        assertFalse(Files.exists(site.resolve("notes.txt")));

        Predicate<Path> all = AmplifyBuilder.deployed(List.of("**/*"));
        assertTrue(all.test(Path.of("index.html")));
        assertTrue(all.test(Path.of("a/b/c.js")));
    }

    @Test
    void fileOutsideTheSiteIsRefused() throws IOException {
        Path site = Files.createDirectories(folder.resolve("site"));
        try (TarArchiveInputStream entries = tar("output/../../escaped.txt")) {
            assertThrows(IOException.class, () -> AmplifyBuilder.extract(entries, site, path -> true));
        }
        assertFalse(Files.exists(folder.resolve("escaped.txt")));
    }

    @Test
    void buildStoppedBeforeItsWorkerStartsItGetsNoContainer() {
        ContainerLifecycleManager containers = mock(ContainerLifecycleManager.class);
        AmplifyBuilder builder = new AmplifyBuilder(mock(DockerClient.class), mock(DockerClient.class),
                mock(ContainerBuilder.class), containers, mock(EmulatorConfig.class));
        Job job = new Job("000000000000", "us-east-1", "d1", "main", 1, "arn", Job.PENDING, 0, true, null, null, null,
                null, null, "files", List.of(), new Job.Build("RELEASE", null, null, null, true));
        Request request = new Request(job, "https://git.example.com/site.git", null, Optional.empty(), Map.of(),
                Duration.ofMinutes(5));

        builder.accept(job);
        builder.stop(job.filesId());
        IOException stopped = assertThrows(IOException.class, () -> builder.build(request, folder.resolve("site"),
                folder.resolve("build.txt"), commit -> { }));

        assertEquals("The build was stopped.", stopped.getMessage());
        verifyNoInteractions(containers);
    }

    private String run(int exitCode, String buildSpec) throws Exception {
        Path script = Files.writeString(folder.resolve("build.sh"), AmplifyBuilder.script(
                AmplifyBuildSpec.parse(buildSpec, Optional.empty()), folder.resolve("out").toString()));
        Path log = folder.resolve("log.txt");
        Process process = new ProcessBuilder("bash", "-e", script.toString()).directory(folder.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(exitCode, process.exitValue(), Files.readString(log));
        return Files.readString(log);
    }

    private static TarArchiveInputStream tar(String... names) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(bytes)) {
            for (String name : names) {
                byte[] content = name.getBytes(StandardCharsets.UTF_8);
                TarArchiveEntry entry = new TarArchiveEntry(name);
                entry.setSize(content.length);
                tar.putArchiveEntry(entry);
                tar.write(content);
                tar.closeArchiveEntry();
            }
        }
        return new TarArchiveInputStream(new ByteArrayInputStream(bytes.toByteArray()));
    }
}
