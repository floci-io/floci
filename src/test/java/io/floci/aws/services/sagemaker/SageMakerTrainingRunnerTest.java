package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.command.LogContainerCmd;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.SageMakerTrainingRunner.InterruptedContainer;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.TrainingJobResource;
import io.floci.aws.testing.DockerArchiveUploadFixture;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A state reset runs the container teardown, which shuts the worker pool down, then
 * {@code clear()}, and {@code afterReset()} last, even when the wipe or a {@code clear()}
 * failed. Shutdown runs only the teardown.
 */
class SageMakerTrainingRunnerTest {

    @Test
    void teardownStopsThePoolAndAfterResetRestoresIt() {
        SageMakerTrainingRunner runner = runner();
        assertTrue(runner.acceptsWork());

        runner.stopManagedContainers();
        assertFalse(runner.acceptsWork());

        // A reset whose wipe threw skips clear(); afterReset() alone must bring the pool back.
        runner.afterReset();
        assertTrue(runner.acceptsWork());
        runner.afterReset();
        assertTrue(runner.acceptsWork());

        runner.stopManagedContainers();
    }

    @Test
    void trainingJobsSubmittedAfterAResetStillRun() throws InterruptedException {
        SageMakerTrainingRunner runner = runner();
        runner.stopManagedContainers();
        runner.clear();
        runner.afterReset();

        TrainingJobResource job = new TrainingJobResource();
        job.trainingJobName = "after-reset";
        job.trainingJobArn = "arn:aws:sagemaker:us-east-1:000000000000:training-job/after-reset";
        job.region = "us-east-1";
        job.accountId = "000000000000";
        job.algorithmSpecification = Map.of("TrainingImage", "busybox:stable");

        // The mocked Docker helpers fail the run at once, and every run that executes reports its
        // outcome, so the report proves the new pool accepted and ran the work.
        runAndAwaitReport(runner, job);
        runner.stopManagedContainers();
    }

