package io.floci.aws.services.efs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.efs.model.AccessPointDescription;
import io.floci.aws.services.efs.model.CreationInfo;
import io.floci.aws.services.efs.model.PosixUser;
import io.floci.aws.services.efs.model.RootDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EfsVolumeMountTest {

    @Test
    void invalidPosixUserDoesNotModifyDockerVolume() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class);
        EmulatorConfig.EfsSharingConfig config = mock(EmulatorConfig.EfsSharingConfig.class);
        AccessPointDescription accessPoint = accessPoint(1000L, null);

        assertThrows(AwsException.class, () -> EfsVolumeMount.attach(
                builder, lifecycle, config, accessPoint, "volume", "/mnt/test", false));

        verifyNoInteractions(lifecycle, builder);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void outOfRangeGroupIsRejectedBeforeMounting(boolean secondary) {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class);
        EmulatorConfig.EfsSharingConfig config = mock(EmulatorConfig.EfsSharingConfig.class);
        long unsupportedGroup = Integer.MAX_VALUE + 1L;
        AccessPointDescription accessPoint = accessPoint(1000L, secondary ? 1000L : unsupportedGroup);
        if (secondary) {
            accessPoint.getPosixUser().setSecondaryGids(List.of(unsupportedGroup));
        }

        AwsException exception = assertThrows(AwsException.class, () -> EfsVolumeMount.attachLambda(
                builder, lifecycle, config, accessPoint, "volume", "/mnt/test"));

        assertTrue(exception.getMessage().contains(accessPoint.getAccessPointId()));
        assertTrue(exception.getMessage().contains(String.valueOf(unsupportedGroup)));
        verifyNoInteractions(lifecycle, builder);
    }

    @Test
    void lambdaRetainsExplicitMountUserForOwnerOnlyRoot() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class);
        EmulatorConfig.EfsSharingConfig config = mock(EmulatorConfig.EfsSharingConfig.class);
        when(config.initImage()).thenReturn("busybox");
        when(config.mountUser()).thenReturn(Optional.of("1000:1000"));
        AccessPointDescription accessPoint = accessPoint(1000L, (long) Integer.MAX_VALUE);

        EfsVolumeMount.attachLambda(builder, lifecycle, config, accessPoint, "volume", "/mnt/test");

        verify(lifecycle).ensureAccessPointVolume("volume", 1000L, 1000L, "0700", "busybox");
        verify(builder).withUser("1000:1000");
        verify(builder).withGroupAdd(String.valueOf(Integer.MAX_VALUE));
    }

    private static AccessPointDescription accessPoint(Long uid, Long gid) {
        CreationInfo creation = new CreationInfo();
        creation.setOwnerUid(1000L);
        creation.setOwnerGid(1000L);
        creation.setPermissions("0700");
        RootDirectory root = new RootDirectory();
        root.setCreationInfo(creation);
        PosixUser user = new PosixUser();
        user.setUid(uid);
        user.setGid(gid);
        AccessPointDescription accessPoint = new AccessPointDescription();
        accessPoint.setAccessPointId("fsap-0123456789abcdef0");
        accessPoint.setRootDirectory(root);
        accessPoint.setPosixUser(user);
        return accessPoint;
    }
}
