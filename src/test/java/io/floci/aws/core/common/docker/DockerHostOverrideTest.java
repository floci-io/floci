package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DockerHostOverrideTest {

    @Test
    void onlyTheDockerKeyIsUsedWithoutAWarning() {
        AtomicBoolean warned = new AtomicBoolean();
        List<LogRecord> records = LogCapture.captureFromThisThread(DockerHostOverride.class,
                () -> assertEquals(Optional.of("floci.docker"),
                        DockerHostOverride.resolve("floci.docker", null, warned)));

        assertTrue(records.isEmpty(), () -> "unexpected log lines: " + records);
    }

    @Test
    void onlyTheLambdaKeyIsStillUsedAndWarnsOnce() {
        AtomicBoolean warned = new AtomicBoolean();
        List<LogRecord> records = LogCapture.captureFromThisThread(DockerHostOverride.class, () -> {
            assertEquals(Optional.of("floci.lambda"), DockerHostOverride.resolve(null, "floci.lambda", warned));
            assertEquals(Optional.of("floci.lambda"), DockerHostOverride.resolve(null, "floci.lambda", warned));
            assertEquals(Optional.of("floci.lambda"), DockerHostOverride.resolve("  ", "floci.lambda", warned));
        });

        assertEquals(1, records.size(), () -> "expected one deprecation warning: " + records);
        assertEquals(Level.WARNING, records.getFirst().getLevel());
        String message = LogCapture.formatted(records.getFirst());
        assertThat(message, containsString("floci.services.lambda.docker-host-override is deprecated"));
        assertThat(message, containsString("floci.docker.host-override"));
    }

    @Test
    void theDockerKeyWinsOverTheLambdaKeyWithoutAWarning() {
        AtomicBoolean warned = new AtomicBoolean();
        List<LogRecord> records = LogCapture.captureFromThisThread(DockerHostOverride.class,
                () -> assertEquals(Optional.of("floci.docker"),
                        DockerHostOverride.resolve("floci.docker", "floci.lambda", warned)));

        assertTrue(records.isEmpty(), () -> "unexpected log lines: " + records);
    }

    @Test
    void neitherKeyIsEmpty() {
        assertEquals(Optional.empty(), DockerHostOverride.resolve(null, null, new AtomicBoolean()));
    }

    @Test
    void readsBothKeysFromTheConfig() {
        assertEquals(Optional.of("floci.docker"), config("floci.docker", null).effectiveDockerHostOverride());
        assertEquals(Optional.of("floci.lambda"), config(null, "floci.lambda").effectiveDockerHostOverride());
        assertEquals(Optional.of("floci.docker"), config("floci.docker", "floci.lambda").effectiveDockerHostOverride());
        assertEquals(Optional.empty(), config(null, null).effectiveDockerHostOverride());
    }

    private static EmulatorConfig config(String hostOverride, String lambdaDockerHostOverride) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        when(config.docker()).thenReturn(docker);
        when(config.services()).thenReturn(services);
        when(services.lambda()).thenReturn(lambda);
        when(docker.hostOverride()).thenReturn(Optional.ofNullable(hostOverride));
        when(lambda.dockerHostOverride()).thenReturn(Optional.ofNullable(lambdaDockerHostOverride));
        when(config.effectiveDockerHostOverride()).thenCallRealMethod();
        return config;
    }
}
