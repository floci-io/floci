package io.floci.aws.services.ssm;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.StreamingDocker;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

@ApplicationScoped
public class SsmDirectCommandExecutor {

    private static final Logger LOG = Logger.getLogger(SsmDirectCommandExecutor.class);
    private static final String RUN_SHELL_SCRIPT = "AWS-RunShellScript";

    private final DockerClient dockerClient;
    /** Carries a command's output, a stream that stays open for as long as the command runs. */
    private final DockerClient streamingDockerClient;
    private final Ec2Service ec2Service;
    private final RegionResolver regionResolver;

    @Inject
    public SsmDirectCommandExecutor(DockerClient dockerClient, @StreamingDocker DockerClient streamingDockerClient,
                                    Ec2Service ec2Service, RegionResolver regionResolver) {
        this.dockerClient = dockerClient;
        this.streamingDockerClient = streamingDockerClient;
        this.ec2Service = ec2Service;
        this.regionResolver = regionResolver;
    }

    public Optional<ExecutionResult> executeIfSupported(
            String instanceId,
            String documentName,
            Map<String, List<String>> parameters,
            int timeoutSeconds) {
        return executeIfSupported(null, instanceId, documentName, parameters, timeoutSeconds);
    }

    public Optional<ExecutionResult> executeIfSupported(
            String accountId,
            String instanceId,
            String documentName,
            Map<String, List<String>> parameters,
            int timeoutSeconds) {
        if (!RUN_SHELL_SCRIPT.equals(documentName)) {
            return Optional.empty();
        }
        Instance instance = containerInstance(accountId, instanceId).orElse(null);
        if (instance == null) {
            return Optional.empty();
        }

        String script = String.join("\n", parameters.getOrDefault("commands", List.of()));
        if (script.isBlank()) {
            return Optional.of(ExecutionResult.success("", "", 0));
        }

        String workingDirectory = parameters.getOrDefault("workingDirectory", List.of(""))
                .stream()
                .filter(value -> value != null && !value.isBlank())
                .findFirst()
                .orElse(null);

        try {
            return Optional.of(executeInContainer(instance.getDockerContainerId(), script, workingDirectory, timeoutSeconds));
        }
        catch (Exception e) {
            LOG.warnv(e, "SSM direct command failed for instance {0}", instanceId);
            return Optional.of(ExecutionResult.failed("", e.getMessage() != null ? e.getMessage() : e.toString(), 1));
        }
    }

    public boolean supports(String instanceId, String documentName) {
        return supports(null, instanceId, documentName);
    }

    public boolean supports(String accountId, String instanceId, String documentName) {
        return RUN_SHELL_SCRIPT.equals(documentName) && isContainerBacked(accountId, instanceId);
    }

    /**
     * Whether {@code instanceId} is a Floci EC2 instance whose Docker container is running.
     * Only such instances get direct command execution and an IMDS registration; any other
     * managed instance is served through the SSM agent polling flow.
     */
    public boolean isContainerBacked(String instanceId) {
        return isContainerBacked(null, instanceId);
    }

    public boolean isContainerBacked(String accountId, String instanceId) {
        return containerInstance(accountId, instanceId).isPresent();
    }

    /**
     * The instance a command runs on, looked up in the Region of the request, which the background execution keeps.
     * The caller's permission is checked on the instance's ARN in that Region, so an instance of another Region is
     * left to the agent flow, as an ID that EC2 does not know is.
     */
    private Optional<Instance> containerInstance(String accountId, String instanceId) {
        return ec2Service.findInstanceForAccount(accountId != null ? accountId : regionResolver.getAccountId(),
                        regionResolver.getRegion(), instanceId)
                .filter(instance -> instance.getDockerContainerId() != null
                        && !instance.getDockerContainerId().isBlank())
                .filter(instance -> accountId != null
                        ? ec2Service.isInstanceContainerRunning(accountId, instanceId)
                        : ec2Service.isInstanceContainerRunning(instanceId));
    }

    private ExecutionResult executeInContainer(String containerId, String script, String workingDirectory, int timeoutSeconds)
            throws InterruptedException {
        SsmCommandTimeout timeout = new SsmCommandTimeout(SsmCommandService.MAX_STDERR_CHARS);
        String[] cmd = {"sh", "-c", timeout.wrap(script, timeoutSeconds)};
        ExecCreateCmd create = dockerClient.execCreateCmd(containerId)
                .withCmd(cmd)
                .withAttachStdout(true)
                .withAttachStderr(true);
        if (workingDirectory != null) {
            create.withWorkingDir(workingDirectory);
        }

        String execId = create.exec().getId();
        CountDownLatch latch = new CountDownLatch(1);
        BoundedOutputCollector stdout = new BoundedOutputCollector(SsmCommandService.MAX_STDOUT_CHARS);
        Instant start = Instant.now();

        ResultCallback<Frame> callback = streamingDockerClient.execStartCmd(execId)
                .exec(new ResultCallback.Adapter<Frame>() {
            @Override
            public void onNext(Frame frame) {
                byte[] payload = frame.getPayload();
                if (payload == null) {
                    return;
                }
                if (frame.getStreamType() == StreamType.STDERR) {
                    timeout.writeError(payload);
                } else {
                    stdout.write(payload);
                }
            }

            @Override
            public void onComplete() {
                latch.countDown();
            }

            @Override
            public void onError(Throwable throwable) {
                timeout.writeError((throwable.getMessage() != null ? throwable.getMessage() : throwable.toString())
                        .getBytes(StandardCharsets.UTF_8));
                latch.countDown();
            }
        });

        boolean completed = latch.await(hostTimeoutSeconds(timeoutSeconds), TimeUnit.SECONDS);
        if (!completed) {
            closeQuietly(callback);
            return ExecutionResult.timedOut(
                    stdout.content(),
                    "Timed out after " + timeoutSeconds + "s",
                    start);
        }

        Long exitCode = dockerClient.inspectExecCmd(execId).exec().getExitCodeLong();
        int responseCode = exitCode != null ? exitCode.intValue() : 1;
        String standardOutput = stdout.content();
        String standardError = timeout.standardError();
        if (timeout.timedOut()) {
            logFailureDiagnostics(containerId);
            return ExecutionResult.timedOut(standardOutput, standardError, start);
        }
        if (responseCode == 0) {
            return ExecutionResult.success(standardOutput, standardError, responseCode, start);
        }
        logFailureDiagnostics(containerId);
        return ExecutionResult.failed(standardOutput, standardError, responseCode, start);
    }

