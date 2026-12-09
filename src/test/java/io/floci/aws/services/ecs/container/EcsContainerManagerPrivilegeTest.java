package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SsmService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class EcsContainerManagerPrivilegeTest {

    @Test
    void privilegedTaskIsRefusedBeforeDockerAccessByDefault() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        EcsContainerManager manager = new EcsContainerManager(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                mock(RegionResolver.class), mock(LaunchedContainerAwsEnv.class),
                mock(SsmService.class), mock(SecretsManagerService.class), mock(S3Service.class),
                mock(EcrRegistryManager.class), new HostVolumePolicy(config));

        ContainerDefinition container = new ContainerDefinition();
        container.setName("worker");
        container.setPrivileged(true);
        TaskDefinition definition = new TaskDefinition();
        definition.setContainerDefinitions(List.of(container));

        AwsException failure = assertThrows(AwsException.class,
                () -> manager.startTask(new EcsTask(), definition, List.of(), "us-east-1"));

        assertEquals("ClientException", failure.getErrorCode());
        assertEquals(400, failure.getHttpStatus());
        assertEquals("Privileged containers require floci.services.ecs.allow-privileged-containers"
                + " (FLOCI_SERVICES_ECS_ALLOW_PRIVILEGED_CONTAINERS) to be enabled.", failure.getMessage());
        verifyNoInteractions(containerBuilder, lifecycleManager);
    }

    @Test
    void aCapabilityBeyondTheDefaultSetIsRefusedBeforeDockerAccessByDefault() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        EcsContainerManager manager = new EcsContainerManager(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                mock(RegionResolver.class), mock(LaunchedContainerAwsEnv.class),
                mock(SsmService.class), mock(SecretsManagerService.class), mock(S3Service.class),
                mock(EcrRegistryManager.class), new HostVolumePolicy(config));

        ContainerDefinition container = new ContainerDefinition();
        container.setName("worker");
        container.setUnparsed(Map.of("linuxParameters",
                Map.of("capabilities", Map.of("add", List.of("SYS_PTRACE", "SYS_ADMIN")))));
        TaskDefinition definition = new TaskDefinition();
        definition.setContainerDefinitions(List.of(container));

        AwsException failure = assertThrows(AwsException.class,
                () -> manager.startTask(new EcsTask(), definition, List.of(), "us-east-1"));

        assertEquals("ClientException", failure.getErrorCode());
        assertEquals(400, failure.getHttpStatus());
        assertEquals("Adding the Linux capabilities [SYS_ADMIN] to container worker requires"
                + " floci.services.ecs.allow-privileged-containers"
                + " (FLOCI_SERVICES_ECS_ALLOW_PRIVILEGED_CONTAINERS) to be enabled.", failure.getMessage());
        verifyNoInteractions(containerBuilder, lifecycleManager);
    }
}
