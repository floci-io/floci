package io.floci.aws.services.rds.telemetry;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.container.RdsContainerManager;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PostgresTelemetryCollectorTest {

    @Test
    void discoversTargetsWhileAnExpiryBatchIsRunning() throws InterruptedException {
        RdsService rds = mock(RdsService.class);
        when(rds.postgresTelemetryTargets()).thenReturn(List.of());
        PostgresLoadHistory history = mock(PostgresLoadHistory.class);
        CountDownLatch sweeping = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        doAnswer(ignored -> {
            sweeping.countDown();
            assertTrue(finish.await(10, TimeUnit.SECONDS));
            return null;
        }).when(history).removeExpired();
        PostgresTelemetryCollector collector = new PostgresTelemetryCollector(rds, mock(RdsContainerManager.class),
                history, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), new ObjectMapper());
        Thread worker = Thread.ofVirtual().start(collector::sweepSafely);
        try {
            assertTrue(sweeping.await(5, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(2), collector::tickSafely);
            verify(rds).postgresTelemetryTargets();
        } finally {
            finish.countDown();
            worker.join();
            collector.onShutdown();
        }
    }
}
