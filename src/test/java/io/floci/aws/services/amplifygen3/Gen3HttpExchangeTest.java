package io.floci.aws.services.amplifygen3;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Gen3HttpExchangeTest {

    private static final Duration LONG = Duration.ofMinutes(1);

    private final HttpGet request = new HttpGet("http://localhost/");
    private final CountDownLatch never = new CountDownLatch(1);

    @Test
    void anExchangeThatDoesNotEndIsGivenUp() {
        assertThrows(SocketTimeoutException.class, () -> Gen3HttpExchange.within(Duration.ofMillis(20), request, () -> {
            never.await();
            return "late";
        }));
        assertTrue(request.isCancelled());
    }

    @Test
    void theCallerStaysInterrupted() {
        Thread.currentThread().interrupt();
        assertThrows(InterruptedIOException.class, () -> Gen3HttpExchange.within(LONG, request, () -> {
            never.await();
            return "late";
        }));
        assertTrue(Thread.interrupted());
    }

    @Test
    void theAnswerOrTheFailureOfTheExchangeIsPassedOn() throws IOException {
        assertEquals("answer", Gen3HttpExchange.within(LONG, request, () -> "answer"));
        IOException refused = new IOException("refused");
        assertSame(refused, assertThrows(IOException.class, () -> Gen3HttpExchange.within(LONG, request, () -> {
            throw refused;
        })));
        IllegalArgumentException wrong = new IllegalArgumentException("wrong");
        assertSame(wrong, assertThrows(IllegalArgumentException.class, () ->
                Gen3HttpExchange.within(LONG, request, () -> {
                    throw wrong;
                })));
    }
}
