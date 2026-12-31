package io.floci.aws.services.amplifygen3;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class Gen3BuildSettingsTest {

    private static final JsonNode STORED = new ObjectMapper().readTree("""
            {"InstallCommand": "npm ci", "BuildCommand": "npm run build", "OutputDirectory": "dist"}""");

    @TempDir
    Path folder;

    @Test
    void thePropertiesOfTheFileWinWhereTheyAreNotEmpty() {
        assertEquals(new Gen3BuildSettings("npm ci", "make", "dist"), Gen3BuildSettings.of(Optional.of("""
                {"deploy": {"build": "make", "install": "",}, // the output is the app's
                }"""), STORED));
        assertEquals(new Gen3BuildSettings("npm ci", "npm run build", "dist"),
                Gen3BuildSettings.of(Optional.empty(), STORED));
        assertEquals(new Gen3BuildSettings("", "", "."),
                Gen3BuildSettings.of(Optional.of("{}"), new ObjectMapper().createObjectNode()));
    }

    @Test
    void anOutputOutsideTheAppIsRefused() {
        for (String output : new String[] {"/dist", "../dist", "a/../../b", "a\\\\b"}) {
            assertThrows(IllegalArgumentException.class, () -> Gen3BuildSettings.of(
                    Optional.of("{\"deploy\": {\"output_directory\": \"" + output + "\"}}"), STORED), output);
        }
    }

    @Test
    void theCommandsShareAShellAndTheirOutputIsTaken() throws Exception {
        Gen3BuildSettings settings = new Gen3BuildSettings("export NAME=\"it's\"", "mkdir out && echo $NAME > out/a",
                "out");

        assertTrue(bash(0, settings.script()).contains("# export NAME=\"it's\""));
        bash(0, settings.outputCheck());
        bash(0, settings.outputScript(folder.resolve("taken").toString()));

        assertEquals("it's\n", Files.readString(folder.resolve("taken/a")));
    }

    @Test
    void aFailedInstallEndsTheBuildAndAMissingOutputIsNamed() throws Exception {
        bash(3, new Gen3BuildSettings("(exit 3)", "touch built", "out").script());
        assertTrue(Files.notExists(folder.resolve("built")));

        assertEquals("The build made no output folder out.\n",
                bash(1, new Gen3BuildSettings("", "", "out").outputCheck()));
    }

    private String bash(int exitCode, String content) throws Exception {
        Path script = Files.writeString(folder.resolve("script.sh"), content);
        Path log = folder.resolve("log.txt");
        Process process = new ProcessBuilder("bash", "-e", script.toString()).directory(folder.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(exitCode, process.exitValue(), Files.readString(log));
        return Files.readString(log);
    }
}
