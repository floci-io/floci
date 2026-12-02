package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.EcsServiceConfig.ImagePullBehavior;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ImagePullPolicy;
import io.floci.aws.core.common.docker.LaunchImage;
import io.floci.aws.core.common.docker.LaunchedContainerAwsEnv;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.RuntimePlatform;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SsmService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A task pulls its images at launch, as the ECS agent does under {@code ECS_IMAGE_PULL_BEHAVIOR},
 * so a tag moved in its registry is what the next task runs, and each container reports the
 * digest of the image it runs.
 */
class EcsContainerManagerImagePullTest {

    private static final String APP_IMAGE = "registry.example:5000/app:latest";
    private static final String SIDECAR_IMAGE = "sidecar:latest";
    private static final String APP_IMAGE_ID = "sha256:" + "a".repeat(64);
    private static final String SIDECAR_IMAGE_ID = "sha256:" + "b".repeat(64);

    private ContainerBuilder containerBuilder;
    private ContainerLifecycleManager lifecycleManager;
    private EcsContainerManager manager;

    @BeforeEach
    void setUp() {
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(containerBuilder.resolveImage(anyString())).thenAnswer(invocation -> invocation.getArgument(0));

        lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStartEphemeral(any(), any())).thenReturn(new ContainerInfo("docker-id", Map.of()));

        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().imagePullBehavior()).thenReturn(ImagePullBehavior.ALWAYS);
        LaunchedContainerAwsEnv awsEnv = mock(LaunchedContainerAwsEnv.class);
        when(awsEnv.sdkBaselineEnv(any(), any())).thenReturn(List.of());
        EcrRegistryManager ecrRegistryManager = mock(EcrRegistryManager.class);
        when(ecrRegistryManager.rewriteImageUri(anyString())).thenAnswer(invocation -> invocation.getArgument(0));

        manager = new EcsContainerManager(containerBuilder, lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config, mock(RegionResolver.class), awsEnv,
                mock(SsmService.class), mock(SecretsManagerService.class), mock(S3Service.class),
                ecrRegistryManager, mock(HostVolumePolicy.class));
    }

    @Test
    void everyImageIsPulledWithTheConfiguredBehaviourBeforeAnyContainerIsCreated() {
        when(lifecycleManager.resolveImageForLaunch(APP_IMAGE, ImagePullPolicy.ALWAYS, null))
                .thenReturn(new LaunchImage(APP_IMAGE_ID, "sha256:new-manifest"));
        when(lifecycleManager.resolveImageForLaunch(SIDECAR_IMAGE, ImagePullPolicy.ALWAYS, null))
                .thenReturn(new LaunchImage(SIDECAR_IMAGE_ID, null));
        EcsTask task = task();

        manager.startTask(task, taskDefinition(), List.of(), "us-east-1");

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).resolveImageForLaunch(APP_IMAGE, ImagePullPolicy.ALWAYS, null);
        order.verify(lifecycleManager).resolveImageForLaunch(SIDECAR_IMAGE, ImagePullPolicy.ALWAYS, null);
        order.verify(lifecycleManager).createAndStartEphemeral(any(), any());
        List<Container> containers = task.getContainers();
        assertEquals("sha256:new-manifest", containers.get(0).getImageDigest());
        assertNull(containers.get(1).getImageDigest(), "a locally built image has no manifest digest");
        assertEquals(APP_IMAGE, containers.get(0).getImage());
    }

    @Test
    void everyContainerIsCreatedFromTheImageIdItsPullResolvedTo() {
        when(lifecycleManager.resolveImageForLaunch(APP_IMAGE, ImagePullPolicy.ALWAYS, null))
                .thenReturn(new LaunchImage(APP_IMAGE_ID, "sha256:new-manifest"));
        when(lifecycleManager.resolveImageForLaunch(SIDECAR_IMAGE, ImagePullPolicy.ALWAYS, null))
                .thenReturn(new LaunchImage(SIDECAR_IMAGE_ID, null));

        manager.startTask(task(), taskDefinition(), List.of(), "us-east-1");

        verify(containerBuilder).newContainer(APP_IMAGE_ID);
        verify(containerBuilder).newContainer(SIDECAR_IMAGE_ID);
        verify(containerBuilder, never()).newContainer(APP_IMAGE);
        verify(containerBuilder, never()).newContainer(SIDECAR_IMAGE);
    }

    @Test
    void theImagePulledIsTheOneTheConfiguredRegistryBaseNames() {
        when(containerBuilder.resolveImage(anyString()))
                .thenAnswer(invocation -> "mirror.example/" + invocation.getArgument(0));
        when(lifecycleManager.resolveImageForLaunch(anyString(), any(), any()))
                .thenReturn(new LaunchImage(APP_IMAGE_ID, null));

        manager.startTask(task(), taskDefinition(), List.of(), "us-east-1");

        verify(lifecycleManager).resolveImageForLaunch("mirror.example/" + APP_IMAGE, ImagePullPolicy.ALWAYS, null);
        verify(lifecycleManager).resolveImageForLaunch("mirror.example/" + SIDECAR_IMAGE, ImagePullPolicy.ALWAYS, null);
    }

    @Test
    void aFailedPullLeavesNoContainerCreated() {
        when(lifecycleManager.resolveImageForLaunch(APP_IMAGE, ImagePullPolicy.ALWAYS, null))
                .thenReturn(new LaunchImage(APP_IMAGE_ID, "sha256:new-manifest"));
        when(lifecycleManager.resolveImageForLaunch(SIDECAR_IMAGE, ImagePullPolicy.ALWAYS, null))
                .thenThrow(new NotFoundException("pull access denied for sidecar"));

        assertThrows(NotFoundException.class,
                () -> manager.startTask(task(), taskDefinition(), List.of(), "us-east-1"));

        verify(lifecycleManager, never()).createAndStartEphemeral(any(), any());
    }

    @Test
    void aTaskWhoseRuntimePlatformNamesAnArchitecturePullsAndRunsEveryImageForIt() {
        when(lifecycleManager.resolveImageForLaunch(APP_IMAGE, ImagePullPolicy.ALWAYS, "linux/amd64"))
                .thenReturn(new LaunchImage(APP_IMAGE_ID, null));
        when(lifecycleManager.resolveImageForLaunch(SIDECAR_IMAGE, ImagePullPolicy.ALWAYS, "linux/amd64"))
                .thenReturn(new LaunchImage(SIDECAR_IMAGE_ID, null));
        when(lifecycleManager.createAndStartEphemeral(any(), eq("linux/amd64")))
                .thenReturn(new ContainerInfo("docker-id", Map.of()));
        TaskDefinition taskDef = taskDefinition();
        taskDef.setRuntimePlatform(new RuntimePlatform("X86_64", "LINUX"));

        manager.startTask(task(), taskDef, List.of(), "us-east-1");

        verify(lifecycleManager).resolveImageForLaunch(APP_IMAGE, ImagePullPolicy.ALWAYS, "linux/amd64");
        verify(lifecycleManager).resolveImageForLaunch(SIDECAR_IMAGE, ImagePullPolicy.ALWAYS, "linux/amd64");
        verify(lifecycleManager, times(2)).createAndStartEphemeral(any(), eq("linux/amd64"));
    }

    @Test
    void aTaskWithoutARuntimePlatformRunsOnTheDaemonsOwnPlatform() {
        when(lifecycleManager.resolveImageForLaunch(anyString(), any(), any()))
                .thenReturn(new LaunchImage(APP_IMAGE_ID, null));

        manager.startTask(task(), taskDefinition(), List.of(), "us-east-1");

        verify(lifecycleManager, times(2)).resolveImageForLaunch(anyString(), any(), isNull());
        verify(lifecycleManager, times(2)).createAndStartEphemeral(any(), isNull());
    }

    @ParameterizedTest
    @EnumSource(ImagePullBehavior.class)
    void eachConfiguredPullBehaviorRunsAsTheSameNamedPullPolicy(ImagePullBehavior behavior) {
        assertEquals(behavior.name(), EcsContainerManager.imagePullPolicy(behavior).name());
    }

    @Test
    void noConfiguredPullBehaviorRunsAsTheDefaultPolicy() {
        assertEquals(ImagePullPolicy.DEFAULT, EcsContainerManager.imagePullPolicy(null));
    }

    private static TaskDefinition taskDefinition() {
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage(APP_IMAGE);
        ContainerDefinition sidecar = new ContainerDefinition();
        sidecar.setName("sidecar");
        sidecar.setImage(SIDECAR_IMAGE);
        TaskDefinition taskDef = new TaskDefinition();
        taskDef.setFamily("app-service");
        taskDef.setContainerDefinitions(List.of(app, sidecar));
        return taskDef;
    }

    private static EcsTask task() {
        EcsTask task = new EcsTask();
        task.setTaskArn("arn:aws:ecs:us-east-1:000000000000:task/test-cluster/abc123");
        return task;
    }
}
