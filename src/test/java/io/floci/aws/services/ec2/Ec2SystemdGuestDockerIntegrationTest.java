package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.core.command.BuildImageResultCallback;
import com.github.dockerjava.core.command.ExecStartResultCallback;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ImageCacheService;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/**
 * A systemd guest sees the Docker host's module tree, read-only, and runs in a private cgroup
 * namespace. The launch goes through the real {@link Ec2ContainerManager} container spec and a
 * real Docker daemon. The image is Alpine rather
 * than a systemd cloud image, which is too heavy to pull in CI: the systemd runtime only decides
 * the container's command and mounts, and Alpine's busybox {@code /sbin/init} stays up as PID 1.
 */
@QuarkusTest
class Ec2SystemdGuestDockerIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final Logger LOG = Logger.getLogger(Ec2SystemdGuestDockerIntegrationTest.class);

    @Inject
    DockerClient docker;

    @Inject
    ContainerBuilder containerBuilder;

    @Inject
    ContainerLifecycleManager lifecycleManager;

    @Inject
    DockerHostResolver dockerHostResolver;

    @Inject
    ImageCacheService imageCacheService;

    @Inject
    PortAllocator portAllocator;

    @Inject
    EmulatorConfig config;

    @Inject
    RegionResolver regionResolver;

    @TempDir
    Path imageContext;

    @Inject
    ContainerReachableEndpoint reachableEndpoint;

    /** This test's config with privileged instances allowed, which a systemd guest needs to launch at all. */
    private EmulatorConfig privilegedInstancesAllowed() {
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class,
                delegatesTo(config.services().ec2()));
        doReturn(true).when(ec2).allowPrivilegedInstances();
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class,
                delegatesTo(config.services()));
        doReturn(ec2).when(services).ec2();
        EmulatorConfig allowed = mock(EmulatorConfig.class, delegatesTo(config));
        doReturn(services).when(allowed).services();
        return allowed;
    }

    @BeforeEach
    void requireDocker() {
        assumeTrue(DockerAvailability.answers(docker), "Docker must be available for EC2 systemd guest tests");
    }

    @Test
    void systemdLaunchMasksConsoleDevicesWithoutBreakingPseudoTerminals() throws Exception {
        String imageId = buildConsoleGuardImage();
        Ec2ContainerManager manager = new Ec2ContainerManager(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), dockerHostResolver, docker,
                portAllocator, privilegedInstancesAllowed(), mock(Ec2MetadataServer.class),
                mock(Ec2PortForwardManager.class), regionResolver, mock(ContainerNetworkReachability.class),
                mock(VpcNetworkManager.class), reachableEndpoint);
        Instance instance = new Instance();
        instance.setInstanceId("i-console" + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
        instance.setRegion(REGION);
        try {
            manager.launch(instance,
                    new ResolvedAmiImage(imageId, ResolvedAmiImage.SYSTEMD_RUNTIME, false, null), null, REGION);
            await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
                assertNotNull(instance.getDockerContainerId(), "EC2 must create the guarded guest");
                String containerId = instance.getDockerContainerId();
                assertTrue(consoleGuardPassed(containerId));
            });

            String execId = docker.execCreateCmd(instance.getDockerContainerId()).withTty(true)
                    .withAttachStdout(true).withAttachStderr(true)
                    .withCmd("sh", "-c", "test -t 0 && test -t 1 && tty").exec().getId();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try (ExecStartResultCallback callback = new ExecStartResultCallback(output, output)) {
                assertTrue(docker.execStartCmd(execId).withTty(true).exec(callback)
                        .awaitCompletion(10, TimeUnit.SECONDS), "PTY probe timed out");
            }
            assertEquals(0L, docker.inspectExecCmd(execId).exec().getExitCodeLong());
            assertTrue(output.toString(StandardCharsets.UTF_8).contains("/dev/pts/"),
                    "guest must retain working pseudo-terminals: " + output.toString(StandardCharsets.UTF_8));
        } finally {
            CountDownLatch tornDown = new CountDownLatch(1);
            manager.terminate(instance, tornDown::countDown);
            try {
                assertTrue(tornDown.await(60, TimeUnit.SECONDS), "guarded guest cleanup timed out");
            } finally {
                manager.stop();
                docker.removeImageCmd(imageId).exec();
            }
        }
    }

    @Test
    void consoleGuardRejectsAnUnprotectedLaunch() throws Exception {
        String imageId = buildConsoleGuardImage();
        String containerId = null;
        try {
            containerId = docker.createContainerCmd(imageId).withCmd("/sbin/init").exec().getId();
            docker.startContainerCmd(containerId).exec();
            String rejectedId = containerId;
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                InspectContainerResponse.ContainerState state = docker.inspectContainerCmd(rejectedId).exec().getState();
                assertFalse(state.getRunning(), "unprotected fixture must exit rather than boot an init");
                assertEquals(78L, state.getExitCodeLong());
            });
        } finally {
            if (containerId != null) {
                docker.removeContainerCmd(containerId).withForce(true).exec();
            }
            docker.removeImageCmd(imageId).exec();
        }
    }

    @Test
    void consoleGuardProbeWaitsForStartAndRejectsExitedContainers() throws Exception {
        imageCacheService.ensureImageExists(TestImages.PYTHON_ALPINE);
        String containerId = docker.createContainerCmd(TestImages.PYTHON_ALPINE)
                .withCmd("sh", "-c", "touch /run/floci-console-guard-passed; exec tail -f /dev/null")
                .exec().getId();
        try {
            assertEquals("created", docker.inspectContainerCmd(containerId).exec().getState().getStatus());
            assertFalse(consoleGuardPassed(containerId), "a created container has not started its guard");
            docker.startContainerCmd(containerId).exec();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertTrue(consoleGuardPassed(containerId)));
            docker.killContainerCmd(containerId).exec();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertEquals("exited", docker.inspectContainerCmd(containerId).exec().getState().getStatus()));
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> consoleGuardPassed(containerId));
            assertTrue(failure.getMessage().contains("exited"), failure.getMessage());
        } finally {
            docker.removeContainerCmd(containerId).withForce(true).exec();
        }
    }

    private boolean consoleGuardPassed(String containerId) throws Exception {
        InspectContainerResponse.ContainerState state = docker.inspectContainerCmd(containerId).exec().getState();
        if (!Boolean.TRUE.equals(state.getRunning())) {
            if ("created".equals(state.getStatus())) {
                return false;
            }
            throw new IllegalStateException("console guard container " + state.getStatus()
                    + " with code " + state.getExitCodeLong() + ": " + containerLogs(containerId));
        }
        ContainerExec.Result guard;
        try {
            guard = ContainerExec.runMerged(docker, containerId,
                    new String[]{"test", "-f", "/run/floci-console-guard-passed"}, 10);
        } catch (ConflictException e) {
            InspectContainerResponse.ContainerState afterExec = docker.inspectContainerCmd(containerId).exec().getState();
            throw new IllegalStateException("console guard container exited with code " + afterExec.getExitCodeLong()
                    + ": " + containerLogs(containerId), e);
        }
        assertEquals(0, guard.exitCode(), "console guard did not admit the launch: " + guard.summary());
        return true;
    }

    private String buildConsoleGuardImage() throws Exception {
        // The guard checks the production launch settings but never runs systemd or a getty.
        String dockerfile = """
                FROM %s
                RUN rm /sbin/init
                COPY systemd-console-guard.sh /sbin/init
                RUN chmod 0755 /sbin/init
                """.formatted(TestImages.PYTHON_ALPINE);
        Files.writeString(imageContext.resolve("Dockerfile"), dockerfile);
        try (InputStream guard = getClass().getResourceAsStream("/ec2/systemd-console-guard.sh")) {
            assertNotNull(guard);
            Files.copy(guard, imageContext.resolve("systemd-console-guard.sh"));
        }
        try (BuildImageResultCallback callback = new BuildImageResultCallback()) {
            String imageId = docker.buildImageCmd(imageContext.toFile())
                    .withTags(Set.of("floci-console-guard-test:" + UUID.randomUUID()))
                    .withRemove(true).exec(callback).awaitImageId(180, TimeUnit.SECONDS);
            assertNotNull(imageId, "Docker must build the console guard fixture");
            return imageId;
        }
    }

    private String containerLogs(String containerId) throws Exception {
        StringBuilder output = new StringBuilder();
        try (ResultCallback.Adapter<Frame> callback = new ResultCallback.Adapter<>() {
            @Override
            public void onNext(Frame frame) {
                output.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
            }
        }) {
            assertTrue(docker.logContainerCmd(containerId).withStdOut(true).withStdErr(true)
                    .exec(callback).awaitCompletion(10, TimeUnit.SECONDS), "guard log retrieval timed out");
        }
        return output.toString();
    }

    @Test
    void systemdGuestSeesHostModulesReadOnlyInPrivateCgroupNamespace() throws Exception {
        Ec2ContainerManager manager = new Ec2ContainerManager(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), dockerHostResolver, docker,
                portAllocator, privilegedInstancesAllowed(), mock(Ec2MetadataServer.class),
                mock(Ec2PortForwardManager.class), regionResolver, mock(ContainerNetworkReachability.class),
                mock(VpcNetworkManager.class), reachableEndpoint);
        Instance instance = new Instance();
        instance.setInstanceId("i-systemd" + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
        instance.setRegion(REGION);
        String modulesDir = "/lib/modules/" + docker.infoCmd().exec().getKernelVersion();
        // Only the modprobe check depends on the host's account: a Docker VM with no module tree has nothing
        // to modprobe, but a guest that cannot see a tree the host has is the bug under test.
        String modulePath = hostModulePath();
        try {
            manager.launch(instance,
                    new ResolvedAmiImage(TestImages.PYTHON_ALPINE, ResolvedAmiImage.SYSTEMD_RUNTIME, false, null),
                    null, REGION);
            await().atMost(Duration.ofSeconds(60)).until(() -> instance.getDockerContainerId() != null
                    && lifecycleManager.isContainerRunning(instance.getDockerContainerId()));
            String containerId = instance.getDockerContainerId();

            InspectContainerResponse.Mount modules = docker.inspectContainerCmd(containerId).exec().getMounts()
                    .stream().filter(m -> m.getDestination() != null
                            && modulesDir.equals(m.getDestination().getPath()))
                    .findFirst().orElse(null);
            assertNotNull(modules, "systemd guest has no " + modulesDir + " mount");
            assertFalse(modules.getRW(), modulesDir + " must be mounted read-only");

            ContainerExec.Result inside = ContainerExec.runMerged(docker, containerId,
                    new String[]{"sh", "-c", "grep ' " + modulesDir + " ' /proc/mounts"}, 30);
            assertEquals(0, inside.exitCode(), "guest cannot see " + modulesDir + ": " + inside.summary());
            assertTrue(inside.stdout().matches("(?s).* " + Pattern.quote(modulesDir) + " \\S+ ro[, ].*"),
                    "guest's " + modulesDir + " is not read-only: " + inside.stdout());

            // The rest of the guest's /lib/modules must stay writable (package managers own it).
            ContainerExec.Result writable = ContainerExec.runMerged(docker, containerId,
                    new String[]{"sh", "-c", "touch /lib/modules/.floci-w && rm /lib/modules/.floci-w"}, 30);
            assertEquals(0, writable.exitCode(),
                    "guest's /lib/modules outside " + modulesDir + " is not writable: " + writable.summary());

            if (modulePath != null) {
                // The bound tree is usable, not just present: modprobe resolves a module from the host's
                // modules.dep, and the module file it lists must open (-D never touches the file).
                String module = modulePath.replaceAll(".*/", "").replaceAll("\\..*", "");
                ContainerExec.Result probe = ContainerExec.runMerged(docker, containerId,
                        new String[]{"sh", "-c", "modprobe -D " + module + " && test -r " + modulesDir + "/" + modulePath},
                        30);
                assertEquals(0, probe.exitCode(),
                        "guest cannot resolve and read " + modulePath + ": " + probe.summary());
            }

            // A privileged guest gets its own cgroup namespace: it sits at the namespace root, and
            // Docker mounts that cgroupfs read-write so the guest's systemd can create slices.
            // Assumes cgroup v2: on v1/hybrid hosts there is no "0::" line.
            ContainerExec.Result cgroup =ContainerExec.runMerged(docker, containerId,
                    new String[]{"cat", "/proc/self/cgroup"}, 30);
            assertEquals(0, cgroup.exitCode(), "cannot read the guest's cgroup: " + cgroup.summary());
            assertTrue(cgroup.stdout().lines().anyMatch("0::/"::equals),
                    "guest is not at the root of a private cgroup namespace: " + cgroup.stdout());
            // Checks only that the cgroupfs is writable; the host namespace is writable too, so the
            // "0::/" line above is what distinguishes a private namespace.
            ContainerExec.Result cgroupfs =ContainerExec.runMerged(docker, containerId,
                    new String[]{"sh", "-c", "mkdir /sys/fs/cgroup/.floci-w && rmdir /sys/fs/cgroup/.floci-w"}, 30);
            assertEquals(0, cgroupfs.exitCode(), "guest's cgroupfs is not writable: " + cgroupfs.summary());

            // Its /run is a shared mount, as systemd makes it on an instance, so a pod's mount propagation from
            // under it (istio-cni's /var/run/netns) works on a node whose kubelet runs in the guest.
            ContainerExec.Result run = ContainerExec.runMerged(docker, containerId,
                    new String[]{"sh", "-c", "grep ' /run ' /proc/self/mountinfo"}, 30);
            assertEquals(0, run.exitCode(), "guest has no /run mount: " + run.summary());
            assertTrue(run.stdout().contains(" shared:"), "guest's /run is not shared: " + run.stdout());
        } finally {
            // terminate() removes the container and releases the SSH port in the shared allocator.
            CountDownLatch torndown = new CountDownLatch(1);
            manager.terminate(instance, torndown::countDown);
            try {
                torndown.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * The first module path in the Docker host's modules.dep for its running kernel, or null when the host has
     * no index or an empty one. Any other failure to read it fails the test rather than skipping the check.
     */
    private String hostModulePath() {
        imageCacheService.ensureImageExists(TestImages.PYTHON_ALPINE);
        String id = docker.createContainerCmd(TestImages.PYTHON_ALPINE)
                .withCmd("sleep", "60")
                .withHostConfig(HostConfig.newHostConfig().withBinds(Bind.parse("/lib/modules:/m:ro")))
                .exec().getId();
        try {
            docker.startContainerCmd(id).exec();
            // Exit 3 is the explicit "no modules.dep" outcome; any other nonzero exit is a read error.
            ContainerExec.Result dep = ContainerExec.run(docker, id, new String[]{"sh", "-c",
                    "f=/m/$(uname -r)/modules.dep; [ -f \"$f\" ] || exit 3; sed -n '1s/:.*//p' \"$f\""}, 30);
            assertFalse(dep.timedOut(), "host modules probe timed out: " + dep.summary());
            if (dep.exitCode() == 3) {
                return null;
            }
            assertEquals(0, dep.exitCode(), "host modules probe failed: " + dep.summary());
            String path = dep.stdout().trim();
            return path.isEmpty() ? null : path;
        } finally {
            docker.removeContainerCmd(id).withForce(true).exec();
        }
    }

    @Test
    void aGuestThatPowersOffIsReported() {
        Ec2ContainerManager manager = guestShutdownManager();
        List<Instance> shutDown = new CopyOnWriteArrayList<>();
        manager.setGuestShutdownHandler(shutDown::add);
        Instance instance = launchSystemdGuest(manager, "i-halt");
        try {
            powerOff(instance.getDockerContainerId());

            await().atMost(Duration.ofSeconds(30)).until(() -> !shutDown.isEmpty());
            assertEquals(List.of(instance), shutDown);
        } finally {
            terminate(manager, instance);
        }
    }

    @Test
    void aRebootIsNotReportedButAPowerOffAfterItIs() {
        Ec2ContainerManager manager = guestShutdownManager();
        List<Instance> shutDown = new CopyOnWriteArrayList<>();
        manager.setGuestShutdownHandler(shutDown::add);
        Instance instance = launchSystemdGuest(manager, "i-reboot");
        try {
            String containerId = instance.getDockerContainerId();
            String bootedAt = docker.inspectContainerCmd(containerId).exec().getState().getStartedAt();

            manager.reboot(instance);
            await().atMost(Duration.ofSeconds(60)).until(() -> {
                InspectContainerResponse.ContainerState state = docker.inspectContainerCmd(containerId).exec().getState();
                return Boolean.TRUE.equals(state.getRunning()) && !bootedAt.equals(state.getStartedAt());
            });
            assertEquals(List.of(), shutDown, "a reboot is not the guest shutting down");
            powerOff(containerId);

            await().atMost(Duration.ofSeconds(30)).until(() -> !shutDown.isEmpty());
            assertEquals(List.of(instance), shutDown);
        } finally {
            terminate(manager, instance);
        }
    }

    private Ec2ContainerManager guestShutdownManager() {
        return new Ec2ContainerManager(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), dockerHostResolver, docker,
                portAllocator, privilegedInstancesAllowed(), mock(Ec2MetadataServer.class),
                mock(Ec2PortForwardManager.class), regionResolver, mock(ContainerNetworkReachability.class),
                mock(VpcNetworkManager.class), reachableEndpoint);
    }

    private static Instance launchSystemdGuest(Ec2ContainerManager manager, String idPrefix) {
        Instance instance = new Instance();
        instance.setInstanceId(idPrefix + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
        instance.setRegion(REGION);
        manager.launch(instance,
                new ResolvedAmiImage(TestImages.PYTHON_ALPINE, ResolvedAmiImage.SYSTEMD_RUNTIME, false, null),
                null, REGION);
        await().atMost(Duration.ofSeconds(60)).until(() -> "running".equals(instance.getState().getName()));
        return instance;
    }

    /** Busybox's poweroff asks its init, PID 1 of the guest, to end, which exits the container. */
    private void powerOff(String containerId) {
        String poweroff = docker.execCreateCmd(containerId).withCmd("poweroff").exec().getId();
        docker.execStartCmd(poweroff).withDetach(true).exec(new ResultCallback.Adapter<>());
    }

    private static void terminate(Ec2ContainerManager manager, Instance instance) {
        CountDownLatch tornDown = new CountDownLatch(1);
        manager.terminate(instance, tornDown::countDown);
        try {
            tornDown.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
