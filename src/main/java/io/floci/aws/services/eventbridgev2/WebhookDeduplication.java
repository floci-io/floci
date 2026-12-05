package io.floci.aws.services.eventbridgev2;

import java.time.Clock;

/**
 * The request hashes each webhook event source saw in the last five minutes, for {@code CONTENT_BASED}
 * deduplication. They are kept in memory only.
 */
final class WebhookDeduplication {
    private final DeduplicationWindow<String, Boolean> window;

    WebhookDeduplication(Clock clock) {
        this.window = new DeduplicationWindow<>(clock);
    }

    /** Records the hash for the source and returns true, or returns false when the source saw it in the window. */
    boolean firstSeen(String sourceArn, String hash) {
        return window.record(sourceArn, hash, Boolean.TRUE);
    }

    void forget(String sourceArn, String hash) {
        window.forget(sourceArn, hash);
    }

    void forget(String sourceArn) {
        window.forget(sourceArn);
    }

    void forgetExpired() {
        window.forgetExpired();
    }

    void clear() {
        window.clear();
    }
}
