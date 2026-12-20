package io.floci.aws.testing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Assertions about processes a test started through a script that writes their pid to a file. */
public final class ProcessAssertions {

    private static final Duration WAIT = Duration.ofSeconds(10);

    private ProcessAssertions() {
    }

    /**
     * Waits up to ten seconds for {@code pidFile} to appear, then up to ten seconds for that process
     * to exit, and fails naming the pid if it still runs. An absent handle means the pid already exited.
     */
    public static void assertProcessGone(Path pidFile) throws Exception {
        long pid = awaitPid(pidFile);
        Optional<ProcessHandle> handle = ProcessHandle.of(pid);
        if (handle.isPresent()) {
            try {
                handle.get().onExit().get(WAIT.toSeconds(), TimeUnit.SECONDS);
            } catch (TimeoutException ignored) {
                // Fall through to the assertion, which reports the pid that is still running.
            }
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "child " + pid + " still runs");
    }

    /** Waits up to ten seconds for a script to write a pid to {@code pidFile}, and returns it. */
    public static long awaitPid(Path pidFile) throws IOException {
        await(pidFile.getFileName() + " written").atMost(WAIT).until(() -> hasPid(pidFile));
        return Long.parseLong(Files.readString(pidFile).trim());
    }

    private static boolean hasPid(Path pidFile) {
        try {
            return Files.exists(pidFile) && !Files.readString(pidFile).isBlank();
        } catch (IOException ignored) {
            // The script may be replacing the file right now; the caller polls again.
            return false;
        }
    }
}
