package io.floci.aws.core.common;

public final class CleanupFailures {
    private CleanupFailures() {
    }

    public static RuntimeException append(RuntimeException first, RuntimeException next) {
        if (first == null) {
            return next;
        }
        if (first != next) {
            first.addSuppressed(next);
        }
        return first;
    }
}
