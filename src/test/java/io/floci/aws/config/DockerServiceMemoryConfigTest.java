package io.floci.aws.config;

import io.floci.aws.testing.ParallelLocks;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The documented environment variable names a service in the map its container's label is looked up in. */
@ResourceLock(ParallelLocks.CONFIG_MAPPING)
class DockerServiceMemoryConfigTest {

    @Test
    void anEnvironmentVariableLimitsTheServiceItNames() {
        EmulatorConfig config = new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withSources(new EnvConfigSource(Map.of("FLOCI_DOCKER_SERVICE_MEMORY_MB_RDS", "1024"), 300))
                .withMapping(EmulatorConfig.class)
                .build().getConfigMapping(EmulatorConfig.class);

        assertEquals(Map.of("rds", 1024), config.docker().serviceMemoryMb());
    }
}
