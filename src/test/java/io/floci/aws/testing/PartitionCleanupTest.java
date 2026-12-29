package io.floci.aws.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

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
}
