package io.floci.aws.testing;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Deletes what a test created, in reverse order, after each test. The {@code @QuarkusTest}
 * emulator is shared by every test class, so a resource left behind outlives the class that made
 * it: one under {@code cn-north-1} shows up in every later cross-region listing (ResourceExplorer
 * scans all resources), and an IAM user or an S3 bucket shows up in the next class to list either
 * one unscoped. A test that leaves such a resource registers each create here.
 *
 * <pre>{@code
 * @RegisterExtension
 * final PartitionCleanup cleanup = new PartitionCleanup();
 * ...
 * createTable(region, name);
 * cleanup.register(() -> deleteTable(region, name));
 * }</pre>
 *
 * By default, a failing cleanup is reported on stderr so the assertion that actually failed
 * stays the headline. Tests that need to fail on a leaked resource can use {@link #strict()}.
 */
public final class PartitionCleanup implements AfterEachCallback {

    private final Deque<Runnable> actions = new ArrayDeque<>();
    private final boolean strict;

    public PartitionCleanup() {
        this(false);
    }

    private PartitionCleanup(boolean strict) {
        this.strict = strict;
    }

    public static PartitionCleanup strict() {
        return new PartitionCleanup(true);
    }

    public void register(Runnable action) {
        actions.push(action);
    }

    @Override
    public void afterEach(ExtensionContext context) {
        AssertionError cleanupFailure = null;
        while (!actions.isEmpty()) {
            Runnable action = actions.pop();
            try {
                action.run();
            } catch (RuntimeException | AssertionError e) {
                if (strict) {
                    if (cleanupFailure == null) {
                        cleanupFailure = new AssertionError("PartitionCleanup: cleanup step failed after "
                                + context.getDisplayName(), e);
                    } else {
                        cleanupFailure.addSuppressed(e);
                    }
                } else {
                    System.err.println("PartitionCleanup: cleanup step failed after "
                            + context.getDisplayName() + ": " + e);
                }
            }
        }
        if (cleanupFailure != null) {
            if (context.getExecutionException().isPresent()) {
                context.getExecutionException().get().addSuppressed(cleanupFailure);
            } else {
                throw cleanupFailure;
            }
        }
    }
}
