package io.floci.aws.services.codebuild;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerCommands;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CodeBuildRunnerTest {

    @Test
    void phaseWithMoreOutputThanOneBufferCanHoldStillReportsItsLastOutput() {
        byte[] chunk = new byte[8 * 1024 * 1024];
        Arrays.fill(chunk, (byte) 'x');
        // 2.5 GiB in total: more than a single Java byte array can hold.
        int chunkCount = 320;
        String lastLine = "error: build step failed\n";
        DockerClient dockerClient = mock(DockerClient.class);
        DockerClient streamingDockerClient = mock(DockerClient.class);
        stubPhase(dockerClient, streamingDockerClient, chunk, chunkCount, lastLine, 2L);
        CodeBuildRunner runner = new CodeBuildRunner(dockerClient, streamingDockerClient, null, null, null, null, null,
                null, null, null, null, null, null, null);

        ContainerCommands.Result result = runner.runPhase("container-1", "/src", List.of(),
                List.of("./build.sh"), 60, new AtomicBoolean(false), null);

        assertTrue(result.failed());
        String expectedTail = "x".repeat(512 - "error: build step failed".length()) + "error: build step failed";
        assertEquals("Exit code 2: " + expectedTail, result.errorMessage());
    }

    // Catches: a timed-out phase leaving its exec's output stream open, so it held a streaming
    // connection for as long as the command ran on.
    @Test
    @SuppressWarnings("unchecked")
    void aPhaseThatTimesOutClosesItsOutputStream() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        DockerClient streamingDockerClient = mock(DockerClient.class);
        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse createResponse = mock(ExecCreateCmdResponse.class);
        when(createResponse.getId()).thenReturn("exec-1");
        when(createCmd.exec()).thenReturn(createResponse);
        when(dockerClient.execCreateCmd("container-1")).thenReturn(createCmd);
        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        ResultCallback.Adapter<Frame> neverCompletes = mock(ResultCallback.Adapter.class);
        when(startCmd.exec(any())).thenReturn(neverCompletes);
        when(streamingDockerClient.execStartCmd("exec-1")).thenReturn(startCmd);
        CodeBuildRunner runner = new CodeBuildRunner(dockerClient, streamingDockerClient, null, null, null, null, null,
                null, null, null, null, null, null, null);

        ContainerCommands.Result result = runner.runPhase("container-1", "/src", List.of(),
                List.of("./build.sh"), 0, new AtomicBoolean(false), null);

        assertEquals("Phase timed out after 0 minutes", result.errorMessage());
        assertTrue(result.timedOut());
        assertTrue(result.failed());
        verify(neverCompletes).close();
    }

    @Test
    void failureMessageIgnoresLongTrailingWhitespace() {
        DockerClient dockerClient = mock(DockerClient.class);
        DockerClient streamingDockerClient = mock(DockerClient.class);
        stubPhase(dockerClient, streamingDockerClient, new byte[0], 0, "tests failed" + "\n".repeat(10_000), 1L);
        CodeBuildRunner runner = new CodeBuildRunner(dockerClient, streamingDockerClient, null, null, null, null, null,
                null, null, null, null, null, null, null);

        ContainerCommands.Result result = runner.runPhase("container-1", "/src", List.of(),
                List.of("./test.sh"), 60, new AtomicBoolean(false), null);

        assertEquals("Exit code 1: tests failed", result.errorMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aPhaseSendsEachLineItPrintsToTheBuildLogStream() {
        DockerClient dockerClient = mock(DockerClient.class);
        DockerClient streamingDockerClient = mock(DockerClient.class);
        stubPhase(dockerClient, streamingDockerClient, List.of(
                new Frame(StreamType.STDOUT, "hello-from-".getBytes(StandardCharsets.UTF_8)),
                new Frame(StreamType.STDOUT, "codebuild\nsecond line\n".getBytes(StandardCharsets.UTF_8)),
                new Frame(StreamType.STDERR, "warning: on stderr\n".getBytes(StandardCharsets.UTF_8)),
                new Frame(StreamType.STDOUT, "no newline at the end".getBytes(StandardCharsets.UTF_8))), 0L);
        ContainerLogSink sink = mock(ContainerLogSink.class);
        ContainerLogStreamer streamer = new ContainerLogStreamer(dockerClient, sink);
        CodeBuildRunner runner = new CodeBuildRunner(dockerClient, streamingDockerClient, null, null, streamer, null,
                null, null, null, null, null, null, null, null);

        ContainerCommands.Result result = runner.runPhase("container-1", "/src", List.of(), List.of("./build.sh"),
                60, new AtomicBoolean(false),
                streamer.execLineCallbackForAccount("111122223333", "/aws/codebuild/p", "2026/12/05/p/1", "us-east-1",
                        "codebuild:p:1"));

        assertTrue(result.succeeded());
        ArgumentCaptor<List<ContainerLogSink.Event>> events = ArgumentCaptor.forClass(List.class);
        verify(sink, atLeastOnce()).putEvents(eq("111122223333"), eq("/aws/codebuild/p"), eq("2026/12/05/p/1"),
                events.capture(), eq("us-east-1"));
        assertEquals(List.of("hello-from-codebuild", "second line", "warning: on stderr", "no newline at the end"),
                events.getAllValues().stream().flatMap(List::stream).map(ContainerLogSink.Event::message).toList());
    }

    @Test
    void endpointUrlUsesListenPortNotFlociPort() {
        // QUARKUS_HTTP_PORT=4811 with floci.port left at 4566: the server listens on 4811.
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.tls()).thenReturn(mock(EmulatorConfig.TlsConfig.class));
        when(config.port()).thenReturn(4566);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerReachableEndpoint endpoint = new ContainerReachableEndpoint(config, null, null, null, 4811);
        CodeBuildRunner runner = new CodeBuildRunner(null, null, null, null, null, null, null, null,
                config, containerDetector, null, endpoint, null, null);

        assertEquals("http://host.docker.internal:4811", runner.resolveEndpointUrl());
    }

    /**
     * The exec is created and inspected on the control-plane client and its output streamed on the
     * streaming client, so a phase whose output took a control-plane lease would find no stub.
     */
    private static void stubPhase(DockerClient dockerClient, DockerClient streamingDockerClient, byte[] chunk,
                                  int chunkCount, String lastLine, long exitCode) {
        List<Frame> frames = new ArrayList<>();
        for (int i = 0; i < chunkCount; i++) {
            frames.add(new Frame(StreamType.STDOUT, chunk));
        }
        frames.add(new Frame(StreamType.STDERR, lastLine.getBytes(StandardCharsets.UTF_8)));
        stubPhase(dockerClient, streamingDockerClient, frames, exitCode);
    }

    private static void stubPhase(DockerClient dockerClient, DockerClient streamingDockerClient, List<Frame> frames,
                                  long exitCode) {

        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse createResponse = mock(ExecCreateCmdResponse.class);
        when(createResponse.getId()).thenReturn("exec-1");
        when(createCmd.exec()).thenReturn(createResponse);
        when(dockerClient.execCreateCmd("container-1")).thenReturn(createCmd);

        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            frames.forEach(callback::onNext);
            callback.onComplete();
            return callback;
        });
        when(streamingDockerClient.execStartCmd("exec-1")).thenReturn(startCmd);

        InspectExecCmd inspectCmd = mock(InspectExecCmd.class);
        InspectExecResponse inspectResponse = mock(InspectExecResponse.class);
        when(inspectResponse.getExitCodeLong()).thenReturn(exitCode);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(dockerClient.inspectExecCmd("exec-1")).thenReturn(inspectCmd);
    }
}
