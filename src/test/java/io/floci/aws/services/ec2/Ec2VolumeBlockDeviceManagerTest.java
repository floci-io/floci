package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.aws.testing.HelperShellFixture;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
            "true, 1, 0 /dev/loop3 1",
            "true, 0, 0 /dev/loop3 0",
            "true, missing, 0 /dev/loop3 0",
            "false, 1, 1 /dev/loop3 0",
            "false, missing, 1 /dev/loop3 0",
    })
    void helperReportsWhetherItAllocatedOrReusedTheLoopAndItsAutoclearMark(boolean reused, String autoclear,
                                                                          String expected, @TempDir Path directory)
            throws Exception {
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                0, "1 /dev/loop3 0", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");
        manager.attachVolume(volume(), runningInstance(), "/dev/xvdf");
        String script = helperCommands.getFirst().get(2);
        String fakeCommands = "losetup() {\n"
                + "  case \"$1\" in\n"
                + "    -j) " + (reused ? "echo \"/dev/loop3: 0 $2\"" : ":") + ";;\n"
                + "    -f) echo /dev/loop3;;\n"
                + "    /dev/loop3) :;;\n"
                + "    *) return 1;;\n"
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
                new String[]{"sh", "-c", fakeCommands + script, "helper", rawFile.toString(), "1"}, directory, Map.of());
        String output = HelperShellFixture.output(directory).trim();
        assertEquals(0, exitCode, output);
        assertEquals(expected, output);
    }

    /**
     * A restore that reuses a loop an earlier release marked to be released at its last close warns once, naming
     * the loop, the volume and the instance, and still restores the device without detaching the loop.
     */
    @Test
    void restoreWarnsOnceWhenTheReusedLoopIsMarkedToBeReleased() {
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                0, "0 /dev/loop3 1", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");

        List<String> warnings = restoreWarnings();

        String warning = "Loop device /dev/loop3 of volume vol-1 on instance i-1 was marked to be released by an"
                + " earlier Floci's shutdown, so the volume loses its device at the instance's next unmount. Stop the"
                + " instance, or the EKS cluster it belongs to, and restart Floci so the volume gets a new loop device.";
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
        return LogCapture.captureFromThisThread(Ec2VolumeBlockDeviceManager.class,
                        () -> manager.restoreInstanceVolumeDevices(instance, List.of(attachment),
                                id -> Optional.of(volume)))
                .stream()
                .filter(record -> record.getLevel().intValue() >= Level.WARNING.intValue())
                .map(LogCapture::formatted)
                .toList();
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
        when(config.storage().hostPersistentPath()).thenReturn(hostPersistentPath.toString());
        when(config.services().ec2().volumeHelperImage()).thenReturn(HELPER_IMAGE);
        when(dockerClient.inspectContainerCmd(anyString()).exec()).thenThrow(new NotFoundException("no such container"));
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        ContainerSpec spec = new ContainerSpec(HELPER_IMAGE);
        when(containerBuilder.newContainer(HELPER_IMAGE)).thenReturn(builder);
        when(builder.build()).thenReturn(spec);
        when(lifecycleManager.createAndStart(spec))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo(CREATED_HELPER_ID, Map.of()));
        ContainerExecStubs.completeEveryExec(dockerClient, CREATED_HELPER_ID, 0, "1 /dev/loop3 0", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");
        return builder;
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

        assertDoesNotThrow(() -> manager.stopManagedContainers());

        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    @Test
    void stopManagedContainersFailsTheReleaseScriptWhenALoopDeviceWillNotDetach() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 1,
                "could not detach /dev/loop3 from /volumes/vol-1.raw", "");

        assertDoesNotThrow(() -> manager.stopManagedContainers());

        String script = commands.getFirst().get(2);
        assertTrue(script.contains("|| { echo \"could not detach $loop from $f\"; failed=1; }"));
        assertTrue(script.endsWith("exit $failed"));
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /**
     * On the process shutdown, a volume whose instance still runs (an EKS node kept running with its cluster) keeps its
     * loop device: detaching it while mounted would only mark it to be released on the instance's next unmount, after
     * which the device node a restarted Floci points at it reaches nothing. The others are released as before.
     */
    @Test
    void shutdownKeepsTheLoopDevicesOfVolumesWhoseInstanceStillRuns(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(lifecycleManager.probeContainer("node")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycleManager.probeContainer("stopped")).thenReturn(ContainerLiveness.NOT_RUNNING);

        manager.beginShutdown();
        manager.attachedAtShutdown(Map.of("vol-kept", "node", "vol-released", "stopped"));
        manager.stopManagedContainers();

        List<String> command = commands.getFirst();
        assertEquals(List.of("release", "/volumes/vol-kept.raw"), command.subList(3, command.size()));
        assertEquals(List.of("detached /dev/loop-released"), runReleaseScript(command, directory));
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /** A reset or nuke, which deletes the records, releases every loop device, those of running instances too. */
    @Test
    void aResetReleasesTheLoopDevicesOfRunningInstancesToo(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(lifecycleManager.probeContainer("node")).thenReturn(ContainerLiveness.RUNNING);

        manager.attachedAtShutdown(Map.of("vol-kept", "node"));
        manager.stopManagedContainers();

        List<String> command = commands.getFirst();
        assertEquals(List.of("release"), command.subList(3, command.size()));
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
        manager.stopManagedContainers();

        List<String> command = commands.getFirst();
        assertEquals(List.of("release", "/volumes/vol-kept.raw"), command.subList(3, command.size()));
    }

    /** Docker is asked once per container, however many of the volumes its instance holds. */
    @Test
    void shutdownProbesEachContainerOnce() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(lifecycleManager.probeContainer("node")).thenReturn(ContainerLiveness.RUNNING);

        manager.beginShutdown();
        manager.attachedAtShutdown(Map.of("vol-a", "node", "vol-b", "node"));
        manager.stopManagedContainers();

        verify(lifecycleManager, times(1)).probeContainer("node");
        List<String> command = commands.getFirst();
        assertEquals(List.of("release", "/volumes/vol-a.raw", "/volumes/vol-b.raw"), command.subList(3, command.size()));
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
        List<String> args = new ArrayList<>(List.of("sh", "-c",
                fakeCommands + command.get(2).replace("/volumes/", volumes + "/")));
        command.subList(3, command.size()).forEach(arg -> args.add(arg.replace("/volumes/", volumes + "/")));
        int exitCode = HelperShellFixture.run(args.toArray(String[]::new), directory, Map.of());
        String output = HelperShellFixture.output(directory).trim();
        assertEquals(0, exitCode, output);
        return output.isEmpty() ? List.of() : List.of(output.split("\n"));
    }

    @Test
    void clearDeletesTheBackingFilesAndRemovesTheHelper() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        manager.clear();

        assertEquals(1, commands.size());
        assertTrue(commands.getFirst().get(2).contains("rm -f \"$f\""));
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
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
}
