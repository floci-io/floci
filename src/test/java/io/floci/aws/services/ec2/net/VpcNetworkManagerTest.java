package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.command.CreateNetworkResponse;
import com.github.dockerjava.api.command.DisconnectFromNetworkCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.ListNetworksCmd;
import com.github.dockerjava.api.command.RemoveNetworkCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ContainerNetworkSettings;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VpcNetworkManagerTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";

    private DockerClient docker;
    private EmulatorConfig config;
    private VpcNetworkManager manager;
    private List<Network> existingNetworks;
    private List<String> removedNetworks;

    @BeforeEach
    void setUp() {
        existingNetworks = new ArrayList<>();
        removedNetworks = new ArrayList<>();
        docker = mock(DockerClient.class);
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.port()).thenReturn(4650);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().ec2().mock()).thenReturn(false);
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        when(config.services().ec2().vpcNetworks().fallbackPool()).thenReturn("10.240.0.0/12");
        when(config.services().ec2().vpcNetworks().fallbackPrefixLength()).thenReturn(16);
        when(config.services().ec2().vpcNetworks().reconcileOnStartup()).thenReturn(true);
        when(config.services().ec2().vpcNetworks().driver()).thenReturn("bridge");
        when(config.docker().extraLabels()).thenReturn(List.of());
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());

        ListNetworksCmd list = mock(ListNetworksCmd.class, RETURNS_SELF);
        when(list.exec()).thenAnswer(invocation -> List.copyOf(existingNetworks));
        when(docker.listNetworksCmd()).thenReturn(list);

        // Inspect resolves against the same fixture list, so a network with live endpoints can be
        // told apart from one that does not exist yet.
        when(docker.inspectNetworkCmd()).thenAnswer(listCall -> {
            InspectNetworkCmd inspect = mock(InspectNetworkCmd.class);
            String[] requested = new String[1];
            when(inspect.withNetworkId(anyString())).thenAnswer(call -> {
                requested[0] = call.getArgument(0);
                return inspect;
            });
            when(inspect.exec()).thenAnswer(call -> existingNetworks.stream()
                    .filter(n -> n.getId().equals(requested[0]) || n.getName().equals(requested[0]))
                    .findFirst()
                    .orElseThrow(() -> new NotFoundException("no such network")));
            return inspect;
        });

        CreateNetworkCmd create = mock(CreateNetworkCmd.class, RETURNS_SELF);
        when(create.exec()).thenReturn(new CreateNetworkResponse());
        when(docker.createNetworkCmd()).thenReturn(create);

        ListContainersCmd containers = mock(ListContainersCmd.class, RETURNS_SELF);
        when(containers.exec()).thenReturn(List.of());
        when(docker.listContainersCmd()).thenReturn(containers);

        ConnectToNetworkCmd connect = mock(ConnectToNetworkCmd.class, RETURNS_SELF);
        when(docker.connectToNetworkCmd()).thenReturn(connect);

        when(docker.disconnectFromNetworkCmd())
                .thenReturn(mock(DisconnectFromNetworkCmd.class, RETURNS_SELF));

        when(docker.removeNetworkCmd(anyString())).thenAnswer(invocation -> {
            removedNetworks.add(invocation.getArgument(0));
            return mock(RemoveNetworkCmd.class, RETURNS_SELF);
        });

        manager = new VpcNetworkManager(config, docker);
    }

    @Test
    void deletingVpcRemovesANetworkWhoseCreationIsStillInFlight() throws Exception {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(docker.createNetworkCmd().exec()).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return new CreateNetworkResponse();
        });

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> attaching = executor.submit(() ->
                    manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address));
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                Future<?> deleting = executor.submit(() -> manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1"));
                await().atMost(2, TimeUnit.SECONDS)
                        .until(() -> manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").isEmpty());
                release.countDown();
                attaching.get(2, TimeUnit.SECONDS);
                deleting.get(2, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }

        assertEquals(List.of(manager.networkName(ACCOUNT, REGION, "vpc-1")), removedNetworks);
        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-2", address).isEmpty());
        verify(docker.createNetworkCmd(), times(1)).exec();
    }

    @Test
    void anAttachThatWasPlanningWhenVpcWasDeletedCannotCreateItsNetwork() throws Exception {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(docker.listNetworksCmd().exec()).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return List.of();
        });

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<Boolean> attaching = executor.submit(() ->
                    manager.attachContainer(ACCOUNT, REGION, "vpc-1", "container-1"));
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");
            } finally {
                release.countDown();
            }
            assertFalse(attaching.get(2, TimeUnit.SECONDS));
        }

        verify(docker, never()).createNetworkCmd();
        assertTrue(removedNetworks.isEmpty());
    }

    // Catches: a start on the same port after which an instance of another data directory cannot start any more, as the
    // network it is on is gone; or one that keeps the range of a network nothing is on.
    @Test
    void aNetworkStaysWithTheStoppedInstanceOfAnotherDataDirectory() {
        existingNetwork("with-instance", "10.1.0.0/16", ourLabels("vpc-1", "4650"));
        existingNetwork("without-instance", "10.2.0.0/16", ourLabels("vpc-2", "4650"));
        existingNetwork("with-leftover", "10.3.0.0/16", ourLabels("vpc-3", "4650"));
        stoppedOn(Map.of("with-instance", Map.of(ContainerStorageHelper.STATE_LABEL, "0".repeat(32)),
                "with-leftover", Map.of(ContainerStorageHelper.OWNER_LABEL, "4650")));

        manager.reconcileOrphans((region, vpcId) -> Set.of());

        assertEquals(List.of("without-instance", "with-leftover"), removedNetworks);
    }

    // Catches: one network whose containers Docker does not list ending the sweep for those after it.
    @Test
    void aNetworkWhoseContainersCannotBeListedStaysAndTheOthersGo() {
        existingNetwork("unlisted", "10.1.0.0/16", ourLabels("vpc-1", "4650"));
        existingNetwork("orphan", "10.2.0.0/16", ourLabels("vpc-2", "4650"));
        ListContainersCmd failing = mock(ListContainersCmd.class, RETURNS_SELF);
        when(failing.exec()).thenThrow(new IllegalStateException("Docker is busy")).thenReturn(List.of());
        when(docker.listContainersCmd()).thenReturn(failing);

        manager.reconcileOrphans((region, vpcId) -> Set.of());

        assertEquals(List.of("orphan"), removedNetworks);
    }

    // Catches: the default VPC, which has one network name for every data directory, taking the network from under an
    // instance that another one keeps, as it makes the network on its own range or deletes the VPC.
    @ParameterizedTest
    @CsvSource({"10.217.0.0/16, true", "10.217.0.0/16, false", "10.9.0.0/16, true", "10.9.0.0/16, false"})
    void theDefaultVpcsNetworkStaysWithTheStoppedInstanceOfAnotherDataDirectory(String range, boolean anothers) {
        String network = manager.networkName(ACCOUNT, REGION, "vpc-default");
        existingNetwork(network, range, ourLabels("vpc-default", "4650"));
        stoppedOn(Map.of(network, anothers ? Map.of(ContainerStorageHelper.STATE_LABEL, "0".repeat(32))
                : Map.of(ContainerStorageHelper.OWNER_LABEL, "4650")));
        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.217.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-default", "subnet-default", "10.217.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default").orElseThrow();

        manager.attach(ACCOUNT, REGION, "vpc-default", "subnet-default", "container-1", address);
        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-default");

        assertEquals(anothers, removedNetworks.isEmpty(), removedNetworks::toString);
    }

    // Catches: an instance, a router or a prefix that is given the address of a container another data directory made on
    // the default VPC's network, so Docker refuses it or never starts the other one again. With the VPC on record, as
    // after an earlier start on this directory, and without.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAddressOfAnotherDataDirectoryIsNotGivenOut(boolean onRecord) {
        Map<String, String> other = Map.of(ContainerStorageHelper.STATE_LABEL, "0".repeat(32));
        String network = manager.networkName(ACCOUNT, REGION, "vpc-default");
        existingNetwork(network, "10.221.0.0/16", ourLabels("vpc-default", "4650"));
        listed(onNetwork(network, "10.221.0.2", "10.221.0.2", other),
                onNetwork(network, "10.221.1.10", "10.221.1.10", other),
                onNetwork(network, "10.221.1.11", "", other),
                onNetwork(network, null, "10.221.1.12", other),
                onNetwork(network, "10.221.1.13", "10.221.1.13", Map.of(ContainerStorageHelper.OWNER_LABEL, "4650")),
                onNetwork("bridge", null, "10.221.1.14", other),
                onNetwork(network, "10.221.1.230", "", other),
                mock(Container.class));

        manager.reconcileOrphans((region, vpcId) -> onRecord ? Set.of(ACCOUNT) : Set.of());
        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.221.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-default", "subnet-default", "10.221.1.0/24");

        assertEquals(List.of(), removedNetworks);
        assertEquals(Optional.of("10.221.1.13"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default"));
        assertEquals(Optional.of("10.221.1.14"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default"));
        assertFalse(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-default", "10.221.1.11"));
        assertEquals("[10.221.1.208/28]",
                manager.allocatePrefixes(ACCOUNT, REGION, "subnet-default", 1, Set.of()).toString());
        InspectContainerCmd router = mock(InspectContainerCmd.class);
        when(router.exec()).thenReturn(mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS));
        when(docker.inspectContainerCmd("router")).thenReturn(router);
        assertEquals(Optional.of("10.221.0.3"),
                manager.attachContainerHoldingAddress(ACCOUNT, REGION, "vpc-default", "router"));
    }

    // Catches: an instance launched into a full subnet, whose address comes from the subnet's records alone, that takes
    // the address of a stopped container of another data directory, so that one does not start again.
    @Test
    void anInstanceStaysOffTheNetworkRatherThanTakeAnAddressOfAnotherDataDirectory() {
        String network = manager.networkName(ACCOUNT, REGION, "vpc-default");
        existingNetwork(network, "10.223.0.0/16", ourLabels("vpc-default", "4650"));
        listed(onNetwork(network, "10.223.1.10", "", Map.of(ContainerStorageHelper.STATE_LABEL, "0".repeat(32))));
        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.223.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-default", "subnet-default", "10.223.1.0/24");

        assertEquals(Optional.empty(),
                manager.attach(ACCOUNT, REGION, "vpc-default", "subnet-default", "container-1", "10.223.1.10"));
        verify(docker, never()).connectToNetworkCmd();
        assertEquals(Optional.of(network),
                manager.attach(ACCOUNT, REGION, "vpc-default", "subnet-default", "container-1", "10.223.1.11"));
    }

    // Catches: a Docker that fails to list the containers, which nothing but a debug line tells.
    @Test
    void theLogWarnsWhenDockerDoesNotTellTheAddressesOfOtherDataDirectories() {
        ListContainersCmd failing = mock(ListContainersCmd.class, RETURNS_SELF);
        when(failing.exec()).thenThrow(new InternalServerErrorException("timeout"));
        when(docker.listContainersCmd()).thenReturn(failing);
        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.224.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-default", "subnet-default", "10.224.1.0/24");
        List<Optional<String>> allocated = new ArrayList<>();

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(VpcNetworkManager.class,
                () -> allocated.add(manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default"))));

        assertEquals(List.of(Optional.of("10.224.1.10")), allocated);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains(manager.networkName(ACCOUNT, REGION, "vpc-default")),
                warnings.getFirst());
    }

    // Catches: a data directory with a new ID, whose own containers have its former one, that loses the addresses of its
    // instances and nodes.
    @Test
    void aRecordedHolderTakesItsAddressBackWhateverIdItsContainerHas() {
        String network = manager.networkName(ACCOUNT, REGION, "vpc-default");
        Map<String, String> former = Map.of(ContainerStorageHelper.STATE_LABEL, "1".repeat(32));
        listed(onNetwork(network, "10.222.1.10", "10.222.1.10", former), onNetwork(network, "10.222.1.11", "", former));
        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.222.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-default", "subnet-default", "10.222.1.0/24");

        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-default", "10.222.1.10"));
        assertFalse(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-default", "10.222.1.10"));
        assertFalse(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-default", "10.222.1.11"));
        assertEquals(Optional.of("10.222.1.12"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default"));
        manager.releasePrivateIp(ACCOUNT, REGION, "subnet-default", "10.222.1.10");
        assertTrue(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-default", "10.222.1.10"));
    }

    /** Docker lists a stopped container with these labels on each of the networks, and no other container. */
    private void stoppedOn(Map<String, Map<String, String>> labelsByNetwork) {
        when(docker.listContainersCmd()).thenAnswer(listing -> {
            ListContainersCmd running = mock(ListContainersCmd.class, RETURNS_SELF);
            when(running.exec()).thenReturn(List.of());
            ListContainersCmd all = mock(ListContainersCmd.class, RETURNS_SELF);
            when(all.exec()).thenReturn(List.of());
            when(running.withShowAll(true)).thenReturn(all);
            labelsByNetwork.forEach((network, labels) ->
                    when(all.withNetworkFilter(List.of(network))).thenAnswer(asked -> {
                        Container container = mock(Container.class);
                        when(container.getLabels()).thenReturn(labels);
                        when(all.exec()).thenReturn(List.of(container));
                        return all;
                    }));
            return running;
        });
    }

    private void listed(Container... containers) {
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(list.exec()).thenReturn(List.of(containers));
        when(docker.listContainersCmd()).thenReturn(list);
    }

    /** A container on {@code network} that is set to the address {@code set} and has {@code current}, stopped blank. */
    private static Container onNetwork(String network, String set, String current, Map<String, String> labels) {
        ContainerNetwork endpoint = new ContainerNetwork().withIpv4Address(current)
                .withIpamConfig(set == null ? null : new ContainerNetwork.Ipam().withIpv4Address(set));
        Container container = mock(Container.class);
        when(container.getLabels()).thenReturn(labels);
        when(container.getNetworkSettings())
                .thenReturn(new ContainerNetworkSettings().withNetworks(Map.of(network, endpoint)));
        return container;
    }

    private void existingNetwork(String name, String subnet, Map<String, String> labels) {
        existingNetwork(name, subnet, labels, Map.of());
    }

    @Test
    void deletingAVpcAfterARestartRemovesTheNetworkItsPredecessorCreated() {
        // A restarted process declares the VPC again but has not materialised it: no instance in
        // it has started since. The network from before the restart must still go with the VPC.
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        manager.reconcileOrphans((region, vpcId) -> Set.of(ACCOUNT)); // startup: the VPC is still declared
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

        assertEquals(List.of(networkName), removedNetworks);
    }

    @Test
    void thePredecessorsNetworkGoesWithItsVpcWithStartupReapingOffToo() {
        when(config.services().ec2().vpcNetworks().reconcileOnStartup()).thenReturn(false);
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        existingNetwork("floci-vpc-4650-us-east-1-vpc-dead", "10.7.0.0/16", ourLabels("vpc-dead", "4650"));
        manager.reconcileOrphans((region, vpcId) -> "vpc-1".equals(vpcId) ? Set.of(ACCOUNT) : Set.of());
        assertTrue(removedNetworks.isEmpty(), "with reaping off an orphan stays");
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

        assertEquals(List.of(networkName), removedNetworks);
    }

    @Test
    void aPredecessorsNetworkUnderItsLegacyNameGoesWithItsVpc() {
        // A version before the floci-aws- prefix named the network floci-vpc-...; it is deleted
        // by that name, not by the one this version would give it.
        String legacyName = "floci-vpc-4650-us-east-1-vpc-1";
        existingNetwork(legacyName, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        manager.reconcileOrphans((region, vpcId) -> Set.of(ACCOUNT));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

        assertEquals(List.of(legacyName), removedNetworks);
    }

    @Test
    void bothSpellingsOfAPredecessorsNetworkGoWithAVpcThisRunNeverMaterialised() {
        // An upgrade plus another restart can leave both: the legacy bridge on a fallback CIDR and
        // the current-named one on the declared CIDR. Neither may be forgotten.
        String legacyName = "floci-vpc-4650-us-east-1-vpc-1";
        String currentName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(legacyName, "10.200.0.0/16", ourLabels("vpc-1", "4650"));
        existingNetwork(currentName, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        manager.reconcileOrphans((region, vpcId) -> Set.of(ACCOUNT));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

        assertEquals(2, removedNetworks.size(), "each removed once: " + removedNetworks);
        assertEquals(Set.of(legacyName, currentName), Set.copyOf(removedNetworks));
    }

    @Test
    void aVpcThisRunMaterialisedNextToItsPredecessorsLegacyNetworkTakesBothWithIt() {
        // An instance started after the restart: this run created the computed-name network while
        // the legacy-named one from before still exists. Deleting the VPC removes both.
        String legacyName = "floci-vpc-4650-us-east-1-vpc-1";
        existingNetwork(legacyName, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        manager.reconcileOrphans((region, vpcId) -> Set.of(ACCOUNT));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isPresent());

        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

        assertEquals(List.of(manager.networkName(ACCOUNT, REGION, "vpc-1"), legacyName), removedNetworks);
    }

    @Test
    void aVpcThisRunReusedItsPredecessorsNetworkForRemovesItOnce() {
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        manager.reconcileOrphans((region, vpcId) -> Set.of(ACCOUNT));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isPresent());

        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

        assertEquals(List.of(networkName), removedNetworks);
    }

    @Test
    void declaringAndDeletingUnusedNetworksDoesNotContactDocker() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-private", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-private", "subnet-a", "10.0.1.0/24");
        manager.declareVpc(ACCOUNT, REGION, "vpc-public", "42.0.0.0/16");
        manager.forgetSubnet(ACCOUNT, REGION, "subnet-a");
        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-private");
        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-public");

        verifyNoInteractions(docker);
        assertTrue(manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").isEmpty());
        assertTrue(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-public").isEmpty());
    }

    @Test
    void collisionChecksSeeNetworksAddedAfterDeclaration() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-late", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-late", "subnet-late", "10.0.1.0/24");
        existingNetwork("external", "10.0.0.0/16", Map.of());

        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-late").orElseThrow();

        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-late"));
        assertFalse(address.startsWith("10.0."));
    }

    @Test
    void addingASubnetAfterPlanningKeepsExistingLeases() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.10"));
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-b", "10.0.2.0/24");

        assertEquals("10.0.1.11", manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow());
        assertEquals("10.0.2.10", manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-b").orElseThrow());
    }

    @Test
    void declaringAnotherVpcDoesNotWaitForBlockedDockerPlanning() throws Exception {
        manager.declareVpc(ACCOUNT, REGION, "vpc-planning", "10.0.0.0/16");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(docker.listNetworksCmd().exec()).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return List.of();
        });
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<Optional<String>> planning = executor.submit(() ->
                    manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-planning"));
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                Future<?> declaration = executor.submit(() ->
                        manager.declareVpc(ACCOUNT, REGION, "vpc-new", "10.1.0.0/16"));
                declaration.get(1, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertEquals("10.0.0.0/16", planning.get(2, TimeUnit.SECONDS).orElseThrow());
        }
    }

    @Test
    void declaringASubnetDoesNotWaitForDockerMaterialization() throws Exception {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        InspectNetworkCmd inspect = mock(InspectNetworkCmd.class, RETURNS_SELF);
        when(docker.inspectNetworkCmd()).thenReturn(inspect);
        when(inspect.exec()).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            throw new NotFoundException("network not created yet");
        });

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<Optional<String>> attaching = executor.submit(() ->
                    manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address));
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                Future<?> declaration = executor.submit(() ->
                        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-b", "10.0.2.0/24"));
                declaration.get(1, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertTrue(attaching.get(2, TimeUnit.SECONDS).isPresent());
        }
        assertEquals("10.0.2.10", manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-b").orElseThrow());
    }

    /**
     * A router leaves a VPC network of this deployment's, and says so; not one of another kind or deployment, nor one
     * Docker failed to disconnect it from.
     */
    @Test
    void aContainerLeavesAVpcNetworkOfThisDeploymentWhenDockerDisconnectsIt() {
        Map<String, String> ours = Map.of(ContainerStorageHelper.COMPONENT_LABEL, VpcNetworkManager.COMPONENT_VALUE,
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        existingNetwork("floci-vpc-ours", "10.1.0.0/16", ours, Map.of());
        existingNetwork("bridge", "172.17.0.0/16", Map.of(), Map.of());
        existingNetwork("floci-vpc-theirs", "10.2.0.0/16", Map.of(
                ContainerStorageHelper.COMPONENT_LABEL, VpcNetworkManager.COMPONENT_VALUE,
                ContainerStorageHelper.OWNER_LABEL, "another-deployment"), Map.of());

        assertEquals(VpcNetworkManager.Departure.LEFT, manager.leaveVpcNetwork("floci-vpc-ours", "router"));
        assertEquals(VpcNetworkManager.Departure.NOT_LEFT, manager.leaveVpcNetwork("bridge", "router"));
        assertEquals(VpcNetworkManager.Departure.NOT_LEFT, manager.leaveVpcNetwork("floci-vpc-theirs", "router"));

        DisconnectFromNetworkCmd failing = mock(DisconnectFromNetworkCmd.class, RETURNS_SELF);
        doThrow(new RuntimeException("endpoint busy")).when(failing).exec();
        when(docker.disconnectFromNetworkCmd()).thenReturn(failing);
        assertEquals(VpcNetworkManager.Departure.FAILED, manager.leaveVpcNetwork("floci-vpc-ours", "router"));
    }

    /**
     * A container Docker finds off the network already, or gone, isn't disconnected by this call, so it isn't reported
     * as having left; nor is that warned about, as a failure would be.
     */
    @Test
    void aContainerOffTheNetworkAlreadyIsNeitherDisconnectedNorAFailure() {
        existingNetwork("floci-vpc-ours", "10.1.0.0/16", Map.of(
                ContainerStorageHelper.COMPONENT_LABEL, VpcNetworkManager.COMPONENT_VALUE,
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)), Map.of());
        DisconnectFromNetworkCmd gone = mock(DisconnectFromNetworkCmd.class, RETURNS_SELF);
        doThrow(new NotFoundException("No such container: router")).when(gone).exec();
        DisconnectFromNetworkCmd off = mock(DisconnectFromNetworkCmd.class, RETURNS_SELF);
        doThrow(new InternalServerErrorException("container router is not connected to network floci-vpc-ours"))
                .when(off).exec();
        List<VpcNetworkManager.Departure> left = new ArrayList<>();

        List<LogRecord> logs = LogCapture.capture(VpcNetworkManager.class, () -> {
            when(docker.disconnectFromNetworkCmd()).thenReturn(gone);
            left.add(manager.leaveVpcNetwork("floci-vpc-ours", "router"));
            when(docker.disconnectFromNetworkCmd()).thenReturn(off);
            left.add(manager.leaveVpcNetwork("floci-vpc-ours", "router"));
        });

        assertEquals(List.of(VpcNetworkManager.Departure.NOT_LEFT, VpcNetworkManager.Departure.NOT_LEFT), left);
        assertEquals(List.of(), logs.stream().filter(log -> log.getLevel().intValue() >= Level.WARNING.intValue())
                .map(LogCapture::formatted).toList());
    }

    /**
     * A network Docker can't inspect may be a VPC network the router is still on: that is a failure to leave it, so the
     * router isn't adopted with an endpoint nothing tracks. A network Docker doesn't know is no VPC network to leave.
     */
    @Test
    void aNetworkDockerFailsToInspectIsAFailureToLeaveIt() {
        InspectNetworkCmd failing = mock(InspectNetworkCmd.class, RETURNS_SELF);
        doThrow(new InternalServerErrorException("daemon busy")).when(failing).exec();
        when(docker.inspectNetworkCmd()).thenReturn(failing);
        assertEquals(VpcNetworkManager.Departure.FAILED, manager.leaveVpcNetwork("floci-vpc-ours", "router"));

        InspectNetworkCmd gone = mock(InspectNetworkCmd.class, RETURNS_SELF);
        doThrow(new NotFoundException("no such network")).when(gone).exec();
        when(docker.inspectNetworkCmd()).thenReturn(gone);
        assertEquals(VpcNetworkManager.Departure.NOT_LEFT, manager.leaveVpcNetwork("floci-vpc-ours", "router"));
    }

    private void existingNetwork(String name, String subnet, Map<String, String> labels,
                                 Map<String, Network.ContainerNetworkConfig> containers) {
        Network network = mock(Network.class);
        when(network.getContainers()).thenReturn(containers);
        when(network.getName()).thenReturn(name);
        when(network.getId()).thenReturn(name);
        when(network.getLabels()).thenReturn(labels);
        when(network.getIpam()).thenReturn(new Network.Ipam()
                .withConfig(new Network.Ipam.Config().withSubnet(subnet)));
        existingNetworks.add(network);
    }

    // ─── The ordinary case: the declared CIDR is what the instance gets ───────

    @Test
    void usesTheDeclaredCidrAndAllocatesInsideTheDeclaredSubnet() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        assertFalse(manager.isSubstituted(ACCOUNT, REGION, "vpc-1"));
        assertEquals("10.0.0.0/16", manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").orElseThrow());
        assertEquals("10.0.1.0/24", manager.effectiveSubnetCidr(ACCOUNT, REGION, "subnet-a").orElseThrow());

        Cidr4 declared = Cidr4.parse("10.0.1.0/24").orElseThrow();
        for (int i = 0; i < 5; i++) {
            String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
            long value = Cidr4.parse(address + "/32").orElseThrow().network();
            assertTrue(declared.containsAddress(value), address + " should be inside 10.0.1.0/24");
            assertNotEquals("10.0.1.0", address, "never the network address");
            assertNotEquals("10.0.1.1", address, "never the Docker gateway");
        }
    }

    @Test
    void handsOutADistinctAddressEachTime() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String first = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        String second = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        assertNotEquals(first, second);
    }

    @Test
    void aReleasedAddressIsHandedOutAgainRatherThanExhaustingTheSubnet() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-tiny", "10.0.9.0/28");

        List<String> allocated = new ArrayList<>();
        Optional<String> next;
        while ((next = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-tiny")).isPresent()) {
            allocated.add(next.get());
        }
        assertTrue(allocated.size() >= 4, "a /28 should yield several usable addresses");
        assertTrue(manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-tiny").isEmpty(), "and then be exhausted");

        manager.releasePrivateIp(ACCOUNT, REGION, "subnet-tiny", allocated.get(0));
        assertEquals(allocated.get(0), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-tiny").orElseThrow(),
                "a terminated instance's address must come back into circulation");
    }

    // ─── Prefixes: /28 blocks a container hands its own addresses out of ────

    @Test
    void prefixesAreTheHighestFreeSlashTwentyEightsOfTheSubnet() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        // .240/28 would hold .255, which AWS reserves; a block one of whose addresses something else holds is skipped.
        assertEquals(List.of("10.0.1.224/28", "10.0.1.192/28"), manager.allocatePrefixes(ACCOUNT, REGION, "subnet-a",
                2, Set.of("10.0.1.215")).stream().map(Cidr4::toString).toList());
        // The prefixes' addresses are leased until they are released.
        assertFalse(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.230"));
        manager.releasePrefix(ACCOUNT, REGION, "subnet-a", Cidr4.parse("10.0.1.224/28").orElseThrow());
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.230"));
    }

    @Test
    void aSubnetWithNoSlashTwentyEightClearOfReservedAddressesLeasesNoPrefix() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-small", "10.0.9.0/27");

        assertTrue(manager.allocatePrefixes(ACCOUNT, REGION, "subnet-small", 1, Set.of()).isEmpty());
    }

    @Test
    void theAddressesContainersHoldOnTheVpcNetworkAreReadFromDocker() {
        Network.ContainerNetworkConfig endpoint = endpointAt("10.0.1.231/16");
        existingNetwork(manager.networkName(ACCOUNT, REGION, "vpc-1"), "10.0.0.0/16", ourLabels("vpc-1", "4650"),
                Map.of("container-1", endpoint));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        assertEquals(Optional.of(Set.of("10.0.1.231")),
                manager.networkEndpointAddresses(ACCOUNT, REGION, "subnet-a"));
    }

    @Test
    void aNetworkNotCreatedYetHoldsNoAddressAndOneDockerCannotDescribeHoldsUnknownOnes() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        assertEquals(Optional.of(Set.of()), manager.networkEndpointAddresses(ACCOUNT, REGION, "subnet-a"));

        InspectNetworkCmd failing = mock(InspectNetworkCmd.class, RETURNS_SELF);
        when(failing.exec()).thenThrow(new RuntimeException("daemon timed out"));
        when(docker.inspectNetworkCmd()).thenReturn(failing);
        assertEquals(Optional.empty(), manager.networkEndpointAddresses(ACCOUNT, REGION, "subnet-a"));
    }

    @Test
    void aRestartReservesAPrefixOnlyWhenNoneOfItsAddressesIsLeasedOrHeld() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        Cidr4 held = Cidr4.parse("10.0.1.224/28").orElseThrow();

        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.20"));
        assertFalse(manager.reservePrefix(ACCOUNT, REGION, "subnet-a", held, Set.of("10.0.1.233")),
                "a container holds 10.0.1.233");
        assertTrue(manager.reservePrefix(ACCOUNT, REGION, "subnet-a", held, Set.of()));
        assertFalse(manager.reservePrefix(ACCOUNT, REGION, "subnet-a", held, Set.of()), "its addresses are leased now");
        assertFalse(manager.reservePrefix(ACCOUNT, REGION, "subnet-a", Cidr4.parse("10.0.1.16/28").orElseThrow(),
                Set.of()), "10.0.1.20 is leased");
        assertFalse(manager.reservePrefix(ACCOUNT, REGION, "subnet-a", Cidr4.parse("10.0.2.0/28").orElseThrow(),
                Set.of()), "outside the subnet");
        assertFalse(manager.reservePrefix(ACCOUNT, REGION, "subnet-a", Cidr4.parse("10.0.1.64/27").orElseThrow(),
                Set.of()), "not a /28");
    }

    @Test
    void aContainerAttachedWithoutAnAddressTakesTheLowestOneNothingLeasesOrHolds() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-low", "10.0.0.0/24");
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-low", "10.0.0.2"));
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-low", "10.0.0.3"));
        Network.ContainerNetworkConfig endpoint = endpointAt("10.0.0.4/16");
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "10.0.0.0/16", ourLabels("vpc-1", "4650"), Map.of("container-1", endpoint));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS));
        when(docker.inspectContainerCmd("node-1")).thenReturn(inspect);
        ConnectToNetworkCmd connect = docker.connectToNetworkCmd();

        assertTrue(manager.attachContainer(ACCOUNT, REGION, "vpc-1", "node-1"));

        ArgumentCaptor<ContainerNetwork> placed = ArgumentCaptor.forClass(ContainerNetwork.class);
        verify(connect).withContainerNetwork(placed.capture());
        assertEquals("10.0.0.5", placed.getValue().getIpamConfig().getIpv4Address());
    }

    /** A VPC peering router: the containers on the network fill .2 to .9, so it takes .10, which no instance gets. */
    @Test
    void anAddressAContainerHoldsIsGivenToNoInstance() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-low", "10.0.0.0/24");
        Map<String, Network.ContainerNetworkConfig> endpoints = new LinkedHashMap<>();
        for (int host = 2; host < 10; host++) {
            endpoints.put("container-" + host, endpointAt("10.0.0." + host + "/16"));
        }
        existingNetwork(manager.networkName(ACCOUNT, REGION, "vpc-1"), "10.0.0.0/16", ourLabels("vpc-1", "4650"),
                endpoints);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS));
        when(docker.inspectContainerCmd("router-1")).thenReturn(inspect);

        assertEquals(Optional.of("10.0.0.10"),
                manager.attachContainerHoldingAddress(ACCOUNT, REGION, "vpc-1", "router-1"));

        assertEquals(Optional.of("10.0.0.11"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-low"));
        assertFalse(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-low", "10.0.0.10"));
    }

    /** Docker refuses the address picked, and puts it at one an instance has leased: it leaves rather than hold it. */
    @Test
    void aContainerDockerPutsAtALeasedAddressHoldsNoneAndLeaves() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-low", "10.0.0.0/24");
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "10.0.0.0/16", ourLabels("vpc-1", "4650"), Map.of());
        assertEquals(Optional.of("10.0.0.10"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-low"));
        InspectContainerResponse detached = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        InspectContainerResponse attached = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        ContainerNetwork onTheNetwork = mock(ContainerNetwork.class);
        when(onTheNetwork.getIpAddress()).thenReturn("10.0.0.10");
        when(attached.getNetworkSettings().getNetworks()).thenReturn(Map.of(networkName, onTheNetwork));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(detached, attached);
        when(docker.inspectContainerCmd("router-1")).thenReturn(inspect);
        ConnectToNetworkCmd connect = docker.connectToNetworkCmd();
        doThrow(new ConflictException("Address already in use")).doNothing().when(connect).exec();
        DisconnectFromNetworkCmd disconnect = docker.disconnectFromNetworkCmd();

        assertEquals(Optional.empty(), manager.attachContainerHoldingAddress(ACCOUNT, REGION, "vpc-1", "router-1"));

        verify(disconnect).withContainerId("router-1");
        verify(disconnect).exec();
        // The address it was refused at is held no more.
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-low", "10.0.0.2"));
    }

    /** As a restart finds a router there before the subnet is planned; given back once the router goes. */
    @Test
    void aHeldAddressIsGivenToNoInstanceOfASubnetPlannedLaterUntilReleased() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        assertTrue(manager.holdAddress(ACCOUNT, REGION, "vpc-1", "10.0.0.10"));
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-low", "10.0.0.0/24");

        assertEquals(Optional.of("10.0.0.11"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-low"));
        assertFalse(manager.holdAddress(ACCOUNT, REGION, "vpc-1", "10.0.0.11"));

        manager.releaseAddress(ACCOUNT, REGION, "vpc-1", "10.0.0.10");
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-low", "10.0.0.10"));
    }

    @Test
    void aContainerDockerRefusesAtThePickedAddressIsAttachedWhereDockerPutsIt() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-low", "10.0.0.0/24");
        existingNetwork(manager.networkName(ACCOUNT, REGION, "vpc-1"), "10.0.0.0/16", ourLabels("vpc-1", "4650"),
                Map.of());
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS));
        when(docker.inspectContainerCmd("node-1")).thenReturn(inspect);
        ConnectToNetworkCmd connect = docker.connectToNetworkCmd();
        doThrow(new ConflictException("Address already in use")).doNothing().when(connect).exec();

        assertTrue(manager.attachContainer(ACCOUNT, REGION, "vpc-1", "node-1"));

        verify(connect, times(2)).exec();
        verify(connect, times(1)).withContainerNetwork(any());
    }

    // ─── Restart: addresses persisted instances still hold ───────────────────

    @Test
    void aReservedAddressIsNeverHandedOutAgain() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        // What a restart looks like: the lease table is empty, but a live container holds .10.
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.10"));

        for (int i = 0; i < 20; i++) {
            assertNotEquals("10.0.1.10", manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow(),
                    "the address a restored instance still holds must not be re-allocated");
        }
    }

    @Test
    void reservingTheSameAddressTwiceRefusesTheSecondClaimWithoutThrowing() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.11"));
        assertFalse(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.11"),
                "two instances claiming one address is reported, not thrown");
    }

    @Test
    void reservingAnAddressOutsideTheSubnetRangeRefusesWithoutThrowing() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        assertFalse(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "172.31.4.9"),
                "an address from a range this subnet no longer uses cannot be reserved");
        assertFalse(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "not-an-address"));
        assertFalse(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-unknown", "10.0.1.10"),
                "a subnet with no Docker-backed range has nothing to reserve in");
        // None of that poisoned the pool.
        assertTrue(manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").isPresent());
    }

    @Test
    void aReservedAddressComesBackAfterRelease() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-tiny", "10.0.9.0/28");

        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-tiny", "10.0.9.10"));
        manager.releasePrivateIp(ACCOUNT, REGION, "subnet-tiny", "10.0.9.10");

        List<String> allocated = new ArrayList<>();
        Optional<String> next;
        while ((next = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-tiny")).isPresent()) {
            allocated.add(next.get());
        }
        assertTrue(allocated.contains("10.0.9.10"),
                "a terminated restored instance's address must return to circulation");
    }

    // ─── Launch: an address RunInstances names for itself ────────────────────

    @Test
    void aClaimedAddressIsNeverHandedOutAndLeavesTheAllocationOrderAlone() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        assertTrue(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.250"));

        assertEquals("10.0.1.10", manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow(),
                "a claimed address must not move the cursor past it");
        List<String> allocated = new ArrayList<>();
        Optional<String> next;
        while ((next = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a")).isPresent()) {
            allocated.add(next.get());
        }
        assertFalse(allocated.contains("10.0.1.250"), "the claimed address must never be handed out");
        assertTrue(allocated.contains("10.0.1.254"), "the addresses after it are still handed out");
    }

    @Test
    void claimingALeasedOrOutOfRangeAddressRefusesWithoutThrowing() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String leased = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertFalse(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-a", leased));
        assertFalse(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-a", "172.31.4.9"));
        assertFalse(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-unknown", "10.0.1.20"));
    }

    @Test
    void subnetsInTheSameVpcGetDisjointRangesOnOneNetwork() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-b", "10.0.2.0/24");

        assertEquals("10.0.1.0/24", manager.effectiveSubnetCidr(ACCOUNT, REGION, "subnet-a").orElseThrow());
        assertEquals("10.0.2.0/24", manager.effectiveSubnetCidr(ACCOUNT, REGION, "subnet-b").orElseThrow());
        // Same VPC, so the same Docker network: subnets inside a VPC route to each other in AWS.
        assertEquals(manager.networkNameFor(ACCOUNT, REGION, "vpc-1"), manager.networkNameFor(ACCOUNT, REGION, "vpc-1"));
    }

    // ─── The three substitution triggers ─────────────────────────────────────

    @Test
    void substitutesWhenTheDeclaredCidrIsOutsideRfc1918() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-public", "54.0.0.0/16");
        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-public"));
        Cidr4 effective = Cidr4.parse(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-public").orElseThrow()).orElseThrow();
        assertTrue(effective.isRfc1918());
        assertTrue(Cidr4.parse("10.240.0.0/12").orElseThrow().contains(effective));
    }

    @Test
    void substitutesWhenNoCidrIsDeclared() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-blank", null);
        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-blank"));
        assertTrue(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-blank").isPresent());
    }

    @Test
    void substitutesWhenTheDeclaredCidrCollidesWithAnExistingDockerNetwork() {
        // OrbStack's default bridge on this machine.
        existingNetwork("orbstack", "192.168.215.0/24", Map.of());

        manager.declareVpc(ACCOUNT, REGION, "vpc-clash", "192.168.215.0/24");

        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-clash"));
        Cidr4 effective = Cidr4.parse(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-clash").orElseThrow()).orElseThrow();
        assertFalse(effective.overlaps(Cidr4.parse("192.168.215.0/24").orElseThrow()));
    }

    @Test
    void twoVpcsMayDeclareTheSameCidrAndBothKeepWorking() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-1", "10.0.1.0/24");
        manager.declareVpc(ACCOUNT, REGION, "vpc-2", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-2", "subnet-2", "10.0.1.0/24");

        assertFalse(manager.isSubstituted(ACCOUNT, REGION, "vpc-1"), "the first claim keeps the declared range");
        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-2"), "the second is substituted, not rejected");

        Cidr4 first = Cidr4.parse(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").orElseThrow()).orElseThrow();
        Cidr4 second = Cidr4.parse(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-2").orElseThrow()).orElseThrow();
        assertFalse(first.overlaps(second));

        // Both still allocate: a duplicate CIDR must not leave a VPC unusable.
        String a = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-1").orElseThrow();
        String b = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-2").orElseThrow();
        assertTrue(first.containsAddress(Cidr4.parse(a + "/32").orElseThrow().network()));
        assertTrue(second.containsAddress(Cidr4.parse(b + "/32").orElseThrow().network()));
    }

    @Test
    void aSubnetOutsideItsVpcRangeIsRemappedInsideIt() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-stray", "172.16.5.0/24");

        Cidr4 effective = Cidr4.parse(manager.effectiveSubnetCidr(ACCOUNT, REGION, "subnet-stray").orElseThrow()).orElseThrow();
        assertTrue(Cidr4.parse("10.0.0.0/16").orElseThrow().contains(effective),
                "an address must be routable on the VPC's own network to mean anything");
    }

    // ─── Materialisation and attachment ──────────────────────────────────────

    @Test
    void createsTheNetworkWithTheEffectiveCidrOnFirstAttach() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isPresent());

        ArgumentCaptor<Network.Ipam> ipam = ArgumentCaptor.forClass(Network.Ipam.class);
        verify(docker.createNetworkCmd()).withIpam(ipam.capture());
        assertEquals("10.0.0.0/16", ipam.getValue().getConfig().get(0).getSubnet());
        verify(docker.connectToNetworkCmd()).withContainerId("container-1");
    }

    @Test
    void refusesToAttachAnAddressItDidNotPlan() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        // The synthesised address Ec2Service falls back to: outside the network's IPAM pool.
        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", "172.31.0.11").isEmpty());
        verify(docker, never()).connectToNetworkCmd();
    }

    @Test
    void adoptsALeftoverNetworkOnlyWhenItsSubnetIsTheOneThisVpcAllocatesFrom() {
        // A Floci restart: the bridge for vpc-1 survived, on the range vpc-1 still plans from.
        existingNetwork(manager.networkName(ACCOUNT, REGION, "vpc-1"), "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isPresent());

        verify(docker, never()).createNetworkCmd();
        assertTrue(removedNetworks.isEmpty(), "a matching network is reused, not churned");
    }

    @Test
    void connectsCurrentFlociContainerBeforeAttachingInstanceToVpcNetwork() {
        CurrentContainerNetworkResolver currentContainerNetworkResolver =
                mock(CurrentContainerNetworkResolver.class);
        when(currentContainerNetworkResolver.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        VpcNetworkManager dockerHostedManager =
                new VpcNetworkManager(config, docker, currentContainerNetworkResolver);
        String networkName = dockerHostedManager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertTrue(dockerHostedManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());

        ConnectToNetworkCmd connect = docker.connectToNetworkCmd();
        verify(connect).withContainerId("floci-container");
        verify(connect).withContainerId("instance-1");
        verify(currentContainerNetworkResolver).membershipChanged();
        verify(connect, times(2)).withNetworkId(networkName);
    }

    @Test
    void theCurrentFlociContainerTakesTheLowestAddressNoOtherContainerOnTheNetworkHolds() {
        CurrentContainerNetworkResolver currentContainerNetworkResolver = mock(CurrentContainerNetworkResolver.class);
        when(currentContainerNetworkResolver.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        VpcNetworkManager dockerHostedManager = new VpcNetworkManager(config, docker, currentContainerNetworkResolver);
        Network.ContainerNetworkConfig endpoint = endpointAt("10.0.0.2/16");
        existingNetwork(dockerHostedManager.networkName(ACCOUNT, REGION, "vpc-1"), "10.0.0.0/16",
                ourLabels("vpc-1", "4650"), Map.of("instance-0", endpoint));
        dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertTrue(dockerHostedManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());

        ArgumentCaptor<ContainerNetwork> placed = ArgumentCaptor.forClass(ContainerNetwork.class);
        verify(docker.connectToNetworkCmd(), times(2)).withContainerNetwork(placed.capture());
        assertEquals(List.of("10.0.0.3", address), placed.getAllValues().stream()
                .map(network -> network.getIpamConfig().getIpv4Address()).toList());
    }

    @Test
    void doesNotReconnectCurrentFlociContainerAlreadyAttachedToVpcNetwork() {
        CurrentContainerNetworkResolver currentContainerNetworkResolver =
                mock(CurrentContainerNetworkResolver.class);
        when(currentContainerNetworkResolver.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        VpcNetworkManager dockerHostedManager =
                new VpcNetworkManager(config, docker, currentContainerNetworkResolver);
        String networkName = dockerHostedManager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "10.0.0.0/16", ourLabels("vpc-1", "4650"), Map.of(
                "floci-container", mock(Network.ContainerNetworkConfig.class)));
        dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertTrue(dockerHostedManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());

        ConnectToNetworkCmd connect = docker.connectToNetworkCmd();
        verify(connect, never()).withContainerId("floci-container");
        verify(connect).withContainerId("instance-1");
        verify(currentContainerNetworkResolver).membershipChanged();
    }

    @Test
    void deletingVpcDisconnectsFlociAndLetsTheNextVpcReuseItsDeclaredCidr() {
        VpcNetworkManager dockerHostedManager = dockerHostedManager("floci-container");
        NetworkLifecycle network = new NetworkLifecycle(dockerHostedManager, "floci-container");
        try {
            dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
            dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
            String address = dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
            assertTrue(dockerHostedManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());
            dockerHostedManager.detach(ACCOUNT, REGION, "vpc-1", "instance-1");
            dockerHostedManager.forgetSubnet(ACCOUNT, REGION, "subnet-a");

            dockerHostedManager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");
            dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-2", "10.0.0.0/16");
            dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-2", "subnet-b", "10.0.1.0/24");

            assertEquals(address, dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-b").orElseThrow(),
                    "deleting the first VPC must release its Docker IPAM reservation");
            assertTrue(existingNetworks.isEmpty());
            assertTrue(network.endpoints.isEmpty());
        } finally {
            dockerHostedManager.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deletingAdoptedVpcDisconnectsItsExistingFlociEndpoint(boolean shortContainerId) {
        String fullContainerId = "0123456789abcdef".repeat(4);
        String resolvedContainerId = shortContainerId ? fullContainerId.substring(0, 12) : fullContainerId;
        VpcNetworkManager dockerHostedManager = dockerHostedManager(resolvedContainerId);
        NetworkLifecycle network = new NetworkLifecycle(dockerHostedManager, fullContainerId);
        network.endpoints.put(fullContainerId, mock(Network.ContainerNetworkConfig.class));
        existingNetwork(network.name, "10.0.0.0/16", ourLabels("vpc-1", "4650"), network.endpoints);
        try {
            dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
            dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
            String address = dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
            assertTrue(dockerHostedManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());
            dockerHostedManager.detach(ACCOUNT, REGION, "vpc-1", "instance-1");

            dockerHostedManager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

            assertTrue(existingNetworks.isEmpty(), "an adopted self endpoint must not keep the network alive");
            assertTrue(network.endpoints.isEmpty());
        } finally {
            dockerHostedManager.shutdown();
        }
    }

    @Test
    void reapingAnOrphanedNetworkWithEndpointsReportsAMembershipChange() {
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        VpcNetworkManager dockerHostedManager = new VpcNetworkManager(config, docker, resolver);
        try {
            existingNetwork("floci-vpc-4650-us-east-1-vpc-dead", "10.7.0.0/16", ourLabels("vpc-dead", "4650"),
                    Map.of("floci-container", mock(Network.ContainerNetworkConfig.class),
                            "crashed-instance", mock(Network.ContainerNetworkConfig.class)));
            existingNetwork("floci-vpc-4650-us-east-1-vpc-gone", "10.8.0.0/16", ourLabels("vpc-gone", "4650"));

            dockerHostedManager.reconcileOrphans((region, vpcId) -> Set.of());

            assertEquals(List.of("floci-vpc-4650-us-east-1-vpc-dead", "floci-vpc-4650-us-east-1-vpc-gone"),
                    removedNetworks);
            verify(resolver, times(1)).membershipChanged();
        } finally {
            dockerHostedManager.shutdown();
        }
    }

    @Test
    void deletingVpcDisconnectsTheRecordedFlociEndpointAndLeavesOthersAttached() {
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        when(resolver.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        VpcNetworkManager dockerHostedManager = new VpcNetworkManager(config, docker, resolver);
        NetworkLifecycle network = new NetworkLifecycle(dockerHostedManager, "floci-container");
        try {
            dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
            dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
            String address = dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
            assertTrue(dockerHostedManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());
            network.endpoints.put("foreign-container", mock(Network.ContainerNetworkConfig.class));
            when(resolver.resolveContainerId()).thenReturn(Optional.of("foreign-container"));

            dockerHostedManager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

            assertEquals(Set.of("instance-1", "foreign-container"), network.endpoints.keySet(),
                    "normal teardown detaches only Floci, leaving other endpoints to drain");
            assertEquals(1, existingNetworks.size(), "Docker must retain a network with live guest endpoints");
            verify(resolver, times(2)).membershipChanged();
        } finally {
            dockerHostedManager.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deletingVpcWithoutASelfEndpointNeedsNoDisconnect(boolean resolverAvailable) {
        VpcNetworkManager hostManager = resolverAvailable
                ? dockerHostedManager(null) : new VpcNetworkManager(config, docker);
        NetworkLifecycle network = new NetworkLifecycle(hostManager, "floci-container");
        try {
            hostManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
            hostManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
            String address = hostManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
            assertTrue(hostManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());
            network.endpoints.remove("instance-1");

            hostManager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

            assertTrue(existingNetworks.isEmpty());
            verify(docker, never()).disconnectFromNetworkCmd();
        } finally {
            hostManager.shutdown();
        }
    }

    @Test
    void deletingVpcRetriesATransientFlociDisconnectFailure() throws Exception {
        VpcNetworkManager dockerHostedManager = dockerHostedManager("floci-container");
        NetworkLifecycle network = new NetworkLifecycle(dockerHostedManager, "floci-container");
        try {
            dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
            dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
            String address = dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
            assertTrue(dockerHostedManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());
            dockerHostedManager.detach(ACCOUNT, REGION, "vpc-1", "instance-1");
            network.failNextDisconnect.set(true);

            dockerHostedManager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

            assertTrue(network.removed.await(5, TimeUnit.SECONDS),
                    "teardown must retry disconnecting Floci before retrying network removal");
            assertTrue(network.endpoints.isEmpty());
            assertTrue(existingNetworks.isEmpty());
        } finally {
            dockerHostedManager.shutdown();
        }
    }

    private VpcNetworkManager dockerHostedManager(String containerId) {
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        when(resolver.resolveContainerId()).thenReturn(Optional.ofNullable(containerId));
        return new VpcNetworkManager(config, docker, resolver);
    }

    private final class NetworkLifecycle {
        final String name;
        final Map<String, Network.ContainerNetworkConfig> endpoints = new ConcurrentHashMap<>();
        final AtomicBoolean failNextDisconnect = new AtomicBoolean();
        final CountDownLatch removed = new CountDownLatch(1);

        NetworkLifecycle(VpcNetworkManager networkManager, String selfContainerId) {
            name = networkManager.networkName(ACCOUNT, REGION, "vpc-1");
            when(docker.createNetworkCmd().exec()).thenAnswer(call -> {
                existingNetwork(name, "10.0.0.0/16", ourLabels("vpc-1", "4650"), endpoints);
                return new CreateNetworkResponse();
            });
            when(docker.connectToNetworkCmd()).thenAnswer(call -> {
                ConnectToNetworkCmd connect = mock(ConnectToNetworkCmd.class, RETURNS_SELF);
                String[] containerId = new String[1];
                when(connect.withContainerId(anyString())).thenAnswer(argument -> {
                    String requested = argument.getArgument(0);
                    containerId[0] = selfContainerId.startsWith(requested) ? selfContainerId : requested;
                    return connect;
                });
                when(connect.withNetworkId(anyString())).thenAnswer(argument -> {
                    assertEquals(name, argument.getArgument(0));
                    return connect;
                });
                doAnswer(execution -> {
                    if (endpoints.putIfAbsent(containerId[0], mock(Network.ContainerNetworkConfig.class)) != null) {
                        throw new ConflictException("container is already connected");
                    }
                    return null;
                }).when(connect).exec();
                return connect;
            });
            when(docker.disconnectFromNetworkCmd()).thenAnswer(call -> {
                DisconnectFromNetworkCmd disconnect = mock(DisconnectFromNetworkCmd.class, RETURNS_SELF);
                String[] containerId = new String[1];
                when(disconnect.withContainerId(anyString())).thenAnswer(argument -> {
                    String requested = argument.getArgument(0);
                    containerId[0] = selfContainerId.startsWith(requested) ? selfContainerId : requested;
                    return disconnect;
                });
                when(disconnect.withNetworkId(anyString())).thenAnswer(argument -> {
                    assertEquals(name, argument.getArgument(0));
                    return disconnect;
                });
                doAnswer(execution -> {
                    if (failNextDisconnect.compareAndSet(true, false)) {
                        throw new RuntimeException("temporary Docker disconnect failure");
                    }
                    endpoints.remove(containerId[0]);
                    return null;
                }).when(disconnect).exec();
                return disconnect;
            });
            when(docker.removeNetworkCmd(anyString())).thenAnswer(call -> {
                assertEquals(name, call.getArgument(0));
                RemoveNetworkCmd remove = mock(RemoveNetworkCmd.class, RETURNS_SELF);
                doAnswer(execution -> {
                    if (!endpoints.isEmpty()) {
                        throw new ConflictException("network has active endpoints");
                    }
                    existingNetworks.removeIf(network -> name.equals(network.getName()));
                    removed.countDown();
                    return null;
                }).when(remove).exec();
                return remove;
            });
        }
    }

    @Test
    void recreatesALeftoverNetworkWhoseSubnetIsNotTheRangeThisVpcAllocatesFrom() {
        // What a previous run with a different declaration leaves behind: this VPC's own network
        // name, carrying a range that has nothing to do with the addresses now being handed out.
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "172.20.0.0/16", ourLabels("vpc-1", "4650"));

        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        assertTrue(Cidr4.parse("10.0.1.0/24").orElseThrow()
                .containsAddress(Cidr4.parse(address + "/32").orElseThrow().network()));

        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isPresent());

        assertEquals(List.of(networkName), removedNetworks,
                "a network routing 172.20/16 cannot carry a 10.0.1.x address, so it is not adopted");
        ArgumentCaptor<Network.Ipam> ipam = ArgumentCaptor.forClass(Network.Ipam.class);
        verify(docker.createNetworkCmd()).withIpam(ipam.capture());
        assertEquals("10.0.0.0/16", ipam.getValue().getConfig().get(0).getSubnet(),
                "the network is recreated on the range the addresses actually come from");
    }

    @Test
    void keepsInstancesOnTheBridgeWhenAStaleNetworkCannotBeRemoved() {
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "172.20.0.0/16", ourLabels("vpc-1", "4650"));
        when(docker.removeNetworkCmd(anyString())).thenThrow(new RuntimeException("has active endpoints"));

        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isEmpty(),
                "an unreachable private IP is a documented degradation; an address the network "
                        + "does not route is a wrong answer");
        verify(docker, never()).connectToNetworkCmd();
    }

    // ─── Small blocks: usable, or refused out loud ───────────────────────────

    @Test
    void aSubnetTooSmallForTenAddressesOfHeadroomStillAllocates() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        // A /29 holds eight addresses in total, so the usual .10 offset falls off the end of it.
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-tiny", "10.0.9.0/29");

        assertEquals("10.0.9.0/29", manager.effectiveSubnetCidr(ACCOUNT, REGION, "subnet-tiny").orElseThrow());
        List<String> allocated = new ArrayList<>();
        Optional<String> next;
        while ((next = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-tiny")).isPresent()) {
            allocated.add(next.get());
        }
        assertEquals(List.of("10.0.9.2", "10.0.9.3", "10.0.9.4", "10.0.9.5", "10.0.9.6"), allocated,
                "past the network address and the Docker gateway, and short of the broadcast address");
    }

    @Test
    void aSubnetWithNoRoomForAnyHostIsRefusedRatherThanAllocatingNothing() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-nothing", "10.0.9.0/31");

        assertTrue(manager.effectiveSubnetCidr(ACCOUNT, REGION, "subnet-nothing").isEmpty(),
                "a subnet that can never hand out an address must not claim a Docker-backed range: "
                        + "the caller has to fall back rather than read empty as exhaustion");
        assertTrue(manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-nothing").isEmpty());
    }

    @Test
    void anUnusableFallbackPrefixLengthIsClampedToOneThatCanServeHosts() {
        // Nothing bounds this config value, and a /30 block has no room for an instance at all.
        when(config.services().ec2().vpcNetworks().fallbackPrefixLength()).thenReturn(30);

        manager.declareVpc(ACCOUNT, REGION, "vpc-public", "54.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-public", "subnet-a", "54.0.1.0/24");

        Cidr4 effective = Cidr4.parse(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-public").orElseThrow()).orElseThrow();
        assertTrue(effective.prefix() <= VpcNetworkManager.MAX_ALLOCATABLE_PREFIX,
                "a configured-but-unusable prefix must not leave every substituted VPC empty");
        assertTrue(manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").isPresent(),
                "the substituted VPC has to be able to hand out an address");
    }

    @Test
    void doesNothingWhenDisabled() {
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(false);
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        assertTrue(manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").isEmpty());
        assertTrue(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").isEmpty());
    }

    // ─── Startup reconciliation ──────────────────────────────────────────────

    @Test
    void reconcileRemovesOnlyThisEmulatorsOwnOrphans() {
        existingNetwork("floci-vpc-4650-us-east-1-vpc-dead", "10.7.0.0/16", ourLabels("vpc-dead", "4650"));
        existingNetwork("floci-vpc-4650-us-east-1-vpc-live", "10.8.0.0/16", ourLabels("vpc-live", "4650"));
        existingNetwork("floci-vpc-4620-us-east-1-vpc-other", "10.9.0.0/16", ourLabels("vpc-other", "4620"));
        existingNetwork("some-users-network", "10.10.0.0/16", Map.of());

        manager.reconcileOrphans((region, vpcId) -> "vpc-live".equals(vpcId) ? Set.of(ACCOUNT) : Set.of());

        assertEquals(List.of("floci-vpc-4650-us-east-1-vpc-dead"), removedNetworks,
                "a live VPC keeps its network, another emulator's networks are never touched, "
                        + "and networks Floci did not create are out of scope entirely");
    }

    @Test
    void reconcileDetachesAContainerTheCrashedRunLeftOnTheNetwork() {
        Map<String, Network.ContainerNetworkConfig> attached =
                Map.of("container-from-a-dead-run", new Network.ContainerNetworkConfig());
        existingNetwork("floci-vpc-4650-us-east-1-vpc-dead", "10.7.0.0/16",
                ourLabels("vpc-dead", "4650"), attached);

        manager.reconcileOrphans((region, vpcId) -> Set.of());

        // Without the disconnect Docker refuses removal with "has active endpoints", and the
        // stale IPAM reservation then pushes the next run's identical CIDR into the fallback pool.
        verify(docker).disconnectFromNetworkCmd();
        assertEquals(List.of("floci-vpc-4650-us-east-1-vpc-dead"), removedNetworks);
    }

    @Test
    void reconcileIsSkippedWhenTurnedOff() {
        when(config.services().ec2().vpcNetworks().reconcileOnStartup()).thenReturn(false);
        existingNetwork("floci-vpc-4650-us-east-1-vpc-dead", "10.7.0.0/16", ourLabels("vpc-dead", "4650"));
        manager.reconcileOrphans((region, vpcId) -> Set.of());
        assertTrue(removedNetworks.isEmpty());
    }

    @Test
    void aSurvivingNetworkForTheSameVpcIsNotReadAsACollision() {
        // What a Floci restart sees: its own bridge for vpc-1 is still up.
        existingNetwork(manager.networkName(ACCOUNT, REGION, "vpc-1"), "10.0.0.0/16", ourLabels("vpc-1", "4650"));

        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        assertFalse(manager.isSubstituted(ACCOUNT, REGION, "vpc-1"),
                "re-planning a VPC must not collide with that VPC's own surviving network");
        assertEquals("10.0.0.0/16", manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").orElseThrow());
    }

    /**
     * Two accounts' default VPCs share one id, but each account's VPC is its own: its own binding and its own
     * network, the non-default account's named with the account, the second's identical CIDR moved to the fallback
     * pool as overlapping VPCs' are, and deleting one leaves the other.
     */
    @Test
    void twoAccountsVpcsOfOneIdGetANetworkEach() {
        String vpc = "vpc-default-us-east-1";
        String subnet = "subnet-default-us-east-1-a";
        manager.declareVpc(ACCOUNT, REGION, vpc, "172.31.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, vpc, subnet, "172.31.0.0/20");
        manager.declareVpc(OTHER_ACCOUNT, REGION, vpc, "172.31.0.0/16");
        manager.declareSubnet(OTHER_ACCOUNT, REGION, vpc, subnet, "172.31.0.0/20");

        assertEquals("172.31.0.0/16", manager.effectiveVpcCidr(ACCOUNT, REGION, vpc).orElseThrow());
        assertTrue(manager.isSubstituted(OTHER_ACCOUNT, REGION, vpc));
        String own = manager.networkNameFor(ACCOUNT, REGION, vpc).orElseThrow();
        String other = manager.networkNameFor(OTHER_ACCOUNT, REGION, vpc).orElseThrow();
        assertNotEquals(own, other);
        assertFalse(own.contains(ACCOUNT), own);
        assertTrue(other.contains(OTHER_ACCOUNT), other);
        Cidr4 otherRange = Cidr4.parse(manager.effectiveSubnetCidr(OTHER_ACCOUNT, REGION, subnet).orElseThrow())
                .orElseThrow();
        String otherAddress = manager.allocatePrivateIp(OTHER_ACCOUNT, REGION, subnet).orElseThrow();
        assertTrue(otherRange.containsAddress(Cidr4.parse(otherAddress + "/32").orElseThrow().network()));
        assertTrue(manager.allocatePrivateIp(ACCOUNT, REGION, subnet).orElseThrow().startsWith("172.31."));

        manager.deleteVpcNetwork(OTHER_ACCOUNT, REGION, vpc);
        assertTrue(manager.effectiveVpcCidr(OTHER_ACCOUNT, REGION, vpc).isEmpty());
        assertEquals("172.31.0.0/16", manager.effectiveVpcCidr(ACCOUNT, REGION, vpc).orElseThrow());
    }

    // Catches: another account's surviving network for a VPC of the same id read as this account's own.
    @Test
    void anotherAccountsNetworkForTheSameVpcIdIsStillACollision() {
        Map<String, String> otherAccount = new LinkedHashMap<>(newLabels("vpc-default", "4650"));
        otherAccount.put("io.floci.account", OTHER_ACCOUNT);
        existingNetwork(manager.networkName(OTHER_ACCOUNT, REGION, "vpc-default"), "10.0.0.0/16", otherAccount);

        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.0.0.0/16");

        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-default"));
    }

    /**
     * A network labelled with an account that no longer declares its VPC is an orphan, even when another account
     * declares a VPC of the same id, as two accounts' default VPCs do.
     */
    @Test
    void aNetworkLabelledWithAnAccountIsKeptOnlyWhileThatAccountDeclaresItsVpc() {
        Map<String, String> labelled = new LinkedHashMap<>(newLabels("vpc-9", "4650"));
        labelled.put("io.floci.account", OTHER_ACCOUNT);
        String name = manager.networkName(OTHER_ACCOUNT, REGION, "vpc-9");
        existingNetwork(name, "10.9.0.0/16", labelled);

        manager.reconcileOrphans((region, vpcId) -> Set.of(ACCOUNT));

        assertEquals(List.of(name), removedNetworks);
    }

    /**
     * An older version keyed networks by Region and id alone and labelled them with no account. On the first start
     * after the upgrade, such a network belongs to the account declaring its VPC, the default account first, so a
     * custom VPC of another account keeps its live network, under the name it had, rather than being reaped.
     */
    @Test
    void anUnlabelledNetworkFromAnOlderVersionIsKeptForTheAccountDeclaringItsVpc() {
        // The name an older version gave every account's network, which the default account's still has.
        String legacy = manager.networkName(ACCOUNT, REGION, "vpc-7");
        existingNetwork(legacy, "10.7.0.0/16", newLabels("vpc-7", "4650"));

        manager.reconcileOrphans((region, vpcId) -> "vpc-7".equals(vpcId) ? Set.of(OTHER_ACCOUNT) : Set.of());
        manager.declareVpc(OTHER_ACCOUNT, REGION, "vpc-7", "10.7.0.0/16");

        assertTrue(removedNetworks.isEmpty(), "the other account's live network must not be reaped");
        assertFalse(manager.isSubstituted(OTHER_ACCOUNT, REGION, "vpc-7"), "its own network is no collision");
        assertEquals(legacy, manager.networkNameFor(OTHER_ACCOUNT, REGION, "vpc-7").orElseThrow());
    }

    // Catches: planning a VPC skipping another Region's surviving network for a VPC with the same id,
    // which then accepts an overlapping CIDR and fails when its own network is created.
    @Test
    void anotherRegionsNetworkForTheSameVpcIdIsStillACollision() {
        Map<String, String> otherRegion = new LinkedHashMap<>(newLabels("vpc-default", "4650"));
        otherRegion.put("io.floci.region", "eu-west-1");
        existingNetwork(manager.networkName(ACCOUNT, "eu-west-1", "vpc-default"), "10.0.0.0/16", otherRegion);

        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.0.0.0/16");

        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-default"),
                "eu-west-1's network for vpc-default holds 10.0.0.0/16; us-east-1's vpc-default cannot reuse it");
        assertNotEquals("10.0.0.0/16", manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-default").orElseThrow());
    }

    // The same rule through the labels a network carried before the io.floci.* keys.
    @Test
    void anotherRegionsLegacyNetworkForTheSameVpcIdIsStillACollision() {
        Map<String, String> otherRegion = new LinkedHashMap<>(ourLabels("vpc-default", "4650"));
        otherRegion.put("floci_vpc_region", "eu-west-1");
        existingNetwork("floci-aws-vpc-4650-eu-west-1-vpc-default", "10.0.0.0/16", otherRegion);

        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.0.0.0/16");

        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-default"));
    }

    @Test
    void createdNetworkCarriesTheIdentityLabelsAndTheirLegacyAliases() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address);

        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("floci", "true");
        expected.put("floci_emulator", "floci-aws");
        expected.put("io.floci", "aws");
        expected.put("io.floci.service", "ec2");
        expected.put("io.floci.resource-id", "vpc-1");
        expected.put("io.floci.account", ACCOUNT);
        expected.put("io.floci.region", REGION);
        expected.put("io.floci.component", "vpc-network");
        expected.put("io.floci.owner", "4650");
        expected.put("floci_component", "ec2-vpc");
        expected.put("floci_vpc_id", "vpc-1");
        expected.put("floci_vpc_region", REGION);
        expected.put("floci_vpc_owner_port", "4650");
        assertEquals(expected, createdNetworkLabels());
    }

    @Test
    void aNamespacedEmulatorOwnsItsNetworksByNamespaceAndPort() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("alpha"));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address);

        Map<String, String> labels = createdNetworkLabels();
        assertEquals("alpha/4650", labels.get("io.floci.owner"));
        assertEquals("alpha/4650", labels.get("floci_vpc_owner_port"));
    }

    /** The labels a namespaced or plain Floci wrote on a VPC network before the io.floci.owner key. */
    private static Map<String, String> preUpgradeLabels(String vpcId, String namespace) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("floci", "true");
        if (namespace != null) {
            labels.put("floci_namespace", namespace);
        }
        labels.put("floci_component", "ec2-vpc");
        labels.put("floci_vpc_id", vpcId);
        labels.put("floci_vpc_region", REGION);
        labels.put("floci_vpc_owner_port", "4650");
        return labels;
    }

    @Test
    void aPreUpgradeNetworkOfThisNamespacedEmulatorIsNotReadAsACollision() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("alpha"));
        existingNetwork(manager.networkName(ACCOUNT, REGION, "vpc-1"), "10.0.0.0/16", preUpgradeLabels("vpc-1", "alpha"));

        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        assertFalse(manager.isSubstituted(ACCOUNT, REGION, "vpc-1"),
                "a network this namespace created before the owner label took the namespace is still its own");
        assertEquals("10.0.0.0/16", manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").orElseThrow());
    }

    @Test
    void reconcileRemovesAPreUpgradeOrphanOnlyWhenItsNamespaceIsThisEmulators() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("alpha"));
        existingNetwork("floci-aws-alpha-vpc-4650-us-east-1-vpc-dead", "10.7.0.0/16",
                preUpgradeLabels("vpc-dead", "alpha"));
        existingNetwork("floci-aws-beta-vpc-4650-us-east-1-vpc-beta", "10.8.0.0/16",
                preUpgradeLabels("vpc-beta", "beta"));
        existingNetwork("floci-aws-vpc-4650-us-east-1-vpc-plain", "10.9.0.0/16",
                preUpgradeLabels("vpc-plain", null));

        manager.reconcileOrphans((region, vpcId) -> Set.of());

        assertEquals(List.of("floci-aws-alpha-vpc-4650-us-east-1-vpc-dead"), removedNetworks,
                "the bare port in the legacy owner key is shared by every deployment on it, so only the "
                        + "namespace label decides which pre-upgrade network is this emulator's");
    }

    @Test
    void reconcileQueriesTheNewAndLegacyKeySetsAndRemovesOrphansUnderEither() {
        existingNetwork("vpc-new", "10.7.0.0/16", newLabels("vpc-new", "4650"));
        existingNetwork("vpc-legacy", "10.8.0.0/16", ourLabels("vpc-legacy", "4650"));
        existingNetwork("vpc-both", "10.9.0.0/16", bothLabels("vpc-both", "4650"));

        manager.reconcileOrphans((region, vpcId) -> Set.of());

        assertEquals(List.of("vpc-new", "vpc-legacy", "vpc-both"), removedNetworks,
                "each network is removed once, however many of the queries list it");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> filters = ArgumentCaptor.forClass(List.class);
        verify(docker.listNetworksCmd(), times(2)).withFilter(eq("label"),
                filters.capture());
        assertEquals(List.of(Set.of("io.floci.service=ec2", "io.floci.component=vpc-network"),
                        Set.of("floci_component=ec2-vpc")),
                filters.getAllValues().stream().map(Set::copyOf).toList());
    }

    @Test
    void reconcileLeavesANetworkWhoseNewAndLegacyLabelsDisagreeAlone() {
        Map<String, String> ownerDisagrees = bothLabels("vpc-1", "4650");
        ownerDisagrees.put("floci_vpc_owner_port", "4620");
        existingNetwork("owner-disagrees", "10.7.0.0/16", ownerDisagrees);
        Map<String, String> vpcDisagrees = bothLabels("vpc-dead", "4650");
        vpcDisagrees.put("floci_vpc_id", "vpc-live");
        existingNetwork("vpc-disagrees", "10.8.0.0/16", vpcDisagrees);

        manager.reconcileOrphans((region, vpcId) -> "vpc-live".equals(vpcId) ? Set.of(ACCOUNT) : Set.of());

        assertTrue(removedNetworks.isEmpty());
    }

    @Test
    void twoNamespacedEmulatorsOnTheSamePortNeverReconcileEachOthersNetworks() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("alpha"));
        existingNetwork("alpha-dead", "10.7.0.0/16", bothLabels("vpc-a", "alpha/4650"));
        existingNetwork("beta-live", "10.8.0.0/16", bothLabels("vpc-b", "beta/4650"));
        // Written by a namespaced emulator before owners carried the namespace: a bare port no
        // longer names this deployment, so it is left alone rather than deleted.
        existingNetwork("bare-port", "10.9.0.0/16", ourLabels("vpc-c", "4650"));

        manager.reconcileOrphans((region, vpcId) -> Set.of());

        assertEquals(List.of("alpha-dead"), removedNetworks);
    }

    @Test
    void anotherNamespacesNetworkForTheSameVpcIdIsStillACollision() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("alpha"));
        existingNetwork("beta-vpc-1", "10.0.0.0/16", bothLabels("vpc-1", "beta/4650"));

        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-1"),
                "a sibling deployment's live network holds that range; it is not this VPC's own");
    }

    @Test
    void aSurvivingNamespacedNetworkForTheSameVpcIsNotReadAsACollision() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("alpha"));
        existingNetwork("alpha-vpc-1", "10.0.0.0/16", newLabels("vpc-1", "alpha/4650"));

        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        assertFalse(manager.isSubstituted(ACCOUNT, REGION, "vpc-1"));
    }

    private Map<String, String> createdNetworkLabels() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.forClass(Map.class);
        verify(docker.createNetworkCmd()).withLabels(labels.capture());
        return labels.getValue();
    }

    /** What a network created before the {@code io.floci.*} keys carries. */
    /** A container's endpoint on a network, as Docker lists it, at {@code address} with its prefix length. */
    private static Network.ContainerNetworkConfig endpointAt(String address) {
        Network.ContainerNetworkConfig endpoint = mock(Network.ContainerNetworkConfig.class);
        when(endpoint.getIpv4Address()).thenReturn(address);
        return endpoint;
    }

    private static Map<String, String> ourLabels(String vpcId, String ownerPort) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("floci_component", "ec2-vpc");
        labels.put("floci_vpc_id", vpcId);
        labels.put("floci_vpc_region", REGION);
        labels.put("floci_vpc_owner_port", ownerPort);
        return labels;
    }

    private static Map<String, String> newLabels(String vpcId, String owner) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("io.floci.service", "ec2");
        labels.put("io.floci.component", "vpc-network");
        labels.put("io.floci.resource-id", vpcId);
        labels.put("io.floci.region", REGION);
        labels.put("io.floci.owner", owner);
        return labels;
    }

    private static Map<String, String> bothLabels(String vpcId, String owner) {
        Map<String, String> labels = newLabels(vpcId, owner);
        labels.putAll(ourLabels(vpcId, owner));
        return labels;
    }

    @Test
    void subBlockAllocationSkipsTakenRanges() {
        Cidr4 parent = Cidr4.parse("10.0.0.0/16").orElseThrow();
        Cidr4 taken = Cidr4.parse("10.0.0.0/24").orElseThrow();
        assertEquals("10.0.1.0/24",
                VpcNetworkManager.allocateSubBlock(parent, 24, List.of(taken)).toString());
        assertEquals(null,
                VpcNetworkManager.allocateSubBlock(parent, 16, List.of(parent)),
                "a fully claimed parent yields nothing rather than an overlapping block");
    }

    @Test
    void gatewayPriorityNetworkSerializesGwPriority() throws Exception {
        String json = JacksonConfig.jsonMapper()
                .writeValueAsString(new VpcNetworkManager.GatewayPriorityNetwork(-1));
        assertTrue(json.contains("\"GwPriority\":-1"), json);
    }
}
