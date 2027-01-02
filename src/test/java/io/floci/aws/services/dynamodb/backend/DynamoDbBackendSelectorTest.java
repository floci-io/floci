package io.floci.aws.services.dynamodb.backend;

import io.floci.aws.config.EmulatorConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The backend selection's startup checks. */
class DynamoDbBackendSelectorTest {

    // Catches: transaction conflicts asked for over DynamoDB Local, which applies its own transactions, starting
    // without them instead of failing at startup.
    @Test
    void transactionConflictsNeedTheNativeBackend() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().dynamodb().backend()).thenReturn("Local");
        when(config.services().dynamodb().transactionConflictsEnabled()).thenReturn(true);

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> new DynamoDbBackendSelector(config, mock(NativeDynamoDbBackend.class),
                        mock(DynamoDbLocalBackend.class)));

        assertTrue(refused.getMessage().contains("transaction-conflicts-enabled"), refused.getMessage());
    }

    @Test
    void transactionConflictsRunOnTheNativeBackend() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().dynamodb().backend()).thenReturn("native");
        when(config.services().dynamodb().transactionConflictsEnabled()).thenReturn(true);

        assertEquals("native", new DynamoDbBackendSelector(config, mock(NativeDynamoDbBackend.class),
                mock(DynamoDbLocalBackend.class)).selected());
    }

    @Test
    void aPartitionLimitNeedsTheNativeBackend() {
        assertEquals("native", limited("native", 5, 5).selected());
        assertRefused("partition-write-units-per-second", () -> limited("local", 5, 0));
        assertRefused("partition-read-units-per-second", () -> limited("local", 0, 5));
    }

    @Test
    void aNegativePartitionLimitStartsOnNoBackend() {
        for (String backend : List.of("native", "local")) {
            assertRefused("partition-write-units-per-second", () -> limited(backend, -1, 0));
            assertRefused("partition-read-units-per-second", () -> limited(backend, 0, -1));
        }
    }

    private static void assertRefused(String setting, Executable start) {
        IllegalStateException refused = assertThrows(IllegalStateException.class, start);
        assertTrue(refused.getMessage().contains(setting), refused.getMessage());
    }

    private static DynamoDbBackendSelector limited(String backend, int writeUnits, int readUnits) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().dynamodb().backend()).thenReturn(backend);
        when(config.services().dynamodb().partitionWriteUnitsPerSecond()).thenReturn(writeUnits);
        when(config.services().dynamodb().partitionReadUnitsPerSecond()).thenReturn(readUnits);
        return new DynamoDbBackendSelector(config, mock(NativeDynamoDbBackend.class), mock(DynamoDbLocalBackend.class));
    }
}
