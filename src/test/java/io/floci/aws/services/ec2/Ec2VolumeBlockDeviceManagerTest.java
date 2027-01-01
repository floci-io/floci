package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Info;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.CachedImageStubs;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.HelperShellFixture;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Covers how the volume manager drives its helper container without a Docker daemon: the command
 * it runs there, and that a Docker failure while running it is reported rather than thrown.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class Ec2VolumeBlockDeviceManagerTest {

    private static final String HELPER_ID = "helper-container-id";
    private static final String CREATED_HELPER_ID = "created-helper-container-id";
    private static final String HELPER_IMAGE = "alpine:3.21";

    private EmulatorConfig config;
    private DockerClient dockerClient;
    private InspectContainerResponse helper;
    private ContainerBuilder containerBuilder;
    private ContainerLifecycleManager lifecycleManager;
    private ContainerDetector containerDetector;
    private Ec2VolumeBlockDeviceManager manager;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ec2().volumeBlockDevices()).thenReturn(true);
        when(config.services().ec2().mock()).thenReturn(false);

        dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        helper = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(helper.getState().getRunning()).thenReturn(true);
        when(helper.getId()).thenReturn(HELPER_ID);
        when(helper.getHostConfig().getNetworkMode()).thenReturn("none");
        when(dockerClient.inspectContainerCmd(anyString()).exec()).thenReturn(helper);

        containerBuilder = mock(ContainerBuilder.class);
        lifecycleManager = mock(ContainerLifecycleManager.class);
        containerDetector = mock(ContainerDetector.class);
        manager = new Ec2VolumeBlockDeviceManager(dockerClient, containerBuilder,
                lifecycleManager, containerDetector, config);
    }

    @Test
    void attachVolumeCreatesTheDeviceBeforeReportingSuccess() {
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                0, "1 /dev/loop3 0", "");
        List<List<String>> targetCommands = ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");

        assertEquals(Optional.of("/dev/xvdf"), manager.attachVolume(volume(), runningInstance(), "xvdf"));
        assertEquals(1, helperCommands.size());
        assertEquals(1, targetCommands.size());
        assertTrue(targetCommands.getFirst().get(2).endsWith("[ -b \"$dev\" ]"));
        assertEquals("/dev/xvdf", targetCommands.getFirst().get(4));
    }

    @Test
    void loopAllocationFailureReturnsAnAwsErrorWithoutReleasingUnownedLoops() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                List.of(1L, 0L), "", "permission denied");

        AwsException error = assertThrows(AwsException.class,
                () -> manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));

        assertEquals("InternalError", error.getErrorCode());
        assertEquals(500, error.getHttpStatus());
        assertFalse(error.getMessage().contains("permission denied"));
        assertEquals(1, commands.size());
        verify(dockerClient, never()).execCreateCmd("guest");
    }

    @Test
    void guestDeviceFailureCleansUpAndAllowsRetry() {
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                0, "1 /dev/loop3 0", "");
        List<List<String>> targetCommands = ContainerExecStubs.completeEveryExec(dockerClient, "guest",
                List.of(1L, 0L, 0L), "", "");
        Instance instance = runningInstance();

        assertThrows(AwsException.class, () -> manager.attachVolume(volume(), instance, "/dev/xvdf"));
        assertEquals(List.of("rm", "-f", "/dev/xvdf"), targetCommands.getLast());
        assertEquals(List.of("losetup", "-d", "/dev/loop3"), helperCommands.getLast());
        assertEquals(Optional.of("/dev/xvdf"), manager.attachVolume(volume(), instance, "/dev/xvdf"));
    }

    @Test
    void failedRestoreDoesNotReleaseTheReusedLoopAndCanBeRetried() {
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                0, "0 /dev/loop3 0", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", List.of(1L, 0L, 0L), "", "");
        Volume volume = volume();
        VolumeAttachment attachment = new VolumeAttachment();
        attachment.setVolumeId(volume.getVolumeId());
        attachment.setDevice("/dev/xvdf");
        attachment.setState("attached");
        volume.setState("in-use");
        volume.getAttachments().add(attachment);
        Instance instance = runningInstance();

        assertDoesNotThrow(() -> manager.restoreInstanceVolumeDevices(instance, List.of(attachment),
                id -> Optional.of(volume)));

        assertEquals(1, helperCommands.size(), "restoration must not detach a pre-existing loop");
        assertEquals("in-use", volume.getState());
        assertEquals("attached", attachment.getState());
        assertEquals(Optional.of("/dev/xvdf"), manager.attachVolume(volume, instance, "/dev/xvdf"));
        assertEquals(2, helperCommands.size());
    }

    /**
     * The helper says whether it bound a new loop or reused one, and whether the reused one is marked to be
     * released at its last close, which it reads from the loop's sysfs autoclear file; a file it cannot read counts
     * as not marked.
     */
    @ParameterizedTest
    @CsvSource({
            "true, 1, /dev/loop3, 0 /dev/loop3 1",
            "true, 0, /dev/loop3, 0 /dev/loop3 0",
            "true, missing, /dev/loop3, 0 /dev/loop3 0",
            "false, 1, /dev/loop3, 1 /dev/loop3 0",
            "false, missing, /dev/loop3, 1 /dev/loop3 0",
            "false, missing, /dev/loop3 (lost), 1 /dev/loop3 0",
    })
    void helperReportsWhetherItAllocatedOrReusedTheLoopAndItsAutoclearMark(boolean reused, String autoclear,
                                                                          String freeDevice, String expected,
                                                                          @TempDir Path directory)
            throws Exception {
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                0, "1 /dev/loop3 0", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");
        manager.attachVolume(volume(), runningInstance(), "/dev/xvdf");
        String script = helperCommands.getFirst().get(2);
        String fakeCommands = "losetup() {\n"
                + "  case \"$1\" in\n"
                + "    -j) " + (reused ? "echo \"/dev/loop3: 0 $2\"" : ":") + ";;\n"
                + "    -f) echo \"$FREE_DEVICE\";;\n"
                + "    /dev/loop3) :;;\n"
                + "    *) echo \"unexpected losetup argument: $1\" >&2; return 1;;\n"
                + "  esac\n"
                + "}\n"
                + "mknod() { :; }\n"
                + "cat() {\n"
                + "  [ \"$1\" = /sys/block/loop3/loop/autoclear ] || { command cat \"$@\"; return; }\n"
                + ("missing".equals(autoclear)
                        ? "  echo \"cat: can't open '$1': No such file or directory\" >&2; return 1\n"
                        : "  echo " + autoclear + "\n")
                + "}\n";
        Path rawFile = Files.createFile(directory.resolve("volume.raw"));
        int exitCode = HelperShellFixture.run(
                new String[]{"sh", "-c", fakeCommands + script, "helper", rawFile.toString(), "1"},
                directory, Map.of("FREE_DEVICE", freeDevice));
        String output = HelperShellFixture.output(directory).trim();
        assertEquals(0, exitCode, output);
        assertEquals(expected, output);
    }

    /**
     * A restore that reuses a loop marked to be released at its last close (by an earlier release's shutdown, or a
     * detach while the volume was mounted) warns once, naming the loop, the volume and the instance, and still
     * restores the device without detaching the loop.
     */
    @Test
    void restoreWarnsOnceWhenTheReusedLoopIsMarkedToBeReleased() {
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                0, "0 /dev/loop3 1", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");

        List<String> warnings = restoreWarnings();

        String warning = "The reused loop device /dev/loop3 of volume vol-1 on instance i-1 is marked to be released"
                + " when it is last closed, so the volume loses its device at the instance's next unmount. An earlier"
                + " Floci's shutdown, or a detach while the volume was mounted, marks it this way. Stop the instance,"
                + " or the EKS cluster it belongs to, and restart Floci so the volume gets a new loop device.";
        assertEquals(List.of(warning), warnings);
        assertEquals(1, helperCommands.size(), "the restore must not detach the loop");
    }

    @Test
    void restoreOfAnUnmarkedLoopDoesNotWarn() {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "0 /dev/loop3 0", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");

        assertEquals(List.of(), restoreWarnings());
    }

    private List<String> restoreWarnings() {
        Volume volume = volume();
        VolumeAttachment attachment = new VolumeAttachment();
        attachment.setVolumeId(volume.getVolumeId());
        attachment.setDevice("/dev/xvdf");
        attachment.setState("attached");
        Instance instance = runningInstance();
        return LogCapture.warnings(LogCapture.captureFromThisThread(Ec2VolumeBlockDeviceManager.class,
                () -> manager.restoreInstanceVolumeDevices(instance, List.of(attachment), id -> Optional.of(volume))));
    }

    @Test
    void cleanupFailureStillReportsTheOriginalAttachmentError() {
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                List.of(0L, 1L), "1 /dev/loop3 0", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 1, "", "permission denied");

        AwsException error = assertThrows(AwsException.class,
                () -> manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));

        assertEquals("InternalError", error.getErrorCode());
        assertEquals(2, helperCommands.size());
        assertEquals(List.of("losetup", "-d", "/dev/loop3"), helperCommands.getLast());
    }

    @Test
    void mockModeRetainsMetadataOnlyTracking() {
        when(config.services().ec2().mock()).thenReturn(true);

        assertEquals(Optional.empty(), manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void unexpectedLoopOutputFailsWithoutCreatingAGuestDevice() {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "not a loop device", "");

        assertThrows(AwsException.class, () -> manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
        verify(dockerClient, never()).execCreateCmd("guest");
    }

    @Test
    void dockerExecExceptionFailsAttachment() {
        when(dockerClient.execCreateCmd(HELPER_ID)).thenThrow(new IllegalStateException("daemon went away"));

        assertThrows(AwsException.class, () -> manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
    }

    @Test
    void unavailableHelperFailsAttachment() {
        when(dockerClient.inspectContainerCmd(anyString()).exec()).thenThrow(new IllegalStateException("unavailable"));

        assertThrows(AwsException.class, () -> manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
    }

    @Test
    void disabledBlockDevicesRetainMetadataOnlyTracking() {
        when(config.services().ec2().volumeBlockDevices()).thenReturn(false);

        assertEquals(Optional.empty(), manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void unavailableDockerRetainsMetadataOnlyTracking() {
        when(dockerClient.pingCmd().exec()).thenThrow(new IllegalStateException("unavailable"));

        assertEquals(Optional.empty(), manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void stoppedInstanceDefersDeviceCreationEvenWhenContainerIsStillRunning() {
        Instance instance = runningInstance();
        instance.setState(InstanceState.stopped());

        assertEquals(Optional.empty(), manager.attachVolume(volume(), instance, "/dev/xvdf"));
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void missingOrStoppedContainerRetainsMetadataOnlyTracking() {
        Instance instance = runningInstance();
        when(lifecycleManager.isContainerRunning("guest")).thenReturn(false);
        assertEquals(Optional.empty(), manager.attachVolume(volume(), instance, "/dev/xvdf"));
        instance.setDockerContainerId(null);
        assertEquals(Optional.empty(), manager.attachVolume(volume(), instance, "/dev/xvdf"));
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void restorationLogsAttachmentFailureAndKeepsExistingRecords() {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 1, "", "permission denied");
        VolumeAttachment attachment = new VolumeAttachment();
        attachment.setVolumeId("vol-1");
        attachment.setDevice("/dev/xvdf");
        attachment.setState("attached");

        assertDoesNotThrow(() -> manager.restoreInstanceVolumeDevices(runningInstance(), List.of(attachment),
                id -> Optional.of(volume())));
        assertEquals("attached", attachment.getState());
    }

    /**
     * Inside a container the host persistent path names a directory on the Docker host, which
     * Floci can neither see nor create. Creating it from here used to fail, so no helper started
     * and every attachment reported the helper unavailable; the daemon creates the bind source.
     */
    @Test
    void helperInsideAContainerLeavesCreatingTheHostBindDirectoryToDocker(@TempDir Path directory) {
        Path hostPersistentPath = directory.resolve("floci-data");
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        ContainerBuilder.Builder helperBuilder = helperToBeCreatedOn(hostPersistentPath);

        assertEquals(Optional.of("/dev/xvdf"), manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
        assertFalse(Files.exists(hostPersistentPath), "Floci must not create the Docker host's directory itself");
        verify(helperBuilder).withBind(hostPersistentPath.resolve("ec2").resolve("volumes").toString(), "/volumes");
    }

    @Test
    void helperOnTheHostCreatesTheBindDirectoryBeforeBindingIt(@TempDir Path directory) {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        ContainerBuilder.Builder helperBuilder = helperToBeCreatedOn(directory);

        assertEquals(Optional.of("/dev/xvdf"), manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
        assertTrue(Files.isDirectory(directory.resolve("ec2").resolve("volumes")));
        verify(helperBuilder).withBind(directory.resolve("ec2").resolve("volumes").toString(), "/volumes");
    }

    /**
     * Stubs bind-mode storage under {@code hostPersistentPath} with no helper container yet, so the
     * next operation creates the helper through the returned builder and its commands succeed.
     */
    private ContainerBuilder.Builder helperToBeCreatedOn(Path hostPersistentPath) {
        return helperToBeCreatedOn(hostPersistentPath, HELPER_IMAGE);
    }

    private ContainerBuilder.Builder helperToBeCreatedOn(Path hostPersistentPath, String image) {
        return helperToBeCreatedOn(hostPersistentPath, image, null);
    }

    /** As above, with {@code found} as the helper container found first, if not null. */
    private ContainerBuilder.Builder helperToBeCreatedOn(Path hostPersistentPath, String image,
                                                        InspectContainerResponse found) {
        when(config.storage().hostPersistentPath()).thenReturn(hostPersistentPath.toString());
        when(config.services().ec2().volumeHelperImage()).thenReturn(image);
        if (found != null) {
            when(dockerClient.inspectContainerCmd(anyString()).exec()).thenReturn(found);
        } else {
            when(dockerClient.inspectContainerCmd(anyString()).exec())
                    .thenThrow(new NotFoundException("no such container"));
        }
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        ContainerSpec spec = new ContainerSpec(image);
        when(containerBuilder.newContainer(image)).thenReturn(builder);
        when(builder.build()).thenReturn(spec);
        when(lifecycleManager.createAndStart(spec))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo(CREATED_HELPER_ID, Map.of()));
        ContainerExecStubs.completeEveryExec(dockerClient, CREATED_HELPER_ID, 0, "1 /dev/loop3 0", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");
        return builder;
    }

    @Test
    void createsVolumeHelperWithoutANetwork(@TempDir Path directory) {
        ContainerBuilder.Builder builder = helperToBeCreatedOn(directory);

        manager.prepareHelper();

        verify(builder).withNetworkMode("none");
    }

    @ParameterizedTest
    @CsvSource({"current, false", "stale, true"})
    void flocisOwnHelperImageIsBuiltFromItsRecipeWhenItIsNotCurrent(String cached, boolean builds,
                                                                    @TempDir Path directory) {
        helperToBeCreatedOn(directory, Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE);
        when(containerBuilder.resolveImage(Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE))
                .thenReturn(Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE);
        when(dockerClient.infoCmd().exec()).thenReturn(new Info().withArchitecture("x86_64").withOsType("linux"));
        CachedImageStubs.image(dockerClient, Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE, "linux", "amd64",
                "current".equals(cached) ? CachedImageStubs.recipe(Ec2VolumeBlockDeviceManager.HELPER_DOCKERFILE)
                        : "an older recipe");

        manager.prepareHelper();

        verify(dockerClient, builds ? times(1) : never()).buildImageCmd(any(InputStream.class));
        if (!builds) {
            verify(containerBuilder).newContainer(Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE);
        }
    }

    @ParameterizedTest
    @CsvSource({"floci/ec2-volume-helper:old, none, true", "alpine:3.21, bridge, true",
            "alpine:3.21, , true", "alpine:3.21, none, false"})
    void adoptsOnlyACompatibleHelperWithoutANetwork(String foundImage, String networkMode, boolean recreated,
                                                    @TempDir Path directory) {
        when(helper.getConfig().getImage()).thenReturn(foundImage);
        when(helper.getHostConfig().getNetworkMode()).thenReturn(networkMode);
        helperToBeCreatedOn(directory, HELPER_IMAGE, helper);

        manager.prepareHelper();

        verify(lifecycleManager, recreated ? times(1) : never()).stopAndRemove(HELPER_ID, null, 0);
        verify(containerBuilder, recreated ? times(1) : never()).newContainer(HELPER_IMAGE);
    }

    @Test
    void reusesTheNewVolumeHelperWhenDockerReportsAnImageId(@TempDir Path directory) {
        helperToBeCreatedOn(directory);
        manager.prepareHelper();

        inspectRunningHelper(CREATED_HELPER_ID, "sha256:" + "a".repeat(64));
        manager.prepareHelper();

        verify(lifecycleManager, never()).stopAndRemove(CREATED_HELPER_ID, null, 0);
        verify(containerBuilder).newContainer(HELPER_IMAGE);
    }

    @Test
    void replacesASameNameHelperRunningTheWrongImage(@TempDir Path directory) {
        helperToBeCreatedOn(directory);
        manager.prepareHelper();

        inspectRunningHelper(HELPER_ID, "floci/ec2-volume-helper:old");
        manager.prepareHelper();

        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
        verify(containerBuilder, times(2)).newContainer(HELPER_IMAGE);
    }

    private void inspectRunningHelper(String id, String image) {
        when(helper.getId()).thenReturn(id);
        when(helper.getConfig().getImage()).thenReturn(image);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(helper);
        when(dockerClient.inspectContainerCmd(anyString())).thenReturn(inspect);
    }

    @Test
    void aHelperImageThatCannotBeBuiltLeavesTheHelperOnItsAlpineBase(@TempDir Path directory) {
        // Offline: the build fails, and the base alone still gives volumes their loop devices.
        helperToBeCreatedOn(directory, Ec2VolumeBlockDeviceManager.HELPER_BASE_IMAGE);
        when(config.services().ec2().volumeHelperImage()).thenReturn(Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE);
        when(containerBuilder.resolveImage(Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE))
                .thenReturn(Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE);
        when(dockerClient.infoCmd().exec()).thenReturn(new Info().withArchitecture("x86_64").withOsType("linux"));
        CachedImageStubs.image(dockerClient, Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE, "linux", "amd64",
                "an older recipe");
        when(dockerClient.buildImageCmd(any(InputStream.class))).thenThrow(new RuntimeException("no network"));

        assertEquals(Optional.of("/dev/xvdf"), manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));

        inspectRunningHelper(CREATED_HELPER_ID, Ec2VolumeBlockDeviceManager.HELPER_BASE_IMAGE);
        manager.prepareHelper();

        verify(lifecycleManager, never()).stopAndRemove(CREATED_HELPER_ID, null, 0);
        verify(containerBuilder).newContainer(Ec2VolumeBlockDeviceManager.HELPER_BASE_IMAGE);
    }

    @Test
    void flocisOwnHelperImageAddsZstdToAlpine() throws Exception {
        try (InputStream dockerfile = Ec2VolumeBlockDeviceManager.class
                .getResourceAsStream(Ec2VolumeBlockDeviceManager.HELPER_DOCKERFILE)) {
            String recipe = new String(Objects.requireNonNull(dockerfile).readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(recipe.startsWith("FROM docker.io/library/" + Ec2VolumeBlockDeviceManager.HELPER_BASE_IMAGE
                    + "\n"), recipe);
            assertTrue(recipe.contains("apk add --no-cache zstd"), recipe);
        }
    }

    @ParameterizedTest
    @CsvSource({"0, true", "127, false"})
    void snapshotsHoldDataOnlyWhenTheHelperHasZstdWhichIsAskedOnce(int exitCode, boolean copies) {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, exitCode, "", "");

        assertEquals(copies, manager.copiesSnapshotData());
        assertEquals(copies, manager.copiesSnapshotData());

        assertEquals(List.of(List.of("sh", "-c", "command -v zstd >/dev/null")), commands);
    }

    @Test
    void snapshotsHoldNoDataWithoutBlockDevices() {
        when(config.services().ec2().volumeBlockDevices()).thenReturn(false);

        assertFalse(manager.copiesSnapshotData());
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    private Instance runningInstance() {
        Instance instance = new Instance();
        instance.setInstanceId("i-1");
        instance.setState(InstanceState.running());
        instance.setDockerContainerId("guest");
        when(lifecycleManager.isContainerRunning("guest")).thenReturn(true);
        return instance;
    }

    private Volume volume() {
        Volume volume = new Volume();
        volume.setVolumeId("vol-1");
        volume.setSize(1);
        return volume;
    }

    @Test
    void stopManagedContainersReleasesLoopDevicesAndRemovesTheHelper() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        manager.stored(List.of("vol-1"), List.of());
        manager.stopManagedContainers();

        assertEquals(1, commands.size());
        String script = commands.getFirst().get(2);
        assertTrue(script.contains("losetup -d \"$loop\""));
        assertFalse(script.contains("rm -f"), "backing files must survive a shutdown");
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    @Test
    void stopManagedContainersRemovesAStoppedHelperWithoutRunningAnythingInIt() {
        when(helper.getState().getRunning()).thenReturn(false);

        manager.stopManagedContainers();

        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    @Test
    void stopManagedContainersNeverCreatesAHelperThatDoesNotExist() {
        when(dockerClient.inspectContainerCmd(anyString()).exec()).thenThrow(new NotFoundException("no such container"));

        manager.stopManagedContainers();

        verifyNoInteractions(lifecycleManager);
    }

    @Test
    void stopManagedContainersStillRemovesTheHelperWhenReleasingLoopDevicesFails() {
        when(dockerClient.execCreateCmd(HELPER_ID)).thenThrow(new IllegalStateException("daemon went away"));
        manager.stored(List.of("vol-1"), List.of());

        assertDoesNotThrow(() -> manager.stopManagedContainers());

        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    @Test
    void stopManagedContainersFailsTheReleaseScriptWhenALoopDeviceWillNotDetach() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 1,
                "could not detach /dev/loop3 from /volumes/vol-1.raw", "");
        manager.stored(List.of("vol-1"), List.of());

        assertDoesNotThrow(() -> manager.stopManagedContainers());

        String script = commands.getFirst().get(2);
        assertTrue(script.contains("|| { echo \"could not detach $loop from $f\"; failed=1; }"));
        assertTrue(script.endsWith("exit $failed"));
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /**
     * On the process shutdown, a volume whose instance still runs (an EKS node kept running with its cluster) keeps its
     * loop device: detaching it while mounted would only mark it to be released on the instance's next unmount, after
     * which the device node a restarted Floci points at it reaches nothing. The others with a record are released.
     */
    @Test
    void shutdownKeepsTheLoopDevicesOfVolumesWhoseInstanceStillRuns(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(lifecycleManager.probeContainer("node")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycleManager.probeContainer("stopped")).thenReturn(ContainerLiveness.NOT_RUNNING);

        manager.beginShutdown();
        manager.attachedAtShutdown(Map.of("vol-kept", "node", "vol-released", "stopped"));
        manager.stored(List.of("vol-kept", "vol-released"), List.of());
        manager.stopManagedContainers();

        List<String> command = commands.getFirst();
        assertEquals(List.of("release", "/volumes/vol-released.raw"), command.subList(3, command.size()));
        assertEquals(List.of("detached /dev/loop-released"), runReleaseScript(command, directory));
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /** A reset or nuke, which deletes the records, releases their volumes' loop devices, also of running instances. */
    @Test
    void aResetReleasesTheLoopDevicesOfRunningInstancesToo(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(lifecycleManager.probeContainer("node")).thenReturn(ContainerLiveness.RUNNING);

        manager.attachedAtShutdown(Map.of("vol-kept", "node"));
        manager.stored(List.of("vol-kept", "vol-released"), List.of("snap-1"));
        manager.stopManagedContainers();

        List<String> command = commands.getFirst();
        assertEquals(List.of("release", "/volumes/vol-kept.raw", "/volumes/vol-released.raw"),
                command.subList(3, command.size()));
        assertEquals(List.of("detached /dev/loop-kept", "detached /dev/loop-released"),
                runReleaseScript(command, directory));
    }

    /**
     * A container Docker could not inspect, as on a timeout, may still hold its volume mounted: its loop device is kept.
     * Only a container Docker reports stopped or gone has its volumes' loop devices released.
     */
    @Test
    void shutdownKeepsTheLoopDeviceOfAContainerDockerCouldNotTellAbout() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(lifecycleManager.probeContainer("unknown")).thenReturn(ContainerLiveness.UNKNOWN);
        when(lifecycleManager.probeContainer("stopped")).thenReturn(ContainerLiveness.NOT_RUNNING);

        manager.beginShutdown();
        manager.attachedAtShutdown(Map.of("vol-kept", "unknown", "vol-released", "stopped"));
        manager.stored(List.of("vol-kept", "vol-released"), List.of());
        manager.stopManagedContainers();

        List<String> command = commands.getFirst();
        assertEquals(List.of("release", "/volumes/vol-released.raw"), command.subList(3, command.size()));
    }

    /** Every file in the storage but for those of the records can be another Floci's, which may have it attached. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTeardownReleasesNoLoopDeviceWithoutARecordOfItsVolume(boolean shutdown) {
        if (shutdown) {
            manager.beginShutdown();
            manager.attachedAtShutdown(Map.of());
        }
        manager.stored(List.of(), List.of("snap-1"));
        manager.stopManagedContainers();

        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /** Docker is asked once per container, however many of the volumes its instance holds. */
    @Test
    void shutdownProbesEachContainerOnce() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(lifecycleManager.probeContainer("node")).thenReturn(ContainerLiveness.RUNNING);

        manager.beginShutdown();
        manager.attachedAtShutdown(Map.of("vol-a", "node", "vol-b", "node"));
        manager.stored(List.of("vol-a", "vol-b", "vol-c"), List.of());
        manager.stopManagedContainers();

        verify(lifecycleManager, times(1)).probeContainer("node");
        List<String> command = commands.getFirst();
        assertEquals(List.of("release", "/volumes/vol-c.raw"), command.subList(3, command.size()));
    }

    /**
     * A shutdown EC2 sent no list of attachments for, as when listing them failed, cannot tell which loop devices are in
     * use: it releases none of them, and still removes the helper.
     */
    @Test
    void shutdownWithoutAListOfAttachmentsKeepsEveryLoopDevice() {
        manager.beginShutdown();
        manager.stopManagedContainers();

        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /** It releases loop devices once EC2's teardown has stopped the instance containers it does not keep. */
    @Test
    void tearsDownAfterEc2() {
        assertTrue(manager.teardownOrder() > mock(Ec2Service.class, CALLS_REAL_METHODS).teardownOrder());
    }

    /**
     * Runs the release script on backing files {@code vol-kept} and {@code vol-released} in {@code directory}, each
     * with its loop device, and returns what it detached.
     */
    private static List<String> runReleaseScript(List<String> command, Path directory) throws Exception {
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        Files.createFile(volumes.resolve("vol-kept.raw"));
        Files.createFile(volumes.resolve("vol-released.raw"));
        String fakeCommands = "losetup() {\n"
                + "  case \"$1\" in\n"
                + "    -j) echo \"/dev/loop-$(basename \"$2\" .raw | sed 's/^vol-//'): 0 $2\";;\n"
                + "    -d) echo \"detached $2\";;\n"
                + "    *) return 1;;\n"
                + "  esac\n"
                + "}\n";
        int exitCode = helperScriptExitCode(command, fakeCommands, directory);
        String output = HelperShellFixture.output(directory).trim();
        assertEquals(0, exitCode, output);
        return output.isEmpty() ? List.of() : List.of(output.split("\n"));
    }

    /**
     * Another Floci keeps its volumes and snapshots in the same storage: a reset leaves them, their copies under way
     * and a volume that an instance of that Floci has attached.
     */
    @Test
    void aResetDeletesTheFilesOfItsOwnRecordsAlone(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.stored(List.of("vol-own", "vol-nofile"), List.of("snap-own"));

        manager.clear();

        List<String> foreign = List.of("snapshots/snap-other.raw.zst", "snapshots/snap-other.raw.zst.part",
                "vol-attached.raw", "vol-other.raw", "vol-other.raw.part", "vol-other.raw.src");
        List<String> own = List.of("snapshots/snap-own.raw.zst", "snapshots/snap-own.raw.zst.part",
                "snapshots/snap-own.raw.zst.src.zst", "vol-nofile.raw.src", "vol-own.raw", "vol-own.raw.part",
                "vol-own.raw.src");
        assertEquals(1, commands.size());
        assertEquals(foreign, filesLeft(commands.getFirst(), 0, foreign, own, directory));
        assertEquals(List.of("/dev/loop-vol-own"), Files.readAllLines(directory.resolve("detached")).stream()
                .filter(loop -> !loop.contains("snap-own")).toList());
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /**
     * The storage of the volumes and snapshots whose records end with the process ends with it. A volume in use and one
     * whose loop device does not detach keep theirs. So does what no record names: an earlier run that kept its records
     * may have left it, or another Floci may use it.
     */
    @Test
    void shutdownDeletesTheFilesOfTheRecordsThatEndWithItAlone(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(lifecycleManager.probeContainer("node")).thenReturn(ContainerLiveness.RUNNING);
        manager.createVolume("vol-used", 1);
        commands.clear();

        manager.beginShutdown();
        manager.attachedAtShutdown(Map.of("vol-used", "node"));
        manager.stored(List.of("vol-own", "vol-stuck", "vol-used"), List.of("snap-own"));
        manager.forgottenAtShutdown();
        manager.stopManagedContainers();

        List<String> kept = List.of("snapshots/snap-other.raw.zst", "vol-other.raw", "vol-other.raw.part",
                "vol-stuck.raw", "vol-used.raw");
        List<String> own = List.of("snapshots/snap-own.raw.zst", "vol-own.raw", "vol-own.raw.src");
        assertEquals(1, commands.size());
        assertEquals(kept, filesLeft(commands.getFirst(), 1, kept, own, directory));
        assertEquals("could not detach /dev/loop-vol-stuck from " + directory.resolve("volumes/vol-stuck.raw"),
                HelperShellFixture.output(directory).trim());
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /**
     * The next run that reads the seed files finds the storage their records name, whichever way this run lets it go.
     * Only the loop devices are released.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theFilesThatSeedFilesNameStay(boolean shutdown, @TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.seeded(List.of("vol-seed", "vol-gone"), List.of("snap-seed", "snap-gone"));
        assertTrue(manager.deleteVolume("vol-gone"));
        assertTrue(manager.deleteSnapshotData("snap-gone"));
        assertFalse(commands.getFirst().get(2).contains("rm -f"));
        assertTrue(commands.getFirst().get(2).contains("losetup -d"));

        manager.stored(List.of("vol-own", "vol-seed"), List.of("snap-own", "snap-seed"));
        if (shutdown) {
            manager.beginShutdown();
            manager.attachedAtShutdown(Map.of());
            manager.forgottenAtShutdown();
        }
        manager.stopManagedContainers();
        if (!shutdown) {
            manager.clear();
        }

        assertEquals(3, commands.size());
        List<String> deletes = commands.get(shutdown ? 1 : 2);
        List<String> seeded = List.of("snapshots/snap-gone.raw.zst", "snapshots/snap-seed.raw.zst", "vol-gone.raw",
                "vol-seed.raw");
        assertEquals(seeded, filesLeft(deletes, 0, seeded, List.of("snapshots/snap-own.raw.zst", "vol-own.raw"),
                directory));
        List<String> releases = commands.get(shutdown ? 2 : 1);
        assertEquals("release", releases.get(3));
        assertTrue(releases.contains("/volumes/vol-seed.raw"), releases::toString);
    }

    /**
     * Every Floci without a resource namespace of its own uses the same helper, so another one's shutdown takes it away.
     * This one's files end with its records all the same, also one whose write ended after EC2 reported its records. A
     * run that wrote none creates no helper for its records.
     */
    @ParameterizedTest
    @ValueSource(strings = {"before the report", "after the report", "never"})
    void shutdownCreatesTheHelperToDeleteTheFilesItWrote(String written, @TempDir Path directory) {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.beginShutdown();
        manager.attachedAtShutdown(Map.of());
        if ("before the report".equals(written)) {
            manager.createVolume("vol-own", 1);
        }
        manager.stored(List.of("vol-recorded"), List.of());
        manager.forgottenAtShutdown();
        if ("after the report".equals(written)) {
            manager.createVolume("vol-own", 1);
        }
        helperToBeCreatedOn(directory);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, CREATED_HELPER_ID, 0, "", "");
        InspectContainerResponse created = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(created.getState().getRunning()).thenReturn(true);
        when(created.getId()).thenReturn(CREATED_HELPER_ID);
        InspectContainerCmd inspect = dockerClient.inspectContainerCmd("floci-aws-ec2-volume-helper");
        doThrow(new NotFoundException("no such container")).doReturn(created).when(inspect).exec();

        manager.stopManagedContainers();

        boolean wrote = !"never".equals(written);
        verify(lifecycleManager, wrote ? times(1) : never()).stopAndRemove(CREATED_HELPER_ID, null, 0);
        assertEquals(wrote ? List.of("/volumes/vol-own.raw", "/volumes/vol-recorded.raw") : List.of(),
                commands.stream().flatMap(command -> command.stream().skip(4)).toList());
    }

    /** A shutdown that cannot tell which volumes are in use deletes none, whatever its records say. */
    @Test
    void shutdownWithoutAListOfAttachmentsDeletesNoFile() {
        manager.beginShutdown();
        manager.stored(List.of("vol-own"), List.of("snap-own"));
        manager.forgottenAtShutdown();
        manager.stopManagedContainers();

        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /**
     * Runs the helper's {@code command}, which exits with {@code exitCode}, on a storage that holds {@code kept} and
     * {@code deleted}, and returns the files it left. Every file has a loop device, and "stuck" ones do not detach.
     */
    private static List<String> filesLeft(List<String> command, int exitCode, List<String> kept, List<String> deleted,
                                          Path directory) throws Exception {
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        Files.createDirectory(volumes.resolve("snapshots"));
        for (String file : Stream.concat(kept.stream(), deleted.stream()).toList()) {
            Files.createFile(volumes.resolve(file));
        }
        String fakeCommands = """
                losetup() {
                  case "$1 $2" in
                    -j*) echo "/dev/loop-$(basename "$2" .raw): 0 $2" ;;
                    *stuck) return 1 ;;
                    -d*) echo "$2" >> "%s" ;;
                  esac
                }
                """.formatted(directory.resolve("detached"));
        assertEquals(exitCode, helperScriptExitCode(command, fakeCommands, directory),
                HelperShellFixture.output(directory));
        try (Stream<Path> files = Files.walk(volumes)) {
            return files.filter(Files::isRegularFile).map(file -> volumes.relativize(file).toString()).sorted().toList();
        }
    }

    @Test
    void aResetWithoutRecordsStartsNoHelper() {
        manager.clear();

        verify(dockerClient, never()).execCreateCmd(anyString());
        verifyNoInteractions(lifecycleManager);
    }

    /**
     * No record names a file that could not be deleted, after a delete or a reset, so the next reset tries again. The
     * file of a volume that a seed file names stays.
     */
    @Test
    void aResetDeletesWhatAnEarlierDeleteOrResetLeft() {
        manager.seeded(List.of("vol-seed"), List.of());
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 1, "read-only file system", "");
        assertFalse(manager.deleteSnapshotData("snap-1"));
        assertFalse(manager.deleteVolume("vol-1"));
        assertFalse(manager.deleteVolume("vol-2"));
        assertFalse(manager.deleteVolume("vol-seed"));
        manager.stored(List.of("vol-3"), List.of());
        manager.clear();
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        assertTrue(manager.deleteVolume("vol-2"));

        for (int reset = 0; reset < 2; reset++) {
            manager.stored(List.of(), List.of());
            manager.clear();
        }

        assertEquals(2, commands.size());
        assertEquals(List.of("/volumes/snapshots/snap-1.raw.zst", "/volumes/vol-1.raw", "/volumes/vol-3.raw"),
                commands.getLast().subList(4, commands.getLast().size()));
    }

    static Stream<Arguments> writes() {
        String volume = "/volumes/vol-late.raw";
        String snapshot = "/volumes/snapshots/snap-late.raw.zst";
        return Stream.of(
                write("create", volume, manager -> manager.createVolume("vol-late", 1)),
                write("resize", volume, manager -> manager.resizeVolume("vol-late", 2)),
                write("restore", volume, manager -> manager.restoreVolume("snap-1", "vol-late", 1, false)),
                write("pin of a restore", volume, manager -> manager.pinForRestore("snap-1", "vol-late")),
                write("pins of a launch", volume, manager -> manager.pinForRestores(Map.of("vol-late", "snap-1"))),
                write("snapshot", snapshot, manager -> manager.snapshotVolume("vol-1", null, "snap-late", 1)),
                write("pin of a snapshot", snapshot, manager -> manager.pinForSnapshot("vol-1", null, "snap-late")),
                write("copy", snapshot, manager -> {
                    manager.copySnapshotData("snap-1", "snap-late", 1);
                    manager.snapshotCopyEnded("snap-late");
                }),
                write("link", snapshot, manager -> {
                    manager.linkSnapshotData("snap-1", "snap-late");
                    manager.snapshotCopyEnded("snap-late");
                }));
    }

    private static Arguments write(String name, String file, Consumer<Ec2VolumeBlockDeviceManager> call) {
        return Arguments.of(name, file, call);
    }

    /**
     * The record of a volume or snapshot made while a reset runs can go with the reset or outlive it. So its file stays,
     * and the next reset deletes it, also without a record.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("writes")
    void theFileOfAWriteDuringAResetGoesWithTheNextReset(String name, String file,
                                                         Consumer<Ec2VolumeBlockDeviceManager> call) {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.stored(List.of(), List.of());
        call.accept(manager);
        commands.clear();

        manager.clear();
        assertTrue(commands.isEmpty(), commands::toString);

        manager.stored(List.of(), List.of());
        manager.clear();
        assertEquals(1, commands.size());
        assertEquals(List.of(file), commands.getFirst().subList(4, commands.getFirst().size()));
    }

    /**
     * CopySnapshot stores the record of the copy after its file, a link or, where the storage takes none, a whole copy.
     * A reset in between wipes the records and leaves that file, as the record outlives it. The next reset deletes it.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSnapshotCopiedDuringAResetKeepsItsFile(boolean linked) throws Exception {
        AtomicReference<Runnable> beforeTheRecord = new AtomicReference<>();
        InMemoryStorageFactory storage = snapshotStorage(beforeTheRecord);
        Ec2Service service = ec2(storage);
        String sourceId = completedSnapshot(service);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                linked ? List.of(0L) : List.of(1L, 0L), "", "");
        beforeTheRecord.set(() -> reset(service, storage));

        Snapshot copy = service.copySnapshot("us-west-2", "us-east-1", sourceId, null, false, List.of(), false);

        assertEquals(List.of(copy), service.describeSnapshots("us-west-2", List.of(copy.getSnapshotId()), List.of(),
                Map.of()));
        String file = "/volumes/snapshots/" + copy.getSnapshotId() + ".raw.zst";
        assertFalse(clearedFiles(commands).contains(file), commands::toString);
        // The record goes first: the reset has to find the file without it, as it does when the record is stored
        // between the reset's listing and its wipe.
        storage.clearAll();
        reset(service, storage);
        assertEquals(List.of(file), clearedFiles(commands));
    }

    /** A copy that failed gets no record, and may have left a file cut short. */
    @Test
    void aResetDeletesWhatAFailedCopyOfASnapshotLeft() throws Exception {
        InMemoryStorageFactory storage = snapshotStorage(new AtomicReference<>());
        Ec2Service service = ec2(storage);
        String sourceId = completedSnapshot(service);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                List.of(1L, 124L, 0L), "", "");
        AwsRefusals.assertRefused("InternalError", 500, "Failed to copy the data of snapshot " + sourceId,
                () -> service.copySnapshot("us-west-2", "us-east-1", sourceId, null, false, List.of(), false));
        String file = commands.getFirst().getLast();

        reset(service, storage);

        assertTrue(clearedFiles(commands).contains(file), commands::toString);
    }

    /**
     * The steps of {@code POST /_floci/state/reset} these tests need, in its order. It leaves out
     * {@code Ec2Service.beforeReset()}, the volume manager's own teardown, which removes the helper, and
     * {@code Ec2Service.clear()}.
     */
    private void reset(Ec2Service service, InMemoryStorageFactory storage) {
        service.stopManagedContainers();
        storage.clearAll();
        manager.clear();
    }

    /** Runs what {@code beforeTheRecord} holds, once, before the next snapshot record is stored. */
    private static InMemoryStorageFactory snapshotStorage(AtomicReference<Runnable> beforeTheRecord) {
        return new InMemoryStorageFactory("000000000000").withStore("ec2-snapshots.json",
                new InMemoryStorage<String, Snapshot>() {
                    @Override
                    public void put(String key, Snapshot snapshot) {
                        Runnable step = beforeTheRecord.getAndSet(null);
                        if (step != null) {
                            step.run();
                        }
                        super.put(key, snapshot);
                    }
                });
    }

    private Ec2Service ec2(StorageFactory storage) {
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.defaultAccountId()).thenReturn("000000000000");
        return new Ec2Service(config, mock(Ec2ContainerManager.class), mock(Ec2PortForwardManager.class),
                mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), storage,
                null, null, manager, null, null);
    }

    /** A snapshot in us-east-1 that holds its volume's data. */
    private String completedSnapshot(Ec2Service service) throws Exception {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        Volume volume = service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 0, null, null, List.of());
        String snapshotId = service.createSnapshot("us-east-1", volume.getVolumeId(), null, List.of(), false)
                .getSnapshotId();
        service.awaitEbsDataCopies();
        return snapshotId;
    }

    /** The files that the last reset deleted. */
    private static List<String> clearedFiles(List<List<String>> commands) {
        List<String> clear = commands.getLast();
        assertEquals("delete", clear.get(3));
        return clear.subList(4, clear.size());
    }

    @Test
    void aResetDeletesTheFileOfAnAttachedVolumeWithoutARecordOfIt() {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "1 /dev/loop3 0", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");
        manager.attachVolume(volume(), runningInstance(), "/dev/xvdf");
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        manager.stored(List.of(), List.of());
        manager.clear();

        assertEquals(List.of("/volumes/vol-1.raw"), commands.getFirst().subList(4, commands.getFirst().size()));
    }

    /** Their records are gone, and a run that kept them wrote the files, so nothing else names these. */
    @Test
    void aResetDeletesWhatWasDeletedWhileDockerWasAway() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        Ec2VolumeBlockDeviceManager offline = spy(manager);
        offline.seeded(List.of("vol-seed"), List.of("snap-seed"));
        doReturn(false).when(offline).isAvailable();
        for (String id : List.of("own", "seed")) {
            assertFalse(offline.deleteVolume("vol-" + id));
            assertFalse(offline.deleteSnapshotData("snap-" + id));
        }
        assertTrue(commands.isEmpty());
        doReturn(true).when(offline).isAvailable();

        offline.stored(List.of(), List.of());
        offline.clear();

        assertEquals(List.of("/volumes/snapshots/snap-own.raw.zst", "/volumes/vol-own.raw"),
                commands.getFirst().subList(4, commands.getFirst().size()));
    }

    /** Without block devices there are no files, and a reset after each test would add the names of its volumes. */
    @Test
    void nothingIsRememberedWithBlockDevicesOff() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(config.services().ec2().volumeBlockDevices()).thenReturn(false);
        assertFalse(manager.deleteVolume("vol-1"));
        assertFalse(manager.deleteSnapshotData("snap-1"));
        manager.stored(List.of("vol-2"), List.of("snap-2"));
        manager.clear();
        when(config.services().ec2().volumeBlockDevices()).thenReturn(true);

        manager.stored(List.of(), List.of());
        manager.clear();

        assertEquals(List.of(), commands);
    }

    @Test
    void stopManagedContainersDoesNothingWhenBlockDevicesAreDisabled() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ec2().volumeBlockDevices()).thenReturn(false);
        Ec2VolumeBlockDeviceManager disabledManager = new Ec2VolumeBlockDeviceManager(dockerClient,
                mock(ContainerBuilder.class), lifecycleManager, mock(ContainerDetector.class), config);

        disabledManager.stopManagedContainers();

        verify(lifecycleManager, never()).stopAndRemove(anyString(), any(), anyInt());
    }

    @Test
    void createVolumeSizesTheBackingFileInsideTheHelperContainer() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        manager.createVolume("vol-1", 0);

        assertEquals(List.of(List.of("sh", "-c", "truncate -s 8G /volumes/vol-1.raw")), commands);
    }

    @Test
    void aDockerFailureWhileRunningTheCommandIsNotThrown() {
        when(dockerClient.execCreateCmd(HELPER_ID)).thenThrow(new IllegalStateException("daemon went away"));

        assertDoesNotThrow(() -> manager.createVolume("vol-1", 8));
    }

    @Test
    void resizeVolumeSizesBackingFileAndRefreshesLoopDevicesInsideHelperContainer() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        boolean ok = manager.resizeVolume("vol-1", 16);

        assertTrue(ok);
        assertEquals(1, commands.size());
        List<String> cmd = commands.getFirst();
        assertEquals("sh", cmd.get(0));
        assertEquals("-c", cmd.get(1));
        assertEquals("resize", cmd.get(3));
        assertEquals("/volumes/vol-1.raw", cmd.get(4));
        assertEquals("16", cmd.get(5));
        assertTrue(cmd.get(2).contains("truncate -s \"${size}G\" \"$raw\""));
        assertTrue(cmd.get(2).contains("losetup -c \"$loop\""));
        assertTrue(cmd.get(2).contains("cur_bytes=$(stat -c %s \"$raw\" 2>/dev/null || echo 0)"));
        assertTrue(cmd.get(2).contains("if [ \"$cur_bytes\" -lt \"$target_bytes\" ]; then"));
        assertTrue(cmd.get(2).contains("truncate -s \"$cur_bytes\" \"$raw\""));
        assertTrue(cmd.get(2).contains("for rloop in $(find_loops \"$raw\"); do"));
    }

    @Test
    void resizeVolumeDockerFailureWhileRunningIsNotThrown() {
        when(dockerClient.execCreateCmd(HELPER_ID)).thenThrow(new IllegalStateException("daemon went away"));

        assertDoesNotThrow(() -> {
            boolean ok = manager.resizeVolume("vol-1", 16);
            assertFalse(ok);
        });
    }

    @Test
    void resizeVolumeTruncateFailureLogsAndReturnsFalseWithoutThrowing() {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 1, "", "truncate: out of space");

        assertDoesNotThrow(() -> {
            boolean ok = manager.resizeVolume("vol-1", 16);
            assertFalse(ok);
        });
    }

    @Test
    void resizeVolumeRefreshFailureLogsAndReturnsFalseWithoutThrowing() {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 2, "", "losetup: invalid option -- c");

        assertDoesNotThrow(() -> {
            boolean ok = manager.resizeVolume("vol-1", 16);
            assertFalse(ok);
        });
    }

    @Test
    void resizeVolumeReturnsFalseWhenNotAvailable() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ec2().volumeBlockDevices()).thenReturn(false);
        Ec2VolumeBlockDeviceManager disabledManager = new Ec2VolumeBlockDeviceManager(dockerClient,
                mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(ContainerDetector.class), config);

        assertFalse(disabledManager.resizeVolume("vol-1", 16));
    }

    @Test
    void snapshotVolumeCopiesTheBackingFileIntoTheSnapshotUnderATimeout() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        assertTrue(manager.snapshotVolume("vol-1", null, "snap-1", 2));

        assertEquals(1, commands.size());
        List<String> command = commands.getFirst();
        assertEquals(List.of("timeout", "120", "sh", "-c"), command.subList(0, 4));
        assertEquals(List.of("snapshot", "/volumes/snapshots/snap-1.raw.zst", "/volumes/vol-1.raw"),
                command.subList(5, command.size()));
        assertTrue(command.get(4).contains("zstd -q -T0 -3 -c <&3"), command.get(4));
    }

    @Test
    void restoreVolumeCopiesTheSnapshotIntoTheBackingFileUnderATimeout() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        assertTrue(manager.restoreVolume("snap-1", "vol-2", 3, false));

        assertEquals(1, commands.size());
        List<String> command = commands.getFirst();
        assertEquals(List.of("timeout", "150", "sh", "-c"), command.subList(0, 4));
        assertEquals(List.of("restore", "/volumes/snapshots/snap-1.raw.zst", "/volumes/vol-2.raw", "3", "replace"),
                command.subList(5, command.size()));
        assertTrue(command.get(4).contains("zstd -q -d --sparse -c <&3"), command.get(4));
    }

    @Test
    void copySnapshotDataLinksTheSourcesFileUnderATimeout() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        assertTrue(manager.copySnapshotData("snap-1", "snap-2", 4));

        List<String> command = commands.getFirst();
        assertEquals(List.of("timeout", "180", "sh", "-c"), command.subList(0, 4));
        assertEquals(List.of("copy", "/volumes/snapshots/snap-1.raw.zst", "/volumes/snapshots/snap-2.raw.zst"),
                command.subList(5, command.size()));
        assertTrue(command.get(4).contains("ln -f \"$src\" \"$dst\""));
    }

    @ParameterizedTest
    @CsvSource({"0, true", "1, false"})
    void linkSnapshotDataHardLinksTheSourcesFile(int exitCode, boolean linked) {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, exitCode, "",
                "");

        assertEquals(linked, manager.linkSnapshotData("snap-1", "snap-2"));

        assertEquals(List.of(List.of("ln", "-f", "/volumes/snapshots/snap-1.raw.zst",
                "/volumes/snapshots/snap-2.raw.zst")), commands);
    }

    @Test
    void deleteSnapshotDataDeletesTheFileAndAnyCopyCutShortOrPinned() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        assertTrue(manager.deleteSnapshotData("snap-1"));

        assertEquals(List.of(List.of("rm", "-f", "/volumes/snapshots/snap-1.raw.zst",
                "/volumes/snapshots/snap-1.raw.zst.part", "/volumes/snapshots/snap-1.raw.zst.src",
                "/volumes/snapshots/snap-1.raw.zst.src.zst")), commands);
    }

    @ParameterizedTest
    @CsvSource({"snapshot", "restore", "copy"})
    void aFailedCopyIsReportedWithoutThrowing(String copy) {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 1, "", "No space left on device");

        assertFalse(switch (copy) {
            case "snapshot" -> manager.snapshotVolume("vol-1", null, "snap-1", 1);
            case "restore" -> manager.restoreVolume("snap-1", "vol-1", 1, false);
            default -> manager.copySnapshotData("snap-1", "snap-2", 1);
        });
    }

    @Test
    void copiesAndDeletionsOfSnapshotDataDoNothingWithoutBlockDevices() {
        when(config.services().ec2().volumeBlockDevices()).thenReturn(false);

        assertFalse(manager.snapshotVolume("vol-1", null, "snap-1", 1));
        assertFalse(manager.restoreVolume("snap-1", "vol-1", 1, false));
        assertFalse(manager.copySnapshotData("snap-1", "snap-2", 1));
        assertFalse(manager.linkSnapshotData("snap-1", "snap-2"));
        assertFalse(manager.deleteSnapshotData("snap-1"));
        verifyNoInteractions(lifecycleManager);
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void deleteVolumeAlsoDeletesACopyCutShortOrPinned() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        manager.deleteVolume("vol-1");

        assertTrue(commands.getFirst().get(2).endsWith("rm -f \"$raw\" \"$raw.part\" \"$raw.src\""));
    }

    @Test
    void aSnapshotHoldsTheVolumesDataCompressedAndARestoreGivesItBackSparseAndGrown(@TempDir Path directory)
            throws Exception {
        assumeZstd();
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.snapshotVolume("vol-1", null, "snap-1", 1);
        manager.restoreVolume("snap-1", "vol-2", 1, false);
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        Path volume = volumes.resolve("vol-1.raw");
        long volumeBytes = 64L << 20;
        try (RandomAccessFile file = new RandomAccessFile(volume.toFile(), "rw")) {
            file.setLength(volumeBytes);
            file.seek(5L << 20);
            file.write("floci-snapshot-data".getBytes(StandardCharsets.UTF_8));
            file.seek(volumeBytes - 3);
            file.write("end".getBytes(StandardCharsets.UTF_8));
        }

        runCopyScript(commands.get(0), directory);
        Path snapshot = volumes.resolve("snapshots/snap-1.raw.zst");
        assertArrayEquals(Files.readAllBytes(volume), decompressed(snapshot));
        assertFalse(Files.exists(volumes.resolve("snapshots/snap-1.raw.zst.part")));
        // 64 MiB of zeros but for two short runs: a few KiB once compressed.
        assertTrue(Files.size(snapshot) < 64L << 10, "snapshot of " + Files.size(snapshot) + " bytes");

        Files.delete(volume);
        runCopyScript(commands.get(1), directory);
        Path restored = volumes.resolve("vol-2.raw");
        assertEquals(1L << 30, Files.size(restored));
        try (RandomAccessFile file = new RandomAccessFile(restored.toFile(), "r")) {
            byte[] data = new byte[19];
            file.seek(5L << 20);
            file.readFully(data);
            assertEquals("floci-snapshot-data", new String(data, StandardCharsets.UTF_8));
            byte[] end = new byte[3];
            file.seek(volumeBytes - 3);
            file.readFully(end);
            assertEquals("end", new String(end, StandardCharsets.UTF_8));
        }
        // Sparse: only the blocks around the two runs are written, the rest of the GiB stays holes.
        assertTrue(allocatedBytes(restored) <= 1L << 20, "allocated " + allocatedBytes(restored));
    }

    @Test
    void aSnapshotOfAVolumeWithNoBackingFileYetRestoresAsZerosOfItsSize(@TempDir Path directory) throws Exception {
        assumeZstd();
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.snapshotVolume("vol-1", null, "snap-1", 2);
        manager.restoreVolume("snap-1", "vol-2", 2, false);
        Files.createDirectories(directory.resolve("volumes"));

        runCopyScript(commands.get(0), directory);
        Path snapshot = directory.resolve("volumes/snapshots/snap-1.raw.zst");
        assertTrue(Files.size(snapshot) < 1L << 10, "snapshot of " + Files.size(snapshot) + " bytes");
        runCopyScript(commands.get(1), directory);

        Path restored = directory.resolve("volumes/vol-2.raw");
        assertEquals(2L << 30, Files.size(restored));
        assertTrue(allocatedBytes(restored) < 1L << 20);
    }

    @Test
    void aCopyOfASnapshotIsTheSameFile(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.copySnapshotData("snap-1", "snap-2", 1);
        Path snapshots = Files.createDirectories(directory.resolve("volumes/snapshots"));
        Files.writeString(snapshots.resolve("snap-1.raw.zst"), "snapshot data");

        runCopyScript(commands.getFirst(), directory);

        assertTrue(Files.isSameFile(snapshots.resolve("snap-1.raw.zst"), snapshots.resolve("snap-2.raw.zst")));
    }

    @Test
    void pinsLinkWhatACopyIsToReadBesideItsTarget() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        manager.pinForSnapshot("vol-1", null, "snap-1");
        manager.pinForSnapshot("vol-1", "snap-0", "snap-2");
        manager.pinForRestore("snap-1", "vol-2");

        // Pairs of a pin and its source; a pin named .src.zst holds a snapshot's file, one named .src a volume's data.
        assertEquals(List.of("pin", "/volumes/snapshots/snap-1.raw.zst.src", "/volumes/vol-1.raw"),
                commands.get(0).subList(3, commands.get(0).size()));
        assertEquals(List.of("pin",
                "/volumes/snapshots/snap-2.raw.zst.src.zst", "/volumes/vol-1.raw.src",
                "/volumes/snapshots/snap-2.raw.zst.src.zst", "/volumes/snapshots/snap-0.raw.zst",
                "/volumes/snapshots/snap-2.raw.zst.src", "/volumes/vol-1.raw"),
                commands.get(1).subList(3, commands.get(1).size()));
        assertEquals(List.of("pin", "/volumes/vol-2.raw.src", "/volumes/snapshots/snap-1.raw.zst"),
                commands.get(2).subList(3, commands.get(2).size()));
    }

    @Test
    void aVolumeDeletedAfterItsSnapshotWasPinnedStillGivesTheSnapshotItsData(@TempDir Path directory)
            throws Exception {
        assumeZstd();
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.pinForSnapshot("vol-1", null, "snap-1");
        manager.snapshotVolume("vol-1", null, "snap-1", 1);
        manager.pinForRestore("snap-1", "vol-2");
        manager.restoreVolume("snap-1", "vol-2", 1, true);
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        Path volume = volumes.resolve("vol-1.raw");
        try (RandomAccessFile file = new RandomAccessFile(volume.toFile(), "rw")) {
            file.setLength(8L << 20);
            file.seek(1L << 20);
            file.write("pinned-data".getBytes(StandardCharsets.UTF_8));
        }

        runPinScript(commands.get(0), directory);
        Files.delete(volume);
        runCopyScript(commands.get(1), directory);
        Path snapshot = volumes.resolve("snapshots/snap-1.raw.zst");
        assertFalse(Files.exists(volumes.resolve("snapshots/snap-1.raw.zst.src")));
        runPinScript(commands.get(2), directory);
        Files.delete(snapshot);
        runCopyScript(commands.get(3), directory);

        assertFalse(Files.exists(volumes.resolve("vol-2.raw.src")));
        try (RandomAccessFile file = new RandomAccessFile(volumes.resolve("vol-2.raw").toFile(), "r")) {
            byte[] data = new byte[11];
            file.seek(1L << 20);
            file.readFully(data);
            assertEquals("pinned-data", new String(data, StandardCharsets.UTF_8));
        }
    }

    @Test
    void nothingIsPinnedForAVolumeWithNoBackingFileYet(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.pinForSnapshot("vol-1", null, "snap-1");
        Files.createDirectories(directory.resolve("volumes"));

        runPinScript(commands.getFirst(), directory);

        assertFalse(Files.exists(directory.resolve("volumes/snapshots/snap-1.raw.zst.src")));
    }

    /** The restore pins say whether they hold the data, so a caller without one can hold the snapshot's file itself. */
    @ParameterizedTest
    @CsvSource({"0, true", "1, false"})
    void restorePinsSayWhetherTheyPinned(int exitCode, boolean pinned) {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, exitCode, "", "");

        assertEquals(pinned, manager.pinForRestore("snap-1", "vol-1"));
        assertEquals(pinned, manager.pinForRestores(Map.of("vol-2", "snap-1")));
        assertTrue(manager.pinForRestores(Map.of()));
    }

    @Test
    void aLaunchPinsTheSnapshotDataOfAllItsVolumesInOneExec(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        Map<String, String> pins = new LinkedHashMap<>();
        pins.put("vol-1", "snap-1");
        pins.put("vol-2", "snap-gone");
        pins.put("vol-3", "snap-1");
        manager.pinForRestores(pins);
        Path snapshots = Files.createDirectories(directory.resolve("volumes/snapshots"));
        Files.writeString(snapshots.resolve("snap-1.raw.zst"), "snapshot-data");

        assertEquals(1, commands.size());
        runPinScript(commands.getFirst(), directory);

        Path volumes = directory.resolve("volumes");
        assertEquals("snapshot-data", Files.readString(volumes.resolve("vol-1.raw.src")));
        assertFalse(Files.exists(volumes.resolve("vol-2.raw.src")));
        assertEquals("snapshot-data", Files.readString(volumes.resolve("vol-3.raw.src")));
    }

    @Test
    void aSnapshotOfALaunchVolumeYetToGetItsDataTakesTheVolumesOwnPinOfIt(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.pinForSnapshot("vol-1", "snap-0", "snap-1");
        manager.snapshotVolume("vol-1", "snap-0", "snap-1", 1);
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        // The launch pinned snap-0 for the volume, and snap-0 itself was deleted since.
        Files.writeString(volumes.resolve("vol-1.raw.src"), "launch-snapshot-data");

        runPinScript(commands.get(0), directory);
        runCopyScript(commands.get(1), directory);

        // Copied as it is: the pin is a snapshot's file, already compressed, so it is not compressed again.
        assertEquals("launch-snapshot-data", Files.readString(volumes.resolve("snapshots/snap-1.raw.zst")));
        assertFalse(Files.exists(volumes.resolve("snapshots/snap-1.raw.zst.src.zst")));
        assertTrue(Files.exists(volumes.resolve("vol-1.raw.src")), "the volume keeps its own pin");
    }

    @Test
    void aSnapshotOfALaunchVolumeWhoseCopyJustEndedPinsTheVolumesOwnFile(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.pinForSnapshot("vol-1", "snap-0", "snap-1");
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        // The launch's copy put the data in and took its pin; snap-0 was deleted before.
        Files.writeString(volumes.resolve("vol-1.raw"), "restored-data");

        runPinScript(commands.getFirst(), directory);
        Files.delete(volumes.resolve("vol-1.raw"));

        assertEquals("restored-data", Files.readString(volumes.resolve("snapshots/snap-1.raw.zst.src")));
        assertFalse(Files.exists(volumes.resolve("snapshots/snap-1.raw.zst.src.zst")));
    }

    @Test
    void aSnapshotOfALaunchVolumeWhoseSourceSnapshotIsGoneReadsTheVolumesOwnFile(@TempDir Path directory)
            throws Exception {
        assumeZstd();
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.snapshotVolume("vol-1", "snap-0", "snap-1", 1);
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        // The launch's copy had just put the data in when the snapshot was taken, and snap-0 was deleted since.
        Files.writeString(volumes.resolve("vol-1.raw"), "restored-data");

        runCopyScript(commands.getFirst(), directory);

        assertEquals("restored-data",
                new String(decompressed(volumes.resolve("snapshots/snap-1.raw.zst")), StandardCharsets.UTF_8));
    }

    @Test
    void aLaunchRestoreKeepsABackingFileThatAppearedMeanwhile(@TempDir Path directory) throws Exception {
        assumeZstd();
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.restoreVolume("snap-1", "vol-1", 1, true);
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        Files.createDirectories(volumes.resolve("snapshots"));
        compress("snapshot-data".getBytes(StandardCharsets.UTF_8), volumes.resolve("snapshots/snap-1.raw.zst"));
        Files.writeString(volumes.resolve("vol-1.raw"), "attached-elsewhere");

        assertEquals(3, helperScriptExitCode(commands.getFirst(), "", directory));

        assertEquals(18, Files.size(volumes.resolve("vol-1.raw")));
        assertEquals("attached-elsewhere", Files.readString(volumes.resolve("vol-1.raw")));
        assertFalse(Files.exists(volumes.resolve("vol-1.raw.part")));
    }

    private static void runPinScript(List<String> command, Path directory) throws Exception {
        assertEquals(0, helperScriptExitCode(command, "", directory), HelperShellFixture.output(directory));
    }

    /** Runs a copy command, without its BusyBox {@code timeout}, on the files under {@code directory}/volumes. */
    private static void runCopyScript(List<String> command, Path directory) throws Exception {
        assertEquals(0, helperScriptExitCode(command, "", directory), HelperShellFixture.output(directory));
    }

    /**
     * Runs the {@code sh -c} script of helper {@code command} on the files under {@code directory}/volumes, with
     * {@code fakeCommands} defined first; words before {@code sh}, such as a BusyBox {@code timeout}, are left out.
     */
    private static int helperScriptExitCode(List<String> command, String fakeCommands, Path directory)
            throws Exception {
        String volumes = directory.resolve("volumes") + "/";
        int sh = command.indexOf("sh");
        List<String> args = new ArrayList<>(List.of("sh", "-c",
                fakeCommands + command.get(sh + 2).replace("/volumes/", volumes)));
        command.subList(sh + 3, command.size()).forEach(arg -> args.add(arg.replace("/volumes/", volumes)));
        return HelperShellFixture.run(args.toArray(String[]::new), directory, Map.of());
    }

    /** Skips a test that runs the helper's zstd on this host, which lacks it. */
    private static void assumeZstd() {
        assumeTrue(HelperShellFixture.onPath("zstd").isPresent(), "zstd is not installed on this host");
    }

    private static byte[] decompressed(Path file) throws Exception {
        Process zstd = new ProcessBuilder("zstd", "-q", "-d", "-c", file.toString()).start();
        byte[] data = zstd.getInputStream().readAllBytes();
        assertEquals(0, zstd.waitFor(), new String(zstd.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
        return data;
    }

    private static void compress(byte[] data, Path file) throws Exception {
        Process zstd = new ProcessBuilder("zstd", "-q", "-o", file.toString()).start();
        try (OutputStream in = zstd.getOutputStream()) {
            in.write(data);
        }
        assertEquals(0, zstd.waitFor(), new String(zstd.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    /** The bytes the file system has allocated to {@code file}, which a sparse file's holes do not take. */
    private static long allocatedBytes(Path file) throws Exception {
        Process stat = new ProcessBuilder("stat", "-c", "%b %B", file.toString()).redirectErrorStream(true).start();
        String[] blocks = new String(stat.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim().split(" ");
        assertEquals(0, stat.waitFor());
        return Long.parseLong(blocks[0]) * Long.parseLong(blocks[1]);
    }
}
