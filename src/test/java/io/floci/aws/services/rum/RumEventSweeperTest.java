package io.floci.aws.services.rum;

import io.floci.aws.config.EmulatorConfig;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RumEventSweeperTest {

    @Test
    void aFailingSweepDoesNotEndTheScheduledTask() {
        RumDataService data = mock(RumDataService.class);
        when(data.deleteExpiredEvents()).thenThrow(new IllegalStateException("sweep failed"));
        RumEventSweeper sweeper = new RumEventSweeper(data, mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS));

        assertDoesNotThrow(sweeper::sweep);
        verify(data).deleteExpiredEvents();
    }
}
