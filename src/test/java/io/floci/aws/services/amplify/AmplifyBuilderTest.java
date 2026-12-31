package io.floci.aws.services.amplify;

import com.github.dockerjava.api.DockerClient;
import com.sun.net.httpserver.BasicAuthenticator;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.SimpleFileServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.FileTrees;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.amplify.AmplifyBuilder.Progress;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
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
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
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
        BuildContainers.extract(tar("output/index.html", "output/css/a.css", "output/notes.txt"), site,
                AmplifyBuilder.deployed(List.of("**/*.css", "index.html")), false);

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
            assertThrows(IOException.class, () -> BuildContainers.extract(entries, site, path -> true, false));
        }
        assertFalse(Files.exists(folder.resolve("escaped.txt")));
    }

    @Test
    void buildStoppedBeforeItsWorkerStartsItGetsNoContainer() {
        ContainerLifecycleManager containers = mock(ContainerLifecycleManager.class);
        AmplifyBuilder builder = builder(containers);
        Job job = job();
        Request request = request(job, "https://git.example.com/site.git");

        builder.accept(job);
        builder.stop(job.filesId());
        IOException stopped = assertThrows(IOException.class, () -> builder.build(request, folder,
                mock(Progress.class)));

        assertEquals("The build was stopped.", stopped.getMessage());
        verifyNoInteractions(containers);
    }

    @Test
    void discardedPathsPutEveryFileAtTheRoot() throws IOException {
        Path site = Files.createDirectories(folder.resolve("site"));
        BuildContainers.extract(tar("output/index.html", "output/css/a.css", "output/old/a.css"), site, path -> true,
                true);

        assertEquals("output/old/a.css", Files.readString(site.resolve("a.css")));
        assertFalse(Files.exists(site.resolve("css")));
    }

    @Test
    void cacheOfOneBuildIsThereForTheNext() throws Exception {
        String spec = """
                frontend:
                  phases:
                    build:
                      commands:
                        - mkdir -p dist "my modules/.bin" logs
                        - cat "my modules/.bin/tool" logs/a.log logs/a.txt 2>/dev/null || true
                        - echo cached | tee "my modules/.bin/tool" logs/a.log logs/a.txt > /dev/null
                  artifacts: {baseDirectory: dist}
                  cache: {paths: ['my modules/**/*', 'logs/*.log', absent]}
                """;
        assertFalse(run(0, spec).contains("\ncached\n"));
        FileTrees.delete(folder.resolve("my modules"));
        FileTrees.delete(folder.resolve("logs"));

        String log = run(0, spec);
        assertTrue(log.contains("\ncached\ncached\n# echo"), log);
    }

    @Test
    void artifactsOfTestsAreTakenThoughTheyFail() throws Exception {
        AmplifyBuildSpec spec = AmplifyBuildSpec.parse("""
                frontend: {artifacts: {baseDirectory: dist}}
                test:
                  phases:
                    test: {commands: [mkdir -p cypress/shots, touch cypress/shots/a.png, cd cypress, (exit 4)]}
                    postTest: {commands: [touch b.png, echo after, "false", echo unreached]}
                  artifacts: {baseDirectory: cypress, files: ['**/*.png']}
                """, Optional.empty());

        String log = bash(4, AmplifyBuilder.testScript(spec, spec.tests().orElseThrow(),
                folder.resolve("tested").toString()), Map.of());

        assertTrue(log.contains("\nafter\n"), log);
        assertFalse(log.contains("\nunreached\n"), log);
        assertTrue(Files.exists(folder.resolve("tested/shots/a.png")));
        assertTrue(Files.exists(folder.resolve("tested/b.png")));
    }

    @ParameterizedTest
    @CsvSource({"0, echo tested, echo after, true", "3, echo tested, (exit 3), true", "5, (exit 5), echo after, false"})
    void endOfTheTestsIsThatOfTheirFirstFailure(int exitCode, String before, String after, boolean postTestRuns)
            throws Exception {
        AmplifyBuildSpec spec = AmplifyBuildSpec.parse("""
                frontend: {artifacts: {baseDirectory: dist}}
                test: {phases: {preTest: {commands: '%s'}, test: {commands: 'true'}, postTest: {commands: '%s'}}}
                """.formatted(before, after), Optional.empty());

        String log = bash(exitCode, AmplifyBuilder.testScript(spec, spec.tests().orElseThrow(),
                folder.resolve("tested").toString()), Map.of());

        assertEquals(postTestRuns, log.contains("## test postTest"), log);
    }

    @Test
    void repositoryIsClonedWithTheTokenOfItsApp() throws Exception {
        Path work = Files.createDirectories(folder.resolve("work"));
        bash(0, """
                git init --quiet --initial-branch=main work
                git -C work -c user.name=t -c user.email=t@example.com -c commit.gpgsign=false commit --quiet \
                  --allow-empty --message=First
                git clone --quiet --bare work www/site.git
                git -C www/site.git update-server-info
                """, Map.of());
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", SimpleFileServer.createFileHandler(folder.resolve("www").toRealPath()))
                .setAuthenticator(new BasicAuthenticator("git") {
                    @Override
                    public boolean checkCredentials(String user, String password) {
                        return "x-access-token".equals(user) && "secret".equals(password);
                    }
                });
        server.start();
        try {
            String repository = "http://127.0.0.1:" + server.getAddress().getPort() + "/site.git";
            Map<String, String> variables = RepositoryClone.variables(repository, "main", null);
            Path clone = folder.resolve("clone");
            bash(128, RepositoryClone.script(clone.toString()), variables);

            variables.putAll(RepositoryClone.login(repository, "secret"));
            String log = bash(0, RepositoryClone.script(clone.toString()), variables);
            assertTrue(Files.readString(clone.resolve("commit")).endsWith("\nt\nFirst\n"));
            assertFalse((log + Files.readString(clone.resolve("source/.git/config"))
                    + Files.readString(clone.resolve("askpass"))).contains("secret"));

            FileTrees.delete(clone.resolve("source"));
            variables.put("FLOCI_HOST", "other.example.com");
            bash(128, RepositoryClone.script(clone.toString()), variables);
        } finally {
            server.stop(0);
        }
        assertTrue(Files.exists(work));
    }

    @Test
    void aPullRequestIsClonedAtItsCommit() throws Exception {
        String git = "git -C site -c user.name=t -c user.email=t@example.com -c commit.gpgsign=false ";
        bash(0, "git init --quiet --initial-branch=main site\n"
                + git + "commit --quiet --allow-empty --message=First\n"
                + "git -C site checkout --quiet --detach\n"
                + git + "commit --quiet --allow-empty --message=Accepted\n"
                + "git -C site rev-parse HEAD > accepted\n"
                + git + "commit --quiet --allow-empty --message=Later\n"
                + "git -C site update-ref refs/pull/7/head HEAD\n"
                + "git -C site checkout --quiet main\n", Map.of());
        String accepted = Files.readString(folder.resolve("accepted")).strip();
        String repository = folder.resolve("site").toString();

        Path clone = folder.resolve("clone");
        bash(0, RepositoryClone.script(clone.toString()),
                RepositoryClone.variables(repository, "dev", "refs/pull/7/head", accepted));
        assertTrue(Files.readString(clone.resolve("commit")).startsWith(accepted + "\n"));
        assertTrue(Files.readString(clone.resolve("commit")).endsWith("\nAccepted\n"));

        FileTrees.delete(clone.resolve("source"));
        String log = bash(1, RepositoryClone.script(clone.toString()),
                RepositoryClone.variables(repository, "dev", "refs/pull/7/head", "a".repeat(40)));
        assertTrue(log.contains("has no commit"), log);
    }

    @Test
    void onlyARepositoryAtAnHttpUrlGetsTheToken() {
        assertEquals(Map.of("FLOCI_HOST", "gitlab.com", "FLOCI_USER", "oauth2", "FLOCI_TOKEN", "t"),
                RepositoryClone.login("https://user@gitlab.com/a/b", "t"));
        assertEquals(Map.of(), RepositoryClone.login("git@github.com:a/b.git", "t"));
        assertEquals(Map.of(), RepositoryClone.login("ssh://git@github.com/a/b.git", "t"));
        assertEquals(Map.of(), RepositoryClone.login("http+other://github.com/a/b.git", "t"));
    }

    @Test
    void tokenStaysWithTheRepositoryItWasGivenFor() {
        AmplifyBuilder builder = builder(mock(ContainerLifecycleManager.class));
        Job job = job();
        String repository = "https://git.example.com/site.git";
        builder.useToken(job.accountId(), job.region(), job.appId(), repository, "t");

        assertEquals("t", builder.cloneVariables(request(job, repository)).get("FLOCI_TOKEN"));
        assertFalse(builder.cloneVariables(request(job, "https://other.example.com/site.git"))
                .containsKey("FLOCI_TOKEN"));
    }

    private static AmplifyBuilder builder(ContainerLifecycleManager containers) {
        DockerClient docker = mock(DockerClient.class);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        return new AmplifyBuilder(new BuildContainers(docker, docker, mock(ContainerBuilder.class), containers,
                mock(RoleCredentials.class), config), docker, config);
    }

    private static Job job() {
        return new Job("000000000000", "us-east-1", "d1", "main", 1, "arn", Job.PENDING, 0, true, null, null, null,
                null, null, "files", List.of(), new Job.Build("RELEASE", null, null, null, true));
    }

    private static Request request(Job job, String repository) {
        return new Request(job, repository, null, Optional.empty(), Map.of(), null, Duration.ofMinutes(5));
    }

    private String run(int exitCode, String buildSpec) throws Exception {
        return bash(exitCode, AmplifyBuilder.script(AmplifyBuildSpec.parse(buildSpec, Optional.empty()),
                folder.resolve("out").toString(), folder.resolve("cache.tar").toString()), Map.of());
    }

    private String bash(int exitCode, String content, Map<String, String> variables) throws Exception {
        Path script = Files.writeString(folder.resolve("build.sh"), content);
        Path log = folder.resolve("log.txt");
        ProcessBuilder builder = new ProcessBuilder("bash", "-e", script.toString()).directory(folder.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().putAll(variables);
        Process process = builder.start();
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
