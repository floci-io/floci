package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.model.HostConfig;
import io.floci.aws.config.EmulatorConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DockerServiceBudgetTest {

    private static final String SERVICE = "budget-test-rds";

    @AfterEach
    void forgetContainers() {
        for (int i = 0; i < 4; i++) {
            DockerContainerServices.forget("budget-container-" + i);
        }
    }

    // Catches: the AWS error a client sees for an exhausted budget, which decides whether its SDK backs off.
    @Test
    void anExhaustedBudgetIsTheServicesOwnCapacityError() {
        DockerCapacityExceededException lambda = new DockerCapacityExceededException("lambda", 2);
        assertEquals("TooManyRequestsException", lambda.getErrorCode());
        assertEquals(429, lambda.getHttpStatus());

        DockerCapacityExceededException rds = new DockerCapacityExceededException("rds", 2);
        assertEquals("InsufficientDBInstanceCapacity", rds.getErrorCode());
        assertEquals(400, rds.getHttpStatus());
        assertTrue(rds.getMessage().contains("floci.docker.service-max-containers.rds"), rds.getMessage());

        // botocore models DBClusterQuotaExceededFault as a 403 for both DocumentDB and Neptune.
        assertEquals(403, new DockerCapacityExceededException("docdb", 1).getHttpStatus());
        assertEquals(403, new DockerCapacityExceededException("neptune", 1).getHttpStatus());

        assertEquals("ThrottlingException", new DockerCapacityExceededException("ecs", 1).getErrorCode());
    }

    // Catches: a service's removed containers still counting against it, or a reservation never coming back.
    @Test
    void liveContainersAndReservationsCountUntilRemovedOrReleased() {
        DockerContainerServices.record("budget-container-0", "budget-name-0",
                Map.of(ContainerStorageHelper.SERVICE_LABEL, SERVICE));
        DockerServiceBudget.reserve(SERVICE, 2);

        assertThrows(DockerCapacityExceededException.class, () -> DockerServiceBudget.reserve(SERVICE, 2),
                "one live container and one reservation fill a budget of two");

        DockerServiceBudget.release(SERVICE);
        assertDoesNotThrow(() -> DockerServiceBudget.reserve(SERVICE, 2));
        DockerServiceBudget.release(SERVICE);

        DockerContainerServices.forget("budget-name-0");
        assertEquals(0, DockerContainerServices.liveContainers(SERVICE), "a remove by name forgets the container");
    }

    // Catches: the budget not enforced at the one place every container create passes, or a create over
    // budget still reaching the daemon.
    @Test
    void aCreatePastTheBudgetFailsBeforeReachingTheDaemon() {
        DockerClient docker = mock(DockerClient.class);
        CreateContainerCmd create = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(docker.createContainerCmd(any())).thenReturn(create);
        AtomicInteger ids = new AtomicInteger();
        when(create.exec()).thenAnswer(invocation -> {
            CreateContainerResponse response = mock(CreateContainerResponse.class);
            when(response.getId()).thenReturn("budget-container-" + ids.getAndIncrement());
            return response;
        });
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.DockerConfig dockerConfig = mock(EmulatorConfig.DockerConfig.class);
        when(config.docker()).thenReturn(dockerConfig);
        when(config.tls()).thenReturn(mock(EmulatorConfig.TlsConfig.class));
        when(dockerConfig.resourceNamespace()).thenReturn(Optional.empty());
        when(dockerConfig.serviceMaxContainers()).thenReturn(Map.of(SERVICE, 1));
        ImageCacheService images = mock(ImageCacheService.class);
        when(images.ensureImageExists(any())).thenAnswer(invocation -> invocation.getArgument(0));
        ContainerLifecycleManager manager = new ContainerLifecycleManager(docker, docker, images, null, config);
        ContainerSpec spec = new ContainerSpec(
                "busybox:stable", null, List.of(), null, null, null, Map.of(), List.of(), List.of(), null,
                List.of(), List.of(), List.of(), Map.of(ContainerStorageHelper.SERVICE_LABEL, SERVICE), null, false,
                null, List.of(), null, null, List.of());

        assertEquals("budget-container-0", manager.create(spec));
        DockerCapacityExceededException e = assertThrows(DockerCapacityExceededException.class,
                () -> manager.create(spec));
        assertEquals(SERVICE, e.service());
        verify(create, times(1)).exec();

        DockerContainerServices.forget("budget-container-0");
        assertEquals("budget-container-1", manager.create(spec), "a removed container frees its place");
    }

    // Catches: a service's limit not applied, or replacing the limit a request gave its own container.
    @Test
    void aServicesMemoryLimitAppliesToItsContainersThatSetNone() {
        DockerClient docker = mock(DockerClient.class);
        CreateContainerCmd create = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(docker.createContainerCmd(any())).thenReturn(create);
        CreateContainerResponse response = mock(CreateContainerResponse.class);
        when(response.getId()).thenReturn("budget-container-0");
        when(create.exec()).thenReturn(response);
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.DockerConfig dockerConfig = mock(EmulatorConfig.DockerConfig.class);
        when(config.docker()).thenReturn(dockerConfig);
        when(config.tls()).thenReturn(mock(EmulatorConfig.TlsConfig.class));
        when(dockerConfig.resourceNamespace()).thenReturn(Optional.empty());
        when(dockerConfig.serviceMemoryMb()).thenReturn(Map.of(SERVICE, 512));
        ImageCacheService images = mock(ImageCacheService.class);
        when(images.ensureImageExists(any())).thenAnswer(invocation -> invocation.getArgument(0));
        ContainerLifecycleManager manager = new ContainerLifecycleManager(docker, docker, images, null, config);

        manager.create(memorySpec(null, SERVICE));
        manager.create(memorySpec(64L * 1024 * 1024, SERVICE));
        manager.create(memorySpec(null, "budget-test-other"));

        ArgumentCaptor<HostConfig> hostConfigs = ArgumentCaptor.forClass(HostConfig.class);
        verify(create, times(3)).withHostConfig(hostConfigs.capture());
        assertEquals(Arrays.asList(512L * 1024 * 1024, 64L * 1024 * 1024, null),
                hostConfigs.getAllValues().stream().map(HostConfig::getMemory).toList());
    }

    @Test
    void aMemoryLimitThatIsNotPositiveIsRefusedNamingItsSetting() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.DockerConfig dockerConfig = mock(EmulatorConfig.DockerConfig.class);
        when(config.docker()).thenReturn(dockerConfig);
        when(dockerConfig.serviceMemoryMb()).thenReturn(Map.of(SERVICE, 0));

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> ContainerStorageHelper.applyServiceMemory(config,
                        Map.of(ContainerStorageHelper.SERVICE_LABEL, SERVICE), HostConfig.newHostConfig()));

        assertTrue(refused.getMessage().contains("floci.docker.service-memory-mb." + SERVICE), refused.getMessage());
    }

    private static ContainerSpec memorySpec(Long memoryBytes, String service) {
        return new ContainerSpec(
                "busybox:stable", null, List.of(), null, null, memoryBytes, Map.of(), List.of(), List.of(), null,
                List.of(), List.of(), List.of(), Map.of(ContainerStorageHelper.SERVICE_LABEL, service), null, false,
                null, List.of(), null, null, List.of());
    }
}
