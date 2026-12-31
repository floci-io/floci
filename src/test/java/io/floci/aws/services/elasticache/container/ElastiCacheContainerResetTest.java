package io.floci.aws.services.elasticache.container;

import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class ElastiCacheContainerResetTest {

    @Test
    void resetRetriesOnlyContainersWhoseRemovalFailed() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        ElastiCacheContainerHandle retained = new ElastiCacheContainerHandle("retained", "a", "localhost", 6379);
        ElastiCacheContainerHandle removed = new ElastiCacheContainerHandle("removed", "b", "localhost", 11211);
        Map<String, ElastiCacheContainerHandle> active = new ConcurrentHashMap<>(Map.of("a", retained, "b", removed));
        doThrow(new IllegalStateException("Docker removal failed")).doNothing()
                .when(lifecycleManager).stopAndRemoveStrict("retained", null);

        assertThrows(IllegalStateException.class, () -> ElastiCacheContainerReset.stopAll(active, lifecycleManager));
        assertEquals(Map.of("a", retained), active);

        ElastiCacheContainerReset.stopAll(active, lifecycleManager);
        assertTrue(active.isEmpty());
        verify(lifecycleManager, times(2)).stopAndRemoveStrict("retained", null);
        verify(lifecycleManager).stopAndRemoveStrict("removed", null);
    }
}
