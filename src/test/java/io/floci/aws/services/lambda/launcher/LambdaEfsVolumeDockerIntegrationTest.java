package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.ImageProvider;
import io.floci.aws.services.efs.EfsVolumeMount;
import io.floci.aws.services.efs.model.AccessPointDescription;
import io.floci.aws.services.efs.model.CreationInfo;
import io.floci.aws.services.efs.model.PosixUser;
import io.floci.aws.services.efs.model.RootDirectory;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@QuarkusTest
@TestProfile(LambdaEfsVolumeDockerIntegrationTest.Profile.class)
class LambdaEfsVolumeDockerIntegrationTest {

    private static final String NAMESPACE = "lambda-efs-it-" + UUID.randomUUID();

    @Inject DockerClient dockerClient;
    @Inject ContainerBuilder containerBuilder;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject ContainerDetector containerDetector;
    @Inject ImageProvider imageProvider;
    @Inject EmulatorConfig config;

    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.docker.resource-namespace", NAMESPACE);
        }
    }

    @Test
    void ownerOnlyMountIsEmptyAndModeChangesSurviveManagerRestart() {
        Assumptions.assumeTrue(dockerAvailable(), "Docker is required for the Lambda EFS mount test");
        String volume = "lambda-efs-test-" + UUID.randomUUID();
        EmulatorConfig.EfsSharingConfig efsConfig = mock(EmulatorConfig.EfsSharingConfig.class);
        when(efsConfig.mountUser()).thenReturn(Optional.of("1000:1000"));
        when(efsConfig.initImage()).thenReturn(TestImages.BUSYBOX);
        AccessPointDescription accessPoint = ownerOnlyAccessPoint();

        try {
            assertEquals(0, runWithMount(lifecycle, efsConfig, accessPoint, volume, """
                    test "$(id -u)" = 1000 &&
                    test "$(stat -c '%u:%g %a' /mnt/test)" = '1000:1000 700' &&
                    test -z "$(ls -A /mnt/test)" &&
                    echo persisted > /mnt/test/data &&
                    chmod 0710 /mnt/test
                    """));
            ContainerLifecycleManager restarted = new ContainerLifecycleManager(
                    dockerClient, dockerClient, imageProvider, containerDetector, config);
            assertEquals(0, runWithMount(restarted, efsConfig, accessPoint, volume, """
                    test "$(stat -c '%a' /mnt/test)" = 710 &&
                    test "$(ls -A /mnt/test)" = data &&
                    grep -qx persisted /mnt/test/data
                    """));
            lifecycle.removeVolumeStrict(volume);
            assertEquals(0, runWithMount(restarted, efsConfig, accessPoint, volume, """
                    test "$(stat -c '%u:%g %a' /mnt/test)" = '1000:1000 700' &&
                    test -z "$(ls -A /mnt/test)"
                    """));
        } finally {
            try {
                lifecycle.removeVolumeStrict(volume);
            } finally {
                lifecycle.removeVolumeStrict(ContainerStorageHelper.dockerName(config, "efs-access-point-state"));
            }
        }
    }

    private Integer runWithMount(ContainerLifecycleManager manager, EmulatorConfig.EfsSharingConfig efsConfig,
                                 AccessPointDescription accessPoint, String volume, String script) {
        ContainerBuilder.Builder builder = containerBuilder.newContainer(TestImages.BUSYBOX)
                .withCmd(List.of("sh", "-c", script));
        EfsVolumeMount.attachLambda(builder, manager, efsConfig, accessPoint, volume, "/mnt/test");
        String containerId = manager.createAndStart(builder.build()).containerId();
        try {
            return dockerClient.waitContainerCmd(containerId).exec(new WaitContainerResultCallback())
                    .awaitStatusCode(30, TimeUnit.SECONDS);
        } finally {
            manager.stopAndRemove(containerId, null);
        }
    }

    private static AccessPointDescription ownerOnlyAccessPoint() {
        CreationInfo creation = new CreationInfo();
        creation.setOwnerUid(1000L);
        creation.setOwnerGid(1000L);
        creation.setPermissions("0700");
        RootDirectory root = new RootDirectory();
        root.setCreationInfo(creation);
        PosixUser user = new PosixUser();
        user.setUid(1000L);
        user.setGid(1000L);
        AccessPointDescription point = new AccessPointDescription();
        point.setAccessPointId("fsap-0123456789abcdef0");
        point.setRootDirectory(root);
        point.setPosixUser(user);
        return point;
    }

    private boolean dockerAvailable() {
        try {
            dockerClient.pingCmd().exec();
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
}
