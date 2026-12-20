package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CliSlotsTest {

    @Test
    void aCallerWhoLeftDoesNotTakeAFreeSlot() {
        CliSlots slots = new CliSlots(1, System::nanoTime);

        assertThrows(CliProcess.CallerGoneException.class,
                () -> slots.acquire(System.nanoTime() + Duration.ofSeconds(10).toNanos(), () -> true));

        assertEquals(0, slots.running());
        assertEquals(0, slots.waiting());
    }

    @Test
    void anExpiredRequestDoesNotTakeAFreeSlot() {
        CliSlots slots = new CliSlots(1, System::nanoTime);

        AwsException error = assertThrows(AwsException.class,
                () -> slots.acquire(System.nanoTime() - 1, () -> false));

        assertEquals(408, error.getHttpStatus());
        assertEquals(0, slots.running());
        assertEquals(0, slots.waiting());
    }

    @Test
    void aLiveRequestTakesAFreeSlot() {
        CliSlots slots = new CliSlots(1, System::nanoTime);

        slots.acquire(System.nanoTime() + Duration.ofSeconds(10).toNanos(), () -> false);

        assertEquals(1, slots.running());
    }
}