    @Test
    void environmentOfTheRequestReachesTheContainerAndKeepsFlocisOwnVariables() throws InterruptedException {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.port()).thenReturn(4566);
        when(config.docker().network()).thenReturn(Optional.empty());
        when(config.services().sagemaker().dockerNetwork()).thenReturn(Optional.empty());
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().logMaxSize()).thenReturn("10m");
        when(config.docker().logMaxFile()).thenReturn("3");
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.create(any(ContainerSpec.class))).thenThrow(new IllegalStateException("not started"));
        SageMakerTrainingRunner runner = new SageMakerTrainingRunner(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)), lifecycle,
                mock(ContainerLogStreamer.class), config, mock(ContainerDetector.class), mock(S3Service.class),
                JacksonConfig.jsonMapper(), mock(SageMakerGpuResolver.class));
        String arn = "arn:aws:sagemaker:us-east-1:000000000000:training-job/env-job";
        TrainingJobResource job = new TrainingJobResource();
        job.trainingJobName = "env-job";
        job.trainingJobArn = arn;
        job.region = "us-east-1";
        job.accountId = "000000000000";
        job.algorithmSpecification = Map.of("TrainingImage", "busybox:stable");
        job.environment = Map.of("MODE", "dev", "TRAINING_JOB_NAME", "other", "AWS_ENDPOINT_URL", "http://other");

        try {
            runAndAwaitReport(runner, job);
        } finally {
            runner.stopManagedContainers();
        }

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycle).create(spec.capture());
        String endpoint = "http://host.docker.internal:4566";
        assertEquals(List.of("AWS_ACCESS_KEY_ID=test", "AWS_DEFAULT_REGION=us-east-1", "AWS_ENDPOINT_URL=" + endpoint,
                "AWS_REGION=us-east-1", "AWS_SECRET_ACCESS_KEY=test", "AWS_SESSION_TOKEN=test",
                "FLOCI_ENDPOINT=" + endpoint, "MODE=dev", "SAGEMAKER_REGION=us-east-1", "TRAINING_JOB_ARN=" + arn,
                "TRAINING_JOB_NAME=env-job"), spec.getValue().env().stream().sorted().toList());
    }

    @Test
    void trainingInputIncludesEveryObjectUnderTheChannelPrefix(@TempDir Path directory) throws Exception {
        S3Service s3 = spy(channelStorage(directory));
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 1005; i++) {
            String name = "part-%04d".formatted(i);
            s3.putObject("bucket", "many/" + name, new byte[]{1}, "text/plain", Map.of());
            expected.add("opt/ml/input/data/train/" + name);
        }
        s3.putObject("bucket", "other/file", new byte[]{2}, "text/plain", Map.of());

        DockerArchiveUploadFixture uploads = copyChannel(s3, "many/");
        verify(s3).listObjectsWithPrefixes(eq("bucket"), eq("many/"), isNull(), anyInt(),
                nullable(String.class), isNull());

        List<String> actual = channelInputEntries(uploads.completed.getFirst());
        assertEquals(expected.size(), actual.size());
        assertEquals(expected, actual);
    }

    @Test
    void trainingInputWritesS3ConsoleFolderObjectsAsDirectories(@TempDir Path directory) throws Exception {
        S3Service s3 = channelStorage(directory);
        // The S3 console creates a folder as a 0-byte object whose key ends in "/".
        s3.putObject("bucket", "many/sub/", new byte[0], "application/octet-stream", Map.of());
        s3.putObject("bucket", "many/sub/part-1", new byte[]{1}, "text/plain", Map.of());

        DockerArchiveUploadFixture uploads = copyChannel(s3, "many/");

        List<String> actual = channelInputEntries(uploads.completed.getFirst());
        assertEquals(List.of("opt/ml/input/data/train/sub/", "opt/ml/input/data/train/sub/part-1"), actual);
    }

    @Test
    void trainingInputKeepsTheChannelDirectoryForAnEmptyConsoleFolder(@TempDir Path directory) throws Exception {
        S3Service s3 = channelStorage(directory);
        s3.putObject("bucket", "many/sub/", new byte[0], "application/octet-stream", Map.of());

        DockerArchiveUploadFixture uploads = copyChannel(s3, "many/");

        assertEquals(List.of("opt/ml/input/data/train/sub/"),
                channelInputEntries(uploads.completed.getFirst()));
    }

    @Test
    void trainingInputRejectsDuplicatePathsBeyondTheFirstThousandKeys(@TempDir Path directory) {
        S3Service s3 = channelStorage(directory);
        s3.putObject("bucket", "input", new byte[]{1}, "text/plain", Map.of());
        for (int i = 0; i < 999; i++) {
            s3.putObject("bucket", "input/" + i, new byte[]{2}, "text/plain", Map.of());
        }
        s3.putObject("bucket", "input/input", new byte[]{3}, "text/plain", Map.of());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> copyChannel(s3, "input"));
        assertTrue(error.getMessage().contains("train/input"));
    }

    /** A job name is only unique within an account and a Region. */
    @Test
    void jobsOfTheSameNameInTwoAccountsOrRegionsHaveTheirOwnContainerNames() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        List<String> names = new ArrayList<>();
        for (String owner : List.of("111111111111/us-east-1", "222222222222/us-east-1", "111111111111/eu-west-1")) {
            TrainingJobResource job = new TrainingJobResource();
            job.trainingJobName = "job";
            job.accountId = owner.split("/")[0];
            job.region = owner.split("/")[1];
            names.add(SageMakerTrainingRunner.containerName(config, job));
        }
        assertEquals(3, Set.copyOf(names).size(), names.toString());
    }

    @Test
    void aJobsLogsGoToItsOwnAccount(@TempDir Path directory) throws Exception {
        TrainingRun run = new TrainingRun(directory);

        run.start();
        assertTrue(run.training.await(5, TimeUnit.SECONDS));
        run.runner.stop(run.job);
        run.awaitEnd();

        verify(run.logStreamer).attachForAccount("111111111111", "container", "/aws/sagemaker/TrainingJobs",
                "job/algo-1", "us-east-1", "sagemaker:job");
    }

    @Test
    void failureReasonIsTheFailureFileRatherThanTheLog() throws Exception {
        assertEquals("column y is missing",
                failureReason(new ByteArrayInputStream(failureArchive("column y is missing\n")), "some warning\n"));
    }

    @Test
    void failureReasonIsTheFirst1024CharactersOfTheFailureFile() throws Exception {
        String kept = "a".repeat(1023) + "\uD83D\uDE00";

        assertEquals(kept, failureReason(new ByteArrayInputStream(failureArchive(kept + "tail")), "some warning\n"));
    }

    @Test
    void failureReasonKeepsCharactersWholeWhenEachTakesFourBytes() throws Exception {
        String emoji = "\uD83D\uDE00";

        // The leading letter puts the end of the bytes that are read inside an emoji.
        assertEquals("a" + emoji.repeat(1023), failureReason(
                new ByteArrayInputStream(failureArchive("a" + emoji.repeat(2000))), "some warning\n"));
    }

    @Test
    void onlyTheStartOfAHugeFailureFileIsTakenIntoMemory() throws Exception {
        byte[] archive = failureArchive("x".repeat(1024 * 1024));
        ByteArrayInputStream stream = new ByteArrayInputStream(archive);

        assertEquals("x".repeat(1024), failureReason(stream, "some warning\n"));
        int read = archive.length - stream.available();
        assertTrue(read < 64 * 1024, "read " + read + " bytes");
    }

    @Test
    void failureReasonIsTheLogWithoutAFailureFile() {
        assertEquals("some warning", failureReason(
                new NotFoundException("Could not find the file /opt/ml/output/failure"), "some warning\n"));
        assertEquals("Container exited with code 3", failureReason(
                new NotFoundException("Could not find the file /opt/ml/output/failure"), ""));
    }

    @Test
    void failureReasonIsTheLogWhenTheFailureFileIsBlank() throws Exception {
        assertEquals("some warning",
                failureReason(new ByteArrayInputStream(failureArchive("")), "some warning\n"));
        assertEquals("some warning",
                failureReason(new ByteArrayInputStream(failureArchive(" \n")), "some warning\n"));
    }

    @Test
    void failureReasonIsTheLogWhenTheFailureFileCannotBeRead() {
        assertEquals("some warning", failureReason(new DockerException("daemon error", 500), "some warning\n"));
        // An archive that ends inside its first header.
        assertEquals("some warning",
                failureReason(new ByteArrayInputStream(new byte[]{1, 2, 3}), "some warning\n"));
    }

    private static String failureReason(ByteArrayInputStream archive, String stderr) {
        CopyArchiveFromContainerCmd copy = mock(CopyArchiveFromContainerCmd.class);
        when(copy.exec()).thenReturn(archive);
        return failureReason(copy, stderr);
    }

    private static String failureReason(RuntimeException copyFailure, String stderr) {
        CopyArchiveFromContainerCmd copy = mock(CopyArchiveFromContainerCmd.class);
        when(copy.exec()).thenThrow(copyFailure);
        return failureReason(copy, stderr);
    }

    /** The reason for a container that exited with code 3, wrote {@code stderr} and answers {@code copy} for the file. */
    private static String failureReason(CopyArchiveFromContainerCmd copy, String stderr) {
        DockerClient docker = mock(DockerClient.class);
        when(docker.copyArchiveFromContainerCmd("container", "/opt/ml/output/failure")).thenReturn(copy);
        LogContainerCmd logs = mock(LogContainerCmd.class, RETURNS_SELF);
        when(docker.logContainerCmd("container")).thenReturn(logs);
        when(logs.exec(any())).thenAnswer(reading -> {
            ResultCallback<Frame> reader = reading.getArgument(0);
            reader.onNext(new Frame(StreamType.STDERR, stderr.getBytes(StandardCharsets.UTF_8)));
            reader.onComplete();
            return reader;
        });
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        SageMakerTrainingRunner runner = runner(lifecycle, mock(S3Service.class));
        try {
            return runner.readFailure("container", 3);
        } finally {
            runner.stopManagedContainers();
        }
    }

    private static byte[] failureArchive(String content) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(out)) {
            SageMakerEndpointManager.addFile(tar, "failure", content.getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }

    @Test
    void aJobPastItsTimeLimitEndsStoppedWithItsModel(@TempDir Path directory) throws Exception {
        TrainingRun run = new TrainingRun(directory);
        run.job.stoppingCondition = Map.of("MaxRuntimeInSeconds", 1);

        run.start();
        run.awaitEnd();

        assertEquals("Stopped", run.job.trainingJobStatus);
        assertEquals("MaxRuntimeExceeded", run.job.secondaryStatus);
        assertFalse(run.job.secondaryStatusTransitions.isEmpty());
        assertEquals("MaxRuntimeExceeded", run.job.secondaryStatusTransitions.getLast().status);
        assertTrue(run.job.secondaryStatusTransitions.getLast().endTime > 0);
        assertNull(run.job.failureReason);
        run.assertModelSavedAfterAGracefulStop();
    }

    @Test
    void aJobThatFinishesAtItsTimeLimitIsCompleted(@TempDir Path directory) throws Exception {
        TrainingRun run = new TrainingRun(directory);
        run.job.stoppingCondition = Map.of("MaxRuntimeInSeconds", 1);
        // The container is polled at 0 and 500 ms, and once more when the second is over.
        when(run.docker.inspectContainerCmd("container").exec().getState().getRunning())
                .thenReturn(true, true, false);

        run.start();
        run.awaitEnd();

        assertEquals("Completed", run.job.trainingJobStatus);
        verify(run.lifecycle, never()).stop(any(), anyInt());
    }

    @Test
    void aContainerThatCannotBeStoppedDoesNotPublishItsModel(@TempDir Path directory) throws Exception {
        TrainingRun run = new TrainingRun(directory);
        run.job.stoppingCondition = Map.of("MaxRuntimeInSeconds", 1);
        when(run.lifecycle.stop("container", 120)).thenReturn(false);

        run.start();
        run.awaitEnd();

        assertEquals("Failed", run.job.trainingJobStatus);
        assertNull(run.job.modelArtifactsS3ModelArtifacts);
    }

    @Test
    void aRequestedStopEndsStoppedWithTheModel(@TempDir Path directory) throws Exception {
        TrainingRun run = new TrainingRun(directory);

        run.start();
        assertTrue(run.training.await(5, TimeUnit.SECONDS));
        run.runner.stop(run.job);
        run.awaitEnd();

        assertEquals("Stopped", run.job.trainingJobStatus);
        assertEquals("Stopped", run.job.secondaryStatus);
        run.assertModelSavedAfterAGracefulStop();
    }

    @Test
    void aRequestedStopWhoseModelCannotBeSavedIsNotAFailure(@TempDir Path directory) throws Exception {
        TrainingRun run = new TrainingRun(directory);
        run.job.outputDataConfig = Map.of("S3OutputPath", "s3://missing-bucket/output");

        run.start();
        assertTrue(run.training.await(5, TimeUnit.SECONDS));
        run.runner.stop(run.job);
        run.awaitEnd();

        assertEquals("Stopped", run.job.trainingJobStatus);
        assertNull(run.job.failureReason);
        assertNull(run.job.modelArtifactsS3ModelArtifacts);
    }

    @Test
    void aStopRequestedBeforeTheContainerStartsNeverStartsIt(@TempDir Path directory) throws Exception {
        TrainingRun run = new TrainingRun(directory);

        run.runner.stop(run.job);
        run.start();
        run.awaitEnd();

        assertEquals("Stopped", run.job.trainingJobStatus);
        verify(run.lifecycle, never()).startCreated(any(), any());
        verify(run.lifecycle).stopAndRemove("container", null);
    }

    @Test
    void aStopRequestedWhilePullingTheImageStopsAndRemovesTheContainer(@TempDir Path directory) throws Exception {
        TrainingRun run = new TrainingRun(directory);
        when(run.lifecycle.create(any())).thenAnswer(invocation -> {
            run.runner.stop(run.job);
            return "container";
        });

        run.start();
        run.awaitEnd();

        assertEquals("Stopped", run.job.trainingJobStatus);
        assertEquals("Stopped", run.job.secondaryStatus);
        assertFalse(run.job.secondaryStatusTransitions.isEmpty());
        assertEquals("Stopped", run.job.secondaryStatusTransitions.getLast().status);
        verify(run.lifecycle, never()).startCreated(any(), any());
        verify(run.lifecycle).stopAndRemove("container", null);
    }

    /** A job whose mocked container runs until it is stopped and leaves one file in /opt/ml/model. */
    private static final class TrainingRun {
        final TrainingJobResource job = new TrainingJobResource();
        final CountDownLatch training = new CountDownLatch(1);
        final CountDownLatch ended = new CountDownLatch(1);
        final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        final ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        final SageMakerService service = mock(SageMakerService.class);
        final S3Service s3;
        final SageMakerTrainingRunner runner;

        TrainingRun(Path directory) throws Exception {
            s3 = channelStorage(directory);
            job.trainingJobName = "job";
            job.trainingJobArn = "arn:aws:sagemaker:us-east-1:111111111111:training-job/job";
            job.accountId = "111111111111";
            job.region = "us-east-1";
            job.algorithmSpecification = Map.of("TrainingImage", "busybox:stable");
            job.outputDataConfig = Map.of("S3OutputPath", "s3://bucket/output");

            new DockerArchiveUploadFixture(docker, "container");
            when(docker.inspectContainerCmd("container").exec().getState().getRunning()).thenReturn(true);
            ByteArrayOutputStream model = new ByteArrayOutputStream();
            try (TarArchiveOutputStream tar = new TarArchiveOutputStream(model)) {
                SageMakerEndpointManager.addFile(tar, "model/weights", new byte[]{1});
            }
            when(docker.copyArchiveFromContainerCmd("container", "/opt/ml/model").exec())
                    .thenReturn(new ByteArrayInputStream(model.toByteArray()));
            when(lifecycle.getDockerClient()).thenReturn(docker);
            when(lifecycle.create(any())).thenReturn("container");
            when(lifecycle.stop("container", 120)).thenReturn(true);
            doAnswer(invocation -> {
                if ("Training".equals(job.secondaryStatus)) {
                    training.countDown();
                }
                if (job.trainingEndTime > 0) {
                    ended.countDown();
                }
                return true;
            }).when(service).updateTrainingJob(job);
            ContainerBuilder containers = mock(ContainerBuilder.class);
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
            when(containers.newContainer("busybox:stable")).thenReturn(builder);
            runner = runner(containers, lifecycle, logStreamer, s3);
        }

        void start() {
            runner.runAsync(job, service, 0);
        }

        void awaitEnd() throws InterruptedException {
            try {
                assertTrue(ended.await(10, TimeUnit.SECONDS));
            } finally {
                runner.stopManagedContainers();
            }
        }

        void assertModelSavedAfterAGracefulStop() {
            InOrder order = inOrder(lifecycle);
            order.verify(lifecycle).stop("container", 120);
            order.verify(lifecycle).stopAndRemove(eq("container"), any());
            assertEquals("s3://bucket/output/job/output/model.tar.gz", job.modelArtifactsS3ModelArtifacts);
            assertTrue(s3.getObject("bucket", "output/job/output/model.tar.gz").getData().length > 0);
        }
    }

    private static List<String> channelInputEntries(byte[] tarBytes) throws Exception {
        List<String> names = new ArrayList<>();
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new ByteArrayInputStream(tarBytes))) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                if (entry.getName().startsWith("opt/ml/input/data/")) {
                    names.add(entry.getName());
                }
            }
        }
        return names;
    }

    static S3Service channelStorage(Path directory) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.storage().services().s3().mode()).thenReturn(Optional.of("memory"));
        S3Service s3 = new S3Service(new InMemoryStorageFactory("000000000000"), config,
                null, null, null, null, null, new RegionResolver("us-east-1", "000000000000"),
                JacksonConfig.jsonMapper(), null);
        s3.createBucket("bucket", "us-east-1");
        return s3;
    }

    private static DockerArchiveUploadFixture copyChannel(S3Service s3, String prefix) throws Exception {
        DockerClient docker = mock(DockerClient.class);
        DockerArchiveUploadFixture uploads = new DockerArchiveUploadFixture(docker, "container");
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        SageMakerTrainingRunner runner = runner(lifecycle, s3);
        TrainingJobResource job = new TrainingJobResource();
        job.inputDataConfig = List.of(Map.of("ChannelName", "train", "DataSource",
                Map.of("S3DataSource", Map.of("S3Uri", "s3://bucket/" + prefix))));
        try {
            runner.copyTrainingInput("container", job, 0);
        } finally {
            runner.stopManagedContainers();
        }
        return uploads;
    }

    @Test
    void restartCleanupOnlyConfirmsRemovedContainers() throws InterruptedException {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        SageMakerTrainingRunner runner = runner(lifecycle, mock(S3Service.class));
        SageMakerService service = mock(SageMakerService.class);
        InterruptedContainer pending = new InterruptedContainer("account", "first", "busy");
        InterruptedContainer removed = new InterruptedContainer("account", "second", "gone");
        when(lifecycle.stopAndConfirmRemoved("gone", null, 5, false)).thenReturn(true);
        CountDownLatch confirmed = new CountDownLatch(1);
        doAnswer(invocation -> {
            confirmed.countDown();
            return null;
        }).when(service).confirmTrainingCleanup(removed);
        try {
            runner.cleanupAfterRestart(List.of(pending, removed), service);
            assertTrue(confirmed.await(5, TimeUnit.SECONDS));
            verify(lifecycle).stopAndConfirmRemoved("busy", null, 5, false);
            verify(service, never()).confirmTrainingCleanup(pending);
        } finally {
            runner.stopManagedContainers();
        }
    }

    private static void runAndAwaitReport(SageMakerTrainingRunner runner, TrainingJobResource job)
            throws InterruptedException {
        SageMakerService service = mock(SageMakerService.class);
        CountDownLatch reported = new CountDownLatch(1);
        // A latch rather than verify(timeout): updateTrainingJob is synchronized, and a timed
        // verify holds the mock's monitor while it polls, blocking the very call it waits for.
        doAnswer(invocation -> {
            reported.countDown();
            return true;
        }).when(service).updateTrainingJob(job);
        runner.runAsync(job, service);
        assertTrue(reported.await(5, TimeUnit.SECONDS));
    }

    private static SageMakerTrainingRunner runner() {
        return runner(mock(ContainerLifecycleManager.class), mock(S3Service.class));
    }

    private static SageMakerTrainingRunner runner(ContainerLifecycleManager lifecycle, S3Service s3) {
        return runner(mock(ContainerBuilder.class), lifecycle, mock(ContainerLogStreamer.class), s3);
    }

    private static SageMakerTrainingRunner runner(ContainerBuilder containers, ContainerLifecycleManager lifecycle,
                                                  ContainerLogStreamer logStreamer, S3Service s3) {
        return new SageMakerTrainingRunner(containers, lifecycle,
                logStreamer, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                mock(ContainerDetector.class), s3, JacksonConfig.jsonMapper(),
                mock(SageMakerGpuResolver.class));
    }
}
