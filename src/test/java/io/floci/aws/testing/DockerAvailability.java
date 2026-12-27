package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;
import org.junit.jupiter.api.Assumptions;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** Probe that lets Docker-backed integration tests skip themselves when no daemon answers. */
public final class DockerAvailability {

    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(30);

    private DockerAvailability() {
    }

    /** True when the Docker server answers a version request within the probe timeout. */
    public static boolean isAvailable() throws InterruptedException {
        return isAvailable("docker", PROBE_TIMEOUT);
    }

    static boolean isAvailable(String docker, Duration timeout) throws InterruptedException {
        Process process;
        try {
            process = new ProcessBuilder(docker, "version", "--format", "{{.Server.Version}}")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException expected) {
            // The Docker CLI is optional on development machines.
            return false;
        }
        try {
            return process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS) && process.exitValue() == 0;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    /** True when the daemon Floci itself talks to, through {@code dockerClient}, answers a ping. */
    public static boolean answers(DockerClient dockerClient) {
        try {
            dockerClient.pingCmd().exec();
            return true;
        } catch (Exception expected) {
            // An unreachable daemon only means the caller skips its test rather than failing it.
            return false;
        }
    }

    /**
     * Skips the calling test unless the daemon {@code dockerClient} talks to answers and runs Linux containers, as the
     * tests that set up network namespaces, nftables or tunnels in them need.
     */
    public static void assumeLinuxDocker(DockerClient dockerClient) {
        String osType = osType(dockerClient);
        Assumptions.assumeTrue("linux".equalsIgnoreCase(osType), "Docker runs " + osType + " containers, not Linux ones");
    }

    private static String osType(DockerClient dockerClient) {
        try {
            return dockerClient.infoCmd().exec().getOsType();
        } catch (RuntimeException unavailable) {
            return Assumptions.abort("Docker daemon is unavailable: " + unavailable.getMessage());
        }
    }
}
