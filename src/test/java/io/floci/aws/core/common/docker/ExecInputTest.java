package io.floci.aws.core.common.docker;

import io.floci.aws.testing.HelperShellFixture;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Runs the wrapper with this host's {@code /bin/sh}, against a client that records what it was given. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ExecInputTest {

    private static final String SECRET = "Pw-7f3a9c";

    @TempDir
    Path directory;

    @Test
    void theClientReadsTheInputOnItsStdinAndNowhereElse() throws Exception {
        String input = "ALTER ROLE \"rdsadmin\" WITH PASSWORD '" + SECRET + "';\nSELECT 1;";
        String[] command = ExecInput.command(recordingClient().toString(), "-f", "-");

        assertEquals(0, run(command, input, 0), HelperShellFixture.output(directory));

        assertEquals(input + "\n", Files.readString(directory.resolve("stdin")));
        assertEquals(List.of("-f", "-"), Files.readAllLines(directory.resolve("arguments")));
        String environment = Files.readString(directory.resolve("environment"));
        assertFalse(environment.contains(ExecInput.VARIABLE), environment);
        assertFalse(environment.contains(SECRET), environment);
        for (String part : command) {
            assertFalse(part.contains(SECRET), part);
        }
    }

    @Test
    void whatTheShellWouldReadArrivesAsWrittenAndRunsNothing() throws Exception {
        Path marker = directory.resolve("ran");
        String input = "$(touch " + marker + ") `touch " + marker + "` $HOME %s %d \\n \\c -n '\"";

        assertEquals(0, run(ExecInput.command(recordingClient().toString()), input, 0),
                HelperShellFixture.output(directory));

        assertEquals(input + "\n", Files.readString(directory.resolve("stdin")));
        assertFalse(Files.exists(marker));
    }

    @Test
    void theCommandExitsWithTheClientsStatus() throws Exception {
        assertEquals(3, run(ExecInput.command(recordingClient().toString()), "SELECT 1;", 3));
    }

    private Path recordingClient() throws IOException {
        Path bin = Files.createDirectories(directory.resolve("bin"));
        HelperShellFixture.writeTool(bin, "client", """
                printf '%s\\n' "$@" > "$RECORD/arguments"
                cat > "$RECORD/stdin"
                env > "$RECORD/environment"
                exit "$CLIENT_EXIT"
                """);
        return bin.resolve("client");
    }

    private int run(String[] command, String input, int clientExit) throws Exception {
        String entry = ExecInput.environment(input);
        int separator = entry.indexOf('=');
        return HelperShellFixture.run(command, directory, Map.of(
                entry.substring(0, separator), entry.substring(separator + 1),
                "RECORD", directory.toString(),
                "CLIENT_EXIT", String.valueOf(clientExit)));
    }
}
