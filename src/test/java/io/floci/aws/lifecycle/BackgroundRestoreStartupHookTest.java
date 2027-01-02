package io.floci.aws.lifecycle;

import io.floci.aws.testutil.LogCapture;
import io.floci.core.lifecycle.StartupOrder;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class BackgroundRestoreStartupHookTest {

    private static final IllegalStateException BOOM = new IllegalStateException("boom");

    @Test
    void aDisabledServiceRestoresNothing() {
        TestHook hook = new TestHook(false, () -> CompletableFuture.completedFuture(null));

        List<LogRecord> records = LogCapture.captureFromThisThread(EmulatorLifecycle.class, hook::onStartup);

        assertEquals(0, hook.restores.get());
        assertEquals(List.of(), records);
    }

    @Test
    void aSuccessfulRestoreLogsNothing() {
        TestHook hook = new TestHook(true, () -> CompletableFuture.completedFuture(null));

        List<LogRecord> records = LogCapture.captureFromThisThread(EmulatorLifecycle.class, hook::onStartup);

        assertEquals(1, hook.restores.get());
        assertEquals(List.of(), records);
    }

    @Test
    void onStartupDoesNotWaitForTheRestore() {
        CompletableFuture<Void> pending = new CompletableFuture<>();
        TestHook hook = new TestHook(true, () -> pending);

        assertTimeoutPreemptively(Duration.ofSeconds(1), hook::onStartup);

        assertEquals(1, hook.restores.get());
    }

    @Test
    void aFailedRestoreIsLoggedAtErrorWithItsStackTraceUnderTheLifecycleCategory() {
        TestHook hook = new TestHook(true, () -> CompletableFuture.failedFuture(BOOM));

        List<LogRecord> records = LogCapture.captureFromThisThread(EmulatorLifecycle.class, hook::onStartup);

        assertEquals(1, records.size(), records.toString());
        assertEquals("ERROR Failed to restore the test runtime at startup", describe(records.get(0)));
        assertSame(BOOM, records.get(0).getThrown());
    }

    @Test
    void aRestoreThatThrowsBeforeItsFutureExistsFailsTheStartup() {
        TestHook hook = new TestHook(true, () -> {
            throw BOOM;
        });

        assertSame(BOOM, assertThrows(IllegalStateException.class, hook::onStartup));
    }

    @Test
    void aHookCanLogItsFailureItsOwnWay() {
        TestHook hook = new TestHook(true, () -> CompletableFuture.failedFuture(BOOM)) {
            @Override
            protected void logRestoreFailure(Throwable failure) {
                LOG.warnv("{0}: {1}", restoreFailureMessage(), failure.getMessage());
            }
        };

        List<LogRecord> records = LogCapture.captureFromThisThread(EmulatorLifecycle.class, hook::onStartup);

        assertEquals(1, records.size(), records.toString());
        assertEquals("WARN Failed to restore the test runtime at startup: boom", describe(records.get(0)));
    }

    private static String describe(LogRecord record) {
        return record.getLevel().getName() + " " + LogCapture.formatted(record);
    }

    private static class TestHook extends BackgroundRestoreStartupHook {

        final AtomicInteger restores = new AtomicInteger();
        private final boolean enabled;
        private final Supplier<CompletableFuture<Void>> restore;

        TestHook(boolean enabled, Supplier<CompletableFuture<Void>> restore) {
            this.enabled = enabled;
            this.restore = restore;
        }

        @Override
        public String startupHookName() {
            return "test runtime";
        }

        @Override
        public int startupOrder() {
            return StartupOrder.RUNTIME_RESTORE;
        }

        @Override
        protected boolean serviceEnabled() {
            return enabled;
        }

        @Override
        protected CompletableFuture<Void> restorePersistedRuntime() {
            restores.incrementAndGet();
            return restore.get();
        }

        @Override
        protected String restoreFailureMessage() {
            return "Failed to restore the test runtime at startup";
        }
    }
}
