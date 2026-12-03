package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.testing.ParallelLocks;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.smallrye.config.source.yaml.YamlConfigSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Both environment variables bind to their keys in the shipped configuration. */
@ResourceLock(ParallelLocks.TLS_CONFIG)
@ResourceLock(ParallelLocks.CONFIG_MAPPING)
class DockerHostOverrideConfigTest {

    @Test
    void unsetByDefault() throws IOException {
        assertEquals(Optional.empty(), config(Map.of()).effectiveDockerHostOverride());
    }

    @Test
    void theDockerVariableSetsTheDockerKey() throws IOException {
        EmulatorConfig config = config(Map.of("FLOCI_DOCKER_HOST_OVERRIDE", "floci.docker"));

        assertEquals(Optional.of("floci.docker"), config.docker().hostOverride());
        assertEquals(Optional.of("floci.docker"), config.effectiveDockerHostOverride());
    }

    @Test
    void theLambdaVariableStillSetsTheOverride() throws IOException {
        EmulatorConfig config = config(Map.of("FLOCI_SERVICES_LAMBDA_DOCKER_HOST_OVERRIDE", "floci.lambda"));

        assertEquals(Optional.empty(), config.docker().hostOverride());
        assertEquals(Optional.of("floci.lambda"), config.effectiveDockerHostOverride());
    }

    @Test
    void theDockerVariableWinsOverTheLambdaVariable() throws IOException {
        EmulatorConfig config = config(Map.of(
                "FLOCI_DOCKER_HOST_OVERRIDE", "floci.docker",
                "FLOCI_SERVICES_LAMBDA_DOCKER_HOST_OVERRIDE", "floci.lambda"));

        assertEquals(Optional.of("floci.docker"), config.effectiveDockerHostOverride());
    }

    private static EmulatorConfig config(Map<String, String> env) throws IOException {
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withMapping(EmulatorConfig.class)
                .withSources(new YamlConfigSource(Path.of("src/main/resources/application.yml").toUri().toURL()))
                .withSources(new EnvConfigSource(env, 300))
                .build();
        return config.getConfigMapping(EmulatorConfig.class);
    }
}
