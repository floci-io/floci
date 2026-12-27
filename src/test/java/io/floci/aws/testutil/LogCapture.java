package io.floci.aws.testutil;

import org.jboss.logmanager.ExtLogRecord;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

/** Captures a class logger for the duration of one test action. */
public final class LogCapture {

    private static final Formatter JUL = new SimpleFormatter();

    private LogCapture() {
    }

    public static List<LogRecord> capture(Class<?> source, Runnable action) {
        // A record logged from another thread while the action runs is collected too.
        List<LogRecord> records = new CopyOnWriteArrayList<>();
        withHandler(source, records::add, () -> {
            action.run();
            return null;
        });
        return records;
    }

    /**
     * Like {@link #capture}, keeping only what the calling thread logged: plain test classes run side
     * by side, and another one using {@code source} would otherwise land its own lines in the capture.
     */
    public static List<LogRecord> captureFromThisThread(Class<?> source, Runnable action) {
        List<LogRecord> records = new ArrayList<>();
        listenFromThisThread(source, records::add, action);
        return records;
    }

    /**
     * The text of each record {@code source} logged from this thread while {@code action} ran, as {@link #formatted}
     * reads it.
     */
    public static List<String> formattedFromThisThread(Class<?> source, Runnable action) {
        return captureFromThisThread(source, action).stream().map(LogCapture::formatted).toList();
    }

    /**
     * The text of each record {@code source} logged while {@code action} ran, from any thread, as {@link #formatted}
     * reads it: what a server thread logs for a request the action sends.
     */
    public static List<String> formatted(Class<?> source, Runnable action) {
        return capture(source, action).stream().map(LogCapture::formatted).toList();
    }

    /**
     * As {@link #formatted(Class, Runnable)}, for an action that may throw a checked exception, as a signed request
     * does: the exception is rethrown wrapped in an {@link IllegalStateException}.
     */
    public static List<String> formattedCalling(Class<?> source, Callable<?> action) {
        return formatted(source, () -> {
            try {
                action.call();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /**
     * The lines of {@link #formattedCalling} that contain {@code needle}: what a server thread logs for the one request
     * a test names by it, such as its role, access key or target.
     */
    public static List<String> formattedContaining(Class<?> source, String needle, Callable<?> action) {
        return formattedCalling(source, action).stream().filter(line -> line.contains(needle)).toList();
    }

    /**
     * Like {@link #captureFromThisThread}, handing each record to {@code listener} as it is logged rather than
     * collecting them, so a test can interleave the log lines with the other events it records.
     */
    public static void listenFromThisThread(Class<?> source, Consumer<LogRecord> listener, Runnable action) {
        Thread caller = Thread.currentThread();
        withHandler(source, record -> {
            if (Thread.currentThread() == caller) {
                listener.accept(record);
            }
        }, () -> {
            action.run();
            return null;
        });
    }

    /**
     * The record's text as a reader sees it, formatted the way its logging backend formats it: a JBoss
     * LogManager record, which the tests' {@code java.util.logging.manager} hands out, in its own
     * format style ({@code printf} for {@code infof}, {@code MessageFormat} for {@code infov}), and any
     * other record as {@link java.util.logging.Formatter#formatMessage} does, which leaves a pattern it
     * cannot format as it is. A record without a message reads {@code "null"}.
     */
    public static String formatted(LogRecord record) {
        String text = record instanceof ExtLogRecord ext ? ext.getFormattedMessage() : JUL.formatMessage(record);
        return String.valueOf(text);
    }

    /**
     * The text of each record at {@code WARN} or above, in order, as {@link #formatted} reads it. Compared by severity,
     * not identity: JBoss LogManager has its own Level constants, so its WARN is not java.util.logging's WARNING.
     */
    public static List<String> warnings(List<LogRecord> records) {
        return records.stream()
                .filter(record -> record.getLevel().intValue() >= Level.WARNING.intValue())
                .map(LogCapture::formatted)
                .toList();
    }

    /** Runs the action with capture installed, then waits for a matching asynchronous record. */
    public static <T> T awaitRecord(Class<?> source, Duration timeout, Predicate<LogRecord> matches,
                                    Supplier<T> action) {
        CompletableFuture<LogRecord> matched = new CompletableFuture<>();
        return withHandler(source, record -> {
            if (matches.test(record)) {
                matched.complete(record);
            }
        }, () -> {
            T result = action.get();
            matched.orTimeout(timeout.toNanos(), TimeUnit.NANOSECONDS).join();
            return result;
        });
    }

    private static <T> T withHandler(Class<?> source, Consumer<LogRecord> observer, Supplier<T> action) {
        Logger logger = Logger.getLogger(source.getName());
        Level originalLevel = logger.getLevel();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                observer.accept(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        handler.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            logger.setLevel(Level.ALL);
            return action.get();
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(originalLevel);
        }
    }
}
