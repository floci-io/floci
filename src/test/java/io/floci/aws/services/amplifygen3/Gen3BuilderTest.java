package io.floci.aws.services.amplifygen3;

import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.amplify.BuildContainers;
import io.floci.aws.services.amplify.BuildContainers.Build;
import io.floci.aws.services.amplify.RepositoryClone.Commit;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.GitSource;
import io.floci.aws.services.amplifygen3.model.Gen3Environment.Variable;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Answers;
import org.mockito.InOrder;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Gen3BuilderTest {

    private static final String REGION = "us-east-1";
    private static final String GROUP = "/aws/amplifygen3/shop/build";

    private final BuildContainers containers = mock(BuildContainers.class);
    private final CloudWatchLogsService logs = mock(CloudWatchLogsService.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final Gen3GitConnections connections = mock(Gen3GitConnections.class);
    private final Gen3Builder builder = new Gen3Builder(containers, logs, config, connections);
    private final Gen3Deployment deployment = new Gen3Deployment("000000000000", REGION, "shop", "preview", "d1",
            "arn", "up", Gen3Deployment.SOURCE_CODE, null, Map.of(), Map.of(
                    "ANY", new Variable("0", "PLAINTEXT", null, null),
                    "BUILT", new Variable("1", "PLAINTEXT", "BUILD", null),
                    "BOTH", new Variable("2", "PLAINTEXT", "ALL", null),
                    "SERVED", new Variable("3", "PLAINTEXT", "RUNTIME", null),
                    "BEHIND", new Variable("4", "PLAINTEXT", "BACKEND", null)),
            Gen3Deployment.IN_PROGRESS, null, null, 0, 0.0, null, null, null, null, null, null);

    @TempDir
    Path folder;
    private Path source;
    private Path work;

    @BeforeEach
    void prepareTheBuild() throws IOException {
        source = Files.createDirectory(folder.resolve("source"));
        work = Files.createDirectory(folder.resolve("work"));
        BuildContainers accepting = new BuildContainers(null, null, null, null, null, config);
        accepting.accept("arn", "000000000000");
        Build build = accepting.of("arn");
        when(containers.of("arn")).thenReturn(build);
        doAnswer(call -> {
            call.getArgument(5, BuildContainers.Log.class).line("built");
            return null;
        }).when(containers).runScript(any(), eq("build.sh"), any(), any(), any(), any());
    }

    @Test
    void onlyTheVariablesOfABuildReachIt() throws IOException {
        build();

        verify(containers).runScript(any(), eq("build.sh"), any(),
                eq(Map.of("ANY", "0", "BUILT", "1", "BOTH", "2")), any(), any());
        hasLogged("built");
    }

    @Test
    void onlyAMissingFolderIsAMissingOutput() throws IOException {
        fail("output.sh");
        assertEquals("BUILD_FAILED", assertThrows(Gen3Builder.BuildException.class, this::build).code());

        fail("check.sh");
        assertEquals("OUTPUT_DIRECTORY_NOT_FOUND",
                assertThrows(Gen3Builder.BuildException.class, this::build).code());
    }

    @Test
    void aConfigurationThatCannotBeUsedIsInTheLog() throws IOException {
        Files.writeString(source.resolve("amplify.jsonc"), "{\"deploy\": {\"output_directory\": \"../out\"}}");

        String reason = assertThrows(IllegalArgumentException.class, this::build).getMessage();

        hasLogged(reason);
    }

    @Test
    void aGroupAnotherBuildJustMadeIsUsed() throws IOException {
        doThrow(new AwsException("ResourceAlreadyExistsException", "It exists.", 400)).when(logs)
                .createLogGroup(GROUP, null, null, REGION);

        build();

        hasLogged("built");
    }

    @Test
    void aBuildDoesNotFailForItsLog() throws IOException {
        doThrow(new AwsException("ServiceUnavailableException", "No logs.", 503)).when(logs)
                .createLogStream(GROUP, "d1", REGION);

        assertEquals(work.resolve("built"), build());
    }

    @Test
    void aRepositoryIsClonedAndBuiltInOneContainer() throws IOException {
        when(containers.read(any(), eq(BuildContainers.FOLDER + "/commit")))
                .thenReturn(Optional.of("c1\n5\nAnn\nAdd the page\n"));
        when(containers.read(any(), endsWith("source/./web/amplify.jsonc")))
                .thenReturn(Optional.of("{\"deploy\": {\"output_directory\": \"out\"}}"));
        when(connections.login(any(), eq(REGION))).thenReturn(Map.of("FLOCI_TOKEN", "secret"));
        List<Commit> cloned = new ArrayList<>();

        Path site = buildRepository(cloned);

        assertEquals(List.of(new Commit("c1", 5, "Ann", "Add the page")), cloned);
        assertEquals("{\"deploy\": {\"output_directory\": \"out\"}}", Files.readString(site.resolve("amplify.jsonc")));
        InOrder order = inOrder(containers);
        order.verify(containers).start(any(), any(), any(), any(), any(), any());
        order.verify(containers).run(any(), any(), argThat(variables ->
                "https://git.example.com/shop.git".equals(variables.get("FLOCI_REPOSITORY"))
                        && "main".equals(variables.get("FLOCI_BRANCH"))
                        && "secret".equals(variables.get("FLOCI_TOKEN"))), any(), any());
        order.verify(containers).runScript(any(), eq("build.sh"), startsWith("cd './web'\n"), any(), any(), any());
        order.verify(containers).remove(any());
        verify(containers, never()).copySource(any(), any(), any(), any());
    }

    @Test
    void aRepositoryThatCannotBeClonedIsNotBuilt() throws IOException {
        doThrow(new IOException("exit code 128")).when(containers).run(any(), any(), any(), any(), any());

        assertEquals("GIT_CLONE_FAILED", assertThrows(Gen3Builder.BuildException.class,
                () -> buildRepository(new ArrayList<>())).code());

        verify(containers, never()).runScript(any(), any(), any(), any(), any(), any());
        verify(containers).remove(any());
    }

    @Test
    void onlyAConfigurationOfMoreThanItMayHaveIsRefused() throws IOException {
        when(containers.read(any(), eq(BuildContainers.FOLDER + "/commit")))
                .thenReturn(Optional.of("c1\n5\nAnn\nAdd the page\n"));
        when(containers.read(any(), endsWith("amplify.jsonc")))
                .thenReturn(Optional.of("{}" + " ".repeat(Gen3SiteRules.MAX_BYTES - 2)))
                .thenReturn(Optional.of("{}" + " ".repeat(Gen3SiteRules.MAX_BYTES - 1)));

        buildRepository(new ArrayList<>());
        assertThrows(IllegalArgumentException.class, () -> buildRepository(new ArrayList<>()));
    }

    @Test
    void aRootOutsideTheRepositoryIsRefused() throws IOException {
        for (String root : List.of("..", "../other", "web/../../other", "/../other")) {
            assertThrows(IllegalArgumentException.class, () -> buildRepository(root, new ArrayList<>()), root);
        }
        verify(containers, never()).start(any(), any(), any(), any(), any(), any());
    }

    @Test
    void theMigrationsOfARepositoryRunBeforeItsBuild() throws IOException {
        when(containers.read(any(), eq(BuildContainers.FOLDER + "/commit")))
                .thenReturn(Optional.of("c1\n5\nAnn\nAdd the page\n"));
        doAnswer(call -> {
            Path target = call.getArgument(2);
            Files.writeString(target.resolve("1.sql"), "select 1");
            return null;
        }).when(containers).copyOutput(any(), eq(BuildContainers.SOURCE + "/db/sql"), any(), any(), eq(false));
        Gen3Deployment fromGit = withBackend("db/sql")
                .withGit(new GitSource("main", "https://git.example.com/shop.git", null));
        IOException failure = new Gen3Builder.BuildException("MIGRATION_FAILED", "no", null);

        assertSame(failure, assertThrows(IOException.class, () -> builder.buildRepository(fromGit,
                new ObjectMapper().createObjectNode(), work, commit -> { }, (migrations, config, emails) -> {
                    assertEquals("select 1", Files.readString(migrations.resolve("1.sql")));
                    throw failure;
                })));

        verify(containers, never()).runScript(any(), any(), any(), any(), any(), any());
        verify(containers).remove(any());
    }

    @Test
    void aRepositoryNeedNotHaveMigrations() throws IOException {
        when(containers.read(any(), eq(BuildContainers.FOLDER + "/commit")))
                .thenReturn(Optional.of("c1\n5\nAnn\nAdd the page\n"));
        doThrow(new NotFoundException("no such folder")).when(containers)
                .copyOutput(any(), endsWith("/migrations"), any(), any(), eq(false));
        List<Path> heard = new ArrayList<>();

        builder.buildRepository(withBackend("migrations")
                        .withGit(new GitSource("main", "https://git.example.com/shop.git", null)),
                new ObjectMapper().createObjectNode(), work, commit -> { },
                (folder, config, emails) -> heard.add(folder));

        assertEquals(List.of(work.resolve("migrations")), heard);
    }

    @Test
    void theMigrationsOfAnUploadAreInItsFolder() throws IOException {
        List<Path> heard = new ArrayList<>();
        builder.build(withBackend("db"), new ObjectMapper().createObjectNode(), source, work,
                (folder, config, emails) -> heard.add(folder));
        assertEquals(List.of(source.resolve("db")), heard);

        assertThrows(IllegalArgumentException.class, () -> builder.build(withBackend("../db"),
                new ObjectMapper().createObjectNode(), source, work, (folder, config, emails) -> heard.add(folder)));
    }

    private Gen3Deployment withBackend(String migrations) {
        return new Gen3Deployment("000000000000", REGION, "shop", "preview", "d1", "arn", "up",
                Gen3Deployment.SOURCE_CODE, null, Map.of(), Map.of(), Gen3Deployment.IN_PROGRESS, null, null, 0, 0.0,
                null, null, null, null, new Gen3Deployment.Backend("main", migrations, null, null, null, false,
                        null, null), null);
    }

    private Path buildRepository(List<Commit> cloned) throws IOException {
        return buildRepository("web", cloned);
    }

    private Path buildRepository(String root, List<Commit> cloned) throws IOException {
        Gen3Deployment fromGit = deployment.withGit(new GitSource("main", "https://git.example.com/shop.git", null));
        return builder.buildRepository(fromGit, new ObjectMapper().createObjectNode()
                .put("RootDirectory", root), work,
                cloned::add, (folder, config, emails) -> { });
    }

    private Path build() throws IOException {
        return builder.build(deployment, new ObjectMapper().createObjectNode(), source, work,
                (folder, config, emails) -> { });
    }

    private void fail(String script) throws IOException {
        doThrow(new IOException("exit code 1")).when(containers)
                .runScript(any(), eq(script), any(), any(), any(), any());
    }

    private void hasLogged(String line) {
        verify(logs).putLogEvents(eq(GROUP), eq("d1"), argThat(events -> events.size() == 1
                && line.equals(events.getFirst().get("message"))), eq(REGION));
    }
}
