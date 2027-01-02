package io.floci.aws.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PartitionCleanupTest {

    @Test
    void assertionFailureDoesNotStopEarlierCleanup() {
        PartitionCleanup cleanup = new PartitionCleanup();
        List<String> order = new ArrayList<>();
        cleanup.register(() -> order.add("bucket"));
        cleanup.register(() -> {
            order.add("index");
            throw new AssertionError("failed removal");
        });

        assertDoesNotThrow(() -> cleanup.afterEach(mock(ExtensionContext.class)));
        assertEquals(List.of("index", "bucket"), order);
    }

    @Test
    void failedCleanupFailsAnOtherwiseSuccessfulTestAfterRunningEveryAction() {
        PartitionCleanup cleanup = PartitionCleanup.strict();
        List<String> order = new ArrayList<>();
        cleanup.register(() -> {
            order.add("bucket");
            throw new AssertionError("bucket still exists");
        });
        cleanup.register(() -> {
            order.add("index");
            throw new AssertionError("index still exists");
        });

        ExtensionContext context = mock(ExtensionContext.class);
        when(context.getDisplayName()).thenReturn("vectors");
        when(context.getExecutionException()).thenReturn(Optional.empty());
        AssertionError failure = assertThrows(AssertionError.class, () -> cleanup.afterEach(context));
        assertEquals("index still exists", failure.getCause().getMessage());
        assertEquals(1, failure.getSuppressed().length);
        assertEquals("bucket still exists", failure.getSuppressed()[0].getMessage());
        assertEquals(List.of("index", "bucket"), order);
    }

    @Test
    void failedCleanupIsSuppressedUnderTheOriginalTestFailure() {
        PartitionCleanup cleanup = PartitionCleanup.strict();
        AssertionError primary = new AssertionError("page size failed");
        cleanup.register(() -> {
            throw new AssertionError("index still exists");
        });

        ExtensionContext context = mock(ExtensionContext.class);
        when(context.getDisplayName()).thenReturn("vectors");
        when(context.getExecutionException()).thenReturn(Optional.of(primary));
        assertDoesNotThrow(() -> cleanup.afterEach(context));
        assertEquals(1, primary.getSuppressed().length);
        assertEquals("index still exists", primary.getSuppressed()[0].getCause().getMessage());
    }
}
