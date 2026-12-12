package io.floci.aws.services.emr;

import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.emr.EmrServiceFixture.REGION;
import static io.floci.aws.services.emr.EmrServiceFixture.cluster;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmrServiceFixtureTest {

    private final EmrServiceFixture fixture = new EmrServiceFixture();

    @Test
    void anotherThreadCanPublishWhileAWakeupIsRunning() {
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            fixture.runWakeup(() -> {
                Future<?> publication = executor.submit(() ->
                        fixture.service.runJobFlow(cluster("other-thread", true), REGION));
                assertDoesNotThrow(() -> publication.get(5, TimeUnit.SECONDS));
            });
        }
        assertEquals(List.of("STARTING", "WAITING"), fixture.states());
    }

    @Test
    void theWakeupThreadCannotPublish() {
        AssertionFailedError failure = assertThrows(AssertionFailedError.class, () ->
                fixture.runWakeup(() -> fixture.service.runJobFlow(cluster("same-thread", true), REGION)));
        assertTrue(failure.getMessage().contains("published by a wakeup itself"));
        assertTrue(fixture.published.isEmpty());
    }

    @Test
    void failedWakeupClearsItsPublicationRestriction() {
        IllegalStateException failure = new IllegalStateException("callback failed");
        assertEquals(failure, assertThrows(IllegalStateException.class, () -> fixture.runWakeup(() -> {
            throw failure;
        })));
        fixture.service.runJobFlow(cluster("after-failure", true), REGION);
        assertEquals(List.of("STARTING", "WAITING"), fixture.states());
    }

    @Test
    void nestedWakeupRetainsTheOuterPublicationRestriction() {
        fixture.runWakeup(() -> {
            fixture.runWakeup(() -> { });
            AssertionFailedError failure = assertThrows(AssertionFailedError.class, () ->
                    fixture.service.runJobFlow(cluster("outer-wakeup", true), REGION));
            assertTrue(failure.getMessage().contains("published by a wakeup itself"));
        });
        assertTrue(fixture.published.isEmpty());
    }
}
