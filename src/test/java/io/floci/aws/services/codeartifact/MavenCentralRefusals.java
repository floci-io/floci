package io.floci.aws.services.codeartifact;

import io.floci.aws.testutil.LogCapture;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.logging.LogRecord;
import java.util.regex.Pattern;

/**
 * What {@link MavenExternalConnectionClient} logged about the external repository while one request ran. The client
 * logs a warning for each fetch or check the repository refused, with a status other than 404 (a 429 rate limit, a
 * 5xx) or no answer at all, naming the path, and stays silent on a 404 and on success. A live test reads those lines,
 * not a later request of its own, to tell the repository's refusal of that very request from a fault of Floci's.
 */
final class MavenCentralRefusals {

    private MavenCentralRefusals() {
    }

    /** {@code result}, and the warnings the client logged while it was produced. */
    record Captured<T>(T result, List<String> warnings) {

        /** The first warning that names {@code path}, or {@code null} when the repository refused nothing of it. */
        String refusalOf(String path) {
            Pattern named = Pattern.compile("(?<![\\w./-])" + Pattern.quote(path) + "(?![\\w./-])");
            return warnings.stream().filter(warning -> named.matcher(warning).find()).findFirst().orElse(null);
        }
    }

    /**
     * Runs {@code request}, keeping the warnings the client logs from any thread while it runs: for an HTTP test, whose
     * request the client serves on one of Floci's own threads.
     */
    static <T> Captured<T> capture(Supplier<T> request) {
        return capture(request, LogCapture::capture);
    }

    /**
     * Runs {@code request}, keeping only the warnings the client logs on the calling thread: for a plain test, which
     * calls the client itself, while another class may log through the same logger at the same time.
     */
    static <T> Captured<T> captureFromThisThread(Supplier<T> request) {
        return capture(request, LogCapture::captureFromThisThread);
    }

    private static <T> Captured<T> capture(Supplier<T> request,
            BiFunction<Class<?>, Runnable, List<LogRecord>> logs) {
        AtomicReference<T> result = new AtomicReference<>();
        List<String> warnings = LogCapture.warnings(
                logs.apply(MavenExternalConnectionClient.class, () -> result.set(request.get())));
        return new Captured<>(result.get(), warnings);
    }

    /**
     * Why a test whose request Floci answered {@code status} cannot check what it checks: {@code refusal}, when the
     * repository refused the path ({@code refusal} not {@code null}) and {@code status} is one a refused fetch or check
     * of it produces ({@code refusedStatuses}: a 404 for a retention, a 200 or 201 for a publish let through).
     * {@code null} otherwise, as for a 401, 403 or 5xx of Floci's own, which the test asserts as it is.
     */
    static String skipReason(int status, Set<Integer> refusedStatuses, String refusal) {
        return refusal != null && refusedStatuses.contains(status) ? refusal : null;
    }
}
