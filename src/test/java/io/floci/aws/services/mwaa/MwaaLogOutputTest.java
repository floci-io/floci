package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs the shell and Python the Airflow container runs to mark its log. */
// A read of a line that never comes does not end by itself, so the test is abandoned rather than interrupted.
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class MwaaLogOutputTest {

    private static final String TASK = "dag_id=d/run_id=manual__2025-01-01T00:00:00+00:00/task_id=t/attempt=1.log";
    private static final String TASK_STREAM =
            "dag_id=d/run_id=manual__2025-01-01T00_00_00+00_00/task_id=t/attempt=1.log";

    @Test
    void theFileReaderSendsEachEventOnceUnderItsStream(@TempDir Path logs) throws Exception {
        Process first = readFiles(logs);
        try (BufferedReader output = first.inputReader(StandardCharsets.UTF_8)) {
            awaitStarted(logs);
            append(logs, TASK, "[2025-01-01] {a.py:1} ERROR - broken\nTraceback:\n  line é\n[2025-01-01] INFO - on\n");
            assertEvent(output, true, TASK_STREAM, "[2025-01-01] {a.py:1} ERROR - broken\nTraceback:\n  line é");
            assertEvent(output, true, TASK_STREAM, "[2025-01-01] INFO - on");

            append(logs, "dag_id=d/attempt=2.log", "{\"event\": \"one\"}\n{\"event\": \"two\"}\n");
            assertEvent(output, true, "dag_id=d/attempt=2.log", "{\"event\": \"one\"}");
            assertEvent(output, true, "dag_id=d/attempt=2.log", "{\"event\": \"two\"}");

            append(logs, "scheduler/2025-01-01/team/d.py.log", "[2025-01-01] parsed\n");
            assertEvent(output, false, "scheduler_d.py.log", "[2025-01-01] parsed");
            append(logs, "dag_processor/2025-01-01/dags-folder/d.py.log", "{\"event\": \"parsed\"}\n");
            assertEvent(output, false, "scheduler_dag_processor_d.py.log", "{\"event\": \"parsed\"}");
            append(logs, "dag_processor_manager/dag_processor_manager.log", "[2025-01-01] managed\n");
            assertEvent(output, false, "dag_processor_manager.log", "[2025-01-01] managed");
        } finally {
            stop(first);
        }

        // The environment comes back on the same volume: what was sent is not sent again, the rest is.
        append(logs, TASK, "[2025-01-01] INFO - while no reader ran\n");
        Process second = readFiles(logs);
        try (BufferedReader output = second.inputReader(StandardCharsets.UTF_8)) {
            assertEvent(output, true, TASK_STREAM, "[2025-01-01] INFO - while no reader ran");
        } finally {
            stop(second);
        }
    }

    @Test
    void aLongEventTakesSeveralLinesDockerDoesNotCut(@TempDir Path logs) throws Exception {
        String emoji = "\uD83D\uDE00";
        Process reader = readFiles(logs);
        try (BufferedReader output = reader.inputReader(StandardCharsets.UTF_8)) {
            awaitStarted(logs);
            // One line longer than one read of the file, whose end falls inside a character.
            String message = "x" + emoji.repeat(300_000);
            append(logs, TASK, message + "\n");

            StringBuilder joined = new StringBuilder();
            while (joined.length() < message.length()) {
                String line = output.readLine();
                assertTrue(line.length() < 16 * 1024, () -> "A line of " + line.length());
                JsonNode part = eventOf(line);
                assertEquals(joined.isEmpty(), part.get("first").asBoolean());
                joined.append(part.get("message").asString());
                assertEquals(joined.length() < message.length(), part.get("more").asBoolean());
            }
            assertEquals(message, joined.toString());
        } finally {
            stop(reader);
        }
    }

    @Test
    void theFilesOfAnEnvironmentFromBeforeTheReaderCountAsRead(@TempDir Path logs) throws Exception {
        append(logs, "dag_id=old/attempt=1.log", "[2024-01-01] INFO - old\n");
        Process reader = readFiles(logs);
        try (BufferedReader output = reader.inputReader(StandardCharsets.UTF_8)) {
            awaitStarted(logs);
            append(logs, "dag_id=old/attempt=1.log", "[2025-01-01] INFO - new\n");
            assertEvent(output, true, "dag_id=old/attempt=1.log", "[2025-01-01] INFO - new");
        } finally {
            stop(reader);
        }
    }

    @Test
    void aComponentsOutputIsMarkedAcrossItsRestarts() throws Exception {
        String component = "test-" + ProcessHandle.current().pid();
        Path pipe = Path.of("/tmp/floci-" + component + ".pipe");
        String command = "(for run in 1 2; do sh -c \"echo out $run; echo err $run >&2\"; done)";
        Process shell = shell("exec 2>&1; " + MwaaLogOutput.markedInBackground(component, "[scheduler] ", command)
                + "wait");
        try (BufferedReader output = shell.inputReader(StandardCharsets.UTF_8)) {
            for (String expected : new String[] {"out 1", "err 1", "out 2", "err 2"}) {
                assertEquals("[scheduler] " + expected, output.readLine());
            }
        } finally {
            stop(shell);
            Files.deleteIfExists(pipe);
        }
    }

    private static Process readFiles(Path logs) throws IOException {
        return shell(MwaaLogOutput.readFilesInBackground(logs.toString()) + "wait");
    }

    private static Process shell(String script) throws IOException {
        return new ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start();
    }

    /** The reader saves how far the files there were are read once it has listed them. */
    private static void awaitStarted(Path logs) {
        await().atMost(Duration.ofSeconds(20)).until(() -> Files.exists(logs.resolve(".floci-log-offsets")));
    }

    private static void append(Path logs, String file, String text) throws IOException {
        Path path = logs.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static void assertEvent(BufferedReader output, boolean task, String stream, String message)
            throws IOException {
        String line = output.readLine();
        JsonNode event = eventOf(line);
        assertTrue(event.get("first").asBoolean() && !event.get("more").asBoolean(), line);
        assertEquals(task, event.get("task").asBoolean(), line);
        assertEquals(stream, event.get("stream").asString());
        assertEquals(message, event.get("message").asString());
    }

    private static JsonNode eventOf(String line) {
        assertTrue(line != null && line.startsWith("[log-file] "), line);
        return JacksonConfig.jsonMapper().readTree(line.substring("[log-file] ".length()));
    }

    private static void stop(Process shell) throws InterruptedException {
        shell.descendants().forEach(ProcessHandle::destroyForcibly);
        shell.destroyForcibly().waitFor();
        shell.descendants().forEach(ProcessHandle::destroyForcibly);
    }
}
