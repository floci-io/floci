package io.floci.aws.services.emr;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.model.Image;
import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.core.common.docker.StateDirectoryId;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;
import io.floci.aws.services.emrserverless.FakeAwsCli;
import io.floci.aws.services.lambda.launcher.BootstrapProcess;
import io.floci.aws.services.lambda.launcher.LambdaExecutionRoleCredentials;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A cluster's bootstrap actions run one after the other through {@code docker exec}, as root, in one
 * container of the release's image, which is then kept as the image the cluster's steps run in.
 */
@ResourceLock(ParallelLocks.TLS_CONFIG)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrBootstrapRunnerTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "eu-west-1";
    private static final String CONTAINER = "bootstrap";
    private static final String RELEASE_IMAGE = "public.ecr.aws/emr-serverless/spark/emr-7.5.0:latest";
    private static final String RELEASE_IMAGE_ID = "sha256:" + "1".repeat(64);
    private static final String IMAGE_ID = "sha256:" + "2".repeat(64);
    private static final List<String> ENV = List.of("AWS_ACCESS_KEY_ID=ASIAEXAMPLE", "AWS_ENDPOINT_URL=http://floci");

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final ContainerBuilder builder = mock(ContainerBuilder.class);
    private final ContainerBuilder.Builder spec = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final LaunchedContainerAwsEnv awsEnv = mock(LaunchedContainerAwsEnv.class);
    private final LambdaExecutionRoleCredentials roleCredentials = mock(LambdaExecutionRoleCredentials.class);
    private final S3Service s3 = mock(S3Service.class);
    private final EmrBootstrapRunner runner =
            new EmrBootstrapRunner(builder, lifecycle, awsEnv, roleCredentials, s3, config);
    // What the runner put in S3, by bucket and key, gunzipped: read as it is put, as its files then go.
    private final Map<String, String> uploaded = new LinkedHashMap<>();

    @BeforeEach
    void setUp() {
        when(builder.newContainer(anyString())).thenReturn(spec);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        when(lifecycle.getStreamingDockerClient()).thenReturn(docker);
        when(lifecycle.createAndStart(any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo(CONTAINER, Map.of()));
        when(roleCredentials.forRole(any(), any(), any())).thenReturn(Optional.empty());
        when(awsEnv.sdkBaselineEnv(REGION, Optional.empty(), Optional.empty(), ACCOUNT)).thenReturn(ENV);
        // The container runs the release image, under whatever name an image-registry-base gave it.
        when(docker.inspectContainerCmd(CONTAINER).exec().getImageId()).thenReturn(RELEASE_IMAGE_ID);
        when(docker.inspectImageCmd(RELEASE_IMAGE_ID).exec().getConfig().getUser()).thenReturn("hadoop");
        when(docker.inspectImageCmd(ContainerStorageHelper.dockerName(config, "emr-bootstrap") + ":j-1").exec()
                .getId()).thenReturn(IMAGE_ID);
        script("bucket", "bootstrap/install.sh");
        script("bucket", "bootstrap/jars.sh");
        when(s3.putObjectFromStream(anyString(), anyString(), any(InputStream.class), eq("application/x-gzip"),
                anyMap())).thenAnswer(put -> {
                    try (GZIPInputStream gunzip = new GZIPInputStream(put.<InputStream>getArgument(2))) {
                        uploaded.put(put.getArgument(0) + "/" + put.getArgument(1),
                                new String(gunzip.readAllBytes(), StandardCharsets.UTF_8));
                    }
                    return null;
                });
    }

    // Catches: a bootstrap action, a user's script with no timeout, holding a control-plane connection for
    // as long as it runs instead of a streaming one.
    @Test
    void eachActionsOutputStreamsOnTheStreamingClient() {
        DockerClient streaming = mock(DockerClient.class);
        when(lifecycle.getStreamingDockerClient()).thenReturn(streaming);
        ContainerExecStubs.completeEveryExec(docker, streaming, CONTAINER, 0, "installed\n", "");

        runner.run(bootstrap(null, action("s3://bucket/bootstrap/install.sh"),
                action("s3n://bucket/bootstrap/jars.sh")), () -> false);

        verify(streaming, times(2)).execStartCmd(anyString());
    }

    @Test
    void eachActionRunsInTurnAsRootThenTheContainerIsKeptAsTheImageTheStepsRunIn() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "installed\n", "");

        BootstrapRunner.Outcome outcome = runner.run(bootstrap("s3://logs/j-1/node/i-1/bootstrap-actions/",
                action("s3://bucket/bootstrap/install.sh", "pandas", "2.2"),
                action("s3n://bucket/bootstrap/jars.sh")), () -> false);

        // The steps get the kept image's id, which runs as it is, whatever registry Floci pulls images from.
        assertEquals(BootstrapRunner.Outcome.succeeded(IMAGE_ID), outcome);
        verify(builder).newContainer(RELEASE_IMAGE);
        verify(spec).withUser("root");
        verify(spec).withEntrypoint(List.of("sleep", "infinity"));
        verify(spec).withLabels(argThat(labels -> "emr".equals(labels.get(ContainerStorageHelper.SERVICE_LABEL))
                && "j-1".equals(labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL))
                && "emr-bootstrap".equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))));
        // Each script is read as the cluster's account and copied in, then run with its arguments.
        verify(s3).getObject("bucket", "bootstrap/install.sh");
        verify(s3).getObject("bucket", "bootstrap/jars.sh");
        assertEquals(List.of("bootstrap-action", "/tmp/floci-bootstrap-action-1-install.sh", "pandas", "2.2"),
                commands.get(1).subList(3, commands.get(1).size()));
        assertEquals(List.of("bootstrap-action", "/tmp/floci-bootstrap-action-2-jars.sh"),
                commands.get(2).subList(3, commands.get(2).size()));
        assertEquals(List.of("bash", "-c"), commands.get(1).subList(0, 2));
        assertTrue(commands.get(1).get(2).contains("chown -R hadoop:hadoop /home/hadoop"));
        assertEquals(4, commands.size());
        // The credentials go to each action's exec alone, never to the container the image is made of.
        ExecCreateCmd exec = docker.execCreateCmd(CONTAINER);
        verify(exec, times(2)).withEnv(ENV);
        verify(spec, never()).withEnv(any(List.class));
        // The image runs as the user of the image the container ran, as the steps do.
        String repository = ContainerStorageHelper.dockerName(config, "emr-bootstrap");
        verify(lifecycle).commit(eq(CONTAINER), eq(repository), eq("j-1"), eq("hadoop"),
                argThat(labels -> "emr-bootstrap".equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))));
        assertEquals(Map.of("logs/j-1/node/i-1/bootstrap-actions/1/stdout.gz", "installed\n",
                "logs/j-1/node/i-1/bootstrap-actions/1/stderr.gz", "",
                "logs/j-1/node/i-1/bootstrap-actions/2/stdout.gz", "installed\n",
                "logs/j-1/node/i-1/bootstrap-actions/2/stderr.gz", ""), uploaded);
        verify(lifecycle).stopAndRemove(CONTAINER, null, 0);
    }

    @Test
    void theActionsJvmsTrustFlocisCaWhoseTrustStoreIsNotKeptInTheImage() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");
        List<Integer> execsBeforeTheCopy = new ArrayList<>();
        when(lifecycle.copyJavaTrustStore(CONTAINER)).thenAnswer(copy -> {
            execsBeforeTheCopy.add(commands.size());
            return true;
        });

        runner.run(bootstrap(null, action("s3://bucket/bootstrap/install.sh")), () -> false);

        // In once the container is up, before the first action runs, which points its JVMs at it.
        assertEquals(List.of(0), execsBeforeTheCopy);
        assertTrue(commands.get(1).get(2).startsWith(ContainerCaBundle.JAVA_TRUST_SHELL_LINE + "\n"));
        // Each step's container gets its own, so the image goes without it.
        assertEquals(3, commands.size());
        assertTrue(commands.get(2).get(2).contains("rm -f ") && commands.get(2).get(2).contains(
                " " + ContainerCaBundle.JAVA_TRUST_STORE_PATH + " "), commands.get(2).get(2));
    }

    @Test
    void aFailingActionEndsTheBootstrapThereAndNothingIsKept() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, List.of(0L, 0L, 3L), "",
                "");

        BootstrapRunner.Outcome outcome = runner.run(bootstrap(null, action("s3://bucket/bootstrap/install.sh"),
                action("s3://bucket/bootstrap/jars.sh"), action("s3://bucket/bootstrap/never.sh")), () -> false);

        assertEquals(BootstrapRunner.Outcome.actionFailed(2, 3), outcome);
        assertEquals(3, commands.size());
        verify(lifecycle, never()).commit(any(), any(), any(), any(), any());
        assertTrue(uploaded.isEmpty());
        verify(lifecycle).stopAndRemove(CONTAINER, null, 0);
    }

    @Test
    void anActionsOutputReachesItsLogsWholeHoweverLongAndLeavesNoFileBehind() throws IOException {
        // Megabytes of output, as a chatty pip install gives, which is kept on disk as it arrives, not in memory.
        String output = IntStream.range(0, 2_000).mapToObj(line -> "Collecting package-" + line + " "
                + "x".repeat(1_000) + "\n").collect(Collectors.joining());
        ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, output, "WARNING: no newline at the end");
        Set<Path> filesBefore = bootstrapFiles();

        runner.run(bootstrap("s3://logs/j-1/node/i-1/bootstrap-actions/", action("s3://bucket/bootstrap/install.sh")),
                () -> false);

        assertEquals(output, uploaded.get("logs/j-1/node/i-1/bootstrap-actions/1/stdout.gz"));
        assertEquals("WARNING: no newline at the end", uploaded.get("logs/j-1/node/i-1/bootstrap-actions/1/stderr.gz"));
        assertEquals(filesBefore, bootstrapFiles());
    }

    @Test
    void aScriptThatCannotBeReadFailsItsActionWithoutRunningIt() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");
        when(s3.getObject("bucket", "bootstrap/missing.sh"))
                .thenThrow(new AwsException("NoSuchKey", "The specified key does not exist.", 404));

        BootstrapRunner.Outcome outcome = runner.run(bootstrap(null, action("s3://bucket/bootstrap/missing.sh")),
                () -> false);

        assertEquals(BootstrapRunner.Outcome.notDownloaded(1, "The specified key does not exist."), outcome);
        // The node's files alone.
        assertEquals(1, commands.size());
    }

    @Test
    void aClusterThatEndsWhileAnActionRunsStopsTheBootstrapThere() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");
        AtomicBoolean ended = new AtomicBoolean();
        when(s3.getObject("bucket", "bootstrap/install.sh")).thenAnswer(read -> {
            ended.set(true);
            return content("#!/bin/bash\n");
        });

        BootstrapRunner.Outcome outcome = runner.run(bootstrap(null, action("s3://bucket/bootstrap/install.sh"),
                action("s3://bucket/bootstrap/jars.sh")), ended::get);

        assertEquals(BootstrapRunner.Outcome.halted(), outcome);
        assertEquals(2, commands.size());
        verify(lifecycle, never()).commit(any(), any(), any(), any(), any());
    }

    @Test
    void aCoreNodesBootstrapRunsInAContainerOfItsOwnAsThatNodeAndIsKeptAsItsImage() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");
        String repository = ContainerStorageHelper.dockerName(config, "emr-bootstrap");
        String nodeImage = "sha256:" + "3".repeat(64);
        when(docker.inspectImageCmd(repository + ":j-1-1-2").exec().getId()).thenReturn(nodeImage);

        BootstrapRunner.Outcome outcome = runner.run(bootstrap(null, action("s3://bucket/bootstrap/install.sh"))
                .onNode("1-2", "CORE", "s3://logs/j-1/node/i-00000000000000003/bootstrap-actions/"), () -> false);

        // Apart from the primary node's, and from each other node's, with a session of its own.
        assertEquals(BootstrapRunner.Outcome.succeeded(nodeImage), outcome);
        verify(spec).withName(ContainerStorageHelper.dockerName(config, "emr-j-1-bootstrap-1-2"));
        verify(roleCredentials).forRole("arn:aws:iam::" + ACCOUNT + ":role/emr-ec2", ACCOUNT, "j-1-1-2-bootstrap");
        // Its files say which node it is.
        assertEquals(List.of("env", "FLOCI_INSTANCE_ROLE=CORE", "bash", "-c", EmrServerlessSparkRunner.NODE_INFO),
                commands.get(0));
        verify(lifecycle).commit(eq(CONTAINER), eq(repository), eq("j-1-1-2"), eq("hadoop"), any());
        assertTrue(uploaded.containsKey("logs/j-1/node/i-00000000000000003/bootstrap-actions/1/stdout.gz"),
                uploaded.toString());
    }

    @Test
    void stoppingAClustersBootstrapStopsEachOfItsNodesButNoOtherClusters() {
        ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");
        when(s3.getObject("bucket", "bootstrap/install.sh")).thenAnswer(read -> {
            runner.stop("j-10");
            runner.stop("j-1-1");
            verify(lifecycle, never()).stopAndRemove(CONTAINER, null, 0);
            runner.stop("j-1");
            return content("#!/bin/bash\n");
        });

        BootstrapRunner.Outcome outcome = runner.run(bootstrap(null, action("s3://bucket/bootstrap/install.sh"))
                .onNode("1-1", "CORE", null), () -> false);

        assertEquals(BootstrapRunner.Outcome.halted(), outcome);
        verify(lifecycle).stopAndRemove(CONTAINER, null, 0);
    }

    @Test
    void thePrimaryNodesFilesAreWrittenBeforeTheFirstActionAndGoBeforeTheImageIsKept() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");

        runner.run(bootstrap(null, action("s3://bucket/bootstrap/install.sh")), () -> false);

        // The actions run as on the primary node, whose files say so.
        assertEquals(List.of("env", "FLOCI_INSTANCE_ROLE=MASTER", "bash", "-c", EmrServerlessSparkRunner.NODE_INFO),
                commands.get(0));
        // A node started from the image writes its own.
        String cleanup = commands.get(2).get(2);
        assertTrue(cleanup.contains(" /mnt/var/lib/info/instance.json ")
                && cleanup.contains(" /mnt/var/lib/instance-controller/extraInstanceData.json;"), cleanup);
    }

    @Test
    void filesThatCannotBeWrittenEndTheBootstrapBeforeAnyActionRuns() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 1, "",
                "mkdir: cannot create directory '/mnt/var': Permission denied\n");

        BootstrapRunner.Outcome outcome = runner.run(bootstrap(null, action("s3://bucket/bootstrap/install.sh")),
                () -> false);

        assertEquals(BootstrapRunner.Outcome.couldNotRun("Could not write the primary node's "
                + "/mnt/var/lib/info/instance.json: mkdir: cannot create directory '/mnt/var': Permission denied"),
                outcome);
        assertEquals(1, commands.size());
        verify(lifecycle, never()).commit(any(), any(), any(), any(), any());
    }

    @Test
    void aClusterThatEndsWhileTheTrustStoreIsCopiedRunsNoAction() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");
        AtomicBoolean ended = new AtomicBoolean();
        when(lifecycle.copyJavaTrustStore(CONTAINER)).thenAnswer(copy -> {
            ended.set(true);
            return true;
        });

        BootstrapRunner.Outcome outcome = runner.run(bootstrap(null, action("s3://bucket/bootstrap/install.sh")),
                ended::get);

        assertEquals(BootstrapRunner.Outcome.halted(), outcome);
        assertTrue(commands.isEmpty());
        verify(lifecycle, never()).commit(any(), any(), any(), any(), any());
        verify(lifecycle).stopAndRemove(CONTAINER, null, 0);
    }

    @Test
    void imagesOfClustersThatAreGoneAreRemovedAndTheOthersKept() {
        String goneId = "sha256:" + "3".repeat(64);
        Image kept = mock(Image.class);
        when(kept.getId()).thenReturn(IMAGE_ID);
        Image gone = mock(Image.class);
        when(gone.getId()).thenReturn(goneId);
        when(docker.listImagesCmd().withLabelFilter(anyMap()).exec()).thenReturn(List.of(kept, gone));

        runner.removeImages(Set.of(IMAGE_ID));

        verify(lifecycle).removeImage(goneId);
        verify(lifecycle, never()).removeImage(IMAGE_ID);
    }

    // Catches: an image that does not name its data directory, which any other Floci on the port then removes.
    @Test
    void theImageCarriesTheIdOfTheDataDirectory(@TempDir Path directory) {
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        StateDirectories.start(config, Set.of("emr"));
        String id = StateDirectoryId.of(config).orElseThrow();
        ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "", "");

        runner.run(bootstrap(null, action("s3://bucket/bootstrap/install.sh")), () -> false);

        verify(lifecycle).commit(eq(CONTAINER), anyString(), eq("j-1"), eq("hadoop"),
                argThat(labels -> id.equals(labels.get(ContainerStorageHelper.STATE_LABEL))));
    }

    // Catches: a start on the same port that removes the images of the clusters another data directory keeps.
    @Test
    void theImagesAnotherDataDirectoryKeepsStay() {
        Image other = mock(Image.class);
        when(other.getId()).thenReturn(IMAGE_ID);
        when(other.getLabels()).thenReturn(Map.of(ContainerStorageHelper.STATE_LABEL, "0".repeat(32)));
        when(docker.listImagesCmd().withLabelFilter(anyMap()).exec()).thenReturn(List.of(other));

        runner.removeImages(Set.of());

        verify(lifecycle, never()).removeImage(anyString());
    }

    @Test
    void sudoDropsItsOptionsAndRunsItsCommandAsItIs(@TempDir Path directory) throws Exception {
        Path sudo = directory.resolve("sudo");
        Files.writeString(sudo, EmrServerlessSparkRunner.SUDO + "\n");

        BootstrapProcess.Result ended = BootstrapProcess.run(new ProcessBuilder("bash", sudo.toString(), "-E", "-u",
                "root", "--", "GREETING=hello", "sh", "-c", "printf '%s %s|' \"$GREETING\" \"$1\"", "sh", "two words"));

        assertEquals(new BootstrapProcess.Result(0, "hello two words|"), ended);
    }

    @Test
    void awsGivesACliTooOldToReadAwsEndpointUrlFlocisEndpointAheadOfTheCommandsOwn(@TempDir Path directory)
            throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path image = Files.createDirectory(directory.resolve("image"));
        Path aws = FakeAwsCli.wrapper(bin);
        FakeAwsCli.write(image, "1.18.147");
        String path = bin + ":" + image + ":/usr/bin:/bin";

        // The emr-6.x images' CLI, and a command's own --endpoint-url after Floci's, which the CLI takes.
        assertEquals(new BootstrapProcess.Result(0, "--endpoint-url|http://floci:4566|s3|cp|s3://bucket/a key|/tmp/|"),
                BootstrapProcess.run(FakeAwsCli.command(List.of(aws.toString(), "s3", "cp", "s3://bucket/a key",
                        "/tmp/"), path, "http://floci:4566", directory)));
        assertEquals(new BootstrapProcess.Result(0,
                        "--endpoint-url|http://floci:4566|s3|ls|--endpoint-url|http://other:4566|"),
                BootstrapProcess.run(FakeAwsCli.command(List.of(aws.toString(), "s3", "ls", "--endpoint-url",
                        "http://other:4566"), path, "http://floci:4566", directory)));
        // Its version is asked once, and kept.
        assertEquals(1, FakeAwsCli.asked(image));
        // Without the variable, the command runs as it is, and no version is asked.
        Path unasked = Files.createDirectory(directory.resolve("unasked"));
        FakeAwsCli.write(unasked, "1.18.147");
        assertEquals(new BootstrapProcess.Result(0, "s3|ls|"), BootstrapProcess.run(FakeAwsCli.command(
                List.of(aws.toString(), "s3", "ls"), bin + ":" + unasked + ":/usr/bin:/bin", null, directory)));
        assertEquals(0, FakeAwsCli.asked(unasked));
    }

    @Test
    void awsRunsACliThatReadsAwsEndpointUrlAsItIsSoAServicesOwnEndpointStillWins(@TempDir Path directory)
            throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path aws = FakeAwsCli.wrapper(bin);
        // "Configure the endpoint URL ... via an environment variable" came in 1.29.0 and 2.13.0.
        for (String version : List.of("1.28.9", "2.12.7", "1.29.0", "2.13.0", "2.38.0")) {
            Path image = Files.createDirectory(directory.resolve(version));
            FakeAwsCli.write(image, version);
            String expected = version.equals("1.28.9") || version.equals("2.12.7")
                    ? "--endpoint-url|http://floci:4566|s3|ls|" : "s3|ls|";

            assertEquals(new BootstrapProcess.Result(0, expected), BootstrapProcess.run(FakeAwsCli.command(
                    List.of(aws.toString(), "s3", "ls"), bin + ":" + image + ":/usr/bin:/bin", "http://floci:4566",
                    directory)), version);
        }
    }

    @Test
    void awsRunsTheAwsTheShellWouldPickAfterItself(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path aws = FakeAwsCli.wrapper(bin);
        Path image = Files.createDirectory(directory.resolve("image"));
        FakeAwsCli.write(image, "2.38.0");
        Path work = Files.createDirectory(directory.resolve("work"));
        Path here = Files.writeString(work.resolve("aws"), "#!/bin/sh\nprintf 'here|'\nprintf '%s|' \"$@\"\n");
        assertTrue(here.toFile().setExecutable(true));
        Path folders = Files.createDirectory(directory.resolve("folders"));
        Files.createDirectory(folders.resolve("aws"));

        // Itself under another spelling, and a folder named aws, are passed over.
        assertEquals(new BootstrapProcess.Result(0, "s3|ls|"), BootstrapProcess.run(FakeAwsCli.command(
                List.of(aws.toString(), "s3", "ls"), bin + "/.:" + folders + ":" + image + ":/usr/bin:/bin",
                "http://floci:4566", directory)));
        // An empty entry is the working directory, as for the shell.
        ProcessBuilder empty = FakeAwsCli.command(List.of(aws.toString(), "s3", "ls"),
                bin + "::" + image + ":/usr/bin:/bin", null, directory);
        assertEquals(new BootstrapProcess.Result(0, "here|s3|ls|"),
                BootstrapProcess.run(empty.directory(work.toFile())));
        // With no other aws on the PATH, it is missing, as it would be without Floci's.
        assertEquals(new BootstrapProcess.Result(127, "aws: command not found\n"), BootstrapProcess.run(
                FakeAwsCli.command(List.of(aws.toString(), "s3", "ls"), bin.toString(), "http://floci:4566",
                        directory)));
    }

    @Test
    void eachActionFindsFlocisSudoAndAwsWhichGoBeforeTheImageIsKept(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, CONTAINER, 0, "installed\n", "");
        runner.run(bootstrap(null, action("s3://bucket/bootstrap/install.sh")), () -> false);
        String action = commands.get(1).get(2);
        Path bin = directory.resolve("bin");
        Path image = Files.createDirectory(directory.resolve("image"));
        FakeAwsCli.write(image, "1.18.147");

        // The action's lines that write them and put them first on its PATH, in a folder of the test's.
        int start = action.indexOf("mkdir -p /tmp/floci-bin");
        int end = action.indexOf("\n", action.indexOf("export PATH=\"/tmp/floci-bin:$PATH\"", start));
        String lines = FakeAwsCli.forHost(action.substring(start, end)
                .replace("/tmp/floci-bin", bin.toString()), bin);
        ProcessBuilder shell = FakeAwsCli.command(List.of("bash", "-c",
                lines + "\nsudo -u hadoop aws s3 cp s3://bucket/key /tmp/"), image + ":/usr/bin:/bin",
                "http://floci:4566", directory);
        assertEquals(new BootstrapProcess.Result(0, "--endpoint-url|http://floci:4566|s3|cp|s3://bucket/key|/tmp/|"),
                BootstrapProcess.run(shell));
        // Both go, with the versions it kept, before the container is kept as the image.
        String cleanup = commands.get(commands.size() - 1).get(2);
        assertTrue(cleanup.startsWith("rm -f /tmp/floci-bin/sudo /tmp/floci-bin/aws /tmp/floci-aws-cli-* "), cleanup);
        assertTrue(cleanup.contains("; rmdir /tmp/floci-bin;"), cleanup);
    }

    // The files an action's output is gzipped into while it runs, in the temporary directory.
    private static Set<Path> bootstrapFiles() throws IOException {
        try (Stream<Path> files = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return files.filter(file -> file.getFileName().toString().startsWith("floci-emr-bootstrap-"))
                    .collect(Collectors.toSet());
        }
    }

    private void script(String bucket, String key) {
        S3Object object = content("#!/bin/bash\necho installed\n");
        when(s3.getObject(bucket, key)).thenReturn(object);
    }

    private static S3Object content(String script) {
        S3Object object = mock(S3Object.class);
        when(object.getData()).thenReturn(script.getBytes(StandardCharsets.UTF_8));
        return object;
    }

    private static BootstrapRunner.Action action(String path, String... args) {
        return new BootstrapRunner.Action(path.substring(path.lastIndexOf('/') + 1), path, List.of(args));
    }

    private static BootstrapRunner.Bootstrap bootstrap(String logFolder, BootstrapRunner.Action... actions) {
        return new BootstrapRunner.Bootstrap("j-1", ACCOUNT, REGION, "emr-7.5.0", null, null,
                "arn:aws:iam::" + ACCOUNT + ":role/emr-ec2", List.of(actions), logFolder);
    }
}
