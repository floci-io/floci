package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.SageMakerTrainingRunner.InterruptedContainer;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.TrainingJobResource;
import io.floci.aws.testing.DockerArchiveUploadFixture;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.docker.ContainerDetector;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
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

        SageMakerService service = mock(SageMakerService.class);
        CountDownLatch reported = new CountDownLatch(1);
        TrainingJobResource job = new TrainingJobResource();
        job.trainingJobName = "after-reset";
        job.region = "us-east-1";
        job.algorithmSpecification = Map.of("TrainingImage", "busybox:stable");
        // A latch rather than verify(timeout): updateTrainingJob is synchronized, and a timed
        // verify holds the mock's monitor while it polls, blocking the very call it waits for.
        doAnswer(invocation -> {
            reported.countDown();
            return true;
        }).when(service).updateTrainingJob(job);
        runner.runAsync(job, service);

        // The mocked Docker helpers fail the run at once, and every run that executes reports its
        // outcome, so the report proves the new pool accepted and ran the work.
        assertTrue(reported.await(5, TimeUnit.SECONDS));
        runner.stopManagedContainers();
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

        List<String> actual = new ArrayList<>();
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new ByteArrayInputStream(uploads.completed.getFirst()))) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                if (entry.getName().startsWith("opt/ml/input/data/")) {
                    actual.add(entry.getName());
                }
            }
        }
        assertEquals(expected.size(), actual.size());
        assertEquals(expected, actual);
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

    private static S3Service channelStorage(Path directory) {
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

    private static SageMakerTrainingRunner runner() {
        return runner(mock(ContainerLifecycleManager.class), mock(S3Service.class));
    }

    private static SageMakerTrainingRunner runner(ContainerLifecycleManager lifecycle, S3Service s3) {
        return new SageMakerTrainingRunner(mock(ContainerBuilder.class), lifecycle,
                mock(ContainerLogStreamer.class), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                mock(ContainerDetector.class), s3, JacksonConfig.jsonMapper(),
                mock(SageMakerGpuResolver.class));
    }
}
