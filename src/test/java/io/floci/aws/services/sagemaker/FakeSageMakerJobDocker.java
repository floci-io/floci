package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.WaitContainerCmd;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.WaitResponse;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The Docker of a SageMaker job test: it creates one container, which runs until {@link #watch} gets its exit. */
final class FakeSageMakerJobDocker {

    final DockerClient client = mock(DockerClient.class);
    final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    final EcrRegistryManager ecrRegistry = mock(EcrRegistryManager.class);
    final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    /** Completes with the callback of the runner once it watches the container. */
    final CompletableFuture<WaitContainerResultCallback> watch = new CompletableFuture<>();
    /** The exit code of a container that has exited by the time it is watched, or null. */
    volatile Integer exitCode;

    FakeSageMakerJobDocker(String containerId) {
        when(config.docker().network()).thenReturn(Optional.empty());
        when(config.services().sagemaker().dockerNetwork()).thenReturn(Optional.empty());
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().logMaxSize()).thenReturn("10m");
        when(config.docker().logMaxFile()).thenReturn("3");
        when(config.port()).thenReturn(4566);

        when(lifecycle.getDockerClient()).thenReturn(client);
        when(lifecycle.getStreamingDockerClient()).thenReturn(client);
        when(lifecycle.create(any())).thenReturn(containerId);
        when(lifecycle.lastLogLines(eq(containerId), anyInt(), any())).thenReturn("");
        when(ecrRegistry.rewriteImageUri(anyString())).thenAnswer(rewrite -> rewrite.getArgument(0));

        WaitContainerCmd wait = mock(WaitContainerCmd.class);
        when(client.waitContainerCmd(containerId)).thenReturn(wait);
        when(wait.exec(any())).thenAnswer(watching -> {
            WaitContainerResultCallback callback = watching.getArgument(0);
            if (exitCode != null) {
                callback.onNext(exited(exitCode));
            }
            watch.complete(callback);
            return callback;
        });
        containers(List.of());
    }

    /** Sets what Docker lists. */
    void containers(List<Container> containers) {
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(client.listContainersCmd()).thenReturn(list);
        when(list.exec()).thenReturn(containers);
    }

    /**
     * A SageMaker container of this Floci.
     *
     * @param runLabel the label that holds the run of a job container
     * @param run the run that started it, or null for a container that belongs to no job
     */
    static Container container(String id, String accountId, String region, String runLabel, String run) {
        Map<String, String> labels = new LinkedHashMap<>(
                ContainerStorageHelper.resourceIdentityLabels("sagemaker", id, accountId, region));
        labels.put(ContainerStorageHelper.OWNER_LABEL, "4566");
        if (run != null) {
            labels.put(runLabel, run);
        }
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getLabels()).thenReturn(labels);
        return container;
    }

    static WaitResponse exited(int exitCode) {
        WaitResponse response = mock(WaitResponse.class);
        when(response.getStatusCode()).thenReturn(exitCode);
        return response;
    }
}
