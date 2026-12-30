package io.floci.aws.config;

import io.floci.core.docker.ContainerDetector;
import io.quarkus.runtime.StartupEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisabledOnOs(OS.WINDOWS)
class BedrockRuntimeCliValidationTest {

    @TempDir
    Path dir;

    @Test
    void cliBackendStartsInsideAContainerWhenTheCommandIsInstalledThere() throws IOException {
        assertDoesNotThrow(() -> BedrockRuntimeStartupValidator.validateCliBackend(cli(executable().toString()), true, ""));
    }

    @Test
    void aMissingCommandInsideAContainerSaysToInstallItInTheContainer() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> BedrockRuntimeStartupValidator.validateCliBackend(cli("/nonexistent/command"), true, ""));

        assertThat(error.getMessage(), containsString("not an executable file"));
        assertThat(error.getMessage(), containsString("installed in that container"));
    }

    @Test
    void aMissingCommandOnTheHostHasNoContainerHint() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> BedrockRuntimeStartupValidator.validateCliBackend(cli("/nonexistent/command"), false, ""));

        assertThat(error.getMessage(), not(containsString("container")));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void cliBackendNeedsAPositiveMaxConcurrency(int value) throws IOException {
        EmulatorConfig.BedrockCliConfig cli = cli(executable().toString());
        when(cli.maxConcurrency()).thenReturn(value);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> BedrockRuntimeStartupValidator.validateCliBackend(cli, false, ""));

        assertThat(error.getMessage(), containsString("max-concurrency must be positive"));
    }

    @Test
    void cliBackendNeedsACommand() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> BedrockRuntimeStartupValidator.validateCliBackend(cli(null), false, ""));

        assertThat(error.getMessage(), containsString("cli.command is required"));
    }

    @Test
    void cliBackendRejectsACommandThatIsNotExecutable() throws IOException {
        Path script = dir.resolve("not-executable.sh");
        Files.writeString(script, "#!/bin/sh\n");

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> BedrockRuntimeStartupValidator.validateCliBackend(cli(script.toString()), false, ""));

        assertThat(error.getMessage(), containsString("not an executable file"));
    }

    @Test
    void cliBackendAcceptsAnAbsolutePathOrANameOnThePath() throws IOException {
        Path script = executable();

        assertDoesNotThrow(() -> BedrockRuntimeStartupValidator.validateCliBackend(cli(script.toString()), false, ""));
        assertDoesNotThrow(() -> BedrockRuntimeStartupValidator.validateCliBackend(
                cli(script.getFileName().toString()), false, "/nonexistent:" + dir));
    }

    @Test
    void stubBackendStartsWithoutAnyCliSettings() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().bedrockRuntime().proxy().errorBodyTimeoutMillis()).thenReturn(1000);
        when(config.services().bedrockRuntime().enabled()).thenReturn(true);
        when(config.services().bedrockRuntime().backend()).thenReturn("stub");
        when(config.services().bedrockRuntime().guardrails().semanticChecks()).thenReturn("none");
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);

        assertDoesNotThrow(() -> new BedrockRuntimeStartupValidator(config, detector).onStart(new StartupEvent()));
    }

    private Path executable() throws IOException {
        Path script = dir.resolve("bedrock-command");
        Files.writeString(script, "#!/bin/sh\n");
        assertTrue(script.toFile().setExecutable(true));
        return script;
    }

    private static EmulatorConfig.BedrockCliConfig cli(String command) {
        EmulatorConfig.BedrockCliConfig cli = mock(EmulatorConfig.BedrockCliConfig.class);
        when(cli.command()).thenReturn(Optional.ofNullable(command));
        when(cli.args()).thenReturn(Optional.empty());
        when(cli.requestTimeoutSeconds()).thenReturn(300);
        when(cli.maxConcurrency()).thenReturn(4);
        return cli;
    }
}
