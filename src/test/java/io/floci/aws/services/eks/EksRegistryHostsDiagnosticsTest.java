package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.LogContainerCmd;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.testing.TestTime;
import io.floci.aws.testing.TimelineDeadlineWaits;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EksRegistryHostsDiagnosticsTest {

    @Test
    void capturesReplacementBeforeCleanupAndPreservesOriginalFailure() {
        List<String> events = new ArrayList<>();
        AssertionError original = new AssertionError("pod remains pending");
        EksRegistryHostsDockerNightlyIntegrationTest fixture = new EksRegistryHostsDockerNightlyIntegrationTest() {
            @Override
            void verifyRegistryHosts() {
                diagnosticClusterName = "owned-cluster";
                cleanup.register(() -> events.add("cleanup"));
                throw original;
            }

            @Override
            void logPodDiagnostics(String containerId) {
                events.add(containerId);
            }
        };
        fixture.eksService = mock(EksService.class);
        Cluster replacement = new Cluster();
        replacement.setContainerId("replacement");
        when(fixture.eksService.describeCluster("owned-cluster")).thenReturn(replacement);
        assertSame(original, assertThrows(AssertionError.class,
                fixture::podPullsThroughRegistryHostConfiguredViaLaunchTemplateUserData));
        assertEquals(List.of("replacement"), events);
        fixture.cleanup.afterEach(null);
        assertEquals(List.of("replacement", "cleanup"), events);
    }

    @Test
    void lookupFailureDoesNotReplaceExecFailure() {
        IllegalStateException original = new IllegalStateException("container is not running");
        EksRegistryHostsDockerNightlyIntegrationTest fixture = new EksRegistryHostsDockerNightlyIntegrationTest() {
            @Override
            void verifyRegistryHosts() {
                diagnosticClusterName = "owned-cluster";
                throw original;
            }
        };
        fixture.eksService = mock(EksService.class);
        IllegalStateException missing = new IllegalStateException("cluster already absent");
        when(fixture.eksService.describeCluster("owned-cluster")).thenThrow(missing);
        assertSame(original, assertThrows(IllegalStateException.class,
                fixture::podPullsThroughRegistryHostConfiguredViaLaunchTemplateUserData));
        assertArrayEquals(new Throwable[]{missing}, original.getSuppressed());
    }

    @Test
    void failureBeforeClusterAllocationDoesNotInspectUnownedResources() {
        EksRegistryHostsDockerNightlyIntegrationTest fixture = new EksRegistryHostsDockerNightlyIntegrationTest() {
            @Override
            void verifyRegistryHosts() {
                throw new IllegalStateException("image upload failed");
            }
        };
        fixture.eksService = mock(EksService.class);
        assertThrows(IllegalStateException.class,
                fixture::podPullsThroughRegistryHostConfiguredViaLaunchTemplateUserData);
        verifyNoInteractions(fixture.eksService);
    }

    @Test
    void stoppedContainerCapturesStateAndLogsWithoutExec() throws Exception {
        EksRegistryHostsDockerNightlyIntegrationTest fixture = new EksRegistryHostsDockerNightlyIntegrationTest();
        fixture.dockerClient = mock(DockerClient.class);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse response = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        LogContainerCmd logs = mock(LogContainerCmd.class, RETURNS_SELF);
        when(fixture.dockerClient.inspectContainerCmd("stopped")).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);
        when(response.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(false);
        when(state.getOOMKilled()).thenReturn(true);
        when(state.getExitCodeLong()).thenReturn(137L);
        when(fixture.dockerClient.logContainerCmd("stopped")).thenReturn(logs);
        when(logs.exec(any())).thenAnswer(invocation -> {
            ResultCallback<?> callback = invocation.getArgument(0);
            callback.onComplete();
            return callback;
        });
        fixture.logPodDiagnostics("stopped");
        InOrder order = inOrder(fixture.dockerClient, state);
        order.verify(fixture.dockerClient).inspectContainerCmd("stopped");
        order.verify(state).getExitCodeLong();
        order.verify(state).getOOMKilled();
        order.verify(fixture.dockerClient).logContainerCmd("stopped");
        verify(fixture.dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void inspectionTimeoutStillReadsLogsAndSkipsExec() throws Exception {
        EksRegistryHostsDockerNightlyIntegrationTest fixture = logFixture("stalled", "latest failure\n");
        TestTime time = TestTime.create();
        TimelineDeadlineWaits waits = new TimelineDeadlineWaits(time);
        fixture.diagnosticWaits = waits;
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        when(fixture.dockerClient.inspectContainerCmd("stalled")).thenReturn(inspect);
        when(inspect.exec()).thenAnswer(invocation -> {
            started.countDown();
            try {
                release.await();
                throw new AssertionError("inspection should have been interrupted");
            } catch (InterruptedException expected) {
                interrupted.countDown();
                throw new IllegalStateException("inspection interrupted", expected);
            }
        });
        FutureTask<Void> diagnostics = new FutureTask<>(() -> {
            fixture.logPodDiagnostics("stalled");
            return null;
        });
        Thread caller = Thread.ofVirtual().start(diagnostics);
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            waits.awaitWaiting(1);
            time.advance(Duration.ofSeconds(2).minusNanos(1));
            assertFalse(diagnostics.isDone(), "inspection must keep waiting until its deadline");
            assertEquals(1, interrupted.getCount());
            verify(fixture.dockerClient, never()).logContainerCmd(anyString());

            time.advance(Duration.ofNanos(1));
            diagnostics.get(5, TimeUnit.SECONDS);
            assertTrue(interrupted.await(5, TimeUnit.SECONDS), "the expired inspection must be interrupted");
            verify(fixture.dockerClient).logContainerCmd("stalled");
            verify(fixture.dockerClient, never()).execCreateCmd(anyString());
        } finally {
            release.countDown();
            caller.join(5000);
            assertFalse(caller.isAlive());
        }
    }

    @Test
    void logTailPreservesOutputAtTheByteLimitWithoutTruncationNote() {
        String output = "a".repeat(256 * 1024 - 4) + "end\n";
        EksRegistryHostsDockerNightlyIntegrationTest fixture = logFixture("owned", output);
        assertEquals(output, fixture.k3sLogTail("owned"));
    }

    @Test
    void logTailKeepsNewestBytesAcrossFramesAndMarksTruncation() {
        String first = "a".repeat(200 * 1024);
        String second = "b".repeat(100 * 1024);
        String last = "latest failure\n";
        EksRegistryHostsDockerNightlyIntegrationTest fixture = logFixture("owned", first, second, last);
        String expected = "a".repeat(156 * 1024 - last.length()) + second + last;
        assertEquals("(older log output truncated; showing newest 256 KiB)\n" + expected,
                fixture.k3sLogTail("owned"));
    }

    @Test
    void logTailKeepsTheEndOfAnOversizedFrameAndSubsequentOutput() {
        String large = "discard\n" + "b".repeat(256 * 1024);
        String last = "latest failure\n";
        EksRegistryHostsDockerNightlyIntegrationTest fixture = logFixture("owned", large, last);
        String expected = "b".repeat(256 * 1024 - last.length()) + last;
        assertEquals("(older log output truncated; showing newest 256 KiB)\n" + expected,
                fixture.k3sLogTail("owned"));
    }

    @Test
    void logTailDropsThePartialUtf8CharacterAtTheTruncatedStart() {
        String retained = "a".repeat(256 * 1024 - 1);
        EksRegistryHostsDockerNightlyIntegrationTest fixture = logFixture("owned", "\u20ac" + retained);
        assertEquals("(older log output truncated; showing newest 256 KiB)\n" + retained,
                fixture.k3sLogTail("owned"));
    }

    private EksRegistryHostsDockerNightlyIntegrationTest logFixture(String containerId, String... frames) {
        EksRegistryHostsDockerNightlyIntegrationTest fixture = new EksRegistryHostsDockerNightlyIntegrationTest();
        fixture.dockerClient = mock(DockerClient.class);
        LogContainerCmd logs = mock(LogContainerCmd.class, RETURNS_SELF);
        when(fixture.dockerClient.logContainerCmd(containerId)).thenReturn(logs);
        when(logs.exec(any())).thenAnswer(invocation -> {
            ResultCallback<Frame> callback = invocation.getArgument(0);
            for (String frame : frames) {
                callback.onNext(new Frame(StreamType.STDOUT, frame.getBytes(StandardCharsets.UTF_8)));
            }
            callback.onComplete();
            return callback;
        });
        return fixture;
    }
}
