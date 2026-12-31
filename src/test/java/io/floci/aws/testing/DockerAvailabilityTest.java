package io.floci.aws.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledOnOs({OS.LINUX, OS.MAC})
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class DockerAvailabilityTest {

    @TempDir
    Path directory;

    @Test
    void probesTheServerVersionOnEveryCall() throws Exception {
        HelperShellFixture.writeTool(directory, "docker", """
                [ "$#" -eq 3 ]
                [ "$1" = version ]
                [ "$2" = --format ]
                [ "$3" = '{{.Server.Version}}' ]
                """);
        String docker = directory.resolve("docker").toString();
        assertTrue(DockerAvailability.isAvailable(docker, Duration.ofSeconds(5)));

        HelperShellFixture.writeTool(directory, "docker", "exit 1");
        assertFalse(DockerAvailability.isAvailable(docker, Duration.ofSeconds(5)));
    }

    @Test
    void missingCliReportsUnavailable() throws InterruptedException {
        String missing = directory.resolve("missing-docker").toString();
        assertFalse(DockerAvailability.isAvailable(missing, Duration.ofSeconds(5)));
    }

    @Test
    void daemonThatMissesTheDeadlineReportsUnavailable() throws Exception {
        HelperShellFixture.writeTool(directory, "docker", "exec sleep 5");
        String docker = directory.resolve("docker").toString();
        assertFalse(DockerAvailability.isAvailable(docker, Duration.ofMillis(100)));
    }
}
