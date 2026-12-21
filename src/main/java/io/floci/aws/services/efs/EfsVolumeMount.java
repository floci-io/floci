package io.floci.aws.services.efs;

import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.VolumeOptions;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.efs.model.AccessPointDescription;
import io.floci.aws.services.efs.model.CreationInfo;
import io.floci.aws.services.efs.model.PosixUser;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

/** Applies EFS access-point settings to a Docker volume and its mounting container. */
public final class EfsVolumeMount {

    private EfsVolumeMount() {}

    public static void attach(ContainerBuilder.Builder specBuilder, ContainerLifecycleManager lifecycleManager,
                              EmulatorConfig.EfsSharingConfig efsCfg, AccessPointDescription accessPoint,
                              String volumeName, String mountPath, boolean readOnly) {
        attach(specBuilder, lifecycleManager, efsCfg, accessPoint, volumeName, mountPath, readOnly, false);
    }

    public static void attachLambda(ContainerBuilder.Builder specBuilder, ContainerLifecycleManager lifecycleManager,
                                     EmulatorConfig.EfsSharingConfig efsCfg, AccessPointDescription accessPoint,
                                     String volumeName, String mountPath) {
        attach(specBuilder, lifecycleManager, efsCfg, accessPoint, volumeName, mountPath, false, true);
    }

    private static void attach(ContainerBuilder.Builder specBuilder, ContainerLifecycleManager lifecycleManager,
                               EmulatorConfig.EfsSharingConfig efsCfg, AccessPointDescription accessPoint,
                               String volumeName, String mountPath, boolean readOnly, boolean lambda) {
        CreationInfo creation = accessPoint != null && accessPoint.getRootDirectory() != null
                ? accessPoint.getRootDirectory().getCreationInfo() : null;
        PosixUser posixUser = accessPoint != null ? accessPoint.getPosixUser() : null;
        String accessPointId = accessPoint != null ? accessPoint.getAccessPointId() : null;
        List<String> groups = mountGroups(efsCfg, posixUser, accessPointId);
        // Lambda keeps its explicit user override even when an access point supplies groups.
        String mountUser = lambda || posixUser == null ? efsCfg.mountUser().orElse(null) : null;
        if (mountUser != null && !mountUser.matches("^\\d+(:\\d+)?$")) {
            throw new IllegalArgumentException(
                    "floci.storage.efs.mount-user must be \"uid\" or \"uid:gid\": " + mountUser);
        }
        if (creation != null) {
            validateCreationInfo(creation, accessPointId);
            if (lambda) {
                lifecycleManager.ensureAccessPointVolume(volumeName, creation.getOwnerUid(), creation.getOwnerGid(),
                        creation.getPermissions(), efsCfg.initImage());
            } else {
                lifecycleManager.ensureSharedVolume(volumeName, creation.getOwnerUid(), creation.getOwnerGid(),
                        creation.getPermissions(), efsCfg.initImage());
            }
        } else {
            lifecycleManager.ensureSharedVolume(volumeName,
                    efsCfg.ownerUid(), efsCfg.ownerGid(), efsCfg.rootPermissions(), efsCfg.initImage());
        }
        if (lambda && creation != null) {
            specBuilder.withMount(new Mount().withType(MountType.VOLUME).withSource(volumeName)
                    .withTarget(mountPath).withReadOnly(readOnly)
                    .withVolumeOptions(new VolumeOptions().withNoCopy(true)));
        } else {
            specBuilder.withNamedVolume(volumeName, mountPath, readOnly);
        }
        if (mountUser != null) {
            specBuilder.withUser(mountUser);
        }
        groups.forEach(specBuilder::withGroupAdd);
    }

    private static void validateCreationInfo(CreationInfo creation, String accessPointId) {
        if (creation.getOwnerUid() == null || creation.getOwnerGid() == null
                || creation.getPermissions() == null) {
            throw new AwsException("ClientException",
                    "EFS access point " + accessPointId + " has incomplete CreationInfo", 400);
        }
        if (!ContainerLifecycleManager.isValidPermissions(creation.getPermissions())) {
            throw new AwsException("ClientException",
                    "EFS access point " + accessPointId + " has invalid CreationInfo permissions: "
                            + creation.getPermissions(), 400);
        }
    }

    private static List<String> mountGroups(EmulatorConfig.EfsSharingConfig efsCfg, PosixUser posixUser,
                                            String accessPointId) {
        if (posixUser == null) {
            OptionalInt fallback = efsCfg.mountGroupAdd();
            return fallback.isPresent() ? List.of(String.valueOf(fallback.getAsInt())) : List.of();
        }
        if (posixUser.getUid() == null || posixUser.getGid() == null) {
            throw new AwsException("ClientException",
                    "EFS access point " + accessPointId + " has incomplete PosixUser", 400);
        }
        List<String> groups = new ArrayList<>();
        groups.add(dockerGroup(posixUser.getGid(), accessPointId));
        if (posixUser.getSecondaryGids() != null) {
            for (Long gid : posixUser.getSecondaryGids()) {
                if (gid != null) {
                    groups.add(dockerGroup(gid, accessPointId));
                }
            }
        }
        return groups;
    }

    private static String dockerGroup(long gid, String accessPointId) {
        if (gid < 0 || gid > Integer.MAX_VALUE) {
            throw new AwsException("ClientException",
                    "EFS access point " + accessPointId + " has a POSIX group ID outside Docker's supported range "
                            + "0 to " + Integer.MAX_VALUE + ": " + gid, 400);
        }
        return String.valueOf(gid);
    }
}
