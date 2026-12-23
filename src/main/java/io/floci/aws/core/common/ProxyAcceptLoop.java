package io.floci.aws.core.common;

import java.time.Duration;

public final class ProxyAcceptLoop {

    public static final Duration DEFAULT_STOP_TIMEOUT = Duration.ofSeconds(5);

    private ProxyAcceptLoop() {
    }

    /** A closed listener can retain its port until the thread blocked in accept exits. */
    public static void awaitExit(Thread acceptThread, Duration timeout, String proxy, String resource) {
        if (acceptThread == null || acceptThread == Thread.currentThread() || !acceptThread.isAlive()) {
            return;
        }
        try {
            if (!acceptThread.join(timeout)) {
                throw new IllegalStateException(proxy + " accept loop did not stop for " + resource);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while stopping " + proxy + " for " + resource, e);
        }
    }
}
