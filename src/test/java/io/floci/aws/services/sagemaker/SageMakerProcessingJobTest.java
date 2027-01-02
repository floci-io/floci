package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.WaitContainerCmd;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.WaitResponse;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.SageMakerProcessingRunner.Outcome;
import io.floci.aws.services.sagemaker.model.SageMakerProcessingJob;
import io.floci.aws.testing.DockerArchiveUploadFixture;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static io.floci.aws.testing.TarFixtures.directory;
import static io.floci.aws.testing.TarFixtures.file;
import static io.floci.aws.testing.TarFixtures.hardLink;
import static io.floci.aws.testing.TarFixtures.symlink;
import static io.floci.aws.testing.TarFixtures.tar;
import static io.floci.aws.testing.TarFixtures.untar;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The processing job operations with their runner, on a fake Docker and the real S3. */
class SageMakerProcessingJobTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String CONTAINER = "container";
    private static final String ROLE = "arn:aws:iam::000000000000:role/processing";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final DockerClient docker = mock(DockerClient.class);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final EcrRegistryManager ecrRegistry = mock(EcrRegistryManager.class);
    private final AccountAwareStorageBackend<SageMakerProcessingJob> store =
            AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final DockerArchiveUploadFixture staged = new DockerArchiveUploadFixture(docker, CONTAINER);
    private final Map<String, byte[]> containerFiles = new ConcurrentHashMap<>();
    private volatile boolean running;
    private volatile int exitCode;
    private final CompletableFuture<WaitContainerResultCallback> watch = new CompletableFuture<>();
    private S3Service s3;
    private SageMakerProcessingRunner runner;
    private SageMakerProcessingService service;

    @BeforeEach
    void setUp(@TempDir Path directory) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().network()).thenReturn(Optional.empty());
        when(config.services().sagemaker().dockerNetwork()).thenReturn(Optional.empty());
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().logMaxSize()).thenReturn("10m");
        when(config.docker().logMaxFile()).thenReturn("3");
        when(config.port()).thenReturn(4566);

        when(lifecycle.getDockerClient()).thenReturn(docker);
        when(lifecycle.create(any())).thenReturn(CONTAINER);
        when(lifecycle.lastLogLines(eq(CONTAINER), anyInt(), any())).thenReturn("");
        when(ecrRegistry.rewriteImageUri(anyString())).thenAnswer(rewrite -> rewrite.getArgument(0));
        when(lifecycle.getStreamingDockerClient()).thenReturn(docker);
        WaitContainerCmd wait = mock(WaitContainerCmd.class);
        when(docker.waitContainerCmd(CONTAINER)).thenReturn(wait);
        when(wait.exec(any())).thenAnswer(watching -> {
            WaitContainerResultCallback callback = watching.getArgument(0);
            if (!running) {
                callback.onNext(exited(exitCode));
            }
            watch.complete(callback);
            return callback;
        });
        when(lifecycle.stop(eq(CONTAINER), anyInt())).thenAnswer(stopping -> {
            watch.join().onNext(exited(137));
            return true;
        });
        when(docker.copyArchiveFromContainerCmd(eq(CONTAINER), anyString())).thenAnswer(copy -> {
            CopyArchiveFromContainerCmd command = mock(CopyArchiveFromContainerCmd.class);
            byte[] archive = containerFiles.get(copy.<String>getArgument(1));
            if (archive == null) {
                when(command.exec()).thenThrow(new NotFoundException("no such file"));
            } else {
                when(command.exec()).thenReturn(new ByteArrayInputStream(archive));
            }
            return command;
        });
        containersOnDocker(List.of());

        s3 = spy(SageMakerTrainingRunnerTest.channelStorage(directory));
        LaunchedContainerAwsEnv awsEnv = mock(LaunchedContainerAwsEnv.class);
        when(awsEnv.sdkBaselineEnv(anyString(), any(), any(), anyString()))
                .thenReturn(List.of("AWS_REGION=" + REGION, "AWS_ENDPOINT_URL=http://floci:4566"));
        runner = new SageMakerProcessingRunner(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycle, mock(ContainerLogStreamer.class), awsEnv,
                new SageMakerProcessingFiles(lifecycle, s3, mapper), mock(SageMakerGpuResolver.class), ecrRegistry,
                config, mapper);
        service = new SageMakerProcessingService(store, new RegionResolver(REGION, ACCOUNT), mapper, s3,
                runner, Clock.systemUTC());
    }

    @AfterEach
    void stopRunner() {
        runner.stopManagedContainers();
    }

    @Test
    void aJobReadsItsInputsRunsAndUploadsItsOutputs() throws IOException {
        s3.putObject("bucket", "in/", new byte[0], null, Map.of());
        s3.putObject("bucket", "in/numbers.txt", bytes("1 2"), null, Map.of());
        s3.putObject("bucket", "in/nested/", new byte[0], null, Map.of());
        s3.putObject("bucket", "in/nested/more.txt", bytes("3"), null, Map.of());
        containerFiles.put("/opt/ml/processing/output", tar(
                directory("output/"), file("output/total.txt", "6"), file("output/part/0.csv", "a,b")));
        containerFiles.put("/opt/ml/output/message", tar(file("message", "6 rows")));
        ObjectNode request = request("job");
        request.putObject("Environment").put("MODE", "fast").put("AWS_REGION", "eu-west-1");
        input(request, "s3://bucket/in/");
        output(request, "s3://bucket/out");

        assertEquals("arn:aws:sagemaker:us-east-1:000000000000:processing-job/job",
                service.createProcessingJob(request, REGION).path("ProcessingJobArn").asString());
        JsonNode job = ended("job");

        assertEquals("Completed", job.path("ProcessingJobStatus").asString());
        assertEquals("6 rows", job.path("ExitMessage").asString());
        assertFalse(job.has("FailureReason"));
        assertFalse(job.path("ProcessingInputs").path(0).path("AppManaged").asBoolean(true));
        assertEquals(86_400, job.path("StoppingCondition").path("MaxRuntimeInSeconds").asInt());
        assertTrue(job.path("ProcessingEndTime").asDouble() >= job.path("ProcessingStartTime").asDouble());
        assertEquals("6", object("out/total.txt"));
        assertEquals("a,b", object("out/part/0.csv"));

        ContainerSpec spec = launched();
        assertNull(spec.entrypoint());
        assertNull(spec.cmd());
        assertEquals(List.of("MODE=fast", "AWS_REGION=us-east-1", "AWS_ENDPOINT_URL=http://floci:4566"),
                spec.env().subList(0, 3));
        assertFalse(spec.env().contains("AWS_REGION=eu-west-1"));
        Map<String, byte[]> files = untar(staged.completed.getFirst());
        assertArrayEquals(bytes("1 2"), files.get("opt/ml/processing/input/numbers.txt"));
        assertArrayEquals(bytes("3"), files.get("opt/ml/processing/input/nested/more.txt"));
        assertTrue(files.containsKey("opt/ml/processing/input/nested/"));
        assertTrue(files.containsKey("opt/ml/processing/output/"));
        JsonNode hosts = mapper.readTree(files.get("opt/ml/config/resourceconfig.json"));
        assertEquals("algo-1", hosts.path("current_host").asString());
        assertEquals("algo-1", hosts.at("/hosts/0").asString());
        JsonNode config = mapper.readTree(files.get("opt/ml/config/processingjobconfig.json"));
        assertEquals("job", config.path("ProcessingJobName").asString());
        assertTrue(config.at("/AppSpecification/ContainerEntrypoint").isNull());
        assertEquals("fast", config.at("/Environment/MODE").asString());
        assertEquals("eu-west-1", job.at("/Environment/AWS_REGION").asString());
        assertEquals("FullyReplicated", config.at("/ProcessingInputs/0/S3Input/S3DataDistributionType").asString());
        assertTrue(config.at("/ProcessingOutputConfig/KmsKeyId").isNull());
        verify(lifecycle).stopAndRemove(eq(CONTAINER), any(), anyInt());
    }

    @Test
    void theRequestReplacesTheEntrypointAndTheArgumentsOfTheImageEachOnItsOwn() throws IOException {
        ObjectNode request = request("job");
        ((ObjectNode) request.path("AppSpecification")).putArray("ContainerArguments").add("--rows").add("3");

        service.createProcessingJob(request, REGION);
        ended("job");

        assertNull(launched().entrypoint());
        assertEquals(List.of("--rows", "3"), launched().cmd());
    }

    @Test
    void anEcrImageIsPulledFromTheRegistryOfFloci() {
        when(ecrRegistry.rewriteImageUri("000000000000.dkr.ecr.us-east-1.amazonaws.com/prepare:1"))
                .thenReturn("registry.floci/prepare:1");
        ObjectNode request = request("job");
        ((ObjectNode) request.path("AppSpecification"))
                .put("ImageUri", "000000000000.dkr.ecr.us-east-1.amazonaws.com/prepare:1");

        service.createProcessingJob(request, REGION);
        JsonNode job = ended("job");

        assertEquals("registry.floci/prepare:1", launched().image());
        assertEquals("000000000000.dkr.ecr.us-east-1.amazonaws.com/prepare:1",
                job.at("/AppSpecification/ImageUri").asString());
    }

    @Test
    void anOutputLeavesOutSymbolicLinksAndReadsEachNameOfAHardLinkedFile() throws IOException {
        containerFiles.put("/opt/ml/processing/output", tar(file("output/a.txt", "x"),
                hardLink("output/b.txt", "output/a.txt"), symlink("output/c.txt", "a.txt")));
        containerFiles.put("/opt/ml/processing/output/b.txt", tar(file("b.txt", "x")));
        ObjectNode request = request("job");
        output(request, "s3://bucket/out/");

        service.createProcessingJob(request, REGION);

        assertEquals("Completed", ended("job").path("ProcessingJobStatus").asString());
        assertEquals(List.of("out/a.txt", "out/b.txt"), keys("out/"));
        assertEquals("x", object("out/b.txt"));
    }

    @Test
    void aFailedContainerFailsTheJobWithItsLogAndUploadsNothing() throws IOException {
        exitCode = 3;
        when(lifecycle.lastLogLines(eq(CONTAINER), anyInt(), any())).thenReturn("x".repeat(2000) + "ValueError: bad");
        containerFiles.put("/opt/ml/processing/output", tar(file("output/partial.txt", "x")));
        containerFiles.put("/opt/ml/output/message", tar(file("message", "row 7 is bad")));
        ObjectNode request = request("job");
        output(request, "s3://bucket/out");

        service.createProcessingJob(request, REGION);
        JsonNode job = ended("job");

        assertEquals("Failed", job.path("ProcessingJobStatus").asString());
        String reason = job.path("FailureReason").asString();
        assertTrue(reason.startsWith("AlgorithmError: Container exited with code 3: x"), reason);
        assertTrue(reason.endsWith("ValueError: bad"), reason);
        assertEquals(1024, reason.length());
        assertEquals("row 7 is bad", job.path("ExitMessage").asString());
        assertEquals(List.of(), keys("out"));
    }

    @Test
    void theExitMessageIsCutBetweenCharactersAndMustBeUtf8() throws IOException {
        containerFiles.put("/opt/ml/output/message", tar(file("message", "x" + "é".repeat(600))));
        service.createProcessingJob(request("long"), REGION);
        assertEquals("x" + "é".repeat(511), ended("long").path("ExitMessage").asString());

        containerFiles.put("/opt/ml/output/message", tar(
                file("message", new byte[]{(byte) 0xff, (byte) 0xfe})));
        service.createProcessingJob(request("binary"), REGION);
        JsonNode job = ended("binary");
        assertEquals("Failed", job.path("ProcessingJobStatus").asString());
        assertThat(job.path("FailureReason").asString(), containsString("ClientError"));
    }

    @Test
    void aMissingOutputBucketFailsTheJob() throws IOException {
        containerFiles.put("/opt/ml/processing/output", tar(file("output/a.txt", "x")));
        ObjectNode request = request("job");
        output(request, "s3://missing/out");

        service.createProcessingJob(request, REGION);
        JsonNode job = ended("job");

        assertEquals("Failed", job.path("ProcessingJobStatus").asString());
        assertThat(job.path("FailureReason").asString(), containsString("s3://missing/out"));
    }

    @Test
    void twoInputsThatMeetInOneFileFailTheJobBeforeItStarts() {
        s3.putObject("bucket", "a/same.txt", bytes("1"), null, Map.of());
        s3.putObject("bucket", "b/same.txt", bytes("2"), null, Map.of());
        ObjectNode request = request("job");
        input(request, "s3://bucket/a/");
        input(request, "s3://bucket/b/");

        service.createProcessingJob(request, REGION);

        assertThat(ended("job").path("FailureReason").asString(),
                containsString("/opt/ml/processing/input/same.txt"));
        verify(lifecycle, never()).startCreated(anyString(), any());
    }

    @Test
    void aFileWhereAnotherFileNeedsAFolderFailsTheJobBeforeItStarts() {
        s3.putObject("bucket", "in/a", bytes("1"), null, Map.of());
        s3.putObject("bucket", "in/a/b/c.txt", bytes("2"), null, Map.of());
        ObjectNode request = request("job");
        input(request, "s3://bucket/in/");

        service.createProcessingJob(request, REGION);

        assertEquals("An S3 object maps to /opt/ml/processing/input/a, which is also a folder that the job needs",
                ended("job").path("FailureReason").asString());
        verify(lifecycle, never()).startCreated(anyString(), any());
    }

    @Test
    void aFolderMarkerGivesWayToAFileOfTheSameName() throws IOException {
        s3.putObject("bucket", "in/a", bytes("1"), null, Map.of());
        s3.putObject("bucket", "in/a/", new byte[0], null, Map.of());
        s3.putObject("bucket", "in/a/b/", new byte[0], null, Map.of());
        s3.putObject("bucket", "in/c/", new byte[0], null, Map.of());
        ObjectNode request = request("job");
        input(request, "s3://bucket/in/");

        service.createProcessingJob(request, REGION);

        assertEquals("Completed", ended("job").path("ProcessingJobStatus").asString());
        assertEquals(Set.of("opt/ml/processing/input/", "opt/ml/processing/input/a", "opt/ml/processing/input/c/"),
                untar(staged.completed.getFirst()).keySet().stream()
                        .filter(name -> name.startsWith("opt/ml/processing/")).collect(Collectors.toSet()));
    }

    @Test
    void aStopDuringTheDownloadEndsTheJobBeforeItStarts() {
        s3.putObject("bucket", "in/a.txt", bytes("1"), null, Map.of());
        doAnswer(read -> {
            stop("job");
            return read.callRealMethod();
        }).when(s3).openObject("bucket", "in/a.txt", null);
        ObjectNode request = request("job");
        input(request, "s3://bucket/in/");

        service.createProcessingJob(request, REGION);
        JsonNode job = ended("job");

        assertEquals("Stopped", job.path("ProcessingJobStatus").asString());
        assertFalse(job.has("FailureReason"));
        assertFalse(job.has("ProcessingStartTime"));
        verify(lifecycle, never()).startCreated(anyString(), any());
        verify(lifecycle).stopAndRemove(eq(CONTAINER), any(), anyInt());
    }

    @Test
    void aStopWhileTheContainerRunsKeepsItsExitMessage() throws IOException {
        running = true;
        containerFiles.put("/opt/ml/output/message", tar(file("message", "half done")));
        containerFiles.put("/opt/ml/processing/output", tar(file("output/a.txt", "x")));
        ObjectNode request = request("job");
        output(request, "s3://bucket/out");
        service.createProcessingJob(request, REGION);
        watch.orTimeout(5, TimeUnit.SECONDS).join();

        stop("job");
        stop("job");
        JsonNode job = ended("job");

        assertEquals("Stopped", job.path("ProcessingJobStatus").asString());
        assertFalse(job.has("FailureReason"));
        assertEquals("half done", job.path("ExitMessage").asString());
        assertEquals(List.of(), keys("out"));
        AwsException refused = assertThrows(AwsException.class, () -> stop("job"));
        assertEquals("ValidationException", refused.getErrorCode());
        assertThat(refused.getMessage(), containsString("Stopped"));
    }

    @Test
    void aStopEndsTheJobWhenItsExitMessageCannotBeRead() {
        running = true;
        doThrow(new DockerException("no space left", 500))
                .when(docker).copyArchiveFromContainerCmd(CONTAINER, "/opt/ml/output/message");
        service.createProcessingJob(request("job"), REGION);
        verify(lifecycle, timeout(5000)).startCreated(eq(CONTAINER), any());

        stop("job");

        assertEquals("Stopped", ended("job").path("ProcessingJobStatus").asString());
        assertFalse(describe("job").has("ExitMessage"));
    }

    @Test
    void aStopDuringTheUploadEndsTheJobStopped() throws IOException {
        containerFiles.put("/opt/ml/processing/output", tar(file("output/a.txt", "x"), file("output/b.txt", "y")));
        doAnswer(put -> {
            Object stored = put.callRealMethod();
            stop("job");
            return stored;
        }).when(s3).putObjectFromStream(eq("bucket"), eq("out/a.txt"), any(), any(), any());
        ObjectNode request = request("job");
        output(request, "s3://bucket/out");

        service.createProcessingJob(request, REGION);

        assertEquals("Stopped", ended("job").path("ProcessingJobStatus").asString());
        assertEquals(List.of("out/a.txt"), keys("out"));
    }

    @Test
    void anExitWhileTheContainerIsWatchedEndsTheJob() {
        running = true;
        service.createProcessingJob(request("job"), REGION);
        WaitContainerResultCallback callback = watch.orTimeout(5, TimeUnit.SECONDS).join();

        callback.onNext(exited(3));
        JsonNode job = ended("job");

        assertEquals("Failed", job.path("ProcessingJobStatus").asString());
        assertEquals("AlgorithmError: Container exited with code 3", job.path("FailureReason").asString());
        verify(lifecycle, never()).stop(anyString(), anyInt());
    }

    @Test
    void aContainerRemovedByAnyoneElseFailsTheJob() {
        running = true;
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd(CONTAINER)).thenReturn(inspect);
        when(inspect.exec()).thenThrow(new NotFoundException("No such container"));
        service.createProcessingJob(request("job"), REGION);

        watch.orTimeout(5, TimeUnit.SECONDS).join().onError(new IOException("closed"));
        JsonNode job = ended("job");

        assertEquals("Failed", job.path("ProcessingJobStatus").asString());
        assertThat(job.path("FailureReason").asString(), containsString("No such container"));
    }

    @Test
    void aJobPastItsMaxRuntimeIsStopped() {
        running = true;
        ObjectNode request = request("job");
        request.putObject("StoppingCondition").put("MaxRuntimeInSeconds", 1);

        service.createProcessingJob(request, REGION);

        JsonNode job = ended("job");
        assertEquals("Stopped", job.path("ProcessingJobStatus").asString());
        assertFalse(job.has("FailureReason"));
        verify(lifecycle).stop(eq(CONTAINER), anyInt());
    }

    @Test
    void aResetEndsTheRunAndALateOutcomeDoesNotReachAJobOfTheSameName() {
        running = true;
        service.createProcessingJob(request("job"), REGION);
        verify(lifecycle, timeout(5000)).startCreated(eq(CONTAINER), any());
        SageMakerProcessingJob old = store.get("us-east-1::job").orElseThrow();

        runner.stopManagedContainers();
        assertEquals("InProgress", describe("job").path("ProcessingJobStatus").asString());
        store.delete("us-east-1::job");
        runner.clear();
        runner.afterReset();
        service.createProcessingJob(request("job"), REGION);
        service.jobEnded(old, Outcome.failed(null, "late"));

        assertEquals("InProgress", describe("job").path("ProcessingJobStatus").asString());
        ArgumentCaptor<ContainerSpec> specs = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycle, timeout(5000).times(2)).create(specs.capture());
        assertEquals(2, specs.getAllValues().stream().map(ContainerSpec::name).distinct().count());
    }

    @Test
    void aContainerAResetCouldNotRemoveIsRemovedByTheNextJob() {
        running = true;
        service.createProcessingJob(request("job"), REGION);
        verify(lifecycle, timeout(5000)).startCreated(eq(CONTAINER), any());
        String generation = launched().labels().get(SageMakerProcessingRunner.RUN_LABEL);
        containersOnDocker(List.of(container("left", generation)));

        runner.stopManagedContainers();
        verify(lifecycle, never()).removeIfExistsStrict(anyString(), anyBoolean());
        store.delete("us-east-1::job");
        runner.afterReset();
        service.createProcessingJob(request("job"), REGION);

        verify(lifecycle, timeout(5000)).removeIfExistsStrict("left", true);
    }

    @Test
    void aJobThatCannotBeStartedDuringATeardownIsNotKept() {
        runner.stopManagedContainers();

        AwsException refused = assertThrows(AwsException.class,
                () -> service.createProcessingJob(request("job"), REGION));

        assertEquals("ServiceUnavailable", refused.getErrorCode());
        assertEquals(503, refused.getHttpStatus());
        assertTrue(store.get("us-east-1::job").isEmpty());
        runner.afterReset();
        service.createProcessingJob(request("job"), REGION);
        assertEquals("Completed", ended("job").path("ProcessingJobStatus").asString());
    }

    @Test
    void aPurgeStopsOnlyTheContainersOfTheAccount() {
        running = true;
        service.createProcessingJob(request("job"), REGION);
        verify(lifecycle, timeout(5000)).startCreated(eq(CONTAINER), any());

        runner.purgeAccount("111111111111");
        verify(lifecycle, never()).stopAndRemove(anyString(), any(), anyInt());
        runner.purgeAccount(ACCOUNT);
        verify(lifecycle).stopAndRemove(eq(CONTAINER), any(), anyInt());
    }

    @Test
    void aRestartEndsTheJobsOfEveryAccountThatWereUnderWay() {
        store.putForAccount(ACCOUNT, "us-east-1::running", stored("running", "InProgress"));
        store.putForAccount("111111111111", "us-east-1::stopping", stored("stopping", "Stopping"));
        store.putForAccount("111111111111", "us-east-1::done", stored("done", "Completed"));
        Container leftover = container("left", "another-process");
        Container endpoint = container("endpoint", null);
        containersOnDocker(List.of(leftover, endpoint));

        service.finishInterruptedJobs();

        SageMakerProcessingJob failed = store.getForAccount(ACCOUNT, "us-east-1::running").orElseThrow();
        assertEquals("Failed", failed.processingJobStatus);
        assertThat(failed.failureReason, containsString("restarted"));
        assertTrue(failed.processingEndTime > 0);
        assertEquals("Stopped", store.getForAccount("111111111111", "us-east-1::stopping").orElseThrow()
                .processingJobStatus);
        assertEquals(0, store.getForAccount("111111111111", "us-east-1::done").orElseThrow().processingEndTime);
        verify(lifecycle, timeout(5000)).removeIfExistsStrict("left", true);
        verify(lifecycle, never()).removeIfExistsStrict("endpoint", true);
    }

    @Test
    void aNameIsUsedOnceEvenAfterItsJobEnded() {
        service.createProcessingJob(request("job"), REGION);
        ended("job");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.createProcessingJob(request("job"), REGION));

        assertEquals("ResourceInUse", refused.getErrorCode());
        assertEquals("Job name must be unique within an AWS account and region, and a job with this name already "
                + "exists (arn:aws:sagemaker:us-east-1:000000000000:processing-job/job)", refused.getMessage());
    }

    @Test
    void unknownJobsAreAnsweredAsAwsWordsThem() {
        ObjectNode unknown = mapper.createObjectNode().put("ProcessingJobName", "none");

        assertEquals("Could not find requested job with name: none", assertThrows(AwsException.class,
                () -> service.describeProcessingJob(unknown, REGION)).getMessage());
        assertEquals("Could not find job to update with name: none", assertThrows(AwsException.class,
                () -> service.stopProcessingJob(unknown, REGION)).getMessage());
    }

    @Test
    void anInputWithoutObjectsIsRefused() {
        ObjectNode request = request("job");
        input(request, "s3://bucket/none/");
        assertEquals(noObjects("bucket"), refusal(request));

        ObjectNode missing = request("job");
        input(missing, "s3://missing/none/");
        assertEquals(noObjects("missing"), refusal(missing));
    }

    private static String noObjects(String bucket) {
        return "No S3 objects found under S3 URL \"s3://" + bucket + "/none/\" given in input data source. Please "
                + "ensure that the bucket exists in the selected region (us-east-1), that objects exist under that S3 "
                + "prefix, and that the role \"" + ROLE + "\" has \"s3:ListBucket\" permissions on bucket \""
                + bucket + "\".";
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            /ProcessingInputs/0/S3Input                | S3DataType          | "ManifestFile"   | ManifestFile is not supported
            /ProcessingInputs/0/S3Input                | S3InputMode         | "Pipe"           | Pipe is not supported
            /ProcessingInputs/0/S3Input                | S3CompressionType   | "Gzip"           | can only be used with
            /ProcessingInputs/0/S3Input                | S3Uri               | "https://b/k"    | must be an s3:// location
            /ProcessingInputs/0/S3Input                | LocalPath           | "/opt/ml/model"  | begins with /opt/ml/processing/
            /ProcessingInputs/0/S3Input                | LocalPath           | "/opt/ml/processing/../x" | begins with
            /ProcessingInputs/0/S3Input                | LocalPath           | null             | LocalPath is required
            /ProcessingInputs/0                        | DatasetDefinition   | {}               | exactly one of S3Input
            /ProcessingOutputConfig/Outputs/0/S3Output | S3UploadMode        | "Continuous"     | Continuous is not supported
            /ProcessingOutputConfig/Outputs/0          | S3Output            | null             | exactly one of S3Output
            /ProcessingResources/ClusterConfig         | InstanceCount       | 2                | InstanceCount must be 1
            /ProcessingResources/ClusterConfig         | InstanceType        | null             | exactly one of InstanceType
            /ProcessingResources/ClusterConfig         | SelectedInstanceCount | 1              | read-only
            /ProcessingResources/ClusterConfig         | VolumeSizeInGB      | 0                | Member must have value greater than or equal to 1
            """)
    void whatAJobCannotDoIsRefused(String holder, String member, String value, String message) {
        s3.putObject("bucket", "in/a.txt", bytes("1"), null, Map.of());
        ObjectNode request = request("job");
        input(request, "s3://bucket/in/");
        output(request, "s3://bucket/out");
        ((ObjectNode) request.at(holder)).set(member, mapper.readTree(value));

        assertThat(refusal(request), containsString(message));
        verify(lifecycle, never()).create(any());
    }

    @Test
    void anApplicationThatMovesItsOwnDataGetsNoCopies() throws IOException {
        ObjectNode request = request("job");
        input(request, "s3://bucket/none/");
        output(request, "s3://bucket/out");
        ((ObjectNode) request.at("/ProcessingInputs/0")).put("AppManaged", true);
        ((ObjectNode) request.at("/ProcessingOutputConfig/Outputs/0")).put("AppManaged", true);
        containerFiles.put("/opt/ml/processing/output", tar(file("output/a.txt", "x")));

        service.createProcessingJob(request, REGION);

        assertEquals("Completed", ended("job").path("ProcessingJobStatus").asString());
        assertEquals(List.of(), keys("out"));
        assertFalse(untar(staged.completed.getFirst()).containsKey("opt/ml/processing/input/"));
    }

    @Test
    void instancePreferencesRunOnTheFirstTypeOnceTheJobStarted() {
        ObjectNode request = request("job");
        ObjectNode cluster = (ObjectNode) request.at("/ProcessingResources/ClusterConfig");
        cluster.remove("InstanceType");
        cluster.putArray("InstancePreferences").addObject().put("InstanceType", "ml.m5.xlarge");
        assertThat(refusal(request), containsString("InstanceCount must be given either once"));
        cluster.put("InstanceCount", 1);

        service.createProcessingJob(request, REGION);
        JsonNode answered = ended("job").at("/ProcessingResources/ClusterConfig");

        assertEquals("ml.m5.xlarge", answered.path("SelectedInstanceType").asString());
        assertEquals(1, answered.path("SelectedInstanceCount").asInt());
        assertFalse(answered.has("InstanceType"));
    }

    @Test
    void jobsAreListedByFilterInOrderAndPageByPage() {
        for (int i = 1; i <= 3; i++) {
            SageMakerProcessingJob job = stored("job-" + i, i == 2 ? "Failed" : "Completed");
            job.creationTime = i * 1000L;
            job.lastModifiedTime = (10 - i) * 1000L;
            store.put("us-east-1::job-" + i, job);
        }
        store.put("eu-west-1::elsewhere", stored("elsewhere", "Completed"));
        ObjectNode request = mapper.createObjectNode().put("MaxResults", 2);

        ObjectNode first = service.listProcessingJobs(request, REGION);
        assertEquals(List.of("job-1", "job-2"), names(first));
        ObjectNode next = request.deepCopy().put("NextToken", first.path("NextToken").asString());
        ObjectNode last = service.listProcessingJobs(next, REGION);
        assertEquals(List.of("job-3"), names(last));
        assertFalse(last.has("NextToken"));
        assertEquals("Invalid NextToken.", assertThrows(AwsException.class, () -> service.listProcessingJobs(
                next.deepCopy().put("SortOrder", "Descending"), REGION)).getMessage());

        assertEquals(List.of("job-3", "job-2", "job-1"), names(list("SortOrder", "Descending")));
        assertEquals(List.of("job-1", "job-3", "job-2"), names(list("SortBy", "Status")));
        assertEquals(List.of("job-2"), names(list("StatusEquals", "Failed")));
        assertEquals(List.of("job-3"), names(list("NameContains", "-3")));
        assertEquals(List.of("job-2", "job-3"), names(service.listProcessingJobs(
                mapper.createObjectNode().put("CreationTimeAfter", 2), REGION)));
        assertEquals(List.of("job-3"), names(service.listProcessingJobs(
                mapper.createObjectNode().put("LastModifiedTimeBefore", 8), REGION)));
        assertThat(assertThrows(AwsException.class, () -> service.listProcessingJobs(
                mapper.createObjectNode().put("MaxResults", 0), REGION)).getMessage(),
                containsString("Value '0' at 'maxResults' failed to satisfy constraint"));
    }

    @Test
    void aJobsTagsAreReadAndChangedThroughItsArn() {
        ObjectNode request = request("job");
        request.putArray("Tags").addObject().put("Key", "team").put("Value", "data");
        String arn = service.createProcessingJob(request, REGION).path("ProcessingJobArn").asString();
        ObjectNode tagged = mapper.createObjectNode().put("ResourceArn", arn);
        ObjectNode added = tagged.deepCopy();
        added.putArray("Tags").addObject().put("Key", "stage").put("Value", "dev");
        ObjectNode removed = tagged.deepCopy();
        removed.putArray("TagKeys").add("team");

        service.addTags(added, REGION);
        assertEquals(2, service.listTags(tagged, REGION).path("Tags").size());
        service.deleteTags(removed, REGION);
        ended("job");

        assertEquals(Map.of("stage", "dev"), service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(arn.replace(ACCOUNT, "111111111111")));
        assertThrows(AwsException.class, () -> service.listTags(tagged, "eu-west-1"));
        ObjectNode tooMany = tagged.deepCopy();
        for (int i = 0; i < 50; i++) {
            tooMany.withArray("Tags").addObject().put("Key", "key-" + i).put("Value", "");
        }
        assertEquals("Resource cannot have more than 50 tags",
                assertThrows(AwsException.class, () -> service.addTags(tooMany, REGION)).getMessage());
        assertEquals(Map.of("stage", "dev"), service.storedTags(arn));
    }

    private ObjectNode request(String name) {
        ObjectNode request = mapper.createObjectNode();
        request.put("ProcessingJobName", name);
        request.put("RoleArn", ROLE);
        request.putObject("AppSpecification").put("ImageUri", "busybox:stable");
        request.putObject("ProcessingResources").putObject("ClusterConfig")
                .put("InstanceType", "ml.m5.large").put("VolumeSizeInGB", 1);
        return request;
    }

    private static void input(ObjectNode request, String location) {
        int index = request.withArray("ProcessingInputs").size();
        request.withArray("ProcessingInputs").addObject().put("InputName", "input-" + index).putObject("S3Input")
                .put("S3Uri", location).put("LocalPath", "/opt/ml/processing/input").put("S3DataType", "S3Prefix");
    }

    private static void output(ObjectNode request, String location) {
        request.putObject("ProcessingOutputConfig").putArray("Outputs").addObject().put("OutputName", "output")
                .putObject("S3Output").put("S3Uri", location).put("LocalPath", "/opt/ml/processing/output")
                .put("S3UploadMode", "EndOfJob");
    }

    private SageMakerProcessingJob stored(String name, String status) {
        SageMakerProcessingJob job = new SageMakerProcessingJob();
        job.processingJobName = name;
        job.runId = name;
        job.region = REGION;
        job.processingJobStatus = status;
        return job;
    }

    private String refusal(ObjectNode request) {
        AwsException refused = assertThrows(AwsException.class, () -> service.createProcessingJob(request, REGION));
        assertEquals("ValidationException", refused.getErrorCode());
        return refused.getMessage();
    }

    private void stop(String name) {
        service.stopProcessingJob(mapper.createObjectNode().put("ProcessingJobName", name), REGION);
    }

    private JsonNode describe(String name) {
        return service.describeProcessingJob(mapper.createObjectNode().put("ProcessingJobName", name), REGION);
    }

    private JsonNode ended(String name) {
        return await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(20))
                .until(() -> describe(name), job -> job.has("ProcessingEndTime"));
    }

    private ObjectNode list(String member, String value) {
        return service.listProcessingJobs(mapper.createObjectNode().put(member, value), REGION);
    }

    private static List<String> names(JsonNode answer) {
        List<String> names = new ArrayList<>();
        answer.path("ProcessingJobSummaries").forEach(job -> names.add(job.path("ProcessingJobName").asString()));
        return names;
    }

    private ContainerSpec launched() {
        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycle).create(spec.capture());
        return spec.getValue();
    }

    private String object(String key) {
        return new String(s3.getObject("bucket", key).getData(), StandardCharsets.UTF_8);
    }

    private List<String> keys(String prefix) {
        return s3.listObjects("bucket", prefix, null, 100).stream().map(object -> object.getKey()).toList();
    }

    private void containersOnDocker(List<Container> containers) {
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(list);
        when(list.exec()).thenReturn(containers);
    }

    private static Container container(String id, String run) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.resourceIdentityLabels(
                "sagemaker", id, ACCOUNT, REGION));
        labels.put(ContainerStorageHelper.OWNER_LABEL, "4566");
        if (run != null) {
            labels.put(SageMakerProcessingRunner.RUN_LABEL, run);
        }
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getLabels()).thenReturn(labels);
        return container;
    }

    private static WaitResponse exited(int exitCode) {
        WaitResponse response = mock(WaitResponse.class);
        when(response.getStatusCode()).thenReturn(exitCode);
        return response;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
