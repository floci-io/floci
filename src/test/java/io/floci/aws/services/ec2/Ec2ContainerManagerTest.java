package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InfoCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.PingCmd;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.RestartContainerCmd;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.command.WaitContainerCmd;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.DeviceRequest;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.NetworkSettings;
import com.github.dockerjava.api.model.StreamType;
import com.github.dockerjava.api.model.WaitResponse;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.ImagePullPolicy;
import io.floci.aws.core.common.docker.LaunchImage;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.UserDataPipeline;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.services.ec2instanceconnect.InstanceConnectKeys;
import io.floci.aws.testing.GpuFixtures;
import io.floci.aws.testing.HelperShellFixture;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ThreadStates;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class Ec2ContainerManagerTest {

    @Test
    void failedInspectPreservesUnknownContainerLiveness() {
        LaunchHarness harness = launchHarness();
        when(harness.lifecycleManager.probeContainer(TEST_CONTAINER_ID))
                .thenReturn(ContainerLiveness.UNKNOWN, ContainerLiveness.RUNNING, ContainerLiveness.NOT_RUNNING);
        try {
            assertEquals(ContainerLiveness.UNKNOWN, harness.manager.probeContainer(TEST_CONTAINER_ID));
            assertEquals(ContainerLiveness.RUNNING, harness.manager.probeContainer(TEST_CONTAINER_ID));
            assertEquals(ContainerLiveness.NOT_RUNNING, harness.manager.probeContainer(TEST_CONTAINER_ID));
            assertEquals(ContainerLiveness.NOT_RUNNING, harness.manager.probeContainer(null));
            assertEquals(ContainerLiveness.NOT_RUNNING, harness.manager.probeContainer(" "));
        } finally {
            harness.manager.stop();
        }
    }

    @Test
    void terminationRetainsFirewallIdentityAfterInterfacesAreReleased() throws Exception {
        DockerClient docker = mock(DockerClient.class);
        SecurityGroupFirewallManager firewall = mock(SecurityGroupFirewallManager.class);
        when(firewall.enabled()).thenReturn(true);
        Ec2ContainerManager manager = new Ec2ContainerManager(
                mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class),
                mock(DockerHostResolver.class), docker, mock(PortAllocator.class), mock(EmulatorConfig.class),
                mock(Ec2MetadataServer.class), mock(Ec2PortForwardManager.class), mock(RegionResolver.class),
                mock(ContainerNetworkReachability.class), mock(VpcNetworkManager.class),
                mock(ContainerReachableEndpoint.class), firewall);
        Instance instance = instance("i-firewall-teardown");
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        InstanceNetworkInterface eni = new InstanceNetworkInterface();
        eni.setNetworkInterfaceId("eni-firewall-teardown");
        instance.setNetworkInterfaces(new ArrayList<>(List.of(eni)));
        RemoveContainerCmd remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
        when(docker.removeContainerCmd(TEST_CONTAINER_ID)).thenReturn(remove);
        doAnswer(invocation -> {
            // The service releases ENIs while container teardown is still in progress.
            instance.getNetworkInterfaces().clear();
            return null;
        }).when(remove).exec();
        CountDownLatch completed = new CountDownLatch(1);
        try {
            manager.terminate(instance, completed::countDown);
            assertTrue(completed.await(5, TimeUnit.SECONDS), "Container teardown must finish");
            assertEquals("terminated", instance.getState().getName());
            verify(firewall).unregister("eni-firewall-teardown");
        } finally {
            manager.stop();
        }
    }

    private static final String TEST_USER_DATA_OUTPUT = "test-output";
    private static final String TEST_CONTAINER_ID = "container-1";
    private static final String TEST_LOG_STREAM_NAME = "yyyy/MM/dd/user-data";
    private static final String OWN_NAME_SCRIPT =
            Ec2ContainerManager.ownNameScript("/etc/hosts", "10.0.1.10", List.of("172.17.0.9"));
    private static final String TEST_SSH_PUBLIC_KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITest test@floci";

    @AfterEach
    void resetBridgeIpPolling() {
        Ec2ContainerManager.containerBridgeIpAttempts = 30;
        Ec2ContainerManager.containerBridgeIpPollMillis = 500;
    }

    @Test
    void exposeReachablePrivateAddressUpdatesInstanceAndAttachedNetworkInterfaces() {
        Instance instance = new Instance();
        instance.setPrivateIpAddress("10.82.32.10");
        instance.setPrivateDnsName("ip-10-82-32-10.ec2.internal");

        InstanceNetworkInterface networkInterface = new InstanceNetworkInterface();
        networkInterface.setPrivateIpAddress("10.82.32.10");
        networkInterface.setPrivateDnsName("ip-10-82-32-10.ec2.internal");
        instance.setNetworkInterfaces(List.of(networkInterface));

        Ec2ContainerManager.exposeReachablePrivateAddress(instance, "192.168.215.21");

        assertEquals("192.168.215.21", instance.getPrivateIpAddress());
        assertEquals("ip-192-168-215-21.ec2.internal", instance.getPrivateDnsName());
        assertEquals("192.168.215.21", networkInterface.getPrivateIpAddress());
        assertEquals("ip-192-168-215-21.ec2.internal", networkInterface.getPrivateDnsName());
    }

    @Test
    void exposeReachablePrivateAddressUsesInstanceRegion() {
        Instance instance = new Instance();
        instance.setRegion("us-west-2");
        InstanceNetworkInterface networkInterface = new InstanceNetworkInterface();
        instance.setNetworkInterfaces(List.of(networkInterface));

        Ec2ContainerManager.exposeReachablePrivateAddress(instance, "192.168.215.21");

        assertEquals("ip-192-168-215-21.us-west-2.compute.internal", instance.getPrivateDnsName());
        assertEquals(instance.getPrivateDnsName(), networkInterface.getPrivateDnsName());
    }

    @Test
    void exposeReachablePrivateAddressPreservesAllocatedIpWhenAwsFaithful() {
        // #1983: with awsFaithfulPrivateIp=true, the CFN/subnet-allocated private
        // IP set at launch is left untouched — the container bridge IP is not
        // reported (routing still uses it via containerBridgeIp, tracked elsewhere).
        Instance instance = new Instance();
        instance.setPrivateIpAddress("10.82.32.10");
        instance.setPrivateDnsName("ip-10-82-32-10.ec2.internal");

        InstanceNetworkInterface networkInterface = new InstanceNetworkInterface();
        networkInterface.setPrivateIpAddress("10.82.32.10");
        networkInterface.setPrivateDnsName("ip-10-82-32-10.ec2.internal");
        instance.setNetworkInterfaces(List.of(networkInterface));

        Ec2ContainerManager.exposeReachablePrivateAddress(instance, "192.168.215.21", true);

        assertEquals("10.82.32.10", instance.getPrivateIpAddress());
        assertEquals("ip-10-82-32-10.ec2.internal", instance.getPrivateDnsName());
        assertEquals("10.82.32.10", networkInterface.getPrivateIpAddress());
    }

    @Test
    void restoreMetadataRegistrationRegistersRunningPersistedContainer() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);

        DockerClient dockerClient = mock(DockerClient.class);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse response = inspectResponse("192.168.215.42");
        when(dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);

        Ec2MetadataServer metadataServer = mock(Ec2MetadataServer.class);
        Ec2ContainerManager manager = new Ec2ContainerManager(
                mock(ContainerBuilder.class),
                lifecycleManager,
                mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class),
                mock(DockerHostResolver.class),
                dockerClient,
                mock(PortAllocator.class),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                metadataServer,
                mock(Ec2PortForwardManager.class),
                mock(RegionResolver.class),
                mock(ContainerNetworkReachability.class),
                mock(VpcNetworkManager.class),
                mock(ContainerReachableEndpoint.class));

        Instance instance = new Instance();
        instance.setInstanceId("i-restored");
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        instance.setContainerBridgeIp("192.168.215.7");

        assertTrue(manager.restoreMetadataRegistration(instance));

        assertEquals("192.168.215.42", instance.getContainerBridgeIp());
        assertEquals("192.168.215.42", instance.getPrivateIpAddress());
        verify(metadataServer).unregisterContainer("192.168.215.7", instance);
        verify(metadataServer).registerContainer("192.168.215.42", "i-restored", instance);
    }

    @Test
    void restoreMetadataRegistrationAlsoRegistersTheAddressImdsRequestsArriveFrom() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);

        DockerClient dockerClient = mock(DockerClient.class);
        InspectContainerResponse response = vpcAttachedInspectResponse("10.0.1.10", "172.17.0.4");
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);

        Ec2MetadataServer metadataServer = mock(Ec2MetadataServer.class);
        Ec2ContainerManager manager = managerWith(lifecycleManager, dockerClient, metadataServer);

        Instance instance = new Instance();
        instance.setInstanceId("i-vpc-restored");
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        instance.setContainerBridgeIp("10.0.1.10");
        instance.setImdsSourceIp("172.17.0.2");

        assertTrue(manager.restoreMetadataRegistration(instance));

        // The VPC address is what Floci reports, but the container's default route is the bridge,
        // so that is the source address Ec2MetadataServer resolves the instance by.
        verify(metadataServer).registerContainer("10.0.1.10", "i-vpc-restored", instance);
        verify(metadataServer).registerContainer("172.17.0.4", "i-vpc-restored", instance);
        verify(metadataServer).unregisterContainer("172.17.0.2", instance);
        assertEquals("172.17.0.4", instance.getImdsSourceIp());
    }

    @Test
    void restoreRegistersAllNetworksAndReplacesStaleSharedAddress() {
        for (boolean sharedFirst : List.of(true, false)) {
            ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
            when(lifecycle.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);
            DockerClient docker = mock(DockerClient.class);
            InspectContainerCmd command = mock(InspectContainerCmd.class);
            when(docker.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(command);
            InspectContainerResponse response = mock(InspectContainerResponse.class);
            NetworkSettings settings = mock(NetworkSettings.class);
            when(response.getNetworkSettings()).thenReturn(settings);
            Map<String, ContainerNetwork> networks = new LinkedHashMap<>();
            networks.put("bridge", new ContainerNetwork().withIpv4Address("172.17.0.4"));
            String first = sharedFirst ? "shared" : "vpc";
            String second = sharedFirst ? "vpc" : "shared";
            networks.put(first, new ContainerNetwork().withIpv4Address(sharedFirst ? "192.0.2.10" : "10.0.1.10"));
            networks.put(second, new ContainerNetwork().withIpv4Address(sharedFirst ? "10.0.1.10" : "192.0.2.10"));
            when(settings.getNetworks()).thenReturn(networks);
            when(command.exec()).thenReturn(response);
            Ec2MetadataServer server = new Ec2MetadataServer(null, null, null, (InstanceConnectKeys) null);
            Ec2ContainerManager manager = managerWith(lifecycle, docker, server);
            Instance guest = instance("i-multinetwork");
            guest.setDockerContainerId(TEST_CONTAINER_ID);
            server.registerContainer("192.0.2.9", guest.getInstanceId(), guest);

            assertTrue(manager.restoreMetadataRegistration(guest));

            for (String address : List.of("172.17.0.4", "10.0.1.10", "192.0.2.10")) {
                assertEquals(guest, server.registeredContainer(address).orElseThrow());
            }
            assertTrue(server.registeredContainer("192.0.2.9").isEmpty());
        }
    }

    @Test
    void restoreMetadataRegistrationLeavesABridgeOnlyInstanceWithNoSeparateImdsSource() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);

        DockerClient dockerClient = mock(DockerClient.class);
        InspectContainerResponse response = inspectResponse("172.17.0.4");
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);

        Ec2MetadataServer metadataServer = mock(Ec2MetadataServer.class);
        Ec2ContainerManager manager = managerWith(lifecycleManager, dockerClient, metadataServer);

        Instance instance = new Instance();
        instance.setInstanceId("i-bridge-only");
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        instance.setContainerBridgeIp("172.17.0.4");

        assertTrue(manager.restoreMetadataRegistration(instance));

        assertNull(instance.getImdsSourceIp(), "one address means one registration");
        verify(metadataServer).registerContainer("172.17.0.4", "i-bridge-only", instance);
        verify(metadataServer, never()).unregisterContainer(anyString(), any(Instance.class));
    }

    @Test
    void restoreMetadataRegistrationKeepsTheImdsSourceWhenTheContainerCannotBeInspected() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);

        DockerClient dockerClient = mock(DockerClient.class);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenThrow(new DockerException("dial unix /var/run/docker.sock: EOF", 500));

        Ec2MetadataServer metadataServer = mock(Ec2MetadataServer.class);
        Ec2ContainerManager manager = managerWith(lifecycleManager, dockerClient, metadataServer);

        Instance instance = new Instance();
        instance.setInstanceId("i-inspect-failed");
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        instance.setContainerBridgeIp("10.0.1.10");
        instance.setImdsSourceIp("172.17.0.4");

        assertTrue(manager.restoreMetadataRegistration(instance));

        // A failed inspect leaves the bridge attachment unknown, not known to be absent. Tearing
        // the registration down here would stop this healthy instance's metadata requests
        // resolving, with nothing registered in place of what was removed.
        verify(metadataServer, never()).unregisterContainer("172.17.0.4", instance);
        verify(metadataServer, never()).reconcileContainerAddresses(anySet(), any());
        assertEquals("172.17.0.4", instance.getImdsSourceIp(),
                "a transient Docker failure must not drop an existing IMDS source registration");
    }

    @Test
    void restartWaitsForPhysicalStopBeforeStartingTheContainer() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);
        DockerClient docker = mock(DockerClient.class);
        when(docker.startContainerCmd(TEST_CONTAINER_ID)).thenReturn(mock(StartContainerCmd.class, RETURNS_SELF));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse response = vpcAttachedInspectResponse("10.0.1.10", "172.17.0.9");
        when(inspect.exec()).thenReturn(response);
        StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
        when(docker.stopContainerCmd(TEST_CONTAINER_ID)).thenReturn(stop);
        ExecutorService executor = mock(ExecutorService.class);
        List<Runnable> tasks = new ArrayList<>();
        doAnswer(invocation -> {
            tasks.add(invocation.getArgument(0));
            return null;
        }).when(executor).submit(any(Runnable.class));
        Ec2ContainerManager manager = new Ec2ContainerManager(mock(ContainerBuilder.class), lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), mock(DockerHostResolver.class),
                docker, mock(PortAllocator.class), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                mock(Ec2MetadataServer.class), mock(Ec2PortForwardManager.class), mock(RegionResolver.class),
                mock(ContainerNetworkReachability.class), mock(VpcNetworkManager.class),
                mock(ContainerReachableEndpoint.class), namespaceHelper(), executor, Duration.ofSeconds(5),
                Clock.systemUTC());
        Instance instance = new Instance();
        instance.setInstanceId("i-stop-restart");
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        List<String> operations = new ArrayList<>();
        AtomicBoolean physicalRunning = new AtomicBoolean(true);
        when(lifecycle.isContainerRunning(TEST_CONTAINER_ID)).thenAnswer(invocation -> physicalRunning.get());
        doAnswer(invocation -> {
            operations.add("stop");
            physicalRunning.set(false);
            return null;
        }).when(stop).exec();
        StartContainerCmd start = docker.startContainerCmd(TEST_CONTAINER_ID);
        doAnswer(invocation -> {
            operations.add("start");
            physicalRunning.set(true);
            return null;
        }).when(start).exec();

        manager.stop(instance);
        manager.start(instance);
        assertEquals(1, tasks.size(), "start must wait until the physical stop completes");
        tasks.getFirst().run();
        assertEquals(List.of("stop"), operations);
        assertEquals(2, tasks.size());
        tasks.get(1).run();

        assertEquals(List.of("stop", "start"), operations);
        assertTrue(physicalRunning.get());
        assertEquals("running", instance.getState().getName());
    }

    @Test
    void queuedLaunchLeavesTerminationToTeardownWhenNoPortIsFree() {
        ExecutorService executor = mock(ExecutorService.class);
        LaunchHarness harness = launchHarness(executor, Duration.ofSeconds(5));
        when(harness.portAllocator().allocate(anyInt(), anyInt()))
                .thenThrow(new RuntimeException("No free port available in range 2200-2299"));
        Instance instance = instance("i-queued-launch");
        try {
            harness.manager().launch(instance, "ubuntu:24.04", null, "us-west-2");
            ArgumentCaptor<Runnable> launch = ArgumentCaptor.forClass(Runnable.class);
            verify(executor).execute(launch.capture());

            harness.manager().terminate(instance);
            launch.getValue().run();

            assertEquals("shutting-down", instance.getState().getName());
            verify(harness.portAllocator(), never()).allocate(anyInt(), anyInt());
            ArgumentCaptor<Runnable> teardown = ArgumentCaptor.forClass(Runnable.class);
            verify(executor).submit(teardown.capture());
            teardown.getValue().run();
            assertEquals("terminated", instance.getState().getName());
        } finally {
            harness.manager().stop();
        }
    }

    @Test
    void queuedStartDoesNotRestartTheGuestAfterTerminationBegins() {
        ExecutorService executor = mock(ExecutorService.class);
        LaunchHarness harness = launchHarness(executor, Duration.ofSeconds(5));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient().inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(mock(InspectContainerResponse.class));
        StartContainerCmd start = mock(StartContainerCmd.class);
        when(harness.dockerClient().startContainerCmd(TEST_CONTAINER_ID)).thenReturn(start);
        doThrow(new NotFoundException(TEST_CONTAINER_ID)).when(start).exec();
        Instance instance = instanceToRestart(null);
        instance.setState(InstanceState.stopped());
        try {
            harness.manager().start(instance);
            ArgumentCaptor<Runnable> queuedStart = ArgumentCaptor.forClass(Runnable.class);
            verify(executor).submit(queuedStart.capture());

            harness.manager().terminate(instance);
            queuedStart.getValue().run();

            verify(start, never()).exec();
            verify(harness.metadataServer(), never()).suspendDns(instance);
            assertEquals("shutting-down", instance.getState().getName());
        } finally {
            harness.manager().stop();
        }
    }

    @Test
    void queuedRebootDoesNotRestartTheGuestAfterTerminationBegins() {
        ExecutorService executor = mock(ExecutorService.class);
        LaunchHarness harness = launchHarness(executor, Duration.ofSeconds(5));
        RestartContainerCmd restart = mock(RestartContainerCmd.class, RETURNS_SELF);
        when(harness.dockerClient().restartContainerCmd(TEST_CONTAINER_ID)).thenReturn(restart);
        Instance instance = instanceToRestart(null);
        instance.setState(InstanceState.running());
        try {
            harness.manager().reboot(instance);
            ArgumentCaptor<Runnable> queuedReboot = ArgumentCaptor.forClass(Runnable.class);
            verify(executor).submit(queuedReboot.capture());

            harness.manager().terminate(instance);
            queuedReboot.getValue().run();

            verify(restart, never()).exec();
            verify(harness.streamingDockerClient(), never()).waitContainerCmd(TEST_CONTAINER_ID);
            assertEquals("shutting-down", instance.getState().getName());
        } finally {
            harness.manager().stop();
        }
    }

    @Test
    void aContainerThatDoesNotStartRunsTheFailedStartHookOnceTheInstanceIsStopped() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        when(dockerClient.startContainerCmd(TEST_CONTAINER_ID)).thenThrow(new IllegalStateException("daemon refused"));
        Ec2ContainerManager manager = managerWith(mock(ContainerLifecycleManager.class), dockerClient,
                mock(Ec2MetadataServer.class));
        Instance instance = new Instance();
        instance.setInstanceId("i-start-refused");
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        List<String> events = new CopyOnWriteArrayList<>();

        manager.start(instance, () -> events.add("postStart"),
                () -> events.add("failed while " + instance.getState().getName()));

        awaitUntil(() -> !events.isEmpty(), Duration.ofSeconds(5));
        assertEquals(List.of("failed while stopped"), events);
    }

    @Test
    void startRegistersTheNewBridgeAddressDockerHandsOutOnRestart() throws Exception {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);

        DockerClient dockerClient = mock(DockerClient.class);
        List<String[]> execs = recordExecs(dockerClient);
        when(dockerClient.startContainerCmd(TEST_CONTAINER_ID))
                .thenReturn(mock(StartContainerCmd.class, RETURNS_SELF));
        // The VPC address is static, so it survives the stop; the bridge address does not.
        InspectContainerResponse response = vpcAttachedInspectResponse("10.0.1.10", "172.17.0.9");
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);

        Ec2MetadataServer metadataServer = mock(Ec2MetadataServer.class);
        Ec2ContainerManager manager = managerWith(lifecycleManager, dockerClient, metadataServer);

        Instance instance = new Instance();
        instance.setInstanceId("i-vpc-started");
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        instance.setContainerBridgeIp("10.0.1.10");
        instance.setImdsSourceIp("172.17.0.4");

        manager.start(instance);
        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(5));

        verify(metadataServer, timeout(2000)).registerContainer("172.17.0.9", "i-vpc-started", instance);
        verify(metadataServer, timeout(2000)).unregisterContainer("172.17.0.4", instance);
        verify(metadataServer, timeout(2000)).reconcileContainerAddresses(
                Set.of("10.0.1.10", "172.17.0.9"), instance);
        assertEquals("172.17.0.9", instance.getImdsSourceIp(),
                "the stale address would otherwise stay registered while IMDS requests arrive "
                        + "from an address nothing knows about");
        // The restarted container's namespace is new: the link-local IMDS endpoint is set up again.
        awaitUntil(() -> execs.stream().anyMatch(cmd -> Arrays.equals(cmd,
                Ec2ContainerManager.metadataRelayInstallCommand())), Duration.ofSeconds(2));
    }

    /** A minimal guest has no init to start sshd again after its container restarts, as the AMI's would on EC2. */
    @Test
    void startStartsSshdAgainInAMinimalGuest() throws Exception {
        List<String[]> execs = startStoppedInstance("i-ssh-minimal", null).execs();

        awaitUntil(() -> execs.stream().anyMatch(cmd -> Arrays.equals(cmd,
                Ec2ContainerManager.sshdInstallProbeCommand())), Duration.ofSeconds(3));
    }

    /** In a host-recovery burst every setup slot can be busy; a restarted guest waits its turn rather than going without sshd. */
    @Test
    void startWaitsForASetupSlotWhenEveryOneIsBusy() throws Exception {
        StartedInstance started = startStoppedInstance("i-ssh-busy", null, 16);
        List<String[]> execs = started.execs();

        awaitUntil(() -> started.manager().guestSetupSlots().hasQueuedThreads(), Duration.ofSeconds(3));
        assertFalse(execs.stream().anyMatch(cmd -> Arrays.equals(cmd, Ec2ContainerManager.sshdInstallProbeCommand())),
                "the setup ran without a slot");
        started.manager().guestSetupSlots().release(16);
        awaitUntil(() -> execs.stream().anyMatch(cmd -> Arrays.equals(cmd,
                Ec2ContainerManager.sshdInstallProbeCommand())), Duration.ofSeconds(3));
        awaitUntil(() -> started.manager().freeGuestSetupSlots() == 16, Duration.ofSeconds(3));
    }

    /** A systemd guest starts sshd from the image's own unit; a second one would race it for port 22. */
    @Test
    void startLeavesSshdToTheInitOfASystemdGuest() throws Exception {
        StartedInstance started = startStoppedInstance("i-ssh-systemd",
                Ec2ContainerManager.SYSTEMD_INIT_COMMAND.toArray(String[]::new));
        List<String[]> execs = started.execs();

        // The IMDS setup runs first on the same thread; the slot is released only once the sshd decision is made.
        awaitUntil(() -> execs.stream().anyMatch(cmd -> Arrays.equals(cmd,
                Ec2ContainerManager.metadataRelayInstallCommand())), Duration.ofSeconds(3));
        awaitUntil(() -> started.manager().freeGuestSetupSlots() == 16, Duration.ofSeconds(3));
        assertFalse(execs.stream().anyMatch(cmd -> Arrays.equals(cmd, Ec2ContainerManager.sshdInstallProbeCommand())),
                "sshd was started outside the systemd guest's own unit");
    }

    /** A systemd container created before the shared-mount wrapper runs /sbin/init directly; its unit owns sshd too. */
    @Test
    void aSystemdCommandIsRecognisedInItsCurrentAndItsEarlierForm() {
        assertTrue(Ec2ContainerManager.isSystemdInitCommand(Ec2ContainerManager.SYSTEMD_INIT_COMMAND));
        assertTrue(Ec2ContainerManager.isSystemdInitCommand(List.of("/sbin/init",
                "systemd.mask=getty@.service", "systemd.mask=console-getty.service")));
        assertFalse(Ec2ContainerManager.isSystemdInitCommand(List.of("tail", "-f", "/dev/null")));
        assertFalse(Ec2ContainerManager.isSystemdInitCommand(List.of()));
    }

    private record StartedInstance(Ec2ContainerManager manager, List<String[]> execs) {
    }

    private static StartedInstance startStoppedInstance(String instanceId, String[] containerCmd) throws Exception {
        return startStoppedInstance(instanceId, containerCmd, 0);
    }

    private static StartedInstance startStoppedInstance(String instanceId, String[] containerCmd, int slotsHeld)
            throws Exception {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);
        DockerClient dockerClient = mock(DockerClient.class);
        List<String[]> execs = recordExecs(dockerClient);
        when(dockerClient.startContainerCmd(TEST_CONTAINER_ID))
                .thenReturn(mock(StartContainerCmd.class, RETURNS_SELF));
        InspectContainerResponse response = vpcAttachedInspectResponse("10.0.1.10", "172.17.0.9");
        ContainerConfig containerConfig = mock(ContainerConfig.class);
        when(containerConfig.getCmd()).thenReturn(containerCmd);
        when(response.getConfig()).thenReturn(containerConfig);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);
        Ec2ContainerManager manager = managerWith(lifecycleManager, dockerClient, mock(Ec2MetadataServer.class));

        Instance instance = new Instance();
        instance.setInstanceId(instanceId);
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        instance.setContainerBridgeIp("10.0.1.10");
        manager.guestSetupSlots().acquire(slotsHeld);
        manager.start(instance);
        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(5));
        return new StartedInstance(manager, execs);
    }

    @Test
    void startSetsTheImdsEndpointUpOnlyAfterTheInstanceIsRunning() throws Exception {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);

        Instance instance = new Instance();
        instance.setInstanceId("i-imds-after-running");
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        instance.setContainerBridgeIp("10.0.1.10");

        // Setup is best effort and can take minutes on a slow image; it must not hold the
        // instance pending or delay the post-start hook.
        List<String> events = new CopyOnWriteArrayList<>();
        DockerClient dockerClient = mock(DockerClient.class);
        recordExecs(dockerClient, () -> events.add("exec while " + instance.getState().getName()));
        when(dockerClient.startContainerCmd(TEST_CONTAINER_ID))
                .thenReturn(mock(StartContainerCmd.class, RETURNS_SELF));
        InspectContainerResponse response = vpcAttachedInspectResponse("10.0.1.10", "172.17.0.9");
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);
        Ec2ContainerManager manager = managerWith(lifecycleManager, dockerClient, mock(Ec2MetadataServer.class));

        manager.start(instance, () -> events.add("postStart"));

        awaitUntil(() -> events.stream().anyMatch(event -> event.startsWith("exec")), Duration.ofSeconds(5));
        List<String> seen = List.copyOf(events);
        assertEquals(List.of("postStart", "exec while running"), seen.subList(0, 2), seen.toString());
    }

    @Test
    void stopDuringASlowImdsSetupAfterStartDoesNotWaitForTheSetup() throws Exception {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);

        DockerClient dockerClient = mock(DockerClient.class);
        // The package install hangs, as it can on a slow mirror, until the test lets it fail.
        CountDownLatch setupEntered = new CountDownLatch(1);
        CountDownLatch releaseSetup = new CountDownLatch(1);
        ExecCreateCmd execCreate = mock(ExecCreateCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(dockerClient.execCreateCmd(TEST_CONTAINER_ID)).thenReturn(execCreate);
        when(execCreate.exec()).thenAnswer(invocation -> {
            setupEntered.countDown();
            releaseSetup.await(10, TimeUnit.SECONDS);
            throw new IllegalStateException("no exec in this test");
        });
        when(dockerClient.startContainerCmd(TEST_CONTAINER_ID))
                .thenReturn(mock(StartContainerCmd.class, RETURNS_SELF));
        when(dockerClient.stopContainerCmd(TEST_CONTAINER_ID)).thenReturn(mock(StopContainerCmd.class, RETURNS_SELF));
        InspectContainerResponse response = vpcAttachedInspectResponse("10.0.1.10", "172.17.0.9");
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);
        Ec2ContainerManager manager = managerWith(lifecycleManager, dockerClient, mock(Ec2MetadataServer.class));

        Instance instance = new Instance();
        instance.setInstanceId("i-stop-during-imds-setup");
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        instance.setContainerBridgeIp("10.0.1.10");
        try {
            manager.start(instance);
            assertTrue(setupEntered.await(5, TimeUnit.SECONDS), "the IMDS setup never began");

            manager.stop(instance);

            awaitUntil(() -> "stopped".equals(instance.getState().getName()), Duration.ofSeconds(3));
            verify(dockerClient).stopContainerCmd(TEST_CONTAINER_ID);
        } finally {
            releaseSetup.countDown();
        }
    }

    /**
     * The start runs on a launch-executor worker. Handing the IMDS setup to that same executor
     * while its queue is full blocks the worker in backpressure, and with every worker doing so
     * nothing drains the queue: here one worker and a one-slot queue stand in for eight and 64.
     */
    @Test
    void startHandsTheImdsSetupOffWithoutBlockingALaunchWorkerOnAFullQueue() throws Exception {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);
        DockerClient docker = mock(DockerClient.class);
        List<String[]> execs = recordExecs(docker);
        when(docker.startContainerCmd(TEST_CONTAINER_ID)).thenReturn(mock(StartContainerCmd.class, RETURNS_SELF));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse response = vpcAttachedInspectResponse("10.0.1.10", "172.17.0.9");
        when(inspect.exec()).thenReturn(response);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(1), Ec2ContainerManager.BLOCKING_BACKPRESSURE);
        try {
            Ec2ContainerManager manager = new Ec2ContainerManager(mock(ContainerBuilder.class), lifecycle,
                    mock(ContainerLogStreamer.class), mock(ContainerDetector.class), mock(DockerHostResolver.class),
                    docker, mock(PortAllocator.class), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                    mock(Ec2MetadataServer.class), mock(Ec2PortForwardManager.class), mock(RegionResolver.class),
                    mock(ContainerNetworkReachability.class), mock(VpcNetworkManager.class),
                    mock(ContainerReachableEndpoint.class), namespaceHelper(), executor, Duration.ofSeconds(5),
                    Clock.systemUTC());
            Instance instance = new Instance();
            instance.setInstanceId("i-full-launch-queue");
            instance.setDockerContainerId(TEST_CONTAINER_ID);
            instance.setContainerBridgeIp("10.0.1.10");
            CountDownLatch postStartEntered = new CountDownLatch(1);
            CountDownLatch queueFull = new CountDownLatch(1);
            CountDownLatch queuedWorkRan = new CountDownLatch(1);

            manager.start(instance, () -> {
                postStartEntered.countDown();
                try {
                    queueFull.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(postStartEntered.await(5, TimeUnit.SECONDS), "the start never reached its post-start hook");
            executor.execute(queuedWorkRan::countDown);
            queueFull.countDown();

            assertTrue(queuedWorkRan.await(3, TimeUnit.SECONDS),
                    "the launch worker running the start never came back to drain its queue");
            awaitUntil(() -> execs.stream().anyMatch(cmd -> Arrays.equals(cmd,
                    Ec2ContainerManager.metadataRelayInstallCommand())), Duration.ofSeconds(3));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void startOfAProtectedInstanceMigratesTheImdsEndpointInItsHelper() throws Exception {
        // The helper and its old TCP/80 listener survive a workload stop and an emulator upgrade.
        DockerClient dockerClient = mock(DockerClient.class);
        List<String> events = new CopyOnWriteArrayList<>();
        List<String[]> execs = recordExecs(dockerClient, "helper-1", () -> events.add("helper setup"));
        List<String[]> workloadExecs = recordExecs(dockerClient, TEST_CONTAINER_ID);
        Instance instance = startProtectedInstance(mock(Ec2MetadataServer.class), Map.of(
                "floci.security-group-helper", "true",
                "io.floci.service", "ec2",
                "io.floci.resource-id", "i-protected",
                "floci_owner_port", "4566"), dockerClient, () -> events.add("workload start"));

        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(5));
        awaitUntil(() -> execs.stream().anyMatch(cmd -> Arrays.equals(cmd,
                Ec2ContainerManager.metadataProxyInstallCommand())), Duration.ofSeconds(5));
        assertEquals(List.of("helper setup", "workload start"), events,
                "the retained TCP/80 listener must be migrated before the workload can bind port 80");
        // sshd runs in the workload, as at launch; the IMDS endpoint stays in the helper.
        awaitUntil(() -> workloadExecs.stream().anyMatch(cmd -> Arrays.equals(cmd,
                Ec2ContainerManager.sshdInstallProbeCommand())), Duration.ofSeconds(5));
        assertFalse(workloadExecs.stream().anyMatch(cmd -> Arrays.equals(cmd,
                Ec2ContainerManager.metadataProxyInstallCommand())
                || Arrays.equals(cmd, Ec2ContainerManager.metadataRelayInstallCommand())));
    }

    @Test
    void failedProtectedStartRemovesNewMetadataRegistration() throws Exception {
        Ec2MetadataServer metadataServer = new Ec2MetadataServer(null, null, null, (InstanceConnectKeys) null);
        Instance instance = startProtectedInstance(metadataServer, Map.of(
                "floci.security-group-helper", "true",
                "io.floci.service", "ec2",
                "io.floci.resource-id", "i-protected",
                "floci_owner_port", "4566"), mock(DockerClient.class),
                () -> {
                    throw new IllegalStateException("Docker start failed");
                });

        awaitUntil(() -> "stopped".equals(instance.getState().getName())
                && metadataServer.registeredContainer("172.17.0.7").isEmpty(), Duration.ofSeconds(5));
        assertTrue(metadataServer.registeredContainer("172.17.0.7").isEmpty(),
                "a failed Docker start must not leave a new IMDS mapping to a stopped workload");
    }

    @Test
    void failedProtectedStartKeepsExistingMetadataRegistration() throws Exception {
        Ec2MetadataServer metadataServer = new Ec2MetadataServer(null, null, null, (InstanceConnectKeys) null);
        Instance instance = startProtectedInstance(metadataServer, Map.of(
                "floci.security-group-helper", "true",
                "io.floci.service", "ec2",
                "io.floci.resource-id", "i-protected",
                "floci_owner_port", "4566"), mock(DockerClient.class),
                () -> {
                    throw new IllegalStateException("Docker start failed");
                },
                existing -> metadataServer.registerContainer("172.17.0.7", "i-protected", existing));

        awaitUntil(() -> "stopped".equals(instance.getState().getName()), Duration.ofSeconds(5));
        assertEquals(instance, metadataServer.registeredContainer("172.17.0.7").orElseThrow(),
                "a failed restart must retain the mapping left by an earlier successful run");
    }

    @Test
    void failedProtectedStartDoesNotRestorePreviousInstanceAtReusedHelperAddress() throws Exception {
        Ec2MetadataServer metadataServer = new Ec2MetadataServer(null, null, null, (InstanceConnectKeys) null);
        Instance previous = new Instance();
        previous.setInstanceId("i-old-helper-owner");
        Instance instance = startProtectedInstance(metadataServer, Map.of(
                "floci.security-group-helper", "true",
                "io.floci.service", "ec2",
                "io.floci.resource-id", "i-protected",
                "floci_owner_port", "4566"), mock(DockerClient.class),
                () -> {
                    throw new IllegalStateException("Docker start failed");
                },
                ignored -> metadataServer.registerContainer("172.17.0.7", previous.getInstanceId(), previous));

        awaitUntil(() -> "stopped".equals(instance.getState().getName())
                && metadataServer.registeredContainer("172.17.0.7").isEmpty(), Duration.ofSeconds(5));
        assertTrue(metadataServer.registeredContainer("172.17.0.7").isEmpty(),
                "rollback must not resurrect a previous instance after Docker reuses its helper address");
    }

    @Test
    void failedProtectedStartKeepsOtherMetadataAddressesForTheInstance() throws Exception {
        Ec2MetadataServer metadataServer = new Ec2MetadataServer(null, null, null, (InstanceConnectKeys) null);
        Instance instance = startProtectedInstance(metadataServer, Map.of(
                "floci.security-group-helper", "true",
                "io.floci.service", "ec2",
                "io.floci.resource-id", "i-protected",
                "floci_owner_port", "4566"), mock(DockerClient.class),
                () -> {
                    throw new IllegalStateException("Docker start failed");
                },
                existing -> metadataServer.registerContainer("172.17.0.8", "i-protected", existing));

        awaitUntil(() -> "stopped".equals(instance.getState().getName())
                && metadataServer.registeredContainer("172.17.0.7").isEmpty(), Duration.ofSeconds(5));
        assertEquals(instance, metadataServer.registeredContainer("172.17.0.8").orElseThrow(),
                "rolling back the new helper address must preserve other retained addresses");
    }

    @Test
    void cancelledProtectedStartRemovesNewMetadataRegistration() throws Exception {
        Ec2MetadataServer metadataServer = new Ec2MetadataServer(null, null, null, (InstanceConnectKeys) null);
        AtomicReference<Instance> startingInstance = new AtomicReference<>();
        CountDownLatch dockerStarted = new CountDownLatch(1);
        Instance instance = startProtectedInstance(metadataServer, Map.of(
                "floci.security-group-helper", "true",
                "io.floci.service", "ec2",
                "io.floci.resource-id", "i-protected",
                "floci_owner_port", "4566"), mock(DockerClient.class),
                () -> {
                    startingInstance.get().setState(InstanceState.stopping());
                    dockerStarted.countDown();
                }, startingInstance::set);

        assertTrue(dockerStarted.await(5, TimeUnit.SECONDS));
        awaitUntil(() -> metadataServer.registeredContainer("172.17.0.7").isEmpty(), Duration.ofSeconds(5));
        assertEquals("stopping", instance.getState().getName());
    }

    @Test
    void startRunsTheImdsProxyAgainOnceItsDependenciesInstall() throws Exception {
        DockerHostResolver hostResolver = mock(DockerHostResolver.class);
        when(hostResolver.resolve()).thenReturn("floci-imds-host");
        when(hostResolver.attachedAddressOn(any())).thenReturn(Optional.empty());

        List<String[]> execs = startWithImdsDependenciesInstalled(hostResolver, mock(VpcNetworkManager.class),
                instanceToRestart(null), true);

        String[] proxyStart = Ec2ContainerManager.metadataRelayStartCommand("floci-imds-host", 9169, true);
        awaitUntil(() -> execs.stream().anyMatch(cmd -> Arrays.equals(cmd, proxyStart)), Duration.ofSeconds(5));
    }

    /**
     * An instance in a VPC whose network Floci is on reaches IMDS at Floci's address there, not at the docker host
     * override: the override (here a name the guest resolves to its host's loopback) is how other hosts reach Floci,
     * and a request through it would come from the Docker host, which IMDS can't answer for.
     */
    @Test
    void startPointsTheImdsProxyAtFlocisAddressOnTheInstancesVpcNetwork() throws Exception {
        DockerHostResolver hostResolver = mock(DockerHostResolver.class);
        when(hostResolver.resolve()).thenReturn("floci.example.lan");
        when(hostResolver.attachedAddressOn("floci-vpc-4566-us-west-2-vpc-1")).thenReturn(Optional.of("10.0.0.2"));
        VpcNetworkManager vpcNetworkManager = mock(VpcNetworkManager.class);
        when(vpcNetworkManager.networkNameFor("000000000000", "us-west-2", "vpc-1"))
                .thenReturn(Optional.of("floci-vpc-4566-us-west-2-vpc-1"));

        List<String[]> execs = startWithImdsDependenciesInstalled(hostResolver, vpcNetworkManager,
                instanceToRestart("vpc-1"), true);

        String[] proxyStart = Ec2ContainerManager.metadataRelayStartCommand("10.0.0.2", 9169, true);
        awaitUntil(() -> execs.stream().anyMatch(cmd -> Arrays.equals(cmd, proxyStart)), Duration.ofSeconds(5));
    }

    /** An instance whose launch left it on the bridge, outside its VPC's network, keeps dialling the docker host. */
    @Test
    void startKeepsTheImdsProxyOfAnInstanceOutsideItsVpcNetworkOnTheDockerHost() throws Exception {
        DockerHostResolver hostResolver = mock(DockerHostResolver.class);
        when(hostResolver.resolve()).thenReturn("floci-imds-host");
        when(hostResolver.attachedAddressOn("floci-vpc-4566-us-west-2-vpc-1")).thenReturn(Optional.of("10.0.0.2"));
        VpcNetworkManager vpcNetworkManager = mock(VpcNetworkManager.class);
        when(vpcNetworkManager.networkNameFor("000000000000", "us-west-2", "vpc-1"))
                .thenReturn(Optional.of("floci-vpc-4566-us-west-2-vpc-1"));

        List<String[]> execs = startWithImdsDependenciesInstalled(hostResolver, vpcNetworkManager,
                instanceToRestart("vpc-1"), false);

        String[] proxyStart = Ec2ContainerManager.metadataRelayStartCommand("floci-imds-host", 9169, true);
        awaitUntil(() -> execs.stream().anyMatch(cmd -> Arrays.equals(cmd, proxyStart)), Duration.ofSeconds(5));
    }

    private static Instance instanceToRestart(String vpcId) {
        Instance instance = new Instance();
        instance.setInstanceId("i-imds-proxy-restart");
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        instance.setContainerBridgeIp("10.0.1.10");
        instance.setOwnerId("000000000000");
        instance.setRegion("us-west-2");
        instance.setVpcId(vpcId);
        return instance;
    }

    /**
     * Starts {@code instance} again with every exec succeeding, so its IMDS proxy is set up, its container on its VPC
     * network or, without {@code onVpcNetwork}, on the bridge only; returns the execs.
     */
    private static List<String[]> startWithImdsDependenciesInstalled(DockerHostResolver hostResolver,
            VpcNetworkManager vpcNetworkManager, Instance instance, boolean onVpcNetwork) throws Exception {
        return startWithImdsDependenciesInstalled(hostResolver, vpcNetworkManager, instance, onVpcNetwork,
                namespaceHelper(), () -> { });
    }

    /** As above, with {@code firewall} as the manager's network helper (none when null), and {@code onExec} per exec. */
    private static List<String[]> startWithImdsDependenciesInstalled(DockerHostResolver hostResolver,
            VpcNetworkManager vpcNetworkManager, Instance instance, boolean onVpcNetwork,
            SecurityGroupFirewallManager firewall, Runnable onExec) throws Exception {
        return startWithImdsDependenciesInstalled(hostResolver, vpcNetworkManager, instance, onVpcNetwork, firewall,
                onExec, false);
    }

    /** As above, for a container Docker created {@code privileged} or not. */
    private static List<String[]> startWithImdsDependenciesInstalled(DockerHostResolver hostResolver,
            VpcNetworkManager vpcNetworkManager, Instance instance, boolean onVpcNetwork,
            SecurityGroupFirewallManager firewall, Runnable onExec, boolean privileged) throws Exception {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);
        DockerClient dockerClient = mock(DockerClient.class);
        List<String[]> execs = recordExecs(dockerClient, onExec);
        // Unlike recordExecs alone, every exec here completes with exit 0, so the install
        // succeeds and the setup goes on to start the proxy.
        ExecCreateCmd execCreate = dockerClient.execCreateCmd(TEST_CONTAINER_ID);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(created.getId()).thenReturn("imds-exec");
        doReturn(created).when(execCreate).exec();
        ExecStartCmd execStart = mock(ExecStartCmd.class);
        when(dockerClient.execStartCmd("imds-exec")).thenReturn(execStart);
        when(execStart.exec(any())).thenAnswer(invocation -> {
            ResultCallback<?> callback = invocation.getArgument(0);
            callback.onComplete();
            return callback;
        });
        InspectExecCmd inspectExec = mock(InspectExecCmd.class);
        InspectExecResponse inspectExecResponse = mock(InspectExecResponse.class);
        when(inspectExecResponse.getExitCodeLong()).thenReturn(0L);
        when(inspectExec.exec()).thenReturn(inspectExecResponse);
        when(dockerClient.inspectExecCmd("imds-exec")).thenReturn(inspectExec);
        when(dockerClient.startContainerCmd(TEST_CONTAINER_ID))
                .thenReturn(mock(StartContainerCmd.class, RETURNS_SELF));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse response = onVpcNetwork ? vpcAttachedInspectResponse("10.0.1.10", "172.17.0.9")
                : inspectResponse("172.17.0.9");
        when(response.getHostConfig()).thenReturn(HostConfig.newHostConfig().withPrivileged(privileged));
        when(inspect.exec()).thenReturn(response);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ec2().imdsPort()).thenReturn(9169);
        Ec2ContainerManager manager = firewall == null
                ? new Ec2ContainerManager(
                        mock(ContainerBuilder.class), lifecycleManager, mock(ContainerLogStreamer.class),
                        mock(ContainerDetector.class), hostResolver, dockerClient, mock(PortAllocator.class), config,
                        mock(Ec2MetadataServer.class), mock(Ec2PortForwardManager.class), mock(RegionResolver.class),
                        mock(ContainerNetworkReachability.class), vpcNetworkManager,
                        mock(ContainerReachableEndpoint.class))
                : new Ec2ContainerManager(
                        mock(ContainerBuilder.class), lifecycleManager, mock(ContainerLogStreamer.class),
                        mock(ContainerDetector.class), hostResolver, dockerClient, mock(PortAllocator.class), config,
                        mock(Ec2MetadataServer.class), mock(Ec2PortForwardManager.class), mock(RegionResolver.class),
                        mock(ContainerNetworkReachability.class), vpcNetworkManager,
                        mock(ContainerReachableEndpoint.class), firewall);

        manager.start(instance);
        return execs;
    }

    /** Records every command exec'd in the test container; each exec then fails, which start tolerates. */
    private static List<String[]> recordExecs(DockerClient dockerClient) {
        return recordExecs(dockerClient, TEST_CONTAINER_ID, () -> { });
    }

    private static List<String[]> recordExecs(DockerClient dockerClient, String containerId) {
        return recordExecs(dockerClient, containerId, () -> { });
    }

    /** As {@link #recordExecs(DockerClient)}, running {@code onExec} as each exec is created. */
    private static List<String[]> recordExecs(DockerClient dockerClient, Runnable onExec) {
        return recordExecs(dockerClient, TEST_CONTAINER_ID, onExec);
    }

    private static List<String[]> recordExecs(DockerClient dockerClient, String containerId, Runnable onExec) {
        List<String[]> execs = new CopyOnWriteArrayList<>();
        ExecCreateCmd execCreate = mock(ExecCreateCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(dockerClient.execCreateCmd(containerId)).thenReturn(execCreate);
        when(execCreate.withCmd(any(String[].class))).thenAnswer(invocation -> {
            Object[] args = invocation.getArguments();
            execs.add(args.length == 1 && args[0] instanceof String[] cmd
                    ? cmd : Arrays.copyOf(args, args.length, String[].class));
            onExec.run();
            return execCreate;
        });
        when(execCreate.exec()).thenThrow(new IllegalStateException("no exec in this test"));
        return execs;
    }

    @ParameterizedTest
    @CsvSource({"1,,127.0.0.1", "2,,", "2,54.1.2.3,127.0.0.1"})
    void startReplacesAReleasedAddressOnlyWhileTheInstanceHasOneInterface(int interfaces, String kept,
                                                                         String expected) throws Exception {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);
        DockerClient dockerClient = mock(DockerClient.class);
        when(dockerClient.startContainerCmd(TEST_CONTAINER_ID))
                .thenReturn(mock(StartContainerCmd.class, RETURNS_SELF));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse response = inspectResponse("172.17.0.9");
        when(inspect.exec()).thenReturn(response);
        Ec2MetadataServer metadataServer = mock(Ec2MetadataServer.class);
        Ec2ContainerManager manager = managerWith(lifecycleManager, dockerClient, metadataServer);

        // A stopped instance whose launch asked for an address: the stop released the automatic
        // one, and an Elastic IP, when there is one, kept its address.
        Instance instance = new Instance();
        instance.setInstanceId("i-restarted");
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        instance.setAssociatePublicIp(true);
        instance.setPublicIpAddress(kept);
        List<InstanceNetworkInterface> attached = new ArrayList<>();
        for (int i = 0; i < interfaces; i++) {
            attached.add(new InstanceNetworkInterface());
        }
        instance.setNetworkInterfaces(attached);

        manager.start(instance);
        verify(metadataServer, timeout(2000)).registerContainer("172.17.0.9", "i-restarted", instance);

        // As on AWS, a released address is not replaced while a second interface is attached.
        assertEquals(expected, instance.getPublicIpAddress());
    }

    /**
     * A Docker or host restart stops a protected instance's firewall helper with its workload: the helper is started
     * again, through the firewall manager that applies its default-deny table, so the workload has a namespace again.
     */
    @Test
    void aStoppedFirewallHelperOfAProtectedInstanceIsStartedAgain() {
        HelperRestart restart = helperRestart(false, PROTECTED_HELPER_LABELS);

        restart.manager().restartStoppedFirewallHelper(restart.instance());

        verify(restart.firewall()).restartNamespace("helper-1");
    }

    /** A running helper, an unprotected instance or enforcement off leaves the helper alone. */
    @Test
    void aRunningHelperOrAnUnprotectedInstanceIsLeftAlone() {
        HelperRestart running = helperRestart(true, PROTECTED_HELPER_LABELS);
        running.manager().restartStoppedFirewallHelper(running.instance());
        verify(running.firewall(), never()).restartNamespace(anyString());

        HelperRestart disabled = helperRestart(false, PROTECTED_HELPER_LABELS);
        when(disabled.firewall().enabled()).thenReturn(false);
        disabled.manager().restartStoppedFirewallHelper(disabled.instance());
        verify(disabled.firewall(), never()).restartNamespace(anyString());
    }

    /** A helper Floci didn't make for this instance is refused, as a start refuses it, rather than started. */
    @Test
    void aHelperMadeForAnotherInstanceIsRefusedRatherThanStarted() {
        HelperRestart restart = helperRestart(false, Map.of(
                "floci.security-group-helper", "true",
                "io.floci.service", "ec2",
                "io.floci.resource-id", "i-other",
                "floci_owner_port", "4566"));

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> restart.manager().restartStoppedFirewallHelper(restart.instance()));

        assertEquals("EC2 workload network namespace is not Floci protected", refused.getMessage());
        verify(restart.firewall(), never()).restartNamespace(anyString());
    }

    private static final Map<String, String> PROTECTED_HELPER_LABELS = Map.of(
            "floci.security-group-helper", "true",
            "io.floci.service", "ec2",
            "io.floci.resource-id", "i-protected",
            "floci_owner_port", "4566");

    private record HelperRestart(Ec2ContainerManager manager, SecurityGroupFirewallManager firewall,
                                 Instance instance) {
    }

    /** Protected instance {@code i-protected} in {@code helper-1}'s namespace, its helper running or not. */
    private static HelperRestart helperRestart(boolean helperRunning, Map<String, String> helperLabels) {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectContainerResponse workload = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(workload.getHostConfig().getNetworkMode()).thenReturn("container:helper-1");
        InspectContainerCmd inspectWorkload = mock(InspectContainerCmd.class);
        when(inspectWorkload.exec()).thenReturn(workload);
        when(dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspectWorkload);
        InspectContainerResponse helper = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(helper.getConfig().getLabels()).thenReturn(helperLabels);
        when(helper.getState().getRunning()).thenReturn(helperRunning);
        InspectContainerCmd inspectHelper = mock(InspectContainerCmd.class);
        when(inspectHelper.exec()).thenReturn(helper);
        when(dockerClient.inspectContainerCmd("helper-1")).thenReturn(inspectHelper);

        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.port()).thenReturn(4566);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        SecurityGroupFirewallManager firewall = mock(SecurityGroupFirewallManager.class);
        when(firewall.enabled()).thenReturn(true);
        Ec2ContainerManager manager = new Ec2ContainerManager(
                mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class),
                mock(DockerHostResolver.class), dockerClient, mock(PortAllocator.class), config,
                mock(Ec2MetadataServer.class), mock(Ec2PortForwardManager.class), mock(RegionResolver.class),
                mock(ContainerNetworkReachability.class), mock(VpcNetworkManager.class),
                mock(ContainerReachableEndpoint.class), firewall);
        Instance instance = new Instance();
        instance.setInstanceId("i-protected");
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        return new HelperRestart(manager, firewall, instance);
    }

    @Test
    void startOfAProtectedInstanceReusesTheHelperTransportAddress() throws Exception {
        Ec2MetadataServer metadataServer = mock(Ec2MetadataServer.class);
        Instance instance = startProtectedInstance(metadataServer, Map.of(
                "floci.security-group-helper", "true",
                "io.floci.service", "ec2",
                "io.floci.resource-id", "i-protected",
                "floci_owner_port", "4566"));

        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(5));
        verify(metadataServer, timeout(2000)).registerContainer("172.17.0.7", "i-protected", instance);
        assertEquals("172.17.0.7", instance.getContainerBridgeIp(),
                "StartInstances must keep addressing the instance through its protected namespace");
    }

    @Test
    void startOfAProtectedInstanceAcceptsAHelperLabelledWithTheNewKeys() throws Exception {
        Ec2MetadataServer metadataServer = mock(Ec2MetadataServer.class);
        Instance instance = startProtectedInstance(metadataServer, Map.of(
                "io.floci.security-group.helper", "true",
                "io.floci.service", "ec2",
                "io.floci.resource-id", "i-protected",
                "io.floci.owner", "4566"));

        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(5));
        verify(metadataServer, timeout(2000)).registerContainer("172.17.0.7", "i-protected", instance);
    }

    @Test
    void startOfAProtectedInstanceAcceptsAHelperWhoseNewAndLegacyKeysAgree() throws Exception {
        Ec2MetadataServer metadataServer = mock(Ec2MetadataServer.class);
        Instance instance = startProtectedInstance(metadataServer, Map.of(
                "io.floci.security-group.helper", "true",
                "floci.security-group-helper", "true",
                "io.floci.service", "ec2",
                "io.floci.resource-id", "i-protected",
                "io.floci.owner", "4566",
                "floci_owner_port", "4566"));

        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(5));
        verify(metadataServer, timeout(2000)).registerContainer("172.17.0.7", "i-protected", instance);
    }

    @Test
    void startOfAProtectedInstanceRefusesAHelperWhoseNewAndLegacyOwnersDisagree() throws Exception {
        Ec2MetadataServer metadataServer = mock(Ec2MetadataServer.class);
        Instance instance = startProtectedInstance(metadataServer, Map.of(
                "io.floci.security-group.helper", "true",
                "floci.security-group-helper", "true",
                "io.floci.service", "ec2",
                "io.floci.resource-id", "i-protected",
                "io.floci.owner", "4566",
                "floci_owner_port", "4567"));

        awaitUntil(() -> "stopped".equals(instance.getState().getName()), Duration.ofSeconds(5));
        verify(metadataServer, never()).registerContainer(anyString(), anyString(), any());
    }

    private Instance startProtectedInstance(Ec2MetadataServer metadataServer, Map<String, String> helperLabels) {
        return startProtectedInstance(metadataServer, helperLabels, mock(DockerClient.class));
    }

    private Instance startProtectedInstance(Ec2MetadataServer metadataServer, Map<String, String> helperLabels,
                                            DockerClient dockerClient) {
        return startProtectedInstance(metadataServer, helperLabels, dockerClient, () -> { });
    }

    private Instance startProtectedInstance(Ec2MetadataServer metadataServer, Map<String, String> helperLabels,
                                            DockerClient dockerClient, Runnable onStart) {
        return startProtectedInstance(metadataServer, helperLabels, dockerClient, onStart, ignored -> { });
    }

    private Instance startProtectedInstance(Ec2MetadataServer metadataServer, Map<String, String> helperLabels,
                                            DockerClient dockerClient, Runnable onStart, Consumer<Instance> beforeStart) {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);

        StartContainerCmd start = mock(StartContainerCmd.class, RETURNS_SELF);
        when(dockerClient.startContainerCmd(TEST_CONTAINER_ID)).thenReturn(start);
        doAnswer(invocation -> {
            onStart.run();
            return null;
        }).when(start).exec();
        // A workload in the helper's namespace has no Docker attachment of its own, so there is
        // no bridge address on it to rediscover after the restart.
        InspectContainerResponse workload = mock(InspectContainerResponse.class);
        HostConfig hostConfig = mock(HostConfig.class);
        when(hostConfig.getNetworkMode()).thenReturn("container:helper-1");
        when(workload.getHostConfig()).thenReturn(hostConfig);
        InspectContainerCmd inspectWorkload = mock(InspectContainerCmd.class);
        when(inspectWorkload.exec()).thenReturn(workload);
        when(dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspectWorkload);

        InspectContainerResponse helper = mock(InspectContainerResponse.class);
        ContainerConfig helperConfig = mock(ContainerConfig.class);
        when(helperConfig.getLabels()).thenReturn(helperLabels);
        when(helper.getConfig()).thenReturn(helperConfig);
        NetworkSettings helperNetworks = mock(NetworkSettings.class);
        when(helperNetworks.getNetworks())
                .thenReturn(Map.of("bridge", new ContainerNetwork().withIpv4Address("172.17.0.7")));
        when(helper.getNetworkSettings()).thenReturn(helperNetworks);
        InspectContainerCmd inspectHelper = mock(InspectContainerCmd.class);
        when(inspectHelper.exec()).thenReturn(helper);
        when(dockerClient.inspectContainerCmd("helper-1")).thenReturn(inspectHelper);

        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.port()).thenReturn(4566);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());

        Ec2ContainerManager manager = new Ec2ContainerManager(
                mock(ContainerBuilder.class),
                lifecycleManager,
                mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class),
                mock(DockerHostResolver.class),
                dockerClient,
                mock(PortAllocator.class),
                config,
                metadataServer,
                mock(Ec2PortForwardManager.class),
                mock(RegionResolver.class),
                mock(ContainerNetworkReachability.class),
                mock(VpcNetworkManager.class),
                mock(ContainerReachableEndpoint.class),
                mock(SecurityGroupFirewallManager.class));

        Instance instance = new Instance();
        instance.setInstanceId("i-protected");
        instance.setDockerContainerId(TEST_CONTAINER_ID);

        beforeStart.accept(instance);
        manager.start(instance);
        return instance;
    }

    private static Ec2ContainerManager managerWith(ContainerLifecycleManager lifecycleManager,
                                                   DockerClient dockerClient,
                                                   Ec2MetadataServer metadataServer) {
        return new Ec2ContainerManager(
                mock(ContainerBuilder.class),
                lifecycleManager,
                mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class),
                mock(DockerHostResolver.class),
                dockerClient,
                mock(PortAllocator.class),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                metadataServer,
                mock(Ec2PortForwardManager.class),
                mock(RegionResolver.class),
                mock(ContainerNetworkReachability.class),
                mock(VpcNetworkManager.class),
                mock(ContainerReachableEndpoint.class),
                namespaceHelper());
    }

    /**
     * A network helper that sets the link-local IMDS address up in any namespace, as Floci's own does, with security
     * groups not enforced: what an unprivileged instance needs before its guest relay can start.
     */
    private static SecurityGroupFirewallManager namespaceHelper() {
        SecurityGroupFirewallManager helper = mock(SecurityGroupFirewallManager.class);
        when(helper.runInNamespace(anyString(), anyString(), anyInt()))
                .thenReturn(new ContainerExec.Result(0, "", "", false));
        return helper;
    }

    /** A container on both its VPC network and the default bridge, which is what launch leaves. */
    private static InspectContainerResponse vpcAttachedInspectResponse(String vpcIp, String bridgeIp) {
        InspectContainerResponse inspect = mock(InspectContainerResponse.class);
        NetworkSettings networkSettings = mock(NetworkSettings.class);
        when(inspect.getNetworkSettings()).thenReturn(networkSettings);
        when(networkSettings.getNetworks()).thenReturn(Map.of(
                "floci-vpc-4566-us-west-2-vpc-1", new ContainerNetwork().withIpv4Address(vpcIp),
                "bridge", new ContainerNetwork().withIpv4Address(bridgeIp)));
        return inspect;
    }

    @Test
    void userDataExecutionCommandRunsScriptDirectlySoShebangIsHonored() {
        assertArrayEquals(UserDataPipeline.executionCommand(UserDataPipeline.CLOUD_INIT_OUTPUT_LOG_PATH),
                Ec2ContainerManager.userDataExecutionCommand());
    }

    @Test
    void userDataOutputSummaryRetainsBoundedTailAndReportsTruncation() throws Exception {
        Ec2ContainerManager.BoundedOutput output = new Ec2ContainerManager.BoundedOutput(8);
        output.write("0123456789".getBytes(StandardCharsets.UTF_8));

        assertEquals("(output truncated; showing last 8 bytes)\n23456789",
                Ec2ContainerManager.summarizeUserDataOutput(output));
    }

    @Test
    void userDataOutputSummaryRetainsTailAcrossFrames() throws Exception {
        Ec2ContainerManager.BoundedOutput output = new Ec2ContainerManager.BoundedOutput(8);
        output.write("1234".getBytes(StandardCharsets.UTF_8));
        output.write("567890".getBytes(StandardCharsets.UTF_8));

        assertEquals("(output truncated; showing last 8 bytes)\n34567890",
                Ec2ContainerManager.summarizeUserDataOutput(output));
    }

    @Test
    void userDataOutputSummaryPreservesOutputWithinLimit() throws Exception {
        Ec2ContainerManager.BoundedOutput output = new Ec2ContainerManager.BoundedOutput(8);
        output.write("🙂".getBytes(StandardCharsets.UTF_8));

        assertEquals("🙂", Ec2ContainerManager.summarizeUserDataOutput(output));
    }

    @Test
    void userDataOutputSummaryStartsAtUtf8CharacterBoundary() throws Exception {
        Ec2ContainerManager.BoundedOutput output = new Ec2ContainerManager.BoundedOutput(4);
        output.write("🙂YZ".getBytes(StandardCharsets.UTF_8));

        assertEquals("(output truncated; showing last 4 bytes)\nYZ",
                Ec2ContainerManager.summarizeUserDataOutput(output));
    }

    @Test
    void userDataShellScriptsPreservesRawShellScript() {
        String script = "#!/bin/bash\nset -euo pipefail\necho ready\n";

        assertEquals(List.of(script), Ec2ContainerManager.userDataShellScripts(script));
    }

    @Test
    void userDataShellScriptsExtractsMimeShellscriptPartsInOrder() {
        String userData = """
                Content-Type: multipart/mixed; boundary="==SAMPLE-CLOUD-INIT=="
                MIME-Version: 1.0

                --==SAMPLE-CLOUD-INIT==
                Content-Type: text/cloud-config; charset="us-ascii"

                #cloud-config

                --==SAMPLE-CLOUD-INIT==
                Content-Type: text/x-shellscript; charset="us-ascii"

                #!/bin/bash
                echo first

                --==SAMPLE-CLOUD-INIT==
                Content-Type: text/x-shellscript

                #!/bin/sh
                echo second

                --==SAMPLE-CLOUD-INIT==--
                """;

        assertEquals(
                List.of(
                        "#!/bin/bash\necho first\n",
                        "#!/bin/sh\necho second\n"),
                Ec2ContainerManager.userDataShellScripts(userData));
    }

    private static String gzipBase64(String plain) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(plain.getBytes(StandardCharsets.UTF_8));
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    private static final String CLOUDINIT_MULTIPART = """
            Content-Type: multipart/mixed; boundary="MIMEBOUNDARY"
            MIME-Version: 1.0

            --MIMEBOUNDARY
            Content-Disposition: attachment; filename="bastion-default-cloud-init"
            Content-Transfer-Encoding: 7bit
            Content-Type: text/x-shellscript
            Mime-Version: 1.0

            #!/bin/bash
            apt-get install -y redis-tools

            --MIMEBOUNDARY--
            """;

    @Test
    void userDataShellScriptsDecodesBase64OfGzippedCloudInit() throws Exception {
        // What data.cloudinit_config { gzip = true, base64_encode = true } renders, as it
        // reaches the launch-configuration path that stores UserData still wire-encoded.
        assertEquals(
                List.of("#!/bin/bash\napt-get install -y redis-tools\n"),
                Ec2ContainerManager.userDataShellScripts(gzipBase64(CLOUDINIT_MULTIPART)));
    }

    @Test
    void userDataShellScriptsDiscardsGzipBombRatherThanExhaustingHeap() throws Exception {
        // A highly-compressible payload well past the 10 MB decompressed cap this guards
        // against: ~50 MB of a repeated character gzips down to a few KB on the wire, so an
        // Auto Scaling launch configuration can smuggle it through in a single UserData field.
        // Without the bound, GZIPInputStream#readAllBytes materializes the full expansion in
        // the shared emulator JVM. With it, decoding gives up and no scripts are extracted.
        String bomb = "A".repeat(50 * 1024 * 1024);

        assertEquals(List.of(), Ec2ContainerManager.userDataShellScripts(gzipBase64(bomb)));
    }

    @Test
    void ec2UserDataPathsShareAggregateConcurrentDecompressionBudget() throws Exception {
        // Count the submitted work across both entry points without observing unrelated callers.
        // API decoding and guest execution share a budget of at most four active decompressions.
        int concurrentLaunches = 12;
        CountDownLatch firstFourDecompressions = new CountDownLatch(4);
        CountDownLatch fifthDecompression = new CountDownLatch(1);
        CountDownLatch releaseDecompressions = new CountDownLatch(1);
        AtomicInteger totalDecompressions = new AtomicInteger(0);
        AtomicInteger active = new AtomicInteger(0);
        AtomicInteger peakActive = new AtomicInteger(0);
        Set<Thread> observedThreads = ConcurrentHashMap.newKeySet();
        ExecutorService pool = Executors.newFixedThreadPool(concurrentLaunches, task -> {
            Thread thread = Thread.ofPlatform().unstarted(task);
            observedThreads.add(thread);
            return thread;
        });
        UserDataPipeline.userDataDecompressionTestHook = () -> {
            if (!observedThreads.contains(Thread.currentThread())) {
                return;
            }
            totalDecompressions.incrementAndGet();
            int now = active.incrementAndGet();
            peakActive.accumulateAndGet(now, Math::max);
            try {
                firstFourDecompressions.countDown();
                if (now > 4) {
                    fifthDecompression.countDown();
                }
                releaseDecompressions.await();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for concurrent decompressions", ie);
            } finally {
                active.decrementAndGet();
            }
        };

        List<List<String>> results = new CopyOnWriteArrayList<>();
        try {
            // ~9 MB of a repeated character: near the 10 MB per-payload cap, well within it.
            String nearCapPayload = "A".repeat(9 * 1024 * 1024);
            String gzipped = gzipBase64(nearCapPayload);
            // Another caller may decompress user data while this test's observer is installed.
            assertEquals(nearCapPayload, Ec2UserDataDecoder.decode(gzipped));

            List<Future<List<String>>> futures = new ArrayList<>();
            for (int i = 0; i < concurrentLaunches; i++) {
                if (i % 2 == 0) {
                    futures.add(pool.submit(() -> Ec2ContainerManager.userDataShellScripts(gzipped)));
                } else {
                    futures.add(pool.submit(() -> List.of(Ec2UserDataDecoder.decode(gzipped))));
                }
            }
            try {
                assertTrue(firstFourDecompressions.await(10, TimeUnit.SECONDS),
                        "four decompressions did not enter the shared budget concurrently");
                for (Thread thread : observedThreads) {
                    ThreadStates.awaitBlockedOrDone(thread);
                }
                assertEquals(1, fifthDecompression.getCount(),
                        "a fifth decompression entered while four held the shared budget");
            } finally {
                releaseDecompressions.countDown();
            }
            for (Future<List<String>> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
        } finally {
            releaseDecompressions.countDown();
            try {
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
            } finally {
                UserDataPipeline.userDataDecompressionTestHook = null;
            }
        }

        assertEquals(concurrentLaunches, results.size());
        assertEquals(concurrentLaunches, totalDecompressions.get());
        assertTrue(peakActive.get() <= 4,
                "peak concurrent UserData decompressions was " + peakActive.get() + ", expected <= 4");
        assertTrue(peakActive.get() >= 2,
                "test did not exercise real concurrency; peak concurrent decompressions was only "
                        + peakActive.get());
    }

    @Test
    void userDataShellScriptsDecodesPlainBase64ShellScript() {
        String script = "#!/bin/bash\necho ready\n";
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_8));

        assertEquals(List.of(script), Ec2ContainerManager.userDataShellScripts(encoded));
    }

    @Test
    void userDataShellScriptsLeavesAccidentallyBase64ShapedScriptAlone() {
        // Valid base64 by shape, but decodes to nothing cloud-init would recognise, so it must
        // be treated as the literal script it is rather than decoded into binary noise.
        String script = "#!/bin/sh\necho deadbeefdeadbeef\n";

        assertEquals(List.of(script), Ec2ContainerManager.userDataShellScripts(script));
    }

    @Test
    void userDataShellScriptsIgnoresGarbage() {
        assertTrue(Ec2ContainerManager.userDataShellScripts("not a script at all").isEmpty());
    }

    @Test
    void reachablePublicAddressReportsContainerIpWhenRoutable() {
        ContainerNetworkReachability reachability = mock(ContainerNetworkReachability.class);
        when(reachability.isContainerIpRoutable("192.168.215.2")).thenReturn(true);
        Ec2ContainerManager manager = managerWithReachability(reachability);

        Instance instance = new Instance();
        instance.setContainerBridgeIp("192.168.215.2");

        assertEquals("192.168.215.2", manager.reachablePublicAddress(instance));
        manager.exposeReachablePublicAddress(instance);
        assertEquals("192.168.215.2", instance.getPublicIpAddress());
        assertEquals("192.168.215.2", instance.getPublicDnsName());
    }

    @Test
    void reachablePublicAddressFallsBackToLoopbackWhenContainerNetworkIsUnroutable() {
        ContainerNetworkReachability reachability = mock(ContainerNetworkReachability.class);
        when(reachability.isContainerIpRoutable("192.168.215.2")).thenReturn(false);
        Ec2ContainerManager manager = managerWithReachability(reachability);

        Instance instance = new Instance();
        instance.setContainerBridgeIp("192.168.215.2");

        assertEquals("127.0.0.1", manager.reachablePublicAddress(instance));
        manager.exposeReachablePublicAddress(instance);
        assertEquals("127.0.0.1", instance.getPublicIpAddress());
        assertEquals("localhost", instance.getPublicDnsName());
    }

    @Test
    void reachablePublicAddressIsNullBeforeAContainerExists() {
        Ec2ContainerManager manager = managerWithReachability(mock(ContainerNetworkReachability.class));

        assertNull(manager.reachablePublicAddress(new Instance()));
        assertNull(manager.reachablePublicAddress(null));
    }

    @Test
    void reachablePublicAddressReportsTheServiceNetworkAddressWhenEnabledInAContainer() {
        DockerClient docker = guestDocker("172.20.0.9", null);
        Ec2ContainerManager manager = managerOnServiceNetwork(true, true, docker);
        Instance instance = serviceNetworkInstance();

        manager.refreshServiceNetworkIp(instance);

        assertEquals("172.20.0.9", instance.getServiceNetworkIp());
        assertEquals("172.20.0.9", manager.reachablePublicAddress(instance));
    }

    @Test
    void reachablePublicAddressReportsTheRecordedAddressWithoutAskingDocker() {
        DockerClient docker = guestDocker("172.20.0.9", null);
        Ec2ContainerManager manager = managerOnServiceNetwork(true, true, docker);
        Instance instance = serviceNetworkInstance();
        manager.refreshServiceNetworkIp(instance);

        manager.reachablePublicAddress(instance);
        manager.reachablePublicAddress(instance);

        verify(docker, times(1)).inspectContainerCmd(TEST_CONTAINER_ID);
    }

    @Test
    void aFailedLookupIsRetriedInTheBackgroundByTheNextAddressRead() {
        DockerClient docker = guestDocker("172.20.0.9", null);
        InspectContainerResponse guest = docker.inspectContainerCmd(TEST_CONTAINER_ID).exec();
        when(docker.inspectContainerCmd(TEST_CONTAINER_ID).exec())
                .thenThrow(new IllegalStateException("daemon busy")).thenReturn(guest);
        ExecutorService launchExecutor = mock(ExecutorService.class);
        ExecutorService retryExecutor = mock(ExecutorService.class);
        List<Runnable> tasks = new ArrayList<>();
        doAnswer(invocation -> tasks.add(invocation.getArgument(0))).when(retryExecutor).execute(any(Runnable.class));
        Ec2ContainerManager manager = managerOnServiceNetwork(true, true, docker, launchExecutor, retryExecutor);
        Instance instance = serviceNetworkInstance();
        manager.refreshServiceNetworkIp(instance);
        clearInvocations(docker);

        assertEquals("127.0.0.1", manager.reachablePublicAddress(instance));
        assertEquals("127.0.0.1", manager.reachablePublicAddress(instance));
        verify(docker, never()).inspectContainerCmd(anyString());
        assertEquals(1, tasks.size());

        tasks.getFirst().run();

        assertEquals("172.20.0.9", manager.reachablePublicAddress(instance));
        assertEquals(1, tasks.size());
        // Never on the launch pool, whose blocking backpressure could stall the workers behind it.
        verify(launchExecutor, never()).execute(any(Runnable.class));
        verify(launchExecutor, never()).submit(any(Runnable.class));
    }

    @Test
    void aLookupThatOutlivesAContainerReplacementDoesNotOverwriteTheNewAddress() throws Exception {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        InspectContainerResponse oldGuest = inspectWithNetworks(
                Map.of("floci-net", new ContainerNetwork().withIpv4Address("172.20.0.9")));
        InspectContainerResponse newGuest = inspectWithNetworks(
                Map.of("floci-net", new ContainerNetwork().withIpv4Address("172.20.0.21")));
        PausedLookup stale = PausedLookup.onInspect(docker, "old-container", oldGuest, oldGuest);
        when(docker.inspectContainerCmd("new-container").exec()).thenReturn(newGuest);
        Ec2ContainerManager manager = managerOnServiceNetwork(true, true, docker);
        Instance instance = serviceNetworkInstance();
        instance.setDockerContainerId("old-container");

        stale.start(manager, instance);
        synchronized (instance) {
            instance.setDockerContainerId("new-container");
        }
        manager.refreshServiceNetworkIp(instance);
        stale.finish();

        assertEquals("172.20.0.21", instance.getServiceNetworkIp());
        assertEquals("172.20.0.21", manager.reachablePublicAddress(instance));
    }

    @Test
    void aLookupThatOutlivesAStopAndStartDoesNotOverwriteTheNewAddress() throws Exception {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        // A start keeps the container, so both lookups inspect the same id.
        InspectContainerResponse beforeStop = inspectWithNetworks(
                Map.of("floci-net", new ContainerNetwork().withIpv4Address("172.20.0.9")));
        InspectContainerResponse afterStart = inspectWithNetworks(
                Map.of("floci-net", new ContainerNetwork().withIpv4Address("172.20.0.33")));
        PausedLookup stale = PausedLookup.onInspect(docker, TEST_CONTAINER_ID, beforeStop, afterStart);
        Ec2ContainerManager manager = managerOnServiceNetwork(true, true, docker);
        Instance instance = serviceNetworkInstance();

        stale.start(manager, instance);
        manager.refreshServiceNetworkIp(instance);
        stale.finish();

        assertEquals("172.20.0.33", instance.getServiceNetworkIp());
        assertEquals("172.20.0.33", manager.reachablePublicAddress(instance));
    }

    @Test
    void terminationDropsTheLookupStateAndALaterLookupLeavesNone() {
        DockerClient docker = guestDocker("172.20.0.9", null);
        Ec2ContainerManager manager = managerOnServiceNetwork(true, true, docker);
        Instance instance = serviceNetworkInstance();
        manager.refreshServiceNetworkIp(instance);
        assertTrue(manager.hasServiceNetworkLookupStateForTest(instance.getInstanceId()));

        manager.terminate(instance, null);
        clearInvocations(docker);
        // A retry queued before the teardown runs after it.
        manager.refreshServiceNetworkIp(instance);

        assertFalse(manager.hasServiceNetworkLookupStateForTest(instance.getInstanceId()));
        verify(docker, never()).inspectContainerCmd(anyString());
    }

    @Test
    void aLookupInFlightDuringTeardownCannotRestoreTheAddress() throws Exception {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        InspectContainerResponse guest = inspectWithNetworks(
                Map.of("floci-net", new ContainerNetwork().withIpv4Address("172.20.0.9")));
        PausedLookup stale = PausedLookup.onInspect(docker, TEST_CONTAINER_ID, guest, guest);
        Ec2ContainerManager manager = managerOnServiceNetwork(true, true, docker);
        Instance instance = serviceNetworkInstance();
        instance.setState(InstanceState.pending());

        stale.start(manager, instance);
        assertTrue(manager.cancelLaunch(instance));
        stale.finish();

        assertNull(instance.getDockerContainerId());
        assertNull(instance.getServiceNetworkIp());
    }

    @Test
    void aProtectedGuestReportsItsFirewallHelpersServiceNetworkAddress() {
        DockerClient docker = guestDocker(null, "172.20.0.11");
        Ec2ContainerManager manager = managerOnServiceNetwork(true, true, docker);
        Instance instance = serviceNetworkInstance();

        manager.refreshServiceNetworkIp(instance);

        assertEquals("172.20.0.11", manager.reachablePublicAddress(instance));
    }

    @Test
    void reachablePublicAddressIgnoresTheServiceNetworkWhenDisabled() {
        DockerClient docker = guestDocker("172.20.0.9", null);
        Ec2ContainerManager manager = managerOnServiceNetwork(false, true, docker);
        Instance instance = serviceNetworkInstance();

        manager.refreshServiceNetworkIp(instance);

        assertNull(instance.getServiceNetworkIp());
        assertEquals("127.0.0.1", manager.reachablePublicAddress(instance));
        verify(docker, never()).inspectContainerCmd(anyString());
    }

    @Test
    void reachablePublicAddressIgnoresTheServiceNetworkWhenFlociRunsOnTheHost() {
        DockerClient docker = guestDocker("172.20.0.9", null);
        Ec2ContainerManager manager = managerOnServiceNetwork(true, false, docker);
        Instance instance = serviceNetworkInstance();

        manager.refreshServiceNetworkIp(instance);

        assertEquals("127.0.0.1", manager.reachablePublicAddress(instance));
    }

    @Test
    void reachablePublicAddressFallsBackWhenTheInstanceIsNotOnTheServiceNetwork() {
        DockerClient docker = guestDocker(null, null);
        Ec2ContainerManager manager = managerOnServiceNetwork(true, true, docker);
        Instance instance = serviceNetworkInstance();

        manager.refreshServiceNetworkIp(instance);

        assertEquals("127.0.0.1", manager.reachablePublicAddress(instance));
    }

    /**
     * A service-network lookup held inside its first Docker inspect of one container, so a test can
     * replace, restart or tear the instance down underneath it. That inspect answers {@code first}
     * once released; later inspects of the container answer {@code later} at once.
     */
    private static final class PausedLookup {
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private Thread lookup;

        static PausedLookup onInspect(DockerClient docker, String containerId,
                                      InspectContainerResponse first, InspectContainerResponse later) {
            PausedLookup paused = new PausedLookup();
            AtomicBoolean firstInspect = new AtomicBoolean(true);
            when(docker.inspectContainerCmd(containerId).exec()).thenAnswer(invocation -> {
                if (firstInspect.getAndSet(false)) {
                    paused.started.countDown();
                    paused.release.await(5, TimeUnit.SECONDS);
                    return first;
                }
                return later;
            });
            return paused;
        }

        /** Starts the lookup and returns once it is held inside the inspect. */
        void start(Ec2ContainerManager manager, Instance instance) throws InterruptedException {
            lookup = Thread.ofVirtual().start(() -> manager.refreshServiceNetworkIp(instance));
            assertTrue(started.await(5, TimeUnit.SECONDS));
        }

        /** Lets the held inspect answer and waits for the lookup to finish. */
        void finish() throws InterruptedException {
            release.countDown();
            lookup.join(Duration.ofSeconds(5));
            assertFalse(lookup.isAlive());
        }
    }

    private static Instance serviceNetworkInstance() {
        Instance instance = new Instance();
        instance.setInstanceId("i-service-network");
        instance.setDockerContainerId(TEST_CONTAINER_ID);
        instance.setContainerBridgeIp("172.17.0.4");
        return instance;
    }

    /**
     * A daemon whose guest container sits on the bridge, unroutable from the host, and on Floci's
     * own network {@code floci-net} at {@code guestIp} when that is not null. With a
     * {@code helperIp}, the guest instead joins a firewall helper's namespace, as a security-group
     * protected guest does, and the helper is on {@code floci-net} at that address.
     */
    private static DockerClient guestDocker(String guestIp, String helperIp) {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        Map<String, ContainerNetwork> guestNetworks = new LinkedHashMap<>();
        if (helperIp == null) {
            guestNetworks.put("bridge", new ContainerNetwork().withIpv4Address("172.17.0.4"));
        }
        if (guestIp != null) {
            guestNetworks.put("floci-net", new ContainerNetwork().withIpv4Address(guestIp));
        }
        InspectContainerResponse guest = inspectWithNetworks(guestNetworks);
        if (helperIp != null) {
            HostConfig hostConfig = mock(HostConfig.class);
            when(hostConfig.getNetworkMode()).thenReturn("container:helper-1");
            when(guest.getHostConfig()).thenReturn(hostConfig);
            InspectContainerResponse helper = inspectWithNetworks(Map.of(
                    "bridge", new ContainerNetwork().withIpv4Address("172.17.0.5"),
                    "floci-net", new ContainerNetwork().withIpv4Address(helperIp)));
            when(docker.inspectContainerCmd("helper-1").exec()).thenReturn(helper);
        }
        when(docker.inspectContainerCmd(TEST_CONTAINER_ID).exec()).thenReturn(guest);
        clearInvocations(docker);
        return docker;
    }

    private static InspectContainerResponse inspectWithNetworks(Map<String, ContainerNetwork> networks) {
        InspectContainerResponse inspect = mock(InspectContainerResponse.class);
        NetworkSettings settings = mock(NetworkSettings.class);
        when(inspect.getNetworkSettings()).thenReturn(settings);
        when(settings.getNetworks()).thenReturn(networks);
        return inspect;
    }

    private static Ec2ContainerManager managerOnServiceNetwork(boolean enabled, boolean inContainer,
                                                               DockerClient docker) {
        return managerOnServiceNetwork(enabled, inContainer, docker, mock(ExecutorService.class),
                mock(ExecutorService.class));
    }

    /** A manager on {@code docker} whose bridge addresses are unroutable from the host. */
    private static Ec2ContainerManager managerOnServiceNetwork(boolean enabled, boolean inContainer,
                                                               DockerClient docker, ExecutorService executor,
                                                               ExecutorService retryExecutor) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ec2().publicIpFromServiceNetwork()).thenReturn(enabled);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(inContainer);
        ContainerBuilder builder = mock(ContainerBuilder.class);
        when(builder.resolveDockerNetwork(Optional.empty())).thenReturn(Optional.of("floci-net"));

        return new Ec2ContainerManager(
                builder,
                mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class),
                detector,
                mock(DockerHostResolver.class),
                docker,
                mock(PortAllocator.class),
                config,
                mock(Ec2MetadataServer.class),
                mock(Ec2PortForwardManager.class),
                mock(RegionResolver.class),
                mock(ContainerNetworkReachability.class),
                mock(VpcNetworkManager.class),
                mock(ContainerReachableEndpoint.class),
                new Ec2InstanceTypeCatalog(),
                executor,
                retryExecutor,
                Duration.ofSeconds(5));
    }

    @Test
    void readSshHostKeysReturnsTheGuestsHostKeys() {
        DockerClient docker = mock(DockerClient.class);
        String keys = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAII0fBPBUZHaEOBc2mySfmI5btu4mkvFfNRujmF7RH2fj root@guest\n";
        ContainerExecStubs.completeEveryExec(docker, TEST_CONTAINER_ID, 0L, keys, "");

        Ec2ContainerManager manager = managerWith(mock(ContainerLifecycleManager.class), docker,
                mock(Ec2MetadataServer.class));

        assertEquals(keys, manager.readSshHostKeys(TEST_CONTAINER_ID));
    }

    @Test
    void readSshHostKeysIgnoresOutputBeyondWhatHostKeysCanTake() {
        DockerClient docker = mock(DockerClient.class);
        String planted = "x".repeat(Ec2ContainerManager.SSH_HOST_KEYS_MAX_BYTES + 1);
        ContainerExecStubs.completeEveryExec(docker, TEST_CONTAINER_ID, 0L, planted, "");

        Ec2ContainerManager manager = managerWith(mock(ContainerLifecycleManager.class), docker,
                mock(Ec2MetadataServer.class));

        assertEquals("", manager.readSshHostKeys(TEST_CONTAINER_ID));
    }

    private static Ec2ContainerManager managerWithReachability(ContainerNetworkReachability reachability) {
        return new Ec2ContainerManager(
                mock(ContainerBuilder.class),
                mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class),
                mock(DockerHostResolver.class),
                mock(DockerClient.class),
                mock(PortAllocator.class),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                mock(Ec2MetadataServer.class),
                mock(Ec2PortForwardManager.class),
                mock(RegionResolver.class),
                reachability,
                mock(VpcNetworkManager.class),
                mock(ContainerReachableEndpoint.class));
    }

    @Test
    void userDataShellScriptsIgnoresCloudConfigWithoutShellscript() {
        String userData = """
                Content-Type: multipart/mixed; boundary=cloudinit
                MIME-Version: 1.0

                --cloudinit
                Content-Type: text/cloud-config

                #cloud-config

                --cloudinit--
                """;

        assertTrue(Ec2ContainerManager.userDataShellScripts(userData).isEmpty());
    }

    @Test
    void launchReturnsTheLeaseWhenTheContainerNeverJoinsTheVpcNetwork() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 2;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        InspectContainerResponse noIp = inspectResponse(null);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(noIp);
        // attach() returns empty: nothing holds the address, and the instance is about to start
        // reporting its bridge address instead, so the lease is no longer findable from it.

        Instance instance = leasedInstance("i-noattach");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "terminated".equals(instance.getState().getName()), Duration.ofSeconds(2));
        verify(harness.vpcNetworkManager, timeout(2000).atLeastOnce())
                .releasePrivateIp(null, "us-west-2", "subnet-lease", "10.0.1.10");
    }

    @Test
    void launchReturnsTheLeaseWhenTheLaunchThrows() throws Exception {
        LaunchHarness harness = launchHarness();
        when(harness.builder.build()).thenThrow(new IllegalStateException("daemon went away"));

        Instance instance = leasedInstance("i-throws");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "terminated".equals(instance.getState().getName()), Duration.ofSeconds(2));
        // Detach before release: Docker holds the address while the endpoint stands, so handing it
        // to the next launch before disconnecting would have the daemon refuse it.
        verify(harness.vpcNetworkManager, timeout(2000)).detach(null, "us-west-2", "vpc-lease", null);
        verify(harness.vpcNetworkManager, timeout(2000))
                .releasePrivateIp(null, "us-west-2", "subnet-lease", "10.0.1.10");
    }

    /**
     * The instance's IMDS proxy dials Floci's address on the VPC network the launch joined it to, not the docker host
     * override: nodeadm reads its NodeConfig through it on first boot.
     */
    @Test
    void launchPointsTheImdsProxyAtFlocisAddressOnTheVpcNetworkItJoined() throws Exception {
        LaunchHarness harness = launchHarness();
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        onVpcNetwork(harness);
        when(harness.dockerHostResolver.attachedAddressOn("floci-vpc-4566-us-west-2-vpc-1"))
                .thenReturn(Optional.of("10.0.1.2"));

        harness.manager.launch(leasedInstance("i-imds-vpc"), "ubuntu:24.04", null, "us-west-2");

        String[] proxyStart = Ec2ContainerManager.metadataRelayStartCommand("10.0.1.2", 9169, true);
        awaitUntil(() -> harness.executedCommands.stream().anyMatch(cmd -> Arrays.equals(cmd, proxyStart)),
                Duration.ofSeconds(5));
    }

    private static Instance leasedInstance(String instanceId) {
        Instance instance = instance(instanceId);
        instance.setRegion("us-west-2");
        instance.setVpcId("vpc-lease");
        instance.setSubnetId("subnet-lease");
        instance.setPrivateIpAddress("10.0.1.10");
        return instance;
    }

    @Test
    void launchInstanceUserDataStreamToCloudWatch() throws Exception {
        LaunchHarness harness = launchHarness();
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));

        // manually set up container bridge IP
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse response = inspectResponse("192.168.215.42");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);

        String instanceId = "i-userdatacloudwatch";
        Instance instance = instance(instanceId);
        instance.setUserData("""
                #!/bin/bash
                echo test
                """);
        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");
        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));

        verify(harness.logStreamer, timeout(2000)).streamToCloudWatchLogs(
            any(String.class), any(String.class), eq("us-west-2"), eq(TEST_USER_DATA_OUTPUT)
        );
        // The script's output holds its connection for as long as it runs, so it uses the streaming pool.
        verify(harness.streamingDockerClient).execStartCmd("userdata-exec");
        verify(harness.dockerClient, never()).execStartCmd("userdata-exec");
    }

    @Test
    void launchRunsItsStartedHookBeforeTheInstanceIsRunningAndBeforeUserData() throws Exception {
        LaunchHarness harness = launchHarness();
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse response = inspectResponse("192.168.215.42");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);
        Instance instance = instance("i-startedhook");
        instance.setUserData("""
                #!/bin/bash
                test -b /dev/sdf
                """);
        List<String> events = new CopyOnWriteArrayList<>();

        harness.manager.launch(instance, ResolvedAmiImage.minimal("ubuntu:24.04"), null, "us-west-2",
                Ec2PortForwardManager.DesiredPorts.NONE, List.of(), Map.of(), () -> events.add(
                        "hook while " + instance.getState().getName() + ", user data started: "
                                + mockingDetails(harness.streamingDockerClient).getInvocations().stream()
                                .anyMatch(call -> call.getMethod().getName().equals("execStartCmd"))));

        verify(harness.streamingDockerClient, timeout(2000)).execStartCmd("userdata-exec");
        assertEquals(List.of("hook while pending, user data started: false"), events);
    }

    @Test
    void aGuestThatShutsDownWhileRunningIsReported() throws Exception {
        LaunchHarness harness = launchHarness();
        List<ResultCallback<WaitResponse>> exitWatches = stubExitWatches(harness);
        List<Instance> shutDown = new CopyOnWriteArrayList<>();
        harness.manager.setGuestShutdownHandler(shutDown::add);
        Instance instance = launchRunningInstance(harness, "i-guesthalt", exitWatches);

        when(harness.lifecycleManager.probeContainer(TEST_CONTAINER_ID)).thenReturn(ContainerLiveness.NOT_RUNNING);
        exitWatches.getLast().onNext(exitStatus(130));

        assertEquals(List.of(instance), shutDown);
    }

    @Test
    void aGuestShutdownIsReportedWhenDockerAnswersOnlyOnASecondCheck() throws Exception {
        LaunchHarness harness = launchHarness();
        List<ResultCallback<WaitResponse>> exitWatches = stubExitWatches(harness);
        List<Instance> shutDown = new CopyOnWriteArrayList<>();
        harness.manager.setGuestShutdownHandler(shutDown::add);
        Instance instance = launchRunningInstance(harness, "i-flakyprobe", exitWatches);

        when(harness.lifecycleManager.probeContainer(TEST_CONTAINER_ID))
                .thenReturn(ContainerLiveness.UNKNOWN, ContainerLiveness.NOT_RUNNING);
        exitWatches.getLast().onNext(exitStatus(130));

        assertEquals(List.of(instance), shutDown);
    }

    @Test
    void aGuestThatShutsDownAfterAStartIsReported() throws Exception {
        LaunchHarness harness = launchHarness();
        List<ResultCallback<WaitResponse>> exitWatches = stubExitWatches(harness);
        List<Instance> shutDown = new CopyOnWriteArrayList<>();
        harness.manager.setGuestShutdownHandler(shutDown::add);
        when(harness.dockerClient.stopContainerCmd(TEST_CONTAINER_ID)).thenReturn(mock(StopContainerCmd.class, RETURNS_SELF));
        when(harness.dockerClient.startContainerCmd(TEST_CONTAINER_ID)).thenReturn(mock(StartContainerCmd.class));
        Instance instance = launchRunningInstance(harness, "i-restarted", exitWatches);
        harness.manager.stop(instance);
        awaitUntil(() -> "stopped".equals(instance.getState().getName()), Duration.ofSeconds(5));

        harness.manager.start(instance);
        awaitUntil(() -> exitWatches.size() == 2, Duration.ofSeconds(5));
        when(harness.lifecycleManager.probeContainer(TEST_CONTAINER_ID)).thenReturn(ContainerLiveness.NOT_RUNNING);
        exitWatches.getLast().onNext(exitStatus(130));

        assertEquals(List.of(instance), shutDown);
    }

    @Test
    void aRebootIsNotReportedAsAGuestShutdown() throws Exception {
        LaunchHarness harness = launchHarness();
        List<ResultCallback<WaitResponse>> exitWatches = stubExitWatches(harness);
        List<Instance> shutDown = new CopyOnWriteArrayList<>();
        harness.manager.setGuestShutdownHandler(shutDown::add);
        AtomicReference<ContainerLiveness> liveness = stubLiveness(harness);
        RestartContainerCmd restart = mock(RestartContainerCmd.class, RETURNS_SELF);
        when(harness.dockerClient.restartContainerCmd(TEST_CONTAINER_ID)).thenReturn(restart);
        when(restart.exec()).thenAnswer(invocation -> {
            liveness.set(ContainerLiveness.NOT_RUNNING);
            exitWatches.getFirst().onNext(exitStatus(0));
            liveness.set(ContainerLiveness.RUNNING);
            return null;
        });

        Instance instance = launchRunningInstance(harness, "i-reboot", exitWatches);

        harness.manager.reboot(instance);
        awaitUntil(() -> exitWatches.size() == 2, Duration.ofSeconds(5));
        liveness.set(ContainerLiveness.NOT_RUNNING);
        exitWatches.getLast().onNext(exitStatus(130));

        assertEquals(1, shutDown.size(), "only the exit after the reboot is the guest's");
    }

    @ParameterizedTest
    @CsvSource({
            "NOT_RUNNING, , , false",
            "NOT_RUNNING, 2026-01-01T00:00:00Z, 2026-01-01T00:00:00Z, false",
            "NOT_RUNNING, 2026-01-01T00:00:00Z, 2026-01-01T00:01:00Z, true",
            "RUNNING, , , false",
            "RUNNING, 2026-01-01T00:00:00Z, 2026-01-01T00:01:00Z, true",
            "UNKNOWN, , , false"
    })
    void aFailedRebootReportsOnlyAnExitThatMayBelongToANewGuest(
            ContainerLiveness afterError, String previousStart, String latestStart, boolean expectNewWatch)
            throws Exception {
        try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
            LaunchHarness harness = launchHarness(worker, Duration.ofMinutes(30));
            List<ResultCallback<WaitResponse>> watches = stubExitWatches(harness);
            List<Instance> shutDown = new CopyOnWriteArrayList<>();
            harness.manager.setGuestShutdownHandler(shutDown::add);
            AtomicReference<ContainerLiveness> liveness = failRestartWithLiveness(harness, afterError);
            InspectContainerResponse response = inspectResponse("192.168.215.42");
            InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
            when(response.getState()).thenReturn(state);
            when(state.getStartedAt()).thenReturn(previousStart, latestStart);
            Boolean running = switch (afterError) {
                case RUNNING -> true;
                case NOT_RUNNING -> false;
                case UNKNOWN -> null;
            };
            when(state.getRunning()).thenReturn(running);
            Instance instance = launchRunningInstance(harness, "i-failed-reboot", watches, response);

            harness.manager.reboot(instance);
            // The same worker reads the watch count after the reboot task finishes.
            int watchCount = worker.submit(watches::size).get(5, TimeUnit.SECONDS);
            liveness.set(ContainerLiveness.NOT_RUNNING);
            if (expectNewWatch) {
                watches.getFirst().onNext(exitStatus(137));
                assertTrue(shutDown.isEmpty(), "a late callback from the old guest must be ignored");
            }
            watches.getLast().onNext(exitStatus(137));

            assertEquals(expectNewWatch ? List.of(instance) : List.of(), shutDown);
            assertEquals(expectNewWatch ? 2 : 1, watchCount);
        }
    }

    @ParameterizedTest
    @EnumSource(ContainerLiveness.class)
    void aLateRestartIsWatchedEvenIfTheOldGuestIsStillRunningOrInspectionFails(
            ContainerLiveness firstInspection) throws Exception {
        try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
            LaunchHarness harness = launchHarness(worker, Duration.ofMinutes(30));
            List<ResultCallback<WaitResponse>> watches = stubExitWatches(harness);
            List<Instance> shutDown = new CopyOnWriteArrayList<>();
            harness.manager.setGuestShutdownHandler(shutDown::add);
            AtomicReference<ContainerLiveness> liveness = stubLiveness(harness);
            AtomicReference<String> startedAt = new AtomicReference<>("2026-01-01T00:00:00Z");
            AtomicBoolean failNextInspect = new AtomicBoolean();
            InspectContainerResponse response = inspectResponse("192.168.215.42");
            InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
            when(response.getState()).thenReturn(state);
            when(state.getStartedAt()).thenAnswer(call -> startedAt.get());
            when(state.getRunning()).thenAnswer(call -> liveness.get() == ContainerLiveness.RUNNING);
            InspectContainerCmd inspect = mock(InspectContainerCmd.class);
            when(inspect.exec()).thenAnswer(call -> {
                if (failNextInspect.getAndSet(false)) {
                    throw new DockerException("temporarily unavailable", 503);
                }
                return response;
            });
            RestartContainerCmd restart = mock(RestartContainerCmd.class, RETURNS_SELF);
            when(harness.dockerClient.restartContainerCmd(TEST_CONTAINER_ID)).thenReturn(restart);
            when(restart.exec()).thenAnswer(call -> {
                if (firstInspection != ContainerLiveness.RUNNING) {
                    liveness.set(ContainerLiveness.NOT_RUNNING);
                    watches.getFirst().onNext(exitStatus(137));
                }
                failNextInspect.set(firstInspection == ContainerLiveness.UNKNOWN);
                throw new IllegalStateException("Docker restart reply lost");
            });
            Instance instance = launchRunningInstance(harness, "i-late-reboot", watches, inspect);

            harness.manager.reboot(instance);
            assertEquals(1, worker.submit(watches::size).get(5, TimeUnit.SECONDS));
            if (firstInspection == ContainerLiveness.RUNNING) {
                liveness.set(ContainerLiveness.NOT_RUNNING);
                watches.getFirst().onNext(exitStatus(137));
            }
            assertTrue(shutDown.isEmpty(), "the API reboot stopped the old guest");
            // The new guest can start and exit between two inspections.
            startedAt.set("2026-01-01T00:01:00Z");
            awaitUntil(() -> watches.size() == 2, Duration.ofSeconds(5));
            watches.getLast().onNext(exitStatus(0));
            assertEquals(List.of(instance), shutDown);
        }
    }

    @Test
    void aFailedRestartThatLeavesTheSameGuestRunningWatchesItAfterTheGracePeriod() throws Exception {
        try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
            MutableClock clock = new MutableClock();
            LaunchHarness harness = launchHarness(worker, Duration.ofMinutes(30), namespaceHelper(), clock);
            List<ResultCallback<WaitResponse>> watches = stubExitWatches(harness);
            List<Instance> shutDown = new CopyOnWriteArrayList<>();
            harness.manager.setGuestShutdownHandler(shutDown::add);
            AtomicReference<ContainerLiveness> liveness = failRestartWithLiveness(harness, ContainerLiveness.RUNNING);
            InspectContainerResponse response = inspectResponse("192.168.215.42");
            InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
            when(response.getState()).thenReturn(state);
            when(state.getStartedAt()).thenReturn("2026-01-01T00:00:00Z");
            when(state.getRunning()).thenReturn(true);
            Instance instance = launchRunningInstance(harness, "i-reboot-rejected", watches, response);

            harness.manager.reboot(instance);
            assertEquals(1, worker.submit(watches::size).get(5, TimeUnit.SECONDS));
            clock.advance(Duration.ofSeconds(9));
            clearInvocations(state);
            // A second inspection means the first poll finished with the clock still before the deadline.
            verify(state, timeout(5000).atLeast(2)).getStartedAt();
            assertEquals(1, watches.size());

            clock.advance(Duration.ofSeconds(1));
            awaitUntil(() -> watches.size() == 2, Duration.ofSeconds(5));

            liveness.set(ContainerLiveness.NOT_RUNNING);
            watches.getLast().onNext(exitStatus(0));
            assertEquals(List.of(instance), shutDown);
        }
    }

    private static AtomicReference<ContainerLiveness> failRestartWithLiveness(
            LaunchHarness harness, ContainerLiveness afterError) {
        AtomicReference<ContainerLiveness> liveness = stubLiveness(harness);
        RestartContainerCmd restart = mock(RestartContainerCmd.class, RETURNS_SELF);
        when(harness.dockerClient.restartContainerCmd(TEST_CONTAINER_ID)).thenReturn(restart);
        when(restart.exec()).thenAnswer(invocation -> {
            liveness.set(afterError);
            throw new IllegalStateException("Docker restart failed");
        });
        return liveness;
    }

    /** A reboot restarts the container, which ends the sshd the launch started; it is started again. */
    @Test
    void aRebootStartsSshdAgainInAMinimalGuest() throws Exception {
        LaunchHarness harness = launchHarness();
        List<ResultCallback<WaitResponse>> exitWatches = stubExitWatches(harness);
        when(harness.dockerClient.restartContainerCmd(TEST_CONTAINER_ID))
                .thenReturn(mock(RestartContainerCmd.class, RETURNS_SELF));
        Instance instance = launchRunningInstance(harness, "i-reboot-sshd", exitWatches);
        awaitUntil(() -> sshdStarts(harness.executedCommands()) == 1, Duration.ofSeconds(5));

        harness.manager.reboot(instance);

        awaitUntil(() -> sshdStarts(harness.executedCommands()) == 2, Duration.ofSeconds(5));
    }

    /** A reboot gives the container a new namespace without its link-local IMDS address; the endpoint comes back. */
    @Test
    void aRebootSetsTheImdsEndpointUpAgain() throws Exception {
        LaunchHarness harness = launchHarness();
        List<ResultCallback<WaitResponse>> exitWatches = stubExitWatches(harness);
        when(harness.dockerClient.restartContainerCmd(TEST_CONTAINER_ID))
                .thenReturn(mock(RestartContainerCmd.class, RETURNS_SELF));
        Instance instance = launchRunningInstance(harness, "i-reboot-imds", exitWatches);
        awaitUntil(() -> imdsSetups(harness.executedCommands()) == 1, Duration.ofSeconds(5));

        harness.manager.reboot(instance);

        awaitUntil(() -> imdsSetups(harness.executedCommands()) == 2, Duration.ofSeconds(5));
        verify(harness.metadataServer, timeout(2000).times(2))
                .registerContainer("192.168.215.42", "i-reboot-imds", instance);
    }

    private static long imdsSetups(List<String[]> commands) {
        return commands.stream()
                .filter(cmd -> Arrays.equals(cmd, Ec2ContainerManager.metadataRelayInstallCommand())).count();
    }

    private static long sshdStarts(List<String[]> commands) {
        return commands.stream().filter(cmd -> Arrays.equals(cmd, new String[]{"/usr/sbin/sshd"})).count();
    }

    /** The namespace that held the instance's routes goes before the container restarts, and a new one comes up. */
    @Test
    void aRebootTellsTheNamespaceListenerBeforeTheRestartAndAfterIt() throws Exception {
        LaunchHarness harness = launchHarness();
        List<ResultCallback<WaitResponse>> exitWatches = stubExitWatches(harness);
        List<String> events = new CopyOnWriteArrayList<>();
        harness.manager.setNamespaceListener(new Ec2ContainerManager.NamespaceListener() {
            @Override
            public void namespaceReady(Instance instance, boolean mayHoldRoutes) {
                events.add("ready");
            }

            @Override
            public void namespaceGone(Instance instance) {
                events.add("gone");
            }

            @Override
            public void namespaceRestarting(Instance instance) {
                events.add("restarting");
            }
        });
        RestartContainerCmd restart = mock(RestartContainerCmd.class, RETURNS_SELF);
        when(harness.dockerClient.restartContainerCmd(TEST_CONTAINER_ID)).thenReturn(restart);
        when(restart.exec()).thenAnswer(invocation -> {
            events.add("restart");
            return null;
        });
        Instance instance = launchRunningInstance(harness, "i-reboot-namespace", exitWatches);
        awaitUntil(() -> events.contains("ready"), Duration.ofSeconds(5));
        events.clear();

        harness.manager.reboot(instance);
        awaitUntil(() -> events.contains("ready"), Duration.ofSeconds(5));

        assertEquals(List.of("restarting", "restart", "ready"), events);
    }

    @Test
    void aRebootRequestedWhileAnotherRunsIsNotReportedAsAGuestShutdown() throws Exception {
        LaunchHarness harness = launchHarness();
        List<ResultCallback<WaitResponse>> exitWatches = stubExitWatches(harness);
        List<Instance> shutDown = new CopyOnWriteArrayList<>();
        harness.manager.setGuestShutdownHandler(shutDown::add);
        AtomicReference<ContainerLiveness> liveness = stubLiveness(harness);
        RestartContainerCmd restart = mock(RestartContainerCmd.class, RETURNS_SELF);
        when(harness.dockerClient.restartContainerCmd(TEST_CONTAINER_ID)).thenReturn(restart);
        CountDownLatch firstRestartMayFinish = new CountDownLatch(1);
        AtomicInteger restarts = new AtomicInteger();
        when(restart.exec()).thenAnswer(invocation -> {
            if (restarts.incrementAndGet() == 1) {
                firstRestartMayFinish.await();
                return null;
            }
            // The second restart's exit reaches the watch the first reboot re-armed.
            awaitUntil(() -> exitWatches.size() >= 2, Duration.ofSeconds(5));
            liveness.set(ContainerLiveness.NOT_RUNNING);
            exitWatches.getLast().onNext(exitStatus(0));
            liveness.set(ContainerLiveness.RUNNING);
            return null;
        });

        Instance instance = launchRunningInstance(harness, "i-tworeboots", exitWatches);

        harness.manager.reboot(instance);
        awaitUntil(() -> restarts.get() == 1, Duration.ofSeconds(5));
        harness.manager.reboot(instance);
        firstRestartMayFinish.countDown();
        awaitUntil(() -> exitWatches.size() == 3, Duration.ofSeconds(10));

        assertEquals(List.of(), shutDown);
    }

    @Test
    void anExitAfterAStopThroughFlociIsNotReportedAsAGuestShutdown() throws Exception {
        LaunchHarness harness = launchHarness();
        List<ResultCallback<WaitResponse>> exitWatches = stubExitWatches(harness);
        List<Instance> shutDown = new CopyOnWriteArrayList<>();
        harness.manager.setGuestShutdownHandler(shutDown::add);
        when(harness.dockerClient.stopContainerCmd(TEST_CONTAINER_ID)).thenReturn(mock(StopContainerCmd.class, RETURNS_SELF));
        Instance instance = launchRunningInstance(harness, "i-apistop", exitWatches);

        harness.manager.stop(instance);
        when(harness.lifecycleManager.probeContainer(TEST_CONTAINER_ID)).thenReturn(ContainerLiveness.NOT_RUNNING);
        exitWatches.getLast().onNext(exitStatus(0));

        assertEquals(List.of(), shutDown);
    }

    @Test
    void anExitWhileFlociShutsDownIsNotReportedAsAGuestShutdown() throws Exception {
        LaunchHarness harness = launchHarness();
        List<ResultCallback<WaitResponse>> exitWatches = stubExitWatches(harness);
        List<Instance> shutDown = new CopyOnWriteArrayList<>();
        harness.manager.setGuestShutdownHandler(shutDown::add);
        when(harness.dockerClient.stopContainerCmd(TEST_CONTAINER_ID)).thenReturn(mock(StopContainerCmd.class, RETURNS_SELF));
        Instance instance = launchRunningInstance(harness, "i-flocistop", exitWatches);

        harness.manager.stopForShutdown(instance);
        when(harness.lifecycleManager.probeContainer(TEST_CONTAINER_ID)).thenReturn(ContainerLiveness.NOT_RUNNING);
        exitWatches.getLast().onNext(exitStatus(0));

        assertEquals(List.of(), shutDown);
    }

    @Test
    void launchLabelsContainerWithResourceIdentity() throws Exception {
        LaunchHarness harness = launchHarness();
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));

        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse response = inspectResponse("192.168.215.42");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);

        Instance instance = instance("i-labeltest");
        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        verify(harness.builder, timeout(2000)).withLabels(Map.of(
                "io.floci", "aws",
                "io.floci.service", "ec2",
                "io.floci.resource-id", "i-labeltest",
                "io.floci.account", "000000000000",
                "io.floci.region", "us-west-2"));
    }

    @Test
    void metadataProxyInstallCommandInstallsLinkLocalProxyDependencies() {
        String[] command = Ec2ContainerManager.metadataProxyInstallCommand();

        assertEquals("sh", command[0]);
        assertTrue(command[2].contains("iproute2"));
        assertTrue(command[2].contains("socat"));
        assertTrue(command[2].contains("curl"));
        assertTrue(command[2].contains("iptables"));
    }

    @Test
    void sshdInstallProbeAlsoInstallsTheSshClientPackage() {
        // Packer's default file transfer runs scp *on the instance*, so a guest with only
        // openssh-server fails the shell provisioner with "SCP failed to start. This usually
        // means that SCP is not properly installed on the remote system." Real AMIs ship the
        // client; installing only the server leaves sftp-server present but /usr/bin/scp
        // absent. Package names verified against the images themselves: openssh-clients on
        // rpm distributions, openssh-client on Debian, and apk's openssh already has both.
        String script = SSHD_INSTALL_PROBE_CMD[2];

        assertTrue(script.contains("openssh-server openssh-clients"), script);
        assertTrue(script.contains("openssh-server openssh-client >"), script);
        // The guard has to consider scp as well, or an image that already has sshd but no
        // client skips the install and provisioning still fails with nothing in the logs.
        assertTrue(script.contains("! command -v scp"), script);
        // ...and so does the trailing status check, on its own exit code. Ending the script on
        // "command -v sshd" alone would report a guest that has the server but whose client
        // install failed as a success, which is the state this guard was widened to catch.
        assertTrue(script.endsWith("command -v sshd >/dev/null 2>&1 || exit 1;"
                + "command -v scp >/dev/null 2>&1 || exit "
                + Ec2ContainerManager.SSH_CLIENT_MISSING_EXIT_CODE), script);
    }

    @Test
    void sshdInstallProbeHandlesYumForAmazonLinux2() {
        // public.ecr.aws/amazonlinux/amazonlinux:2 ships only yum -- no dnf, no apt-get, no
        // apk. It is NOT the default image (image-catalog.yaml pins that to amazonlinux:2023,
        // which has dnf); it is reached by explicitly requesting ami-amazonlinux2. Without a
        // yum branch the if/elif chain falls through, the trailing "command -v sshd" fails,
        // and startSshd() returns early, so such an instance is never reachable over SSH.
        //
        // Asserted against the production accessor, not the SSHD_INSTALL_PROBE_CMD copy below,
        // so removing the yum branch fails THIS test rather than only the withCmd verify.
        String script = Ec2ContainerManager.sshdInstallProbeCommand()[2];

        assertTrue(script.contains("command -v yum"), script);
        // The yum branch installs the client package alongside the server, exactly as the dnf
        // branch does -- an AL2 guest needs scp for the same reason every other guest does.
        assertTrue(script.contains("yum install -y openssh-server openssh-clients"), script);
        // dnf must still win where both exist (Amazon Linux 2023, modern Fedora/RHEL), where
        // yum is only a compatibility shim over dnf.
        assertTrue(script.indexOf("command -v dnf") < script.indexOf("command -v yum"),
                "dnf must be probed before yum");
    }

    @Test
    void sshdInstallProbeClearsApplicationPathsBeforeThePackageManagerRuns(@TempDir Path directory)
            throws Exception {
        // dnf and yum are Python programs, so an image's PYTHONHOME or LD_LIBRARY_PATH breaks the
        // install. The fake dnf "installs" sshd and scp only when it runs with those cleared.
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("tools");
        HelperShellFixture.writeTool(bin, "dnf", HelperShellFixture.checkedToolEnvironment()
                + "for tool in sshd scp; do\n"
                + "  printf '#!/bin/sh\\nexit 0\\n' > \"$TEST_BIN/$tool\"\n"
                + "  /bin/chmod +x \"$TEST_BIN/$tool\"\n"
                + "done\n");

        assertEquals(0, HelperShellFixture.run(Ec2ContainerManager.sshdInstallProbeCommand(), directory,
                HelperShellFixture.applicationEnvironment(Map.of("PATH", bin.toString(),
                        "TEST_RECORD", record.toString(), "TEST_BIN", bin.toString()))),
                HelperShellFixture.output(directory));
        assertEquals("dnf\n", Files.readString(record));
    }

    @Test
    void metadataProxyInstallCommandHandlesYumForAmazonLinux2() {
        // The IMDS proxy dependency install had the same gap, and unlike the sshd probe it
        // ends in an explicit failure: on an ami-amazonlinux2 instance it reached the else
        // branch and exited 1 with "No supported package manager found for IMDS proxy
        // dependencies", leaving the instance without a link-local metadata endpoint.
        String script = Ec2ContainerManager.metadataProxyInstallCommand()[2];

        assertTrue(script.contains("command -v yum"), script);
        assertTrue(script.contains("yum install -y iproute socat curl ca-certificates"), script);
        assertTrue(script.contains("yum install -y iptables >/dev/null || true"), script);
    }

    @Test
    void metadataProxyInstallCommandLetsDnfReplaceCurlMinimalWithCurl() {
        // public.ecr.aws/amazonlinux/amazonlinux:2023 -- the fallback image AmiImageResolver
        // uses for any unrecognized AMI ID -- ships curl-minimal by default. Without
        // --allowerasing, "dnf install -y iproute socat curl ca-certificates" fails the whole
        // transaction on a curl/curl-minimal conflict (they both provide /usr/bin/curl), so
        // iproute and socat never install either, even though neither of them conflicts with
        // anything. Reproduced against the real image: dnf reported dozens of
        // "package curl-minimal-... conflicts with curl provided by curl-..." lines and the
        // instance was left with no link-local IMDS endpoint.
        String script = Ec2ContainerManager.metadataProxyInstallCommand()[2];

        assertTrue(script.contains("dnf install -y --allowerasing iproute socat curl ca-certificates"), script);
        assertTrue(script.contains("dnf install -y --allowerasing iptables-nft >/dev/null || true"), script);
    }

    @Test
    void metadataProxyStartCommandRoutesAwsLinkLocalMetadataWithoutReservingPort80() {
        String[] command = Ec2ContainerManager.metadataProxyStartCommand("floci", 9169);

        assertEquals("sh", command[0]);
        assertTrue(command[2].contains("169.254.169.254/32"));
        assertTrue(command[2].contains("TCP-LISTEN:42169,bind=169.254.169.254"));
        assertTrue(command[2].contains("-d 169.254.169.254/32 -p tcp --dport 80 -j DNAT"
                + " --to-destination 169.254.169.254:42169"));
        assertTrue(command[2].contains("if [ -z \"$rule_backend\" ]; then"));
        assertTrue(command[2].contains("nohup socat TCP-LISTEN:80,bind=169.254.169.254"));
        assertTrue(command[2].contains("TCP:floci:9169"));
        assertTrue(command[2].contains("http://169.254.169.254/latest/meta-data/instance-id"));
    }

    @Test
    void instanceProfileEnvironmentLetsTheSdkUseImds() {
        List<String> environment = Ec2ContainerManager.localAwsEnvironment(
                "us-west-2", "http://floci:4566", "http://floci:9169", true);
        assertTrue(environment.contains("AWS_EC2_METADATA_SERVICE_ENDPOINT=http://floci:9169"));
        assertTrue(environment.contains("AWS_ENDPOINT_URL=http://floci:4566"));
        assertFalse(environment.stream().anyMatch(value -> value.startsWith("AWS_ACCESS_KEY_ID=")
                || value.startsWith("AWS_SECRET_ACCESS_KEY=") || value.startsWith("AWS_SESSION_TOKEN=")));
    }

    @Test
    void localAwsEnvironmentProvidesCliCredentialsAndFlociEndpoint() {
        assertEquals(
                List.of(
                        "AWS_EC2_METADATA_SERVICE_ENDPOINT=http://floci:9169",
                        "AWS_ENDPOINT_URL=http://floci:4566",
                        "AWS_DEFAULT_REGION=us-west-2",
                        "AWS_REGION=us-west-2",
                        "AWS_ACCESS_KEY_ID=test",
                        "AWS_SECRET_ACCESS_KEY=test",
                        "AWS_SESSION_TOKEN=test-session-token"),
                Ec2ContainerManager.localAwsEnvironment(
                        "us-west-2",
                        "http://floci:4566",
                        "http://floci:9169"));
    }

    @Test
    void launchPointsTheInstanceSdkAtTheSharedContainerEndpointAndKeepsImdsOnTheHostAddress() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse withIp = inspectResponse("172.18.0.13");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(withIp);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        Instance instance = instance("i-endpoint");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));
        verify(harness.builder).withEnv(List.of(
                "AWS_EC2_METADATA_SERVICE_ENDPOINT=http://floci:9169",
                "AWS_ENDPOINT_URL=http://localhost.floci.io:4680",
                "AWS_DEFAULT_REGION=us-west-2",
                "AWS_REGION=us-west-2",
                "AWS_ACCESS_KEY_ID=test",
                "AWS_SECRET_ACCESS_KEY=test",
                "AWS_SESSION_TOKEN=test-session-token"));
    }

    /**
     * An instance's container is created from the image its AMI's tag names locally at launch, read again for each
     * launch rather than remembered, so a worker image rebuilt under the same tag is what the next instance runs.
     */
    @Test
    void launchCreatesTheContainerFromTheImageItsTagNamesAtLaunch() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        String rebuilt = "sha256:" + "b".repeat(64);
        when(harness.containerBuilder.resolveImage("floci/ami-al2023:worker"))
                .thenReturn("registry.example/floci/ami-al2023:worker");
        when(harness.lifecycleManager.resolveImageForLaunch("registry.example/floci/ami-al2023:worker",
                ImagePullPolicy.PREFER_CACHED, null)).thenReturn(new LaunchImage(rebuilt, null));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse withIp = inspectResponse("172.18.0.12");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(withIp);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        Instance instance = instance("i-rebuilt");

        harness.manager.launch(instance, ResolvedAmiImage.minimal("floci/ami-al2023:worker"), null, "us-east-1");

        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));
        verify(harness.containerBuilder).newContainer(rebuilt);
    }

    @Test
    void launchSystemdGuestUsesInitInsteadOfTail() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        InfoCmd infoCmd = mock(InfoCmd.class);
        Info info = mock(Info.class);
        when(harness.dockerClient.infoCmd()).thenReturn(infoCmd);
        when(infoCmd.exec()).thenReturn(info);
        when(info.getKernelVersion()).thenReturn("6.8.0-test");
        when(harness.lifecycleManager.create(any(ContainerSpec.class), eq("linux/arm64")))
                .thenReturn(TEST_CONTAINER_ID);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse withIp = inspectResponse("172.18.0.11");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(withIp);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        when(harness.config.services().ec2().allowPrivilegedInstances()).thenReturn(true);
        Instance instance = instance("i-systemd");
        instance.setUserData("#!/bin/sh\necho ready\n");

        harness.manager.launch(instance,
                new ResolvedAmiImage("floci/ami-ubuntu:24.04-arm64", ResolvedAmiImage.SYSTEMD_RUNTIME, true,
                        "linux/arm64"),
                null,
                "us-west-2");

        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));
        verify(harness.builder).withCmd(Ec2ContainerManager.SYSTEMD_INIT_COMMAND);
        verify(harness.builder).withCgroupnsMode("private");
        verify(harness.builder, never()).withBind("/sys/fs/cgroup", "/sys/fs/cgroup");
        verify(harness.builder).withReadOnlyBind("/lib/modules/6.8.0-test", "/lib/modules/6.8.0-test");
        verify(harness.builder, never()).withReadOnlyBind(eq("/lib/modules"), anyString());
        // User data runs after the sshd step, so once it has started that step is settled.
        awaitUntil(() -> commandIndex(harness.executedCommands, Ec2ContainerManagerTest::isUserDataCommand) >= 0,
                Duration.ofSeconds(2));
        assertEquals(-1, commandIndex(harness.executedCommands, "/usr/sbin/sshd"),
                "a systemd guest's init starts sshd; Floci must not start a second one");
        verify(harness.lifecycleManager).create(any(ContainerSpec.class), eq("linux/arm64"));
    }

    @Test
    void systemdGuestMasksHostConsolesAndKeepsPseudoTerminals() throws Exception {
        ContainerSpec spec = launchSpecForImage(new ResolvedAmiImage(
                "floci/ami-ubuntu:24.04", ResolvedAmiImage.SYSTEMD_RUNTIME, false, null));

        Set<String> consolePaths = new HashSet<>();
        consolePaths.add("/dev/console");
        for (int tty = 0; tty < 64; tty++) {
            consolePaths.add("/dev/tty" + tty);
        }
        Set<String> maskedPaths = new HashSet<>();
        for (Bind bind : spec.binds()) {
            String path = bind.getVolume().getPath();
            if (path.startsWith("/dev/")) {
                assertEquals("/dev/null", bind.getPath(), path);
                assertEquals(AccessMode.ro, bind.getAccessMode(), path);
                maskedPaths.add(path);
            }
        }
        assertEquals(consolePaths, maskedPaths);
        assertTrue(spec.env().contains("container=docker"));
        // The guest's mounts are made shared first, as systemd makes them on an instance; init then takes PID 1.
        assertEquals(List.of("sh", "-c", "mount --make-rshared / || echo 'floci: WARN: mount --make-rshared / failed; "
                + "mount propagation from the guest may not work' >&2; exec /sbin/init \"$@\"", "init",
                "systemd.mask=getty@.service", "systemd.mask=autovt@.service",
                "systemd.mask=console-getty.service", "systemd.mask=container-getty@.service",
                "systemd.mask=serial-getty@.service", "systemd.mask=getty-static.service"), spec.cmd());
    }

    @Test
    void nonSystemdGuestKeepsTheTailCommandWithoutConsoleMasks() throws Exception {
        ContainerSpec spec = launchSpecForImage(ResolvedAmiImage.minimal("ubuntu:24.04"));

        assertEquals(List.of("tail", "-f", "/dev/null"), spec.cmd());
        assertTrue(spec.binds().isEmpty());
        assertFalse(spec.env().contains("container=docker"));
    }

    private ContainerSpec launchSpecForImage(ResolvedAmiImage image) throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        when(harness.config.docker()).thenReturn(docker);
        when(docker.logMaxSize()).thenReturn("10m");
        when(docker.logMaxFile()).thenReturn("3");
        ContainerBuilder actualBuilder = new ContainerBuilder(harness.config, mock(DockerHostResolver.class),
                mock(EmbeddedDnsServer.class));
        ContainerBuilder.Builder builder = actualBuilder.newContainer(image.dockerImage());
        when(harness.containerBuilder.newContainer(image.dockerImage())).thenReturn(builder);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse response = inspectResponse("172.18.0.11");
        when(inspect.exec()).thenReturn(response);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        // A systemd guest launches only with the opt-in; the other images here don't need it.
        when(harness.config.services().ec2().allowPrivilegedInstances()).thenReturn(true);
        Instance instance = instance("i-console-settings");

        try {
            harness.manager.launch(instance, image, null, "us-west-2");

            awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));
            ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
            verify(harness.lifecycleManager).create(spec.capture());
            return spec.getValue();
        } finally {
            harness.manager.stop();
        }
    }

    // Catches: an instance container that is privileged without the operator's opt-in.
    @Test
    void instanceContainersAreUnprivilegedByDefault() throws Exception {
        LaunchHarness harness = launchHarness();
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse response = inspectResponse("172.18.0.11");
        when(inspect.exec()).thenReturn(response);
        Instance instance = instance("i-unprivileged");
        try {
            harness.manager.launch(instance, ResolvedAmiImage.minimal("ubuntu:24.04"), null, "us-west-2");

            awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));
            verify(harness.builder).withPrivileged(false);
            verify(harness.builder, never()).withPrivileged(true);
            awaitUntil(() -> harness.executedCommands.stream().anyMatch(cmd -> Arrays.equals(cmd,
                    Ec2ContainerManager.metadataRelayInstallCommand())), Duration.ofSeconds(2));
            assertFalse(harness.executedCommands.stream().anyMatch(cmd -> Arrays.equals(cmd,
                    Ec2ContainerManager.metadataProxyInstallCommand())), "an unprivileged guest got the full proxy");
        } finally {
            harness.manager.stop();
        }
    }

    // Catches: an opt-in that is ignored, which would break the images and guest scripts that need privilege.
    @Test
    void instanceContainersArePrivilegedWhenTheOperatorAllowsIt() throws Exception {
        LaunchHarness harness = launchHarness();
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        when(harness.config.services().ec2().allowPrivilegedInstances()).thenReturn(true);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse response = inspectResponse("172.18.0.11");
        when(inspect.exec()).thenReturn(response);
        Instance instance = instance("i-privileged");
        try {
            harness.manager.launch(instance, ResolvedAmiImage.minimal("ubuntu:24.04"), null, "us-west-2");

            awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));
            verify(harness.builder).withPrivileged(true);
            // A privileged guest sets its IMDS endpoint up itself, as it did before the opt-in existed.
            awaitUntil(() -> harness.executedCommands.stream().anyMatch(cmd -> Arrays.equals(cmd,
                    Ec2ContainerManager.metadataProxyInstallCommand())), Duration.ofSeconds(2));
            assertFalse(harness.executedCommands.stream().anyMatch(cmd -> Arrays.equals(cmd,
                    Ec2ContainerManager.metadataRelayInstallCommand())), "a privileged guest got only the relay");
        } finally {
            harness.manager.stop();
        }
    }

    // Catches: a systemd guest reaching the container manager without the opt-in, where it would be given the
    // host, through privilege or, under security-group enforcement, the host's cgroup tree.
    @Test
    void aSystemdGuestIsNotCreatedWithoutTheOptIn() throws Exception {
        LaunchHarness harness = launchHarness();
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        Instance instance = instance("i-systemd-refused");
        try {
            harness.manager.launch(instance,
                    new ResolvedAmiImage("floci/ami-ubuntu:24.04", ResolvedAmiImage.SYSTEMD_RUNTIME, true, null),
                    null, "us-west-2");

            awaitUntil(() -> "terminated".equals(instance.getState().getName()), Duration.ofSeconds(2));
            verify(harness.lifecycleManager, never()).create(any(ContainerSpec.class));
            verify(harness.builder, never()).withCgroupnsMode(anyString());
        } finally {
            harness.manager.stop();
        }
    }

    @Test
    void launchLeadsTheInstancesOwnNameToItsPrivateAddressBeforeUserData() throws Exception {
        SecurityGroupFirewallManager firewall = namespaceHelper();
        LaunchHarness harness = launchHarness(null, Duration.ofMinutes(30), firewall);
        onVpcNetwork(harness);
        CountDownLatch userDataStarted = new CountDownLatch(1);
        CountDownLatch finishUserData = new CountDownLatch(1);
        harness.stubSuccessfulExecs(userDataStarted, finishUserData);
        Instance instance = leasedInstance("i-own-name");
        instance.setUserData("#!/bin/sh\nhostname -i\n");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        assertTrue(userDataStarted.await(5, TimeUnit.SECONDS));
        try {
            verify(firewall).runInNamespace(TEST_CONTAINER_ID, OWN_NAME_SCRIPT, 60);
        } finally {
            finishUserData.countDown();
        }
    }

    @Test
    void aFailedOwnNameStepLeavesTheLaunchedInstanceRunning() throws Exception {
        SecurityGroupFirewallManager firewall = namespaceHelper();
        when(firewall.runInNamespace(TEST_CONTAINER_ID, OWN_NAME_SCRIPT, 60))
                .thenThrow(new IllegalStateException("no helper image"));
        LaunchHarness harness = launchHarness(null, Duration.ofMinutes(30), firewall);
        onVpcNetwork(harness);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        Instance instance = leasedInstance("i-own-name-fails");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        // sshd is the launch's last step here, so the launch went on after the failure.
        awaitUntil(() -> sshdStarts(harness.executedCommands()) == 1, Duration.ofSeconds(5));
        verify(firewall).runInNamespace(TEST_CONTAINER_ID, OWN_NAME_SCRIPT, 60);
        assertEquals("running", instance.getState().getName());
    }

    /** Docker writes the hosts file again when the container starts, with the bridge's line in it. */
    @Test
    void startAndRebootLeadTheInstancesOwnNameToItsPrivateAddressAgain() throws Exception {
        SecurityGroupFirewallManager firewall = namespaceHelper();
        LaunchHarness harness = launchHarness(null, Duration.ofMinutes(30), firewall);
        onVpcNetwork(harness);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        when(harness.dockerClient.startContainerCmd(TEST_CONTAINER_ID))
                .thenReturn(mock(StartContainerCmd.class, RETURNS_SELF));
        when(harness.dockerClient.restartContainerCmd(TEST_CONTAINER_ID))
                .thenReturn(mock(RestartContainerCmd.class, RETURNS_SELF));
        Instance instance = leasedInstance("i-own-name-again");
        instance.setDockerContainerId(TEST_CONTAINER_ID);

        harness.manager.start(instance);
        verify(firewall, timeout(5000).times(1)).runInNamespace(TEST_CONTAINER_ID, OWN_NAME_SCRIPT, 60);

        harness.manager.reboot(instance);
        verify(firewall, timeout(5000).times(2)).runInNamespace(TEST_CONTAINER_ID, OWN_NAME_SCRIPT, 60);
    }

    @Test
    void anInstanceThatIsNotOnItsVpcNetworkKeepsItsHostsFile() throws Exception {
        SecurityGroupFirewallManager firewall = namespaceHelper();
        LaunchHarness harness = launchHarness(null, Duration.ofMinutes(30), firewall);
        onVpcNetwork(harness);
        InspectContainerResponse bridgeOnly = inspectResponse("172.17.0.9");
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(bridgeOnly);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));

        harness.manager.launch(leasedInstance("i-bridge-only"), "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> sshdStarts(harness.executedCommands()) == 1, Duration.ofSeconds(5));
        verify(firewall, never()).runInNamespace(eq(TEST_CONTAINER_ID), contains("/etc/hosts"), anyInt());
    }

    private static void onVpcNetwork(LaunchHarness harness) {
        String network = "floci-vpc-4566-us-west-2-vpc-1";
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse response = vpcAttachedInspectResponse("10.0.1.10", "172.17.0.9");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);
        when(harness.vpcNetworkManager.attach(any(), eq("us-west-2"), eq("vpc-lease"), eq("subnet-lease"),
                eq(TEST_CONTAINER_ID), eq("10.0.1.10"))).thenReturn(Optional.of(network));
        when(harness.vpcNetworkManager.networkNameFor(any(), eq("us-west-2"), eq("vpc-lease")))
                .thenReturn(Optional.of(network));
    }

    @Test
    void ownNameScriptDropsOnlyTheNamesLinesOnOtherNetworks(@TempDir Path directory) throws Exception {
        String kept = "127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost\n127.0.1.1\t41e981025755\n";
        String added = "172.17.0.1\thost.docker.internal\n172.17.0.9\t42e981025755\n10.0.1.99\tpeer\n"
                + "172.17.0.9\tproxy # not 41e981025755\n";
        Path hosts = Files.writeString(directory.resolve("hosts"), kept
                + "172.17.0.9\t41e981025755\nfd00::9\t41e981025755\n10.0.1.10\t41e981025755\n" + added);

        for (int run = 0; run < 2; run++) {
            assertEquals(0, runOwnNameScript(directory, hosts, List.of("172.17.0.9", "fd00::9")),
                    HelperShellFixture.output(directory));
            assertEquals(kept + "10.0.1.10\t41e981025755\n" + added, Files.readString(hosts));
        }
    }

    @Test
    void ownNameScriptChangesNothingWhenNoLineGivesThePrivateAddress(@TempDir Path directory) throws Exception {
        String before = "127.0.0.1\tlocalhost\n172.17.0.9\t41e981025755\n";
        Path hosts = Files.writeString(directory.resolve("hosts"), before);

        assertEquals(1, runOwnNameScript(directory, hosts, List.of("172.17.0.9")));

        assertEquals("the hosts file does not name 10.0.1.10", HelperShellFixture.output(directory).strip());
        assertEquals(before, Files.readString(hosts));
    }

    /**
     * Runs the script for 10.0.1.10 as in a container whose host name is 41e981025755: a container id that reads as a
     * number, which the network helper image's awk does not find equal to itself unless they are compared as text.
     */
    private static int runOwnNameScript(Path directory, Path hosts, List<String> otherAddresses) throws Exception {
        Path bin = Files.createDirectories(directory.resolve("bin"));
        HelperShellFixture.writeTool(bin, "uname", "echo 41e981025755\n");
        return HelperShellFixture.run(new String[]{"sh", "-c",
                Ec2ContainerManager.ownNameScript(hosts.toString(), "10.0.1.10", otherAddresses)}, directory,
                Map.of("PATH", bin + File.pathSeparator + System.getenv("PATH")));
    }

    // Catches: the IMDS address or redirect left to the guest, which has no CAP_NET_ADMIN to add them, or the relay
    // started before the address it binds exists.
    @Test
    void theImdsAddressComesFromANetworkHelperBeforeTheGuestRelayStarts() throws Exception {
        DockerHostResolver hostResolver = mock(DockerHostResolver.class);
        when(hostResolver.resolve()).thenReturn("floci-imds-host");
        when(hostResolver.attachedAddressOn(any())).thenReturn(Optional.empty());
        SecurityGroupFirewallManager firewall = mock(SecurityGroupFirewallManager.class);
        List<String> steps = new CopyOnWriteArrayList<>();
        when(firewall.runInNamespace(TEST_CONTAINER_ID, Ec2MetadataProxy.metadataAddressScript(), 60))
                .thenAnswer(invocation -> {
                    steps.add("address");
                    return new ContainerExec.Result(0, "", "", false);
                });

        List<String[]> execs = startWithImdsDependenciesInstalled(hostResolver, mock(VpcNetworkManager.class),
                instanceToRestart(null), false, firewall, () -> steps.add("guest"));

        String[] relayStart = Ec2ContainerManager.metadataRelayStartCommand("floci-imds-host", 9169, true);
        awaitUntil(() -> execs.stream().anyMatch(cmd -> Arrays.equals(cmd, relayStart)), Duration.ofSeconds(5));
        assertEquals("address", steps.getFirst(), "the guest ran a step before the helper added the address");
        assertFalse(execs.stream().anyMatch(cmd -> Arrays.equals(cmd, Ec2ContainerManager.metadataProxyInstallCommand())
                        || Arrays.equals(cmd, Ec2ContainerManager.metadataProxyStartCommand("floci-imds-host", 9169))),
                "the guest was asked to set the address up itself");
    }

    // Catches: a relay started in a guest whose namespace never got the address, which it cannot bind.
    @Test
    void theGuestRelayIsNotStartedWhenTheHelperCannotAddTheAddress() throws Exception {
        DockerHostResolver hostResolver = mock(DockerHostResolver.class);
        when(hostResolver.resolve()).thenReturn("floci-imds-host");
        when(hostResolver.attachedAddressOn(any())).thenReturn(Optional.empty());
        SecurityGroupFirewallManager firewall = mock(SecurityGroupFirewallManager.class);
        CountDownLatch helperRan = new CountDownLatch(1);
        when(firewall.runInNamespace(TEST_CONTAINER_ID, Ec2MetadataProxy.metadataAddressScript(), 60))
                .thenAnswer(invocation -> {
                    helperRan.countDown();
                    return new ContainerExec.Result(1, "", "nft: Operation not permitted", false);
                });

        List<String[]> execs = startWithImdsDependenciesInstalled(hostResolver, mock(VpcNetworkManager.class),
                instanceToRestart(null), false, firewall, () -> { });

        assertTrue(helperRan.await(5, TimeUnit.SECONDS), "the network helper never ran");
        // sshd setup follows the IMDS step on the same thread, so once it shows up the IMDS step is over.
        awaitUntil(() -> execs.stream().anyMatch(cmd -> Arrays.equals(cmd, Ec2ContainerManager.sshdInstallProbeCommand())),
                Duration.ofSeconds(5));
        assertFalse(execs.stream().anyMatch(cmd -> Arrays.equals(cmd, Ec2ContainerManager.metadataRelayInstallCommand())));
    }

    // Catches: a namespace whose redirect could not be added left without IMDS, where a relay on port 80 itself still
    // serves it, as the pre-redirect relay did.
    @Test
    void theGuestRelayListensOnPort80WhenTheHelperCouldNotAddTheRedirect() throws Exception {
        DockerHostResolver hostResolver = mock(DockerHostResolver.class);
        when(hostResolver.resolve()).thenReturn("floci-imds-host");
        when(hostResolver.attachedAddressOn(any())).thenReturn(Optional.empty());
        SecurityGroupFirewallManager firewall = mock(SecurityGroupFirewallManager.class);
        when(firewall.runInNamespace(TEST_CONTAINER_ID, Ec2MetadataProxy.metadataAddressScript(), 60))
                .thenReturn(new ContainerExec.Result(Ec2MetadataProxy.ADDRESS_WITHOUT_REDIRECT, "", "", false));

        List<String[]> execs = startWithImdsDependenciesInstalled(hostResolver, mock(VpcNetworkManager.class),
                instanceToRestart(null), false, firewall, () -> { });

        String[] port80 = Ec2ContainerManager.metadataRelayStartCommand("floci-imds-host", 9169, false);
        awaitUntil(() -> execs.stream().anyMatch(cmd -> Arrays.equals(cmd, port80)), Duration.ofSeconds(5));
        assertFalse(execs.stream().anyMatch(cmd -> Arrays.equals(cmd,
                Ec2ContainerManager.metadataRelayStartCommand("floci-imds-host", 9169, true))));
    }

    // Catches: an operator's privileged instance made to depend on the network helper image, which it never needed,
    // and losing the in-guest fallbacks it had.
    @Test
    void aPrivilegedContainerSetsItsImdsEndpointUpItselfAsBefore() throws Exception {
        DockerHostResolver hostResolver = mock(DockerHostResolver.class);
        when(hostResolver.resolve()).thenReturn("floci-imds-host");
        when(hostResolver.attachedAddressOn(any())).thenReturn(Optional.empty());
        SecurityGroupFirewallManager firewall = mock(SecurityGroupFirewallManager.class);

        List<String[]> execs = startWithImdsDependenciesInstalled(hostResolver, mock(VpcNetworkManager.class),
                instanceToRestart(null), false, firewall, () -> { }, true);

        String[] proxyStart = Ec2ContainerManager.metadataProxyStartCommand("floci-imds-host", 9169);
        awaitUntil(() -> execs.stream().anyMatch(cmd -> Arrays.equals(cmd, proxyStart)), Duration.ofSeconds(5));
        verify(firewall, never()).runInNamespace(anyString(), anyString(), anyInt());
        assertFalse(execs.stream().anyMatch(cmd -> Arrays.equals(cmd, Ec2ContainerManager.metadataRelayInstallCommand())));
    }

    // Catches: a guest relay started where no network helper could add the address it binds.
    @Test
    void noGuestRelayStartsWithoutANetworkHelper() throws Exception {
        DockerHostResolver hostResolver = mock(DockerHostResolver.class);
        when(hostResolver.resolve()).thenReturn("floci-imds-host");
        when(hostResolver.attachedAddressOn(any())).thenReturn(Optional.empty());

        List<String[]> execs = startWithImdsDependenciesInstalled(hostResolver, mock(VpcNetworkManager.class),
                instanceToRestart(null), false, null, () -> { });

        // sshd setup follows the IMDS step on the same thread, so once it shows up the IMDS step is over.
        awaitUntil(() -> execs.stream().anyMatch(cmd -> Arrays.equals(cmd, Ec2ContainerManager.sshdInstallProbeCommand())),
                Duration.ofSeconds(5));
        assertFalse(execs.stream().anyMatch(cmd -> Arrays.equals(cmd, Ec2ContainerManager.metadataRelayInstallCommand())
                || Arrays.equals(cmd, Ec2ContainerManager.metadataProxyInstallCommand())));
    }

    @Test
    void privilegedSystemdGuestGetsAPrivateCgroupNamespaceAndNoHostTree() {
        ContainerBuilder.Builder spec = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        Ec2ContainerManager.applySystemdCgroup(spec, true);
        verify(spec).withCgroupnsMode("private");
        verify(spec, never()).withBind(anyString(), anyString());
    }

    @Test
    void unprivilegedSystemdGuestUnderSecurityGroupEnforcementKeepsAWritableCgroupTree() {
        // Docker mounts an unprivileged container's private cgroupfs read-only, and systemd
        // cannot boot on it.
        ContainerBuilder.Builder spec = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        Ec2ContainerManager.applySystemdCgroup(spec, false);
        verify(spec).withCgroupnsMode("host");
        verify(spec).withBind("/sys/fs/cgroup", "/sys/fs/cgroup");
    }

    @Test
    void preferredMetadataSourceIpUsesConfiguredNetworkBeforeBridge() {
        ContainerNetwork bridge = new ContainerNetwork();
        bridge.withIpv4Address("172.17.0.8");
        ContainerNetwork floci = new ContainerNetwork();
        floci.withIpv4Address("192.168.215.10");

        assertEquals(
                "192.168.215.10",
                Ec2ContainerManager.preferredMetadataSourceIp(Map.of(
                        "bridge", bridge,
                        "custom-floci-network", floci)).orElseThrow());
    }

    @Test
    void preferredMetadataSourceIpFallsBackToBridge() {
        ContainerNetwork bridge = new ContainerNetwork();
        bridge.withIpv4Address("172.17.0.8");

        assertEquals(
                "172.17.0.8",
                Ec2ContainerManager.preferredMetadataSourceIp(Map.of("bridge", bridge)).orElseThrow());
    }

    @Test
    void preferredMetadataSourceIpIsEmptyWithoutUsableAddress() {
        ContainerNetwork bridge = new ContainerNetwork();

        assertTrue(Ec2ContainerManager.preferredMetadataSourceIp(Map.of("bridge", bridge)).isEmpty());
    }

    @Test
    void launchRegistersAllGuestAddressesBeforeUserData() throws Exception {
        LaunchHarness harness = launchHarness();
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        InspectContainerResponse response = vpcAttachedInspectResponse("10.0.1.10", "172.17.0.4");
        Map<String, ContainerNetwork> networks = new LinkedHashMap<>(response.getNetworkSettings().getNetworks());
        networks.put("shared", new ContainerNetwork().withIpv4Address("192.0.2.10"));
        when(response.getNetworkSettings().getNetworks()).thenReturn(networks);
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(command);
        when(command.exec()).thenReturn(response);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        Instance guest = instance("i-three-networks");

        harness.manager.launch(guest, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "running".equals(guest.getState().getName()), Duration.ofSeconds(2));
        verify(harness.metadataServer).reconcileContainerAddresses(
                Set.of("10.0.1.10", "172.17.0.4", "192.0.2.10"), guest);
    }

    @Test
    void launchPublishesTheReachableAddressForAnElasticIpTheInterfaceCarries() throws Exception {
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse withIp = inspectResponse("172.18.0.11");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(withIp);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        // Launched on an existing interface, so not due an automatic address, but the interface
        // carries an Elastic IP, which RunInstances records on the instance.
        Instance instance = instance("i-carried");
        instance.setAssociatePublicIp(false);
        instance.setPublicIpAddress("54.9.9.9");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "127.0.0.1".equals(instance.getPublicIpAddress()), Duration.ofSeconds(2));
    }

    @Test
    void launchWaitsForContainerBridgeIpBeforeRegisteringImds() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 3;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse noIp = inspectResponse(null);
        InspectContainerResponse withIp = inspectResponse("172.18.0.9");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(noIp).thenReturn(withIp);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));

        Instance instance = instance("i-waitip");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));
        assertEquals(TEST_CONTAINER_ID, instance.getDockerContainerId());
        assertEquals("172.18.0.9", instance.getContainerBridgeIp());
        assertEquals("172.18.0.9", instance.getPrivateIpAddress());
        verify(inspect, times(3)).exec();
        verify(harness.metadataServer).registerContainer("172.18.0.9", "i-waitip", instance);
    }

    @Test
    void launchTerminatesWhenContainerBridgeIpNeverAppears() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 2;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse noIp = inspectResponse(null);
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(noIp);

        Instance instance = instance("i-noip");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "terminated".equals(instance.getState().getName()), Duration.ofSeconds(2));
        verify(harness.lifecycleManager, timeout(2_000)).removeIfExists(TEST_CONTAINER_ID);
        verify(harness.portAllocator, timeout(2_000)).release(2201);
        assertNull(instance.getDockerContainerId());
        verify(harness.metadataServer, never()).registerContainer(anyString(), anyString(), any());
    }

    @Test
    void launchRetriesWithNextPortWhenDockerReportsHostPortCollision() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        when(harness.portAllocator.allocate(anyInt(), anyInt())).thenReturn(2201, 2202);
        when(harness.lifecycleManager.create(any(ContainerSpec.class)))
                .thenReturn("container-conflict", TEST_CONTAINER_ID);
        when(harness.lifecycleManager.startCreated(anyString(), any(ContainerSpec.class)))
                .thenThrow(new RuntimeException("Bind for 0.0.0.0:2201 failed: port is already allocated"))
                .thenReturn(null);

        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse withIp = inspectResponse("172.18.0.12");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(withIp);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));

        Instance instance = instance("i-port-collision");
        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));
        assertEquals(2202, instance.getSshHostPort());
        verify(harness.lifecycleManager).removeIfExists("container-conflict");
        verify(harness.portAllocator).release(2201);
        verify(harness.portAllocator, never()).markReserved(anyInt());
        verify(harness.builder).withPortBinding(22, 2201);
        verify(harness.builder).withPortBinding(22, 2202);
    }

    @Test
    void launchCancelledDuringAPortRetryStaysTerminatedWhenNoPortIsLeft() throws Exception {
        ExecutorService launchExecutor = Executors.newSingleThreadExecutor();
        LaunchHarness harness = launchHarness(launchExecutor, Duration.ofSeconds(1));
        Instance instance = instance("i-cancelled-during-retry");
        AtomicBoolean dockerGone = new AtomicBoolean();
        AtomicBoolean cancelled = new AtomicBoolean();
        PingCmd ping = mock(PingCmd.class);
        when(harness.dockerClient.pingCmd()).thenReturn(ping);
        when(ping.exec()).thenAnswer(invocation -> {
            if (dockerGone.get()) {
                throw new RuntimeException("No such file or directory");
            }
            return null;
        });
        when(harness.portAllocator.allocate(anyInt(), anyInt()))
                .thenReturn(2201)
                .thenThrow(new RuntimeException("No free port available in range 2200-2299"));
        when(harness.lifecycleManager.startCreated(eq(TEST_CONTAINER_ID), any(ContainerSpec.class)))
                .thenThrow(new RuntimeException("Bind for 0.0.0.0:2201 failed: port is already allocated"));
        doAnswer(invocation -> {
            cancelled.set(harness.manager.cancelLaunch(instance));
            dockerGone.set(true);
            return null;
        }).when(harness.lifecycleManager).removeIfExists(TEST_CONTAINER_ID);

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");
        launchExecutor.shutdown();
        assertTrue(launchExecutor.awaitTermination(5, TimeUnit.SECONDS), "launch worker should finish");

        assertTrue(cancelled.get(), "the launch should be cancelled while the refused container is removed");
        assertEquals("terminated", instance.getState().getName());
    }

    @Test
    void launchReleasesPortAndCleansUpContainerAfterNonRetryableStartFailure() throws Exception {
        LaunchHarness harness = launchHarness();
        when(harness.lifecycleManager.startCreated(eq(TEST_CONTAINER_ID), any(ContainerSpec.class)))
                .thenThrow(new RuntimeException("Docker daemon unavailable"));

        Instance instance = instance("i-start-failure");
        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "terminated".equals(instance.getState().getName()), Duration.ofSeconds(2));
        verify(harness.lifecycleManager).removeIfExists(TEST_CONTAINER_ID);
        verify(harness.portAllocator).release(2201);
    }

    @Test
    void launchTerminatesBeforeCleanupFailure() throws Exception {
        LaunchHarness harness = launchHarness();
        when(harness.lifecycleManager.startCreated(eq(TEST_CONTAINER_ID), any(ContainerSpec.class)))
                .thenThrow(new RuntimeException("Docker daemon unavailable"));
        doThrow(new RuntimeException("port-forward cleanup failed"))
                .when(harness.portForwardManager).unpublishAll(any(Instance.class));

        Instance instance = instance("i-cleanup-failure");
        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "terminated".equals(instance.getState().getName()), Duration.ofSeconds(2));
        verify(harness.portForwardManager).unpublishAll(instance);
    }

    @Test
    void cancelledLaunchRemovesContainerThatStartsAfterCancellation() throws Exception {
        LaunchHarness harness = launchHarness();
        CountDownLatch startEntered = new CountDownLatch(1);
        CountDownLatch allowStart = new CountDownLatch(1);
        when(harness.lifecycleManager.startCreated(eq(TEST_CONTAINER_ID), any(ContainerSpec.class))).thenAnswer(invocation -> {
            startEntered.countDown();
            assertTrue(allowStart.await(2, TimeUnit.SECONDS));
            return null;
        });

        Instance instance = instance("i-cancelled-launch");
        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        assertTrue(startEntered.await(2, TimeUnit.SECONDS), "container startup should begin");
        assertTrue(harness.manager.cancelLaunch(instance));
        verify(harness.lifecycleManager).removeIfExists(TEST_CONTAINER_ID);
        verify(harness.portAllocator).release(2201);

        allowStart.countDown();
        verify(harness.portAllocator, after(500).times(1)).release(2201);
    }

    @Test
    void cancelledLaunchRemovesContainerCreatedAfterCancellation() throws Exception {
        LaunchHarness harness = launchHarness();
        CountDownLatch createEntered = new CountDownLatch(1);
        CountDownLatch allowCreate = new CountDownLatch(1);
        when(harness.lifecycleManager.create(any(ContainerSpec.class))).thenAnswer(invocation -> {
            createEntered.countDown();
            assertTrue(allowCreate.await(2, TimeUnit.SECONDS));
            return TEST_CONTAINER_ID;
        });

        Instance instance = instance("i-cancelled-during-create");
        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        assertTrue(createEntered.await(2, TimeUnit.SECONDS), "container creation should begin");
        assertTrue(harness.manager.cancelLaunch(instance));
        assertEquals("terminated", instance.getState().getName());

        allowCreate.countDown();
        verify(harness.lifecycleManager, timeout(2_000)).removeIfExists(TEST_CONTAINER_ID);
        verify(harness.portAllocator, timeout(2_000)).release(2201);
        verify(harness.lifecycleManager, never()).startCreated(eq(TEST_CONTAINER_ID), any(ContainerSpec.class));
        assertEquals("terminated", instance.getState().getName());
    }

    @Test
    void launchPublishesThePublicAddressBeforeTheInstanceReportsRunning() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 2;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse withIp = inspectResponse("172.18.0.10");
        when(inspect.exec()).thenReturn(withIp);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        AtomicReference<String> addressWhenRunning = new AtomicReference<>("never running");
        Instance instance = new Instance() {
            @Override
            public void setState(InstanceState state) {
                if (state != null && "running".equals(state.getName())) {
                    addressWhenRunning.set(String.valueOf(getPublicIpAddress()));
                }
                super.setState(state);
            }
        };
        instance.setInstanceId("i-public-before-running");
        instance.setAssociatePublicIp(true);
        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");
        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));

        // A poller that sees running, as Terraform's wait does, must already find the address.
        assertEquals("127.0.0.1", addressWhenRunning.get());
    }

    @Test
    void launchCancelledAfterItsAddressWasPublishedKeepsNoAddress() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 2;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        ExecutorService launchExecutor = Executors.newSingleThreadExecutor();
        try {
            LaunchHarness harness = launchHarness(launchExecutor, Duration.ofMinutes(30));
            InspectContainerCmd inspect = mock(InspectContainerCmd.class);
            when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
            InspectContainerResponse withIp = inspectResponse("172.18.0.10");
            when(inspect.exec()).thenReturn(withIp);
            harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
            Instance instance = instance("i-cancelled-with-address");
            instance.setAssociatePublicIp(true);
            // Cancellation precedes address publication; the worker must finish its cleanup.
            doAnswer(invocation -> {
                instance.setState(InstanceState.terminated());
                return null;
            }).when(harness.metadataServer).registerContainer(any(), any(), any());
            harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

            launchExecutor.shutdown();
            assertTrue(launchExecutor.awaitTermination(5, TimeUnit.SECONDS), "launch worker should finish");
            assertEquals("terminated", instance.getState().getName());
            assertNull(instance.getDockerContainerId());
            assertNull(instance.getPublicIpAddress());
            assertNull(instance.getPublicDnsName());
            verify(harness.lifecycleManager).removeIfExists(TEST_CONTAINER_ID);
        } finally {
            launchExecutor.shutdownNow();
        }
    }

    @Test
    void launchMarksInstanceRunningBeforeUserDataCompletes() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 2;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse withIp = inspectResponse("172.18.0.10");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(withIp);
        CountDownLatch userDataStarted = new CountDownLatch(1);
        CountDownLatch finishUserData = new CountDownLatch(1);
        harness.stubSuccessfulExecs(userDataStarted, finishUserData);
        Instance instance = instance("i-userdata");
        instance.setUserData("#!/bin/sh\necho ready\n");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        assertTrue(userDataStarted.await(2, TimeUnit.SECONDS), "user data should start");
        assertEquals("running", instance.getState().getName());
        assertFalse(finishUserData.await(10, TimeUnit.MILLISECONDS), "user data should still be blocked");
        finishUserData.countDown();
        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));
    }

    @Test
    void userDataIsCopiedAndExecutedOutsideGuestTemporaryMounts() throws Exception {
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse withIp = inspectResponse("172.18.0.10");
        when(inspect.exec()).thenReturn(withIp);
        CountDownLatch userDataStarted = new CountDownLatch(1);
        harness.stubSuccessfulExecs(userDataStarted, new CountDownLatch(0));
        CopyArchiveToContainerCmd copy = harness.dockerClient.copyArchiveToContainerCmd(TEST_CONTAINER_ID);
        Instance instance = instance("i-userdata-persistent-path");
        instance.setUserData("#!/bin/sh\necho ready\n");

        harness.manager.launch(instance, "amazonlinux:2023", null, "us-west-2");

        assertTrue(userDataStarted.await(2, TimeUnit.SECONDS), "user data should start");
        verify(copy).withRemotePath("/var/lib");
        verify(copy, never()).withRemotePath("/tmp");
        assertTrue(harness.executedCommands.stream().anyMatch(command ->
                        Arrays.equals(command,
                                UserDataPipeline.executionCommand(UserDataPipeline.CLOUD_INIT_OUTPUT_LOG_PATH))),
                "launch must pass the guest logging wrapper to the user-data exec");
    }

    @Test
    void launchAppliesBackpressureWhenDockerLaunchesAreSaturated() throws Exception {
        ThreadPoolExecutor launchExecutor = new ThreadPoolExecutor(
                1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1),
                Ec2ContainerManager.BLOCKING_BACKPRESSURE);
        LaunchHarness harness = launchHarness(launchExecutor, Duration.ofSeconds(1));
        ExecutorService callerExecutor = Executors.newSingleThreadExecutor();
        CountDownLatch createEntered = new CountDownLatch(1);
        CountDownLatch releaseCreate = new CountDownLatch(1);
        when(harness.lifecycleManager().create(any(ContainerSpec.class))).thenAnswer(invocation -> {
            createEntered.countDown();
            releaseCreate.await(2, TimeUnit.SECONDS);
            throw new RuntimeException("test launch failure");
        });

        try {
            harness.manager().launch(instance("i-backpressure-1"), "ubuntu:24.04", null, "us-west-2");
            harness.manager().launch(instance("i-backpressure-2"), "ubuntu:24.04", null, "us-west-2");
            Future<?> waitingLaunch = callerExecutor.submit(() ->
                    harness.manager().launch(instance("i-backpressure-3"), "ubuntu:24.04", null, "us-west-2"));

            assertTrue(createEntered.await(2, TimeUnit.SECONDS), "worker launch should enter Docker launch");
            assertFalse(waitingLaunch.isDone(), "saturated launch should wait for queue capacity");

            releaseCreate.countDown();
            waitingLaunch.get(2, TimeUnit.SECONDS);
        } finally {
            releaseCreate.countDown();
            harness.manager().stop();
            callerExecutor.shutdownNow();
            launchExecutor.shutdownNow();
        }
    }

    @Test
    void userDataTimeoutClosesDockerExecStream() throws Exception {
        LaunchHarness harness = launchHarness(new ThreadPoolExecutor(
                1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1),
                new ThreadPoolExecutor.CallerRunsPolicy()), Duration.ofMillis(50));
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient().inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse withIp = inspectResponse("172.18.0.30");
        when(inspect.exec()).thenReturn(withIp);
        Closeable stream = mock(Closeable.class);
        CountDownLatch userDataStarted = new CountDownLatch(1);
        stubUserDataCallback(harness, stream, userDataStarted);
        Instance instance = instance("i-userdata-timeout");
        instance.setUserData("#!/bin/sh\necho ready\n");

        try {
            harness.manager().launch(instance, "ubuntu:24.04", null, "us-west-2");
            assertTrue(userDataStarted.await(2, TimeUnit.SECONDS), "user data should start");
            verify(stream, timeout(2_000)).close();
        } finally {
            harness.manager().stop();
        }
    }

    @Test
    void shutdownClosesActiveUserDataExecStream() throws Exception {
        LaunchHarness harness = launchHarness();
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient().inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse withIp = inspectResponse("172.18.0.31");
        when(inspect.exec()).thenReturn(withIp);
        Closeable stream = mock(Closeable.class);
        CountDownLatch userDataStarted = new CountDownLatch(1);
        stubUserDataCallback(harness, stream, userDataStarted);
        Instance instance = instance("i-userdata-shutdown");
        instance.setUserData("#!/bin/sh\necho ready\n");

        harness.manager().launch(instance, "ubuntu:24.04", null, "us-west-2");
        assertTrue(userDataStarted.await(2, TimeUnit.SECONDS), "user data should start");

        harness.manager().stop();

        verify(stream, timeout(2_000)).close();
    }

    @Test
    void launchCreatesSshdPrivilegeSeparationDirectoryBeforeStartingSshd() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse withIp = inspectResponse("172.18.0.12");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(withIp);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));

        harness.manager.launch(instance("i-sshd"), "ubuntu:24.04", TEST_SSH_PUBLIC_KEY, "us-west-2");

        awaitUntil(() -> commandIndex(harness.executedCommands, "/usr/sbin/sshd") >= 0, Duration.ofSeconds(2));

        int mkdirIndex = commandIndex(harness.executedCommands,
                "sh", "-c", "mkdir -p /run/sshd && chmod 0755 /run/sshd");
        int sshdIndex = commandIndex(harness.executedCommands, "/usr/sbin/sshd");
        assertTrue(mkdirIndex >= 0,
                "sshd startup should create the /run/sshd privilege-separation directory with mode 0755");
        assertTrue(mkdirIndex < sshdIndex,
                "/run/sshd must be created before sshd starts, otherwise sshd exits with "
                        + "\"Missing privilege separation directory\"");
    }

    @Test
    void anAttachStreamErrorOnOneSshdPathStillTriesTheNext() throws Exception {
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse withIp = inspectResponse("172.18.0.21");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(withIp);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        doAnswer(invocation -> {
            ExecStartCmd execStart = mock(ExecStartCmd.class);
            when(execStart.exec(any())).thenAnswer(startInvocation -> {
                ResultCallback<Frame> callback = startInvocation.getArgument(0);
                String[] command = harness.executedCommands.get(harness.executedCommands.size() - 1);
                if (Arrays.equals(command, new String[]{"/usr/sbin/sshd"})) {
                    callback.onError(new IllegalStateException("attach stream broke"));
                } else {
                    callback.onComplete();
                }
                return callback;
            });
            return execStart;
        }).when(harness.dockerClient).execStartCmd(anyString());

        harness.manager.launch(instance("i-sshd-retry"), "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> commandIndex(harness.executedCommands, "/usr/local/sbin/sshd") >= 0, Duration.ofSeconds(2));
        assertTrue(commandIndex(harness.executedCommands, "/usr/sbin/sshd")
                < commandIndex(harness.executedCommands, "/usr/local/sbin/sshd"));
    }

    @Test
    void anInterruptWhileStartingSshdStopsTryingFurtherSshdPaths() throws Exception {
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse withIp = inspectResponse("172.18.0.22");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(withIp);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        doAnswer(invocation -> {
            ExecStartCmd execStart = mock(ExecStartCmd.class);
            when(execStart.exec(any())).thenAnswer(startInvocation -> {
                ResultCallback<Frame> callback = startInvocation.getArgument(0);
                String[] command = harness.executedCommands.get(harness.executedCommands.size() - 1);
                if (Arrays.equals(command, new String[]{"/usr/sbin/sshd"})) {
                    Thread.currentThread().interrupt();
                } else {
                    callback.onComplete();
                }
                return callback;
            });
            return execStart;
        }).when(harness.dockerClient).execStartCmd(anyString());
        Instance instance = instance("i-sshd-interrupted");
        instance.setUserData("#!/bin/sh\necho ready\n");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        // UserData is the next step after sshd, so its exec marks sshd startup as finished.
        awaitUntil(() -> commandIndex(harness.executedCommands, Ec2ContainerManagerTest::isUserDataCommand) >= 0,
                Duration.ofSeconds(2));
        assertEquals(-1, commandIndex(harness.executedCommands, "/usr/local/sbin/sshd"));
    }

    @Test
    void launchWithoutKeyPairStillStartsSshd() throws Exception {
        // Regression for #2184: sshd previously only started when a key pair was supplied, so
        // run-instances without --key-name left no daemon listening at all ("connection refused")
        // instead of matching real AWS AMIs, which run sshd as part of normal boot regardless of
        // whether a key pair is attached to the instance.
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse withIp = inspectResponse("172.18.0.20");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(withIp);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        Instance instance = instance("i-nokeypair");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));
        ExecCreateCmd execCreate = harness.dockerClient.execCreateCmd(TEST_CONTAINER_ID);
        verify(execCreate, timeout(2000)).withCmd(eq(new String[]{"/usr/sbin/sshd"}));
        // No key pair was supplied, so nothing should have been written to authorized_keys.
        verify(harness.dockerClient, never()).copyArchiveToContainerCmd(TEST_CONTAINER_ID);
    }

    private static final String[] SSHD_INSTALL_PROBE_CMD = {"sh", "-c",
            "unset LD_LIBRARY_PATH PYTHONPATH PYTHONHOME;"
            + "if ! command -v sshd >/dev/null 2>&1 || ! command -v scp >/dev/null 2>&1; then"
            + "  if command -v dnf >/dev/null 2>&1; then dnf install -y openssh-server openssh-clients >/dev/null 2>&1;"
            + "  elif command -v yum >/dev/null 2>&1; then yum install -y openssh-server openssh-clients >/dev/null 2>&1;"
            + "  elif command -v apt-get >/dev/null 2>&1; then DEBIAN_FRONTEND=noninteractive apt-get install -y openssh-server openssh-client >/dev/null 2>&1;"
            + "  elif command -v apk >/dev/null 2>&1; then apk add --no-cache openssh >/dev/null 2>&1;"
            + "  fi;"
            + "fi;"
            + "command -v sshd >/dev/null 2>&1 || exit 1;"
            + "command -v scp >/dev/null 2>&1 || exit 2"};

    @Test
    void launchWhenSshdInstallFails_doesNotAttemptKeygenOrStart() throws Exception {
        // Regression reported as a follow-up on #2245 (duytanisme): sshd not starting even when a
        // key pair IS provided. Root cause: execInContainer() discards exit codes entirely, so a
        // shell if/elif chain with no matching package manager - or whose install command itself
        // failed (no network yet, apt lock held, etc.) - still exits 0 by bash convention with no
        // final check, meaning startSshd() proceeded to ssh-keygen and sshd regardless and still
        // logged success. This forces the install probe to report failure and asserts the later
        // steps are never even attempted, rather than running against a daemon that was never
        // installed.
        ExecCreateCmd execCreate = launchWithSshdInstallProbeExitCode(1, "i-sshdinstallfail");

        verify(execCreate, timeout(2000)).withCmd(eq(SSHD_INSTALL_PROBE_CMD));
        verify(execCreate, never()).withCmd(eq(new String[]{"ssh-keygen", "-A"}));
        verify(execCreate, never()).withCmd(eq(new String[]{"/usr/sbin/sshd"}));
    }

    @Test
    void launchWhenOnlySshClientInstallFails_stillStartsSshd() throws Exception {
        // The probe's guard now also fires when scp is missing, so a guest that already has sshd
        // but whose client-package install fails must not be reported as a plain success - that is
        // exactly the state where Packer's default scp-based file transfer breaks. It is not fatal
        // either: sshd is present and the instance is worth making reachable. The script separates
        // the two with exit 2, which warns and carries on rather than returning early.
        ExecCreateCmd execCreate = launchWithSshdInstallProbeExitCode(
                Ec2ContainerManager.SSH_CLIENT_MISSING_EXIT_CODE, "i-scpinstallfail");

        verify(execCreate, timeout(2000)).withCmd(eq(SSHD_INSTALL_PROBE_CMD));
        verify(execCreate, timeout(2000)).withCmd(eq(new String[]{"ssh-keygen", "-A"}));
        verify(execCreate, timeout(2000)).withCmd(eq(new String[]{"/usr/sbin/sshd"}));
    }

    /**
     * Launches an instance where every exec succeeds except the sshd install probe, which reports
     * {@code probeExitCode}. Returns the {@link ExecCreateCmd} the launch issued its commands
     * through so callers can assert on which steps were attempted.
     */
    private ExecCreateCmd launchWithSshdInstallProbeExitCode(int probeExitCode, String instanceId)
            throws Exception {
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse withIp = inspectResponse("172.18.0.21");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(withIp);

        ExecCreateCmd execCreate = mock(ExecCreateCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(harness.dockerClient.execCreateCmd(TEST_CONTAINER_ID)).thenReturn(execCreate);
        AtomicReference<String[]> currentCommand = new AtomicReference<>();
        when(execCreate.withCmd(any(String[].class))).thenAnswer(invocation -> {
            Object[] args = invocation.getArguments();
            currentCommand.set(args.length == 1 && args[0] instanceof String[] cmd
                    ? cmd : Arrays.copyOf(args, args.length, String[].class));
            return execCreate;
        });
        ExecCreateCmdResponse execResponse = mock(ExecCreateCmdResponse.class);
        when(execResponse.getId()).thenReturn("exec-1");
        when(execCreate.exec()).thenReturn(execResponse);

        when(harness.dockerClient.execStartCmd(anyString())).thenAnswer(invocation -> {
            ExecStartCmd execStart = mock(ExecStartCmd.class);
            when(execStart.exec(any())).thenAnswer(startInvocation -> {
                @SuppressWarnings("unchecked")
                ResultCallback<Frame> callback = startInvocation.getArgument(0);
                callback.onComplete();
                return callback;
            });
            return execStart;
        });

        // Every exec succeeds except the sshd-install probe script, simulating an image with none
        // of dnf/apt-get/apk, or whose install command itself failed.
        InspectExecCmd inspectExec = mock(InspectExecCmd.class);
        when(harness.dockerClient.inspectExecCmd(anyString())).thenReturn(inspectExec);
        when(inspectExec.exec()).thenAnswer(invocation -> {
            InspectExecResponse response = mock(InspectExecResponse.class);
            boolean isSshdInstallProbe = Arrays.equals(currentCommand.get(), SSHD_INSTALL_PROBE_CMD);
            when(response.getExitCodeLong()).thenReturn(isSshdInstallProbe ? (long) probeExitCode : 0L);
            return response;
        });

        CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(harness.dockerClient.copyArchiveToContainerCmd(TEST_CONTAINER_ID)).thenReturn(copy);
        when(copy.withTarInputStream(any(InputStream.class))).thenReturn(copy);

        Instance instance = instance(instanceId);

        harness.manager.launch(instance, "ubuntu:24.04", "ssh-ed25519 AAAAtest", "us-west-2");

        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));
        return execCreate;
    }

    private static List<ResultCallback<WaitResponse>> stubExitWatches(LaunchHarness harness) {
        List<ResultCallback<WaitResponse>> watches = new CopyOnWriteArrayList<>();
        WaitContainerCmd wait = mock(WaitContainerCmd.class, RETURNS_SELF);
        when(harness.streamingDockerClient.waitContainerCmd(TEST_CONTAINER_ID)).thenReturn(wait);
        when(wait.exec(any())).thenAnswer(invocation -> {
            ResultCallback<WaitResponse> callback = invocation.getArgument(0);
            watches.add(callback);
            return callback;
        });
        return watches;
    }

    /**
     * Stubs the container's liveness once, before the manager's threads use the mock. Stubbing a mock again while
     * another thread calls it can attach the answer to that other call, so the test flips the returned value instead.
     */
    private static AtomicReference<ContainerLiveness> stubLiveness(LaunchHarness harness) {
        AtomicReference<ContainerLiveness> liveness = new AtomicReference<>(ContainerLiveness.RUNNING);
        when(harness.lifecycleManager.probeContainer(TEST_CONTAINER_ID)).thenAnswer(invocation -> liveness.get());
        return liveness;
    }

    private static Instance launchRunningInstance(LaunchHarness harness, String instanceId,
                                                  List<ResultCallback<WaitResponse>> exitWatches) throws Exception {
        return launchRunningInstance(harness, instanceId, exitWatches, inspectResponse("192.168.215.42"));
    }

    private static Instance launchRunningInstance(LaunchHarness harness, String instanceId,
                                                  List<ResultCallback<WaitResponse>> exitWatches,
                                                  InspectContainerResponse response) throws Exception {
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(response);
        return launchRunningInstance(harness, instanceId, exitWatches, inspect);
    }

    private static Instance launchRunningInstance(LaunchHarness harness, String instanceId,
                                                  List<ResultCallback<WaitResponse>> exitWatches,
                                                  InspectContainerCmd inspect) throws Exception {
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        Instance instance = instance(instanceId);
        harness.manager.launch(instance, ResolvedAmiImage.minimal("ubuntu:24.04"), null, "us-west-2");
        awaitUntil(() -> !exitWatches.isEmpty(), Duration.ofSeconds(5));
        assertEquals("running", instance.getState().getName());
        return instance;
    }

    private static WaitResponse exitStatus(int statusCode) {
        WaitResponse response = mock(WaitResponse.class);
        when(response.getStatusCode()).thenReturn(statusCode);
        return response;
    }

    /** A launch's image resolves to the reference itself, unless a test resolves it to an id of its own. */
    private static void resolvesImagesToThemselves(ContainerLifecycleManager lifecycleManager) {
        when(lifecycleManager.resolveImageForLaunch(anyString(), any(), any()))
                .thenAnswer(invocation -> new LaunchImage(invocation.getArgument(0), null));
    }

    private static LaunchHarness launchHarness() {
        return launchHarness(null, Duration.ofMinutes(30));
    }

    private static LaunchHarness launchHarness(ExecutorService executor, Duration userDataTimeout) {
        return launchHarness(executor, userDataTimeout, namespaceHelper());
    }

    private static LaunchHarness launchHarness(ExecutorService executor, Duration userDataTimeout,
                                               SecurityGroupFirewallManager firewall) {
        return launchHarness(executor, userDataTimeout, firewall, Clock.systemUTC());
    }

    private static LaunchHarness launchHarness(ExecutorService executor, Duration userDataTimeout,
                                               SecurityGroupFirewallManager firewall, Clock clock) {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(containerBuilder.resolveImage(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        when(builder.build()).thenReturn(new ContainerSpec("ubuntu:24.04"));

        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any(ContainerSpec.class))).thenReturn(TEST_CONTAINER_ID);
        resolvesImagesToThemselves(lifecycleManager);
        when(lifecycleManager.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);

        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        when(dockerHostResolver.resolve()).thenReturn("floci");
        ContainerReachableEndpoint reachableEndpoint = mock(ContainerReachableEndpoint.class);
        when(reachableEndpoint.baseUrl()).thenReturn("http://localhost.floci.io:4680");
        PortAllocator portAllocator = mock(PortAllocator.class);
        when(portAllocator.allocate(anyInt(), anyInt())).thenReturn(2201);
        when(portAllocator.allocateAndStart(anyInt(), anyInt(), any())).thenCallRealMethod();

        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.sshPortRangeStart()).thenReturn(2200);
        when(ec2.sshPortRangeEnd()).thenReturn(2299);
        when(ec2.imdsPort()).thenReturn(9169);
        when(ec2.instanceResourceLimits()).thenReturn(true);

        DockerClient dockerClient = mock(DockerClient.class);
        stubDockerPing(dockerClient, true);
        DockerClient streamingDockerClient = mock(DockerClient.class);
        when(lifecycleManager.getStreamingDockerClient()).thenReturn(streamingDockerClient);
        Ec2MetadataServer metadataServer = mock(Ec2MetadataServer.class);
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        Ec2PortForwardManager portForwardManager = mock(Ec2PortForwardManager.class);
        VpcNetworkManager vpcNetworkManager = mock(VpcNetworkManager.class);
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("000000000000");
        Ec2ContainerManager manager = executor == null
                ? new Ec2ContainerManager(
                        containerBuilder,
                        lifecycleManager,
                        logStreamer,
                        mock(ContainerDetector.class),
                        dockerHostResolver,
                        dockerClient,
                        portAllocator,
                        config,
                        metadataServer,
                        portForwardManager,
                        regionResolver,
                        mock(ContainerNetworkReachability.class),
                        vpcNetworkManager,
                        reachableEndpoint,
                        firewall,
                        new Ec2InstanceTypeCatalog(),
                        clock)
                : new Ec2ContainerManager(
                        containerBuilder,
                        lifecycleManager,
                        logStreamer,
                        mock(ContainerDetector.class),
                        dockerHostResolver,
                        dockerClient,
                        portAllocator,
                        config,
                        metadataServer,
                        portForwardManager,
                        regionResolver,
                        mock(ContainerNetworkReachability.class),
                        vpcNetworkManager,
                        reachableEndpoint,
                        firewall,
                        executor,
                        userDataTimeout,
                        clock);
        return new LaunchHarness(manager, lifecycleManager, dockerClient, streamingDockerClient, metadataServer,
                logStreamer, containerBuilder, builder, portAllocator, portForwardManager, config, vpcNetworkManager,
                dockerHostResolver, new CopyOnWriteArrayList<>());
    }

    // ── startup reconciliation of EC2 containers orphaned by a previous run ──────

    @Test
    void launchStampsTheOwnerPortLabelOnTheInstanceContainer() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        when(harness.config.port()).thenReturn(4680);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse withIp = inspectResponse("172.18.0.12");
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(withIp);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));
        Instance instance = instance("i-owned");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));
        // Without this label the reconciler cannot tell one emulator's containers from another's
        // on a shared Docker daemon, so it could only ever be unsafe or a no-op.
        verify(harness.builder).withLabels(Map.of(Ec2ContainerManager.LABEL_OWNER, "4680"));
    }

    @Test
    void reconcileOrphanedContainersRemovesOnlyThisProcessesUnrecordedContainers() {
        LaunchHarness harness = reconcileHarness(true, 4680);
        stubContainerListing(harness.dockerClient,
                labelled("c-orphan", "4680", "us-east-1", "i-orphan"),
                labelled("c-live", "4680", "us-east-1", "i-live"),
                labelled("c-sibling", "4620", "us-east-1", "i-sibling"));

        // Only i-live still has a record. i-sibling belongs to the Floci on :4620 sharing this
        // daemon and must not be touched, however orphaned it looks from here.
        int removed = harness.manager.reconcileOrphanedContainers(
                (region, instanceId) -> "i-live".equals(instanceId));

        verify(harness.lifecycleManager, never()).removeIfExistsStrict("c-sibling");
        verify(harness.lifecycleManager, never()).removeIfExistsStrict("c-live");
        verify(harness.lifecycleManager).removeIfExistsStrict("c-orphan");
        assertEquals(1, removed);
    }

    @Test
    void reconcileOrphanedContainersLeavesStoppedInstancesAlone() {
        LaunchHarness harness = reconcileHarness(true, 4680);
        stubContainerListing(harness.dockerClient, labelled("c-stopped", "4680", "us-east-1", "i-stopped"));

        // Floci stops every running container on shutdown and keeps the id; the record comes
        // back as `stopped`, which stillDeclared answers true for. Sweeping these would break
        // stop/start across a restart.
        int removed = harness.manager.reconcileOrphanedContainers((region, instanceId) -> true);

        verify(harness.lifecycleManager, never()).removeIfExistsStrict(anyString());
        assertEquals(0, removed);
    }

    @Test
    void reconcileOrphanedContainersIgnoresContainersPredatingTheOwnerLabel() {
        LaunchHarness harness = reconcileHarness(true, 4680);
        Container unowned = mock(Container.class);
        when(unowned.getLabels()).thenReturn(Map.of(
                Ec2ContainerManager.LABEL_SERVICE, Ec2ContainerManager.SERVICE_VALUE,
                Ec2ContainerManager.LABEL_REGION, "us-east-1",
                Ec2ContainerManager.LABEL_RESOURCE_ID, "i-legacy"));
        stubContainerListing(harness.dockerClient, unowned);

        int removed = harness.manager.reconcileOrphanedContainers((region, instanceId) -> false);

        verify(harness.lifecycleManager, never()).removeIfExistsStrict(anyString());
        assertEquals(0, removed);
    }

    @Test
    void reconcileOrphanedContainersSparesAnotherNamespacesContainerOnTheSamePort() {
        // Two Flocis can share a daemon on the same internal port and are separated only by the
        // resource namespace. Keying ownership on the port alone made each reap the other's live
        // containers; the owner label carries the namespace so a sibling's container is not ours.
        LaunchHarness harness = reconcileHarness(true, 4566, "alpha");
        stubContainerListing(harness.dockerClient,
                labelled("c-ours", "alpha/4566", "us-east-1", "i-ours"),
                labelled("c-sibling", "beta/4566", "us-east-1", "i-sibling"));

        int removed = harness.manager.reconcileOrphanedContainers((region, instanceId) -> false);

        assertEquals(1, removed);
        verify(harness.lifecycleManager).removeIfExistsStrict("c-ours");
        verify(harness.lifecycleManager, never()).removeIfExistsStrict("c-sibling");
    }

    // Catches: a start on the same port that removes the instances, with their root disks, of another data directory.
    @Test
    void reconcileOrphanedContainersLeavesTheInstancesOfAnotherDataDirectory() {
        LaunchHarness harness = reconcileHarness(true, 4680);
        stubContainerListing(harness.dockerClient,
                withOwners("c-other", Map.of(Ec2ContainerManager.LABEL_OWNER, "4680",
                        ContainerStorageHelper.STATE_LABEL, "0".repeat(32)), "i-other"),
                withOwners("c-orphan", Map.of(Ec2ContainerManager.LABEL_OWNER, "4680"), "i-orphan"));

        int removed = harness.manager.reconcileOrphanedContainers((region, instanceId) -> false);

        assertEquals(1, removed);
        verify(harness.lifecycleManager).removeIfExistsStrict("c-orphan");
        verify(harness.lifecycleManager, never()).removeIfExistsStrict("c-other");
    }

    @Test
    void reconcileOrphanedContainersFindsOwnersUnderTheLegacyKeyOrBoth() {
        LaunchHarness harness = reconcileHarness(true, 4680);
        stubContainerListing(harness.dockerClient,
                withOwners("c-legacy", Map.of("floci_owner_port", "4680"), "i-legacy"),
                withOwners("c-both", Map.of("io.floci.owner", "4680", "floci_owner_port", "4680"), "i-both"),
                withOwners("c-legacy-sibling", Map.of("floci_owner_port", "4620"), "i-sibling"));

        int removed = harness.manager.reconcileOrphanedContainers((region, instanceId) -> false);

        assertEquals(2, removed);
        verify(harness.lifecycleManager).removeIfExistsStrict("c-legacy");
        verify(harness.lifecycleManager).removeIfExistsStrict("c-both");
        verify(harness.lifecycleManager, never()).removeIfExistsStrict("c-legacy-sibling");
    }

    @Test
    void reconcileOrphanedContainersLeavesAContainerWhoseOwnersDisagreeAlone() {
        LaunchHarness harness = reconcileHarness(true, 4680);
        stubContainerListing(harness.dockerClient,
                withOwners("c-new-ours", Map.of("io.floci.owner", "4680", "floci_owner_port", "4620"), "i-1"),
                withOwners("c-legacy-ours", Map.of("io.floci.owner", "4620", "floci_owner_port", "4680"), "i-2"));

        int removed = harness.manager.reconcileOrphanedContainers((region, instanceId) -> false);

        assertEquals(0, removed);
        verify(harness.lifecycleManager, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void reconcileOrphanedContainersLeavesTheRoutersToVpcRouters() {
        // Routers carry the EC2 service label and this Floci's owner, but no Region and no
        // instance id: a transit gateway's router, removed here at startup, was never set up
        // again, and the gateway's routes stayed down until it next changed.
        LaunchHarness harness = reconcileHarness(true, 4680);
        when(harness.vpcNetworkManager.enabled()).thenReturn(true);
        stubContainerListing(harness.dockerClient,
                router("c-tgw-router", TransitGatewayRouters.COMPONENT, TransitGatewayRouters.GATEWAY_LABEL,
                        "tgw-0123456789abcdef0"),
                router("c-pcx-router", VpcPeeringRouters.COMPONENT, VpcPeeringRouters.CONNECTION_LABEL,
                        "pcx-0123456789abcdef0"),
                labelled("c-orphan", "4680", "us-east-1", "i-orphan"));

        int removed = harness.manager.reconcileOrphanedContainers((region, instanceId) -> false);

        assertEquals(1, removed);
        verify(harness.lifecycleManager).removeIfExistsStrict("c-orphan");
        verify(harness.lifecycleManager, never()).removeIfExistsStrict("c-tgw-router");
        verify(harness.lifecycleManager, never()).removeIfExistsStrict("c-pcx-router");
    }

    @Test
    void reconcileOrphanedContainersSweepsTheRoutersWhileVpcNetworkingIsOff() {
        // With Docker-backed VPC networking off, VpcRouters.retainOnly lists no containers, so a
        // router a previous run left is removed here as before.
        LaunchHarness harness = reconcileHarness(true, 4680);
        when(harness.vpcNetworkManager.enabled()).thenReturn(false);
        stubContainerListing(harness.dockerClient,
                router("c-tgw-router", TransitGatewayRouters.COMPONENT, TransitGatewayRouters.GATEWAY_LABEL,
                        "tgw-0123456789abcdef0"),
                router("c-pcx-router", VpcPeeringRouters.COMPONENT, VpcPeeringRouters.CONNECTION_LABEL,
                        "pcx-0123456789abcdef0"));

        int removed = harness.manager.reconcileOrphanedContainers((region, instanceId) -> false);

        assertEquals(2, removed);
        verify(harness.lifecycleManager).removeIfExistsStrict("c-tgw-router");
        verify(harness.lifecycleManager).removeIfExistsStrict("c-pcx-router");
    }

    @Test
    void reconcileOrphanedContainersSweepsAnInstanceWhoseImageNamesARouterComponent() {
        // Docker copies an image's labels onto its containers: a component label alone does not
        // make an orphaned instance a router.
        LaunchHarness harness = reconcileHarness(true, 4680);
        when(harness.vpcNetworkManager.enabled()).thenReturn(true);
        Map<String, String> labels = new HashMap<>(Map.of(
                Ec2ContainerManager.LABEL_OWNER, "4680",
                Ec2ContainerManager.LABEL_SERVICE, Ec2ContainerManager.SERVICE_VALUE,
                Ec2ContainerManager.LABEL_REGION, "us-east-1",
                Ec2ContainerManager.LABEL_RESOURCE_ID, "i-inherited",
                ContainerStorageHelper.COMPONENT_LABEL, TransitGatewayRouters.COMPONENT));
        Container inherited = mock(Container.class);
        when(inherited.getId()).thenReturn("c-inherited");
        when(inherited.getLabels()).thenReturn(labels);
        stubContainerListing(harness.dockerClient, inherited);

        int removed = harness.manager.reconcileOrphanedContainers((region, instanceId) -> false);

        assertEquals(1, removed);
        verify(harness.lifecycleManager).removeIfExistsStrict("c-inherited");
    }

    /** A container labelled as {@code VpcRouters} labels a router: owner, service, component, resource, no Region. */
    private static Container router(String containerId, String component, String resourceLabel, String resourceId) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(containerId);
        when(container.getLabels()).thenReturn(Map.of(
                Ec2ContainerManager.LABEL_OWNER, "4680",
                Ec2ContainerManager.LABEL_SERVICE, Ec2ContainerManager.SERVICE_VALUE,
                ContainerStorageHelper.COMPONENT_LABEL, component,
                resourceLabel, resourceId,
                Ec2ContainerManager.LABEL_RESOURCE_ID, resourceId));
        return container;
    }

    private static Container withOwners(String containerId, Map<String, String> owners, String instanceId) {
        Map<String, String> labels = new HashMap<>(owners);
        labels.put(Ec2ContainerManager.LABEL_SERVICE, Ec2ContainerManager.SERVICE_VALUE);
        labels.put(Ec2ContainerManager.LABEL_REGION, "us-east-1");
        labels.put(Ec2ContainerManager.LABEL_RESOURCE_ID, instanceId);
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(containerId);
        when(container.getLabels()).thenReturn(labels);
        return container;
    }

    @Test
    void reconcileOrphanedContainersDoesNothingWhenDisabled() {
        LaunchHarness harness = reconcileHarness(false, 4680);

        assertEquals(0, harness.manager.reconcileOrphanedContainers((region, instanceId) -> false));

        verify(harness.dockerClient, never()).listContainersCmd();
    }

    private static Container labelled(String containerId, String ownerPort, String region, String instanceId) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(containerId);
        when(container.getLabels()).thenReturn(Map.of(
                Ec2ContainerManager.LABEL_SERVICE, Ec2ContainerManager.SERVICE_VALUE,
                Ec2ContainerManager.LABEL_OWNER, ownerPort,
                Ec2ContainerManager.LABEL_REGION, region,
                Ec2ContainerManager.LABEL_RESOURCE_ID, instanceId));
        return container;
    }

    private static void stubContainerListing(DockerClient dockerClient, Container... containers) {
        ListContainersCmd listCmd = mock(ListContainersCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(dockerClient.listContainersCmd()).thenReturn(listCmd);
        when(listCmd.exec()).thenReturn(new ArrayList<>(Arrays.asList(containers)));
    }

    private static LaunchHarness reconcileHarness(boolean reconcileEnabled, int ownerPort) {
        LaunchHarness harness = launchHarness();
        when(harness.config.port()).thenReturn(ownerPort);
        when(harness.config.services().ec2().reconcileContainersOnStartup()).thenReturn(reconcileEnabled);
        return harness;
    }

    private static LaunchHarness reconcileHarness(boolean reconcileEnabled, int ownerPort, String namespace) {
        LaunchHarness harness = reconcileHarness(reconcileEnabled, ownerPort);
        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        when(docker.resourceNamespace()).thenReturn(Optional.ofNullable(namespace));
        when(harness.config.docker()).thenReturn(docker);
        return harness;
    }

    private static void stubUserDataCallback(LaunchHarness harness, Closeable stream,
                                             CountDownLatch userDataStarted) throws Exception {
        AtomicReference<String[]> currentCommand = new AtomicReference<>();
        ExecCreateCmd execCreate = mock(ExecCreateCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        ExecCreateCmdResponse metadataExec = mock(ExecCreateCmdResponse.class);
        ExecCreateCmdResponse userDataExec = mock(ExecCreateCmdResponse.class);
        when(metadataExec.getId()).thenReturn("metadata-exec");
        when(userDataExec.getId()).thenReturn("userdata-exec");
        when(harness.dockerClient().execCreateCmd(TEST_CONTAINER_ID)).thenReturn(execCreate);
        when(execCreate.withCmd(any(String[].class))).thenAnswer(invocation -> {
            Object[] args = invocation.getArguments();
            currentCommand.set(args.length == 1 && args[0] instanceof String[] command
                    ? command : Arrays.copyOf(args, args.length, String[].class));
            return execCreate;
        });
        when(execCreate.exec()).thenAnswer(invocation -> {
            String[] command = currentCommand.get();
            return command != null && isUserDataCommand(command) ? userDataExec : metadataExec;
        });

        Answer<ExecStartCmd> start = invocation -> {
            String execId = invocation.getArgument(0);
            ExecStartCmd execStart = mock(ExecStartCmd.class);
            when(execStart.exec(any())).thenAnswer(startInvocation -> {
                @SuppressWarnings("unchecked")
                ResultCallback<Frame> callback = startInvocation.getArgument(0);
                if ("userdata-exec".equals(execId)) {
                    callback.onStart(stream);
                    userDataStarted.countDown();
                } else {
                    callback.onComplete();
                }
                return callback;
            });
            return execStart;
        };
        when(harness.dockerClient().execStartCmd(anyString())).thenAnswer(start);
        when(harness.streamingDockerClient().execStartCmd(anyString())).thenAnswer(start);

        InspectExecCmd inspectExec = mock(InspectExecCmd.class);
        InspectExecResponse inspectExecResponse = mock(InspectExecResponse.class);
        when(inspectExecResponse.getExitCodeLong()).thenReturn(0L);
        when(inspectExec.exec()).thenReturn(inspectExecResponse);
        when(harness.dockerClient().inspectExecCmd(anyString())).thenReturn(inspectExec);

        CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(harness.dockerClient().copyArchiveToContainerCmd(TEST_CONTAINER_ID)).thenReturn(copy);
        when(copy.withTarInputStream(any(InputStream.class))).thenReturn(copy);
        when(harness.logStreamer().generateLogStreamName(anyString())).thenReturn(TEST_LOG_STREAM_NAME);
    }

    /**
     * Index of the first exec matching {@code expected} exactly, or -1 when it was never run.
     */
    private static int commandIndex(List<String[]> executedCommands, String... expected) {
        return commandIndex(executedCommands, command -> Arrays.equals(command, expected));
    }

    private static int commandIndex(List<String[]> executedCommands, Predicate<String[]> predicate) {
        for (int i = 0; i < executedCommands.size(); i++) {
            if (predicate.test(executedCommands.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isUserDataCommand(String[] command) {
        if (command == null) {
            return false;
        }
        for (String argument : command) {
            if (argument != null && argument.contains(UserDataPipeline.USER_DATA_SCRIPT_PATH)) {
                return true;
            }
        }
        return false;
    }

    private static Instance instance(String instanceId) {
        Instance instance = new Instance();
        instance.setInstanceId(instanceId);
        return instance;
    }

    private static InspectContainerResponse inspectResponse(String ipAddress) {
        InspectContainerResponse inspect = mock(InspectContainerResponse.class);
        NetworkSettings networkSettings = mock(NetworkSettings.class);
        when(inspect.getNetworkSettings()).thenReturn(networkSettings);
        if (ipAddress != null) {
            ContainerNetwork bridge = new ContainerNetwork().withIpv4Address(ipAddress);
            when(networkSettings.getNetworks()).thenReturn(Map.of("bridge", bridge));
        }
        return inspect;
    }

    private static void awaitUntil(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "condition was not met before timeout");
    }

    @Test
    void launchRunsInstanceAsMetadataOnlyWhenNoDockerDaemonIsReachable() throws Exception {
        LaunchHarness harness = launchHarness();
        stubDockerPing(harness.dockerClient(), false);

        Instance instance = instance("i-nodocker");

        harness.manager().launch(instance, "ubuntu:24.04", null, "us-west-2");

        assertEquals("running", instance.getState().getName());
        assertNull(instance.getDockerContainerId());
        verify(harness.lifecycleManager(), never()).create(any(ContainerSpec.class));
        verify(harness.metadataServer(), never()).registerContainer(anyString(), anyString(), any());
    }

    @Test
    void launchDegradesToRunningWhenDockerDisappearsMidLaunch() throws Exception {
        LaunchHarness harness = launchHarness();
        PingCmd ping = mock(PingCmd.class);
        when(harness.dockerClient().pingCmd()).thenReturn(ping);
        doNothing().doThrow(new RuntimeException("No such file or directory")).when(ping).exec();
        when(harness.lifecycleManager().create(any(ContainerSpec.class)))
                .thenThrow(new RuntimeException("No such file or directory"));

        Instance instance = instance("i-dockergone");

        harness.manager().launch(instance, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));
    }

    @Test
    void gpuInstanceFailsInsteadOfRunningAsMetadataOnlyWhenNoDockerDaemonIsReachable() throws Exception {
        LaunchHarness harness = launchHarness();
        enableGpus(harness);
        stubDockerPing(harness.dockerClient(), false);

        Instance instance = instance("i-gpu-nodocker");
        instance.setInstanceType("g5.xlarge");

        harness.manager().launch(instance, "ubuntu:24.04", null, "us-west-2");

        // Running without a container would be a GPU request answered without the GPU.
        assertEquals("terminated", instance.getState().getName());
        verify(harness.lifecycleManager(), never()).create(any(ContainerSpec.class));
    }

    @Test
    void gpuInstanceFailsWhenDockerDisappearsMidLaunch() throws Exception {
        LaunchHarness harness = launchHarness();
        enableGpus(harness);
        PingCmd ping = mock(PingCmd.class);
        when(harness.dockerClient().pingCmd()).thenReturn(ping);
        doNothing().doThrow(new RuntimeException("No such file or directory")).when(ping).exec();
        when(harness.lifecycleManager().create(any(ContainerSpec.class)))
                .thenThrow(new RuntimeException("No such file or directory"));

        Instance instance = instance("i-gpu-dockergone");
        instance.setInstanceType("g5.xlarge");

        harness.manager().launch(instance, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "terminated".equals(instance.getState().getName()), Duration.ofSeconds(2));
    }

    @Test
    void theTeardownHookRunsOnceTheContainerIsGone() throws Exception {
        // The hook exists so callers can do work that is only valid after the container has
        // released its Docker resources, so it must actually fire on the ordinary path.
        LaunchHarness harness = launchHarness();
        stubDockerPing(harness.dockerClient(), false);
        Instance instance = instance("i-teardown-hook");
        harness.manager().launch(instance, "ubuntu:24.04", null, "us-west-2");
        AtomicBoolean ran = new AtomicBoolean(false);

        harness.manager().terminate(instance, () -> ran.set(true));

        awaitUntil(ran::get, Duration.ofSeconds(2));
    }

    @Test
    void theTeardownHookIsSkippedWhenTheContainerCouldNotBeRemoved() throws Exception {
        // Running it anyway would start work that depends on the container being gone while it
        // demonstrably is not, and nothing retries behind it. Skipping and logging is the
        // honest outcome.
        LaunchHarness harness = launchHarness();
        stubDockerPing(harness.dockerClient(), false);
        Instance instance = instance("i-teardown-hook-refused");
        harness.manager().launch(instance, "ubuntu:24.04", null, "us-west-2");
        instance.setDockerContainerId("c-stuck");
        when(harness.dockerClient().removeContainerCmd("c-stuck"))
                .thenThrow(new RuntimeException("daemon refused"));
        AtomicBoolean ran = new AtomicBoolean(false);

        harness.manager().terminate(instance, () -> ran.set(true));

        awaitUntil(() -> "terminated".equals(instance.getState().getName()), Duration.ofSeconds(2));
        assertFalse(ran.get(), "the hook must not run when the container is still present");
        verify(harness.metadataServer()).revokeInstanceCredentials(instance);
    }

    @Test
    void terminateFreesTheGpuDevicesOfAnInstanceOnceItsContainerIsRemoved() throws Exception {
        LaunchHarness harness = launchHarness();
        stubDockerPing(harness.dockerClient(), false);
        Instance instance = instance("i-gpu-freed");
        harness.manager().launch(instance, "ubuntu:24.04", null, "us-west-2");
        instance.setDockerContainerId("c-gpu-freed");
        instance.setGpuDevices(new ArrayList<>(List.of("nvidia.com/gpu=GPU-a")));
        doReturn(mock(RemoveContainerCmd.class, RETURNS_SELF))
                .when(harness.dockerClient()).removeContainerCmd(anyString());

        harness.manager().terminate(instance);

        awaitUntil(() -> instance.getGpuDevices() == null, Duration.ofSeconds(2));
        assertEquals("terminated", instance.getState().getName());
    }

    /**
     * No container id on the record does not show there is no container: one created just before
     * a crash is not recorded yet. Only the daemon saying so frees the devices.
     */
    @Test
    void terminateOfAnInstanceWithNoContainerRecordedFreesItsGpuDevicesOnlyOnceTheDaemonSaysThereIsNone()
            throws Exception {
        LaunchHarness harness = launchHarness();
        stubDockerPing(harness.dockerClient(), false);
        Instance instance = instance("i-gpu-unrecorded");
        harness.manager().launch(instance, "ubuntu:24.04", null, "us-west-2");
        instance.setGpuDevices(new ArrayList<>(List.of("nvidia.com/gpu=GPU-a")));
        when(harness.dockerClient().removeContainerCmd(anyString()))
                .thenThrow(new RuntimeException("daemon unreachable"));

        harness.manager().terminate(instance);
        awaitUntil(() -> "terminated".equals(instance.getState().getName()), Duration.ofSeconds(2));
        assertFalse(harness.manager().releaseGpuDevicesOfLeftover(instance));
        assertEquals(List.of("nvidia.com/gpu=GPU-a"), instance.getGpuDevices());

        doThrow(new NotFoundException("no such container")).when(harness.dockerClient()).removeContainerCmd(anyString());
        assertTrue(harness.manager().releaseGpuDevicesOfLeftover(instance));
        assertNull(instance.getGpuDevices());
    }

    /**
     * In count mode no devices are recorded, so a GPU container that could not be removed would
     * leave nothing behind to say its GPUs are taken once Floci is switched to naming devices.
     */
    @Test
    void aGpuInstanceWithNoDevicesRecordedIsMarkedAsHoldingSomeWhenItsContainerCannotBeRemoved() throws Exception {
        LaunchHarness harness = launchHarness();
        enableGpus(harness);
        stubDockerPing(harness.dockerClient(), false);
        Instance stuck = instance("i-gpu-count-stuck");
        stuck.setInstanceType("g5.xlarge");
        stuck.setDockerContainerId("c-gpu-count-stuck");
        when(harness.dockerClient().removeContainerCmd(anyString()))
                .thenThrow(new RuntimeException("daemon refused"));

        harness.manager().terminate(stuck);
        awaitUntil(() -> "terminated".equals(stuck.getState().getName()) && stuck.isGpuDevicesUnidentified(),
                Duration.ofSeconds(2));
        assertFalse(harness.manager().releaseGpuDevicesOfLeftover(stuck));

        // Removed without trouble: nothing is left held, and a CPU instance is never marked.
        doReturn(mock(RemoveContainerCmd.class, RETURNS_SELF))
                .when(harness.dockerClient()).removeContainerCmd(anyString());
        Instance removed = instance("i-gpu-count-removed");
        removed.setInstanceType("g5.xlarge");
        removed.setDockerContainerId("c-gpu-count-removed");
        Instance cpu = instance("i-cpu-removed");
        cpu.setDockerContainerId("c-cpu-removed");
        CountDownLatch done = new CountDownLatch(2);
        harness.manager().terminate(removed, done::countDown);
        harness.manager().terminate(cpu, done::countDown);
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertFalse(removed.isGpuDevicesUnidentified());
        assertFalse(cpu.isGpuDevicesUnidentified());
    }

    @Test
    void aFailedGpuLaunchKeepsItsDevicesUntilItsContainerCouldBeRemoved() throws Exception {
        LaunchHarness harness = launchHarness();
        enableGpus(harness, EmulatorConfig.GpuRequestMode.CDI, List.of("nvidia.com/gpu=GPU-a"));
        stubDockerPing(harness.dockerClient(), true);
        when(harness.lifecycleManager().create(any(ContainerSpec.class)))
                .thenThrow(new RuntimeException("could not create"));
        when(harness.dockerClient().removeContainerCmd(anyString()))
                .thenThrow(new RuntimeException("daemon refused"));
        Instance stuck = instance("i-gpu-failed");
        stuck.setInstanceType("g5.xlarge");
        stuck.setGpuDevices(new ArrayList<>(List.of("nvidia.com/gpu=GPU-a")));

        harness.manager().launch(stuck, "ubuntu:24.04", null, "us-west-2");

        // The failed launch itself asked for the removal, and was refused.
        verify(harness.dockerClient(), timeout(2000).atLeastOnce()).removeContainerCmd(anyString());
        awaitUntil(() -> "terminated".equals(stuck.getState().getName()), Duration.ofSeconds(2));
        assertEquals(List.of("nvidia.com/gpu=GPU-a"), stuck.getGpuDevices());

        // With the removal working, a failed launch leaves nothing held, with no one asking again.
        doReturn(mock(RemoveContainerCmd.class, RETURNS_SELF))
                .when(harness.dockerClient()).removeContainerCmd(anyString());
        Instance freed = instance("i-gpu-failed-freed");
        freed.setInstanceType("g5.xlarge");
        freed.setGpuDevices(new ArrayList<>(List.of("nvidia.com/gpu=GPU-a")));
        harness.manager().launch(freed, "ubuntu:24.04", null, "us-west-2");
        awaitUntil(() -> "terminated".equals(freed.getState().getName()) && freed.getGpuDevices() == null,
                Duration.ofSeconds(2));
    }

    @Test
    void anInstanceKeepsItsGpuDevicesUntilItsContainerCouldBeRemoved() throws Exception {
        // The container can still use the card, so another instance must not be given it.
        LaunchHarness harness = launchHarness();
        stubDockerPing(harness.dockerClient(), false);
        Instance instance = instance("i-gpu-stuck");
        harness.manager().launch(instance, "ubuntu:24.04", null, "us-west-2");
        instance.setDockerContainerId("c-gpu-stuck");
        instance.setGpuDevices(new ArrayList<>(List.of("nvidia.com/gpu=GPU-a")));
        when(harness.dockerClient().removeContainerCmd(anyString()))
                .thenThrow(new RuntimeException("daemon refused"));

        harness.manager().terminate(instance);
        awaitUntil(() -> "terminated".equals(instance.getState().getName()), Duration.ofSeconds(2));

        assertEquals(List.of("nvidia.com/gpu=GPU-a"), instance.getGpuDevices());
        assertFalse(harness.manager().releaseGpuDevicesOfLeftover(instance));
        assertEquals(List.of("nvidia.com/gpu=GPU-a"), instance.getGpuDevices());

        doReturn(mock(RemoveContainerCmd.class, RETURNS_SELF))
                .when(harness.dockerClient()).removeContainerCmd(anyString());
        assertTrue(harness.manager().releaseGpuDevicesOfLeftover(instance));
        assertNull(instance.getGpuDevices());
    }

    @Test
    void anInstanceWhoseDevicesCouldNotBeIdentifiedIsFreedOnlyWhenItsContainerIsRemoved() throws Exception {
        LaunchHarness harness = launchHarness();
        Instance instance = instance("i-gpu-bycount");
        instance.setState(InstanceState.terminated());
        instance.setGpuDevicesUnidentified(true);
        when(harness.dockerClient().removeContainerCmd(anyString()))
                .thenThrow(new RuntimeException("daemon refused"));

        assertFalse(harness.manager().releaseGpuDevicesOfLeftover(instance));
        assertTrue(instance.isGpuDevicesUnidentified());

        doReturn(mock(RemoveContainerCmd.class, RETURNS_SELF))
                .when(harness.dockerClient()).removeContainerCmd(anyString());
        assertTrue(harness.manager().releaseGpuDevicesOfLeftover(instance));
        assertFalse(instance.isGpuDevicesUnidentified());
    }

    @Test
    void theDevicesAContainerWasCreatedWithAreReadFromTheDaemon() throws Exception {
        LaunchHarness harness = launchHarness();
        Instance instance = instance("i-gpu-read");
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse response = mock(InspectContainerResponse.class);
        HostConfig hostConfig = mock(HostConfig.class);
        when(harness.dockerClient().inspectContainerCmd(anyString())).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);
        when(response.getHostConfig()).thenReturn(hostConfig);

        when(hostConfig.getDeviceRequests()).thenReturn(List.of(new DeviceRequest().withDriver("cdi")
                .withDeviceIds(List.of("nvidia.com/gpu=GPU-a", "nvidia.com/gpu=GPU-b"))));
        assertEquals(Optional.of(List.of("nvidia.com/gpu=GPU-a", "nvidia.com/gpu=GPU-b")),
                harness.manager().gpuDevicesOfContainer(instance));

        // Given by count: the daemon chose the devices, and the request does not say which.
        when(hostConfig.getDeviceRequests()).thenReturn(List.of(new DeviceRequest().withCount(1)));
        assertEquals(Optional.empty(), harness.manager().gpuDevicesOfContainer(instance));

        when(hostConfig.getDeviceRequests()).thenReturn(null);
        assertEquals(Optional.of(List.of()), harness.manager().gpuDevicesOfContainer(instance));

        when(inspect.exec()).thenThrow(new NotFoundException("no such container"));
        assertEquals(Optional.of(List.of()), harness.manager().gpuDevicesOfContainer(instance));

        // Unreachable is not the same as absent: the container may be there with its devices.
        doThrow(new RuntimeException("daemon unreachable")).when(inspect).exec();
        assertEquals(Optional.empty(), harness.manager().gpuDevicesOfContainer(instance));
    }

    @Test
    void metadataOnlyInstanceStopsStartsAndTerminatesWithoutAContainer() throws Exception {
        LaunchHarness harness = launchHarness();
        stubDockerPing(harness.dockerClient(), false);
        Instance instance = instance("i-lifecycle");

        harness.manager().launch(instance, "ubuntu:24.04", null, "us-west-2");
        assertEquals("running", instance.getState().getName());

        harness.manager().stop(instance);
        assertEquals("stopped", instance.getState().getName());

        harness.manager().start(instance);
        assertEquals("running", instance.getState().getName());

        harness.manager().terminate(instance);
        awaitUntil(() -> "terminated".equals(instance.getState().getName()), Duration.ofSeconds(2));
    }

    @Test
    void launchKnownInstanceTypeAppliesResourceLimitsFromCatalog() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse inspectResponse = inspectResponse("172.18.0.12");
        when(inspect.exec()).thenReturn(inspectResponse);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));

        Instance instance = instance("i-limits-known");
        instance.setInstanceType("t3.micro");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");
        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));

        verify(harness.builder).withMemoryMb(1024);
        verify(harness.builder).withCpuUnits(2048);
    }

    @Test
    void launchDifferentInstanceTypesProduceDifferentLimits() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient.inspectContainerCmd(anyString())).thenReturn(inspect);
        InspectContainerResponse inspectResponse = inspectResponse("172.18.0.12");
        when(inspect.exec()).thenReturn(inspectResponse);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));

        Instance inst1 = instance("i-t2-micro");
        inst1.setInstanceType("t2.micro");
        harness.manager.launch(inst1, "ubuntu:24.04", null, "us-west-2");
        awaitUntil(() -> "running".equals(inst1.getState().getName()), Duration.ofSeconds(2));

        verify(harness.builder).withMemoryMb(1024);
        verify(harness.builder).withCpuUnits(1024);

        Instance inst2 = instance("i-t3-small");
        inst2.setInstanceType("t3.small");
        harness.manager.launch(inst2, "ubuntu:24.04", null, "us-west-2");
        awaitUntil(() -> "running".equals(inst2.getState().getName()), Duration.ofSeconds(2));

        verify(harness.builder).withMemoryMb(2048);
        verify(harness.builder).withCpuUnits(2048);
    }

    @Test
    void launchUnknownInstanceTypeLaunchesUnboundedWithoutLimits() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse inspectResponse = inspectResponse("172.18.0.12");
        when(inspect.exec()).thenReturn(inspectResponse);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));

        Instance instance = instance("i-unknown-type");
        instance.setInstanceType("custom.unknown.type");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");
        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));

        assertEquals("running", instance.getState().getName());
        verify(harness.builder, never()).withMemoryMb(anyInt());
        verify(harness.builder, never()).withCpuUnits(anyInt());
    }

    @Test
    void launchWithResourceLimitsDisabledProducesNoLimits() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        when(harness.config.services().ec2().instanceResourceLimits()).thenReturn(false);

        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse inspectResponse = inspectResponse("172.18.0.12");
        when(inspect.exec()).thenReturn(inspectResponse);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));

        Instance instance = instance("i-disabled-limits");
        instance.setInstanceType("t3.micro");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");
        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));

        assertEquals("running", instance.getState().getName());
        verify(harness.builder, never()).withMemoryMb(anyInt());
        verify(harness.builder, never()).withCpuUnits(anyInt());
    }

    @Test
    void launchGpuInstanceTypeRequestsItsGpusOnTheContainer() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        enableGpus(harness);

        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse inspectResponse = inspectResponse("172.18.0.12");
        when(inspect.exec()).thenReturn(inspectResponse);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));

        Instance instance = instance("i-gpu");
        instance.setInstanceType("g5.12xlarge");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");
        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));

        // The request is part of the container, so StartInstances and RebootInstances, which start
        // the same container again, keep it.
        verify(harness.builder).withGpuCount(4);
    }

    @Test
    void launchGpuInstanceRequestsTheDevicesRunInstancesGaveIt() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;
        LaunchHarness harness = launchHarness();
        enableGpus(harness, EmulatorConfig.GpuRequestMode.CDI, List.of("nvidia.com/gpu=0", "nvidia.com/gpu=1"));

        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(harness.dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse inspectResponse = inspectResponse("172.18.0.12");
        when(inspect.exec()).thenReturn(inspectResponse);
        harness.stubSuccessfulExecs(new CountDownLatch(0), new CountDownLatch(0));

        Instance instance = instance("i-gpu-reserved");
        instance.setInstanceType("g4dn.xlarge");
        instance.setGpuDevices(List.of("nvidia.com/gpu=1"));

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");
        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));

        // Not the first allowed device, which another instance may hold.
        verify(harness.builder).withCdiDevices(List.of("nvidia.com/gpu=1"));
    }

    @Test
    void gpuInstanceGivenNoDevicesAtLaunchFailsRatherThanChoosingSome() throws Exception {
        LaunchHarness harness = launchHarness();
        enableGpus(harness, EmulatorConfig.GpuRequestMode.CDI, List.of("nvidia.com/gpu=0"));

        Instance instance = instance("i-gpu-unreserved");
        instance.setInstanceType("g4dn.xlarge");

        harness.manager.launch(instance, "ubuntu:24.04", null, "us-west-2");

        awaitUntil(() -> "terminated".equals(instance.getState().getName()), Duration.ofSeconds(2));
        verify(harness.lifecycleManager(), never()).create(any(ContainerSpec.class));
    }

    @Test
    void launchProducesContainerSpecWithCatalogMemoryAndCpuLimits() throws Exception {
        Ec2ContainerManager.containerBridgeIpAttempts = 1;
        Ec2ContainerManager.containerBridgeIpPollMillis = 1;

        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        when(dockerHostResolver.resolve()).thenReturn("floci");
        ContainerReachableEndpoint reachableEndpoint = mock(ContainerReachableEndpoint.class);
        when(reachableEndpoint.baseUrl()).thenReturn("http://localhost.floci.io:4680");
        PortAllocator portAllocator = mock(PortAllocator.class);
        when(portAllocator.allocate(anyInt(), anyInt())).thenReturn(2201);
        when(portAllocator.allocateAndStart(anyInt(), anyInt(), any())).thenCallRealMethod();

        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.sshPortRangeStart()).thenReturn(2200);
        when(ec2.sshPortRangeEnd()).thenReturn(2299);
        when(ec2.imdsPort()).thenReturn(9169);
        when(ec2.instanceResourceLimits()).thenReturn(true);

        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        when(docker.network()).thenReturn(Optional.empty());
        when(docker.logMaxSize()).thenReturn("10m");
        when(docker.logMaxFile()).thenReturn("3");
        when(docker.extraLabels()).thenReturn(List.of());
        when(docker.resourceNamespace()).thenReturn(Optional.empty());
        when(docker.imageRegistryBase()).thenReturn(Optional.empty());
        when(config.docker()).thenReturn(docker);

        ContainerBuilder realBuilder = new ContainerBuilder(
                config,
                dockerHostResolver,
                mock(EmbeddedDnsServer.class));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);
        when(lifecycleManager.create(specCaptor.capture())).thenReturn(TEST_CONTAINER_ID);
        when(lifecycleManager.isContainerRunning(TEST_CONTAINER_ID)).thenReturn(true);
        resolvesImagesToThemselves(lifecycleManager);

        DockerClient dockerClient = mock(DockerClient.class);
        stubDockerPing(dockerClient, true);
        Ec2MetadataServer metadataServer = mock(Ec2MetadataServer.class);
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        Ec2PortForwardManager portForwardManager = mock(Ec2PortForwardManager.class);
        VpcNetworkManager vpcNetworkManager = mock(VpcNetworkManager.class);
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("000000000000");

        Ec2ContainerManager manager = new Ec2ContainerManager(
                realBuilder,
                lifecycleManager,
                logStreamer,
                mock(ContainerDetector.class),
                dockerHostResolver,
                dockerClient,
                portAllocator,
                config,
                metadataServer,
                portForwardManager,
                regionResolver,
                mock(ContainerNetworkReachability.class),
                vpcNetworkManager,
                reachableEndpoint,
                new Ec2InstanceTypeCatalog());

        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd(TEST_CONTAINER_ID)).thenReturn(inspect);
        InspectContainerResponse inspectResponse = inspectResponse("172.18.0.12");
        when(inspect.exec()).thenReturn(inspectResponse);

        Instance instance = instance("i-spec-limits");
        instance.setInstanceType("t3.micro");

        manager.launch(instance, "ubuntu:24.04", null, "us-west-2");
        awaitUntil(() -> "running".equals(instance.getState().getName()), Duration.ofSeconds(2));

        ContainerSpec capturedSpec = specCaptor.getValue();
        assertEquals(1024L * 1024 * 1024, capturedSpec.memoryBytes());
        assertEquals(2_000_000_000L, capturedSpec.nanoCpus());
    }

    /** Stubs the daemon reachability probe every launch makes before touching Docker. */
    private static void enableGpus(LaunchHarness harness) {
        enableGpus(harness, EmulatorConfig.GpuRequestMode.COUNT, null);
    }

    private static void enableGpus(LaunchHarness harness, EmulatorConfig.GpuRequestMode mode, List<String> devices) {
        EmulatorConfig.GpuConfig gpu = GpuFixtures.gpu(mode, devices);
        when(harness.config().services().ec2().gpu()).thenReturn(gpu);
    }

    private static void stubDockerPing(DockerClient dockerClient, boolean reachable) {
        PingCmd ping = mock(PingCmd.class);
        when(dockerClient.pingCmd()).thenReturn(ping);
        if (!reachable) {
            doThrow(new RuntimeException("No such file or directory")).when(ping).exec();
        }
    }

    private record LaunchHarness(Ec2ContainerManager manager,
                                 ContainerLifecycleManager lifecycleManager,
                                 DockerClient dockerClient,
                                 DockerClient streamingDockerClient,
                                 Ec2MetadataServer metadataServer,
                                 ContainerLogStreamer logStreamer,
                                 ContainerBuilder containerBuilder,
                                 ContainerBuilder.Builder builder,
                                 PortAllocator portAllocator,
                                 Ec2PortForwardManager portForwardManager,
                                 EmulatorConfig config,
                                 VpcNetworkManager vpcNetworkManager,
                                 DockerHostResolver dockerHostResolver,
                                 List<String[]> executedCommands) {
        void stubSuccessfulExecs(CountDownLatch userDataStarted, CountDownLatch finishUserData) throws Exception {
            AtomicReference<String[]> currentCommand = new AtomicReference<>();
            ExecCreateCmd execCreate = mock(ExecCreateCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
            ExecCreateCmdResponse metadataExec = mock(ExecCreateCmdResponse.class);
            ExecCreateCmdResponse userDataExec = mock(ExecCreateCmdResponse.class);
            when(metadataExec.getId()).thenReturn("metadata-exec");
            when(userDataExec.getId()).thenReturn("userdata-exec");
            when(dockerClient.execCreateCmd(TEST_CONTAINER_ID)).thenReturn(execCreate);
            when(execCreate.withCmd(any(String[].class))).thenAnswer(invocation -> {
                Object[] args = invocation.getArguments();
                if (args.length == 1 && args[0] instanceof String[] command) {
                    currentCommand.set(command);
                } else {
                    currentCommand.set(Arrays.copyOf(args, args.length, String[].class));
                }
                executedCommands.add(currentCommand.get());
                return execCreate;
            });
            when(execCreate.exec()).thenAnswer(invocation -> {
                String[] command = currentCommand.get();
                if (command != null && isUserDataCommand(command)) {
                    return userDataExec;
                }
                return metadataExec;
            });

            // Startable on either client, so a test can verify which pool each exec's output used.
            Answer<ExecStartCmd> start = invocation -> {
                String execId = invocation.getArgument(0);
                ExecStartCmd execStart = mock(ExecStartCmd.class);
                when(execStart.exec(any())).thenAnswer(startInvocation -> {
                    @SuppressWarnings("unchecked")
                    ResultCallback<Frame> callback = startInvocation.getArgument(0);
                    if ("userdata-exec".equals(execId)) {
                        userDataStarted.countDown();
                        // test docker api frame
                        Frame frame = new Frame(StreamType.STDOUT, TEST_USER_DATA_OUTPUT.getBytes(StandardCharsets.UTF_8));
                        callback.onNext(frame);
                        finishUserData.await(2, TimeUnit.SECONDS);
                    }
                    callback.onComplete();
                    return callback;
                });
                return execStart;
            };
            when(dockerClient.execStartCmd(anyString())).thenAnswer(start);
            when(streamingDockerClient.execStartCmd(anyString())).thenAnswer(start);

            InspectExecCmd inspectExec = mock(InspectExecCmd.class);
            InspectExecResponse inspectExecResponse = mock(InspectExecResponse.class);
            when(inspectExecResponse.getExitCodeLong()).thenReturn(0L);
            when(inspectExec.exec()).thenReturn(inspectExecResponse);
            when(dockerClient.inspectExecCmd(anyString())).thenReturn(inspectExec);

            CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
            when(dockerClient.copyArchiveToContainerCmd(TEST_CONTAINER_ID)).thenReturn(copy);
            when(copy.withTarInputStream(any(InputStream.class))).thenReturn(copy);

            when(logStreamer.generateLogStreamName(anyString())).thenReturn(TEST_LOG_STREAM_NAME);
        }
    }
}
