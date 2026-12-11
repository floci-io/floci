package io.floci.aws.services.elasticache.container;

import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;

import java.util.List;
import java.util.Map;

final class ElastiCacheContainerReset {

    private ElastiCacheContainerReset() {
    }

    static void stopAll(Map<String, ElastiCacheContainerHandle> activeContainers,
                        ContainerLifecycleManager lifecycleManager) {
        ContainerTeardowns.stopForReset(List.copyOf(activeContainers.values()), handle -> {
            lifecycleManager.stopAndRemoveStrict(handle.getContainerId(), handle.getLogStream());
            activeContainers.remove(handle.getGroupId(), handle);
        });
    }
}