    static String timeoutWrappedScript(String script, int timeoutSeconds) {
        return new SsmCommandTimeout(SsmCommandService.MAX_STDERR_CHARS).wrap(script, timeoutSeconds);
    }

    static String diagnosticWrappedScript(String script) {
        return "sh -c " + SsmCommandTimeout.quote(script);
    }

    private void logFailureDiagnostics(String containerId) {
        try {
            String diagnostics = collectFailureDiagnostics(containerId);
            if (!diagnostics.isBlank()) {
                LOG.warnf("SSM direct command failed; compact service diagnostics:%n%s", diagnostics);
            }
        }
        catch (Exception e) {
            LOG.debugv(e, "Unable to collect SSM direct command diagnostics for container {0}", containerId);
        }
    }

    private String collectFailureDiagnostics(String containerId) throws InterruptedException {
        ExecCreateCmd create = dockerClient.execCreateCmd(containerId)
                .withCmd("sh", "-c", failureDiagnosticsScript())
                .withAttachStdout(true)
                .withAttachStderr(true);
        String execId = create.exec().getId();
        CountDownLatch latch = new CountDownLatch(1);
        BoundedOutputCollector output = new BoundedOutputCollector(SsmCommandService.MAX_STDOUT_CHARS);
        ResultCallback<Frame> callback = dockerClient.execStartCmd(execId).exec(new ResultCallback.Adapter<Frame>() {
            @Override
            public void onNext(Frame frame) {
                byte[] payload = frame.getPayload();
                if (payload == null) {
                    return;
                }
                output.write(payload);
            }

            @Override
            public void onComplete() {
                latch.countDown();
            }

            @Override
            public void onError(Throwable throwable) {
                latch.countDown();
            }
        });
        boolean completed = latch.await(2, TimeUnit.SECONDS);
        if (!completed) {
            closeQuietly(callback);
        }
        return output.content();
    }

    static String failureDiagnosticsScript() {
        return """
                floci_ssm_redact() {
                  sed -E \\
                    -e 's/(Authorization:[[:space:]]*Bearer[[:space:]]*)[^[:space:]]+/\\1[REDACTED]/Ig' \\
                    -e 's/((password|passwd|secret|token|client[-_ ]?secret)[^=:\\r\\n]{0,80}[=:][[:space:]]*)[^[:space:]]+/\\1[REDACTED]/Ig'
                }
                echo "[floci:ssm] listening ports"
                (ss -ltnp 2>/dev/null || netstat -ltnp 2>/dev/null || true) | head -40 | floci_ssm_redact
                echo "[floci:ssm] processes"
                (ps -eo pid,ppid,comm,args 2>/dev/null || ps aux 2>/dev/null || true) | head -40 | floci_ssm_redact || true
                log_count=0
                for log in /var/log/*.log /var/log/*/*.log; do
                  [ -f "$log" ] || continue
                  log_count=$((log_count + 1))
                  [ "$log_count" -le 5 ] || break
                  echo "[floci:ssm] log tail: $log"
                  tail -40 "$log" 2>/dev/null | floci_ssm_redact || true
                done
                """;
    }

    private static long hostTimeoutSeconds(int timeoutSeconds) {
        if (timeoutSeconds < 1) {
            return 0;
        }
        return timeoutSeconds + 2L;
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        }
        catch (IOException ignored) {
        }
    }

    public record ExecutionResult(
            String status,
            String standardOutput,
            String standardError,
            int responseCode,
            Instant executionStartDateTime,
            Instant executionEndDateTime) {
        static ExecutionResult success(String standardOutput, String standardError, int responseCode) {
            return success(standardOutput, standardError, responseCode, Instant.now());
        }

        static ExecutionResult success(String standardOutput, String standardError, int responseCode, Instant start) {
            return new ExecutionResult("Success", standardOutput, standardError, responseCode, start, Instant.now());
        }

        static ExecutionResult failed(String standardOutput, String standardError, int responseCode) {
            return failed(standardOutput, standardError, responseCode, Instant.now());
        }

        static ExecutionResult failed(String standardOutput, String standardError, int responseCode, Instant start) {
            return new ExecutionResult("Failed", standardOutput, standardError, responseCode, start, Instant.now());
        }

        static ExecutionResult timedOut(String standardOutput, String standardError, Instant start) {
            return new ExecutionResult("TimedOut", standardOutput, standardError, -1, start, Instant.now());
        }
    }
}
