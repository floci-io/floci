package io.floci.aws.services.ssm;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SsmDirectCommandExecutorTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final RegionResolver SCOPE = new RegionResolver(REGION, ACCOUNT);

    @Test
    void executesRunShellScriptInsideEc2Container() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        // The command's output holds its connection for as long as the command runs, so it streams on
        // the streaming client while the exec is created and inspected on the control-plane one.
        DockerClient streamingDockerClient = mock(DockerClient.class);
        Ec2Service ec2Service = mock(Ec2Service.class);
        Instance instance = instance("i-container", "container-1");
        when(ec2Service.findInstanceForAccount(ACCOUNT, REGION, "i-container")).thenReturn(Optional.of(instance));
        when(ec2Service.isInstanceContainerRunning("i-container")).thenReturn(true);

        ExecCreateCmd execCreate = mock(ExecCreateCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        ExecCreateCmdResponse execCreateResponse = mock(ExecCreateCmdResponse.class);
        when(execCreateResponse.getId()).thenReturn("exec-1");
        when(execCreate.exec()).thenReturn(execCreateResponse);
        when(dockerClient.execCreateCmd("container-1")).thenReturn(execCreate);

        ExecStartCmd execStart = mock(ExecStartCmd.class);
        AtomicReference<ResultCallback<Frame>> callback = new AtomicReference<>();
        when(execStart.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback<Frame> resultCallback = invocation.getArgument(0);
            callback.set(resultCallback);
            resultCallback.onNext(new Frame(StreamType.STDOUT, "stdout\n".getBytes()));
            resultCallback.onNext(new Frame(StreamType.STDERR, "stderr\n".getBytes()));
            resultCallback.onComplete();
            return resultCallback;
        });
        when(streamingDockerClient.execStartCmd("exec-1")).thenReturn(execStart);

        InspectExecCmd inspectExec = mock(InspectExecCmd.class);
        InspectExecResponse inspectExecResponse = mock(InspectExecResponse.class);
        when(inspectExecResponse.getExitCodeLong()).thenReturn(0L);
        when(inspectExec.exec()).thenReturn(inspectExecResponse);
        when(dockerClient.inspectExecCmd("exec-1")).thenReturn(inspectExec);

        SsmDirectCommandExecutor executor = new SsmDirectCommandExecutor(dockerClient, streamingDockerClient,
                ec2Service, SCOPE);
        Optional<SsmDirectCommandExecutor.ExecutionResult> result = executor.executeIfSupported(
                "i-container",
                "AWS-RunShellScript",
                Map.of("commands", List.of("echo stdout"), "workingDirectory", List.of("/tmp")),
                30);

        assertTrue(result.isPresent());
        assertEquals("Success", result.get().status());
        assertEquals("stdout\n", result.get().standardOutput());
        assertEquals("stderr\n", result.get().standardError());
        assertEquals(0, result.get().responseCode());
        assertTrue(callback.get() != null);
        verify(execCreate).withCmd(
                eq("sh"),
                eq("-c"),
                argThat(command -> command.contains("setsid sh -c")
                        && !command.contains("floci_ssm_redact")
                        && command.contains("echo stdout")));
    }

    @Test
    void timeoutWrapperLeavesCommandOutputAwsFaithful() {
        String command = SsmDirectCommandExecutor.timeoutWrappedScript("curl http://127.0.0.1:9999/health", 30);

        assertTrue(command.contains("curl http://127.0.0.1:9999/health"));
        assertFalse(command.contains("floci_ssm_redact"));
        assertFalse(command.contains("listening ports"));
        assertFalse(command.contains("/var/log/*.log"));
    }

    @Test
    void failureDiagnosticsAreGenericAndRedacted() {
        String command = SsmDirectCommandExecutor.failureDiagnosticsScript();

        assertTrue(command.contains("listening ports"));
        assertTrue(command.contains("processes"));
        assertTrue(command.contains("/var/log/*.log"));
        assertTrue(command.contains("REDACTED"));
        assertFalse(command.contains("grep"));
    }

    @Test
    void timeoutAppliesOnlyToUserScriptBeforeDiagnosticsRun() {
        String command = SsmDirectCommandExecutor.timeoutWrappedScript("sleep 100", 30);

        assertTrue(command.contains("setsid sh -c 'sleep 100'"));
        assertFalse(command.contains("floci_ssm_redact"));
    }

    @Test
    void returnsEmptyWhenInstanceIsNotContainerBacked() {
        DockerClient dockerClient = mock(DockerClient.class);
        Ec2Service ec2Service = mock(Ec2Service.class);

        SsmDirectCommandExecutor executor = new SsmDirectCommandExecutor(dockerClient, dockerClient, ec2Service, SCOPE);
        Optional<SsmDirectCommandExecutor.ExecutionResult> result = executor.executeIfSupported(
                "i-agent",
                "AWS-RunShellScript",
                Map.of("commands", List.of("echo agent")),
                30);

        assertTrue(result.isEmpty());
    }

    @Test
    void containerBackedRequiresRunningEc2Container() {
        DockerClient dockerClient = mock(DockerClient.class);
        Ec2Service ec2Service = mock(Ec2Service.class);
        Instance running = new Instance();
        running.setInstanceId("i-running");
        running.setDockerContainerId("container-1");
        Instance stopped = new Instance();
        stopped.setInstanceId("i-stopped");
        stopped.setDockerContainerId("container-2");
        when(ec2Service.findInstanceForAccount(ACCOUNT, REGION, "i-running")).thenReturn(Optional.of(running));
        when(ec2Service.findInstanceForAccount(ACCOUNT, REGION, "i-stopped")).thenReturn(Optional.of(stopped));
        when(ec2Service.isInstanceContainerRunning("i-running")).thenReturn(true);
        when(ec2Service.isInstanceContainerRunning("i-stopped")).thenReturn(false);

        SsmDirectCommandExecutor executor = new SsmDirectCommandExecutor(dockerClient, dockerClient, ec2Service, SCOPE);

        assertTrue(executor.isContainerBacked("i-running"));
        assertFalse(executor.isContainerBacked("i-stopped"));
        assertFalse(executor.isContainerBacked("mi-agent-only"));
    }

    @Test
    void returnsEmptyForUnsupportedDocument() {
        DockerClient dockerClient = mock(DockerClient.class);
        Ec2Service ec2Service = mock(Ec2Service.class);

        SsmDirectCommandExecutor executor = new SsmDirectCommandExecutor(dockerClient, dockerClient, ec2Service, SCOPE);
        Optional<SsmDirectCommandExecutor.ExecutionResult> result = executor.executeIfSupported(
                "i-container",
                "AWS-RunPowerShellScript",
                Map.of("commands", List.of("Write-Host nope")),
                30);

        assertTrue(result.isEmpty());
    }

    @Test
    void blankRunShellScriptCompletesWithoutDockerExec() {
        DockerClient dockerClient = mock(DockerClient.class);
        Ec2Service ec2Service = mock(Ec2Service.class);
        Instance instance = instance("i-container", "container-1");
        when(ec2Service.findInstanceForAccount(ACCOUNT, REGION, "i-container")).thenReturn(Optional.of(instance));
        when(ec2Service.isInstanceContainerRunning("i-container")).thenReturn(true);

        SsmDirectCommandExecutor executor = new SsmDirectCommandExecutor(dockerClient, dockerClient, ec2Service, SCOPE);
        Optional<SsmDirectCommandExecutor.ExecutionResult> result = executor.executeIfSupported(
                "i-container",
                "AWS-RunShellScript",
                Map.of("commands", List.of("")),
                30);

        assertTrue(result.isPresent());
        assertEquals("Success", result.get().status());
        assertEquals("", result.get().standardOutput());
        assertEquals(0, result.get().responseCode());
        verifyNoInteractions(dockerClient);
    }

    @Test
    void nonZeroExitCodeMapsToFailedResult() {
        DockerClient dockerClient = mock(DockerClient.class);
        Ec2Service ec2Service = mock(Ec2Service.class);
        Instance instance = instance("i-container", "container-1");
        when(ec2Service.findInstanceForAccount(ACCOUNT, REGION, "i-container")).thenReturn(Optional.of(instance));
        when(ec2Service.isInstanceContainerRunning("i-container")).thenReturn(true);

        ExecCreateCmd execCreate = mock(ExecCreateCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        ExecCreateCmdResponse execCreateResponse = mock(ExecCreateCmdResponse.class);
        when(execCreateResponse.getId()).thenReturn("exec-1");
        when(execCreate.exec()).thenReturn(execCreateResponse);
        when(dockerClient.execCreateCmd("container-1")).thenReturn(execCreate);

        ExecStartCmd execStart = mock(ExecStartCmd.class);
        when(execStart.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback<Frame> resultCallback = invocation.getArgument(0);
            resultCallback.onNext(new Frame(StreamType.STDERR, "nope\n".getBytes()));
            resultCallback.onComplete();
            return resultCallback;
        });
        when(dockerClient.execStartCmd("exec-1")).thenReturn(execStart);

        InspectExecCmd inspectExec = mock(InspectExecCmd.class);
        InspectExecResponse inspectExecResponse = mock(InspectExecResponse.class);
        when(inspectExecResponse.getExitCodeLong()).thenReturn(7L);
        when(inspectExec.exec()).thenReturn(inspectExecResponse);
        when(dockerClient.inspectExecCmd("exec-1")).thenReturn(inspectExec);

        SsmDirectCommandExecutor executor = new SsmDirectCommandExecutor(dockerClient, dockerClient, ec2Service, SCOPE);
        Optional<SsmDirectCommandExecutor.ExecutionResult> result = executor.executeIfSupported(
                "i-container",
                "AWS-RunShellScript",
                Map.of("commands", List.of("exit 7")),
                30);

        assertTrue(result.isPresent());
        assertEquals("Failed", result.get().status());
        assertEquals("nope\n", result.get().standardError());
        assertEquals(7, result.get().responseCode());
    }

    @Test
    void timeoutClosesDockerExecCallback() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        Ec2Service ec2Service = mock(Ec2Service.class);
        Instance instance = instance("i-container", "container-1");
        when(ec2Service.findInstanceForAccount(ACCOUNT, REGION, "i-container")).thenReturn(Optional.of(instance));
        when(ec2Service.isInstanceContainerRunning("i-container")).thenReturn(true);

        ExecCreateCmd execCreate = mock(ExecCreateCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        ExecCreateCmdResponse execCreateResponse = mock(ExecCreateCmdResponse.class);
        when(execCreateResponse.getId()).thenReturn("exec-1");
        when(execCreate.exec()).thenReturn(execCreateResponse);
        when(dockerClient.execCreateCmd("container-1")).thenReturn(execCreate);

        ExecStartCmd execStart = mock(ExecStartCmd.class);
        @SuppressWarnings("unchecked")
        ResultCallback<Frame> callback = mock(ResultCallback.class);
        when(execStart.exec(any())).thenReturn(callback);
        when(dockerClient.execStartCmd("exec-1")).thenReturn(execStart);

        SsmDirectCommandExecutor executor = new SsmDirectCommandExecutor(dockerClient, dockerClient, ec2Service, SCOPE);
        Optional<SsmDirectCommandExecutor.ExecutionResult> result = executor.executeIfSupported(
                "i-container",
                "AWS-RunShellScript",
                Map.of("commands", List.of("sleep 100")),
                0);

        assertTrue(result.isPresent());
        assertEquals("TimedOut", result.get().status());
        assertEquals(-1, result.get().responseCode());
        verify(callback).close();
    }

    @ParameterizedTest
    @ValueSource(longs = {124, 137, 143})
    void ordinaryReservedExitCodeMapsToFailedResult(long exitCode) throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        Ec2Service ec2Service = mock(Ec2Service.class);
        Instance instance = instance("i-container", "container-1");
        when(ec2Service.findInstanceForAccount(ACCOUNT, REGION, "i-container")).thenReturn(Optional.of(instance));
        when(ec2Service.isInstanceContainerRunning("i-container")).thenReturn(true);

        ExecCreateCmd execCreate = mock(ExecCreateCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        ExecCreateCmdResponse execCreateResponse = mock(ExecCreateCmdResponse.class);
        when(execCreateResponse.getId()).thenReturn("exec-1");
        when(execCreate.exec()).thenReturn(execCreateResponse);
        when(dockerClient.execCreateCmd("container-1")).thenReturn(execCreate);

        ExecStartCmd execStart = mock(ExecStartCmd.class);
        when(execStart.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback<Frame> resultCallback = invocation.getArgument(0);
            resultCallback.onNext(new Frame(StreamType.STDERR, "terminated\n".getBytes()));
            resultCallback.onComplete();
            return resultCallback;
        });
        when(dockerClient.execStartCmd("exec-1")).thenReturn(execStart);

        InspectExecCmd inspectExec = mock(InspectExecCmd.class);
        InspectExecResponse inspectExecResponse = mock(InspectExecResponse.class);
        when(inspectExecResponse.getExitCodeLong()).thenReturn(exitCode);
        when(inspectExec.exec()).thenReturn(inspectExecResponse);
        when(dockerClient.inspectExecCmd("exec-1")).thenReturn(inspectExec);

        SsmDirectCommandExecutor executor = new SsmDirectCommandExecutor(dockerClient, dockerClient, ec2Service, SCOPE);
        Optional<SsmDirectCommandExecutor.ExecutionResult> result = executor.executeIfSupported(
                "i-container",
                "AWS-RunShellScript",
                Map.of("commands", List.of("sleep 100")),
                1);

        assertTrue(result.isPresent());
        assertEquals("Failed", result.get().status());
        assertEquals(exitCode, result.get().responseCode());
        assertEquals("terminated\n", result.get().standardError());
    }

    @Test
    void stdoutExceedingAwsLimitIsTruncatedToFirst24000CharsWithoutBufferingItAll() {
        DockerClient dockerClient = mock(DockerClient.class);
        Ec2Service ec2Service = mock(Ec2Service.class);
        Instance instance = instance("i-container", "container-1");
        when(ec2Service.findInstanceForAccount(ACCOUNT, REGION, "i-container")).thenReturn(Optional.of(instance));
        when(ec2Service.isInstanceContainerRunning("i-container")).thenReturn(true);

        ExecCreateCmd execCreate = mock(ExecCreateCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        ExecCreateCmdResponse execCreateResponse = mock(ExecCreateCmdResponse.class);
        when(execCreateResponse.getId()).thenReturn("exec-1");
        when(execCreate.exec()).thenReturn(execCreateResponse);
        when(dockerClient.execCreateCmd("container-1")).thenReturn(execCreate);

        ExecStartCmd execStart = mock(ExecStartCmd.class);
        when(execStart.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback<Frame> resultCallback = invocation.getArgument(0);
            // Far more than the AWS 24,000 char stdout limit, delivered as many frames.
            byte[] chunk = "A".repeat(1000).getBytes();
            for (int i = 0; i < 100; i++) {
                resultCallback.onNext(new Frame(StreamType.STDOUT, chunk));
            }
            resultCallback.onComplete();
            return resultCallback;
        });
        when(dockerClient.execStartCmd("exec-1")).thenReturn(execStart);

        InspectExecCmd inspectExec = mock(InspectExecCmd.class);
        InspectExecResponse inspectExecResponse = mock(InspectExecResponse.class);
        when(inspectExecResponse.getExitCodeLong()).thenReturn(0L);
        when(inspectExec.exec()).thenReturn(inspectExecResponse);
        when(dockerClient.inspectExecCmd("exec-1")).thenReturn(inspectExec);

        SsmDirectCommandExecutor executor = new SsmDirectCommandExecutor(dockerClient, dockerClient, ec2Service, SCOPE);
        Optional<SsmDirectCommandExecutor.ExecutionResult> result = executor.executeIfSupported(
                "i-container",
                "AWS-RunShellScript",
                Map.of("commands", List.of("yes A | head -c 100000")),
                30);

        assertTrue(result.isPresent());
        assertEquals(24_000, result.get().standardOutput().length());
        assertEquals("A".repeat(24_000), result.get().standardOutput());
    }

    @Test
    void stderrExceedingAwsLimitIsTruncatedToFirst8000CharsWithoutBufferingItAll() {
        DockerClient dockerClient = mock(DockerClient.class);
        Ec2Service ec2Service = mock(Ec2Service.class);
        Instance instance = instance("i-container", "container-1");
        when(ec2Service.findInstanceForAccount(ACCOUNT, REGION, "i-container")).thenReturn(Optional.of(instance));
        when(ec2Service.isInstanceContainerRunning("i-container")).thenReturn(true);

        ExecCreateCmd execCreate = mock(ExecCreateCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        ExecCreateCmdResponse execCreateResponse = mock(ExecCreateCmdResponse.class);
        when(execCreateResponse.getId()).thenReturn("exec-1");
        when(execCreate.exec()).thenReturn(execCreateResponse);
        when(dockerClient.execCreateCmd("container-1")).thenReturn(execCreate);

        ExecStartCmd execStart = mock(ExecStartCmd.class);
        when(execStart.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback<Frame> resultCallback = invocation.getArgument(0);
            // Far more than the AWS 8,000 char stderr limit, delivered as many frames.
            byte[] chunk = "E".repeat(1000).getBytes();
            for (int i = 0; i < 100; i++) {
                resultCallback.onNext(new Frame(StreamType.STDERR, chunk));
            }
            resultCallback.onComplete();
            return resultCallback;
        });
        when(dockerClient.execStartCmd("exec-1")).thenReturn(execStart);

        InspectExecCmd inspectExec = mock(InspectExecCmd.class);
        InspectExecResponse inspectExecResponse = mock(InspectExecResponse.class);
        when(inspectExecResponse.getExitCodeLong()).thenReturn(1L);
        when(inspectExec.exec()).thenReturn(inspectExecResponse);
        when(dockerClient.inspectExecCmd("exec-1")).thenReturn(inspectExec);

        SsmDirectCommandExecutor executor = new SsmDirectCommandExecutor(dockerClient, dockerClient, ec2Service, SCOPE);
        Optional<SsmDirectCommandExecutor.ExecutionResult> result = executor.executeIfSupported(
                "i-container",
                "AWS-RunShellScript",
                Map.of("commands", List.of("yes E 1>&2 | head -c 100000")),
                30);

        assertTrue(result.isPresent());
        assertEquals(8_000, result.get().standardError().length());
        assertEquals("E".repeat(8_000), result.get().standardError());
    }

    @Test
    void supportsPassesAccountIdToEc2Service() {
        DockerClient dockerClient = mock(DockerClient.class);
        Ec2Service ec2Service = mock(Ec2Service.class);
        Instance instance = instance("i-container", "container-1");
        when(ec2Service.findInstanceForAccount("111122223333", REGION, "i-container"))
                .thenReturn(Optional.of(instance));
        when(ec2Service.isInstanceContainerRunning("111122223333", "i-container")).thenReturn(true);

        SsmDirectCommandExecutor executor = new SsmDirectCommandExecutor(dockerClient, dockerClient, ec2Service, SCOPE);
        assertTrue(executor.supports("111122223333", "i-container", "AWS-RunShellScript"));
        assertFalse(executor.supports("444455556666", "i-container", "AWS-RunShellScript"));
    }

    @Test
    void anInstanceOfAnotherRegionIsNotExecutedOn() {
        DockerClient dockerClient = mock(DockerClient.class);
        Ec2Service ec2Service = mock(Ec2Service.class);
        Instance instance = instance("i-container", "container-1");
        when(ec2Service.findInstanceForAccount(ACCOUNT, "us-west-2", "i-container")).thenReturn(Optional.of(instance));
        when(ec2Service.findInstanceById(ACCOUNT, "i-container")).thenReturn(instance);
        when(ec2Service.isInstanceContainerRunning(ACCOUNT, "i-container")).thenReturn(true);

        SsmDirectCommandExecutor executor = new SsmDirectCommandExecutor(dockerClient, dockerClient, ec2Service, SCOPE);
        assertFalse(executor.supports(ACCOUNT, "i-container", "AWS-RunShellScript"));
        assertTrue(executor.executeIfSupported(ACCOUNT, "i-container", "AWS-RunShellScript",
                Map.of("commands", List.of("true")), 30).isEmpty());
        verifyNoInteractions(dockerClient);
    }

    private static Instance instance(String instanceId, String containerId) {
        Instance instance = new Instance();
        instance.setInstanceId(instanceId);
        instance.setDockerContainerId(containerId);
        instance.setState(InstanceState.running());
        return instance;
    }
}
