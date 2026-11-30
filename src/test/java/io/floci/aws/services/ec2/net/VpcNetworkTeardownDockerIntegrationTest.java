package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@QuarkusTest
class VpcNetworkTeardownDockerIntegrationTest {

    private static final String REGION = "us-east-1";

    @Inject
    DockerClient docker;

    @Inject
    ContainerBuilder containerBuilder;

    @Inject
    ContainerLifecycleManager lifecycleManager;

    @BeforeEach
    void requireDocker() throws InterruptedException {
        assumeTrue(DockerAvailability.isAvailable(), "Docker must be available for VPC network teardown tests");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deletingDockerHostedVpcFreesItsCidrWithoutStoppingFloci(boolean restored) {
        String namespace = "vpc-delete-" + UUID.randomUUID();
        EmulatorConfig config = teardownConfig(namespace);
        Cidr4 cidr = freeCidr();
        String expectedAddress = cidr.addressAt(10).orElseThrow();
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        VpcNetworkManager manager = new VpcNetworkManager(config, docker, resolver);
        List<String> containers = new ArrayList<>();
        List<String> networks = new ArrayList<>();
        try {
            String self = startContainer(namespace + "-floci");
            containers.add(self);
            when(resolver.resolveContainerId()).thenReturn(Optional.of(self.substring(0, 12)));
            for (int round = 0; round < 2; round++) {
                String vpcId = "vpc-" + round;
                String subnetId = "subnet-" + round;
                manager.declareVpc("000000000000", REGION, vpcId, cidr.toString());
                manager.declareSubnet("000000000000", REGION, vpcId, subnetId, cidr.toString());
                String address = manager.allocatePrivateIp("000000000000", REGION, subnetId).orElseThrow();
                assertEquals(expectedAddress, address);
                assertFalse(manager.isSubstituted("000000000000", REGION, vpcId));

                String guest = startContainer(namespace + "-guest-" + round);
                containers.add(guest);
                String networkName = manager.networkName("000000000000", REGION, vpcId);
                networks.add(networkName);
                assertTrue(manager.attach("000000000000", REGION, vpcId, subnetId, guest, address).isPresent());
                Network network = docker.inspectNetworkCmd().withNetworkId(networkName).exec();
                assertTrue(network.getContainers().containsKey(self));
                assertEquals(address + "/24", network.getContainers().get(guest).getIpv4Address());

                if (restored) {
                    manager.shutdown();
                    manager = new VpcNetworkManager(config, docker, resolver);
                    manager.declareVpc("000000000000", REGION, vpcId, cidr.toString());
                    manager.declareSubnet("000000000000", REGION, vpcId, subnetId, cidr.toString());
                    assertTrue(manager.attachContainer("000000000000", REGION, vpcId, guest));
                }

                docker.removeContainerCmd(guest).withForce(true).exec();
                containers.remove(guest);
                manager.forgetSubnet("000000000000", REGION, subnetId);
                manager.deleteVpcNetwork("000000000000", REGION, vpcId);

                await().pollInterval(Duration.ofMillis(25)).atMost(Duration.ofSeconds(12))
                        .untilAsserted(() -> assertThrows(NotFoundException.class,
                                () -> docker.inspectNetworkCmd().withNetworkId(networkName).exec()));
                assertTrue(docker.inspectContainerCmd(self).exec().getState().getRunning());
                assertFalse(docker.inspectContainerCmd(self).exec().getNetworkSettings()
                        .getNetworks().containsKey(networkName));
            }
        } finally {
            manager.shutdown();
            for (String containerId : containers) {
                docker.removeContainerCmd(containerId).withForce(true).exec();
            }
            for (String networkName : networks) {
                try {
                    Network network = docker.inspectNetworkCmd().withNetworkId(networkName).exec();
                    assertEquals(ContainerStorageHelper.ownerIdentity(config),
                            network.getLabels().get(ContainerStorageHelper.OWNER_LABEL));
                    docker.removeNetworkCmd(network.getId()).exec();
                } catch (NotFoundException expected) {
                    // A successful teardown already removed this test-owned network.
                }
            }
        }
    }

    @Test
    void joiningAVpcNetworkLeavesFlociDefaultRouteAlone() {
        // GwPriority is Engine API 1.48; an older engine ignores it, so the route can still move.
        String[] api = docker.versionCmd().exec().getApiVersion().split("\\.");
        assumeTrue(Integer.parseInt(api[0]) > 1 || Integer.parseInt(api[1]) >= 48,
                "Docker Engine API 1.48+ is needed for GwPriority");
        // Docker picks the default gateway from a container's networks by GwPriority, and at
        // equal priority Floci's own network can lose it to the VPC network: here it is named to
        // sort after "floci-aws-", as a compose project's "<project>_default" often does.
        String namespace = "vpc-gw-" + UUID.randomUUID();
        EmulatorConfig config = teardownConfig(namespace);
        Cidr4 cidr = freeCidr();
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        VpcNetworkManager manager = new VpcNetworkManager(config, docker, resolver);
        String primary = "zz-" + namespace;
        List<String> containers = new ArrayList<>();
        try {
            docker.createNetworkCmd().withName(primary).withDriver("bridge").exec();
            String self = startContainer(namespace + "-floci");
            containers.add(self);
            docker.connectToNetworkCmd().withContainerId(self).withNetworkId(primary).exec();
            docker.disconnectFromNetworkCmd().withContainerId(self).withNetworkId("bridge").exec();
            when(resolver.resolveContainerId()).thenReturn(Optional.of(self.substring(0, 12)));
            String before = defaultRoute(self);

            manager.declareVpc("000000000000", REGION, "vpc-0", cidr.toString());
            manager.declareSubnet("000000000000", REGION, "vpc-0", "subnet-0", cidr.toString());
            String address = manager.allocatePrivateIp("000000000000", REGION, "subnet-0").orElseThrow();
            String guest = startContainer(namespace + "-guest");
            containers.add(guest);
            assertTrue(manager.attach("000000000000", REGION, "vpc-0", "subnet-0", guest, address).isPresent());
            assertTrue(docker.inspectContainerCmd(self).exec().getNetworkSettings().getNetworks()
                    .containsKey(manager.networkName("000000000000", REGION, "vpc-0")));

            assertEquals(before, defaultRoute(self));
        } finally {
            for (String containerId : containers) {
                docker.removeContainerCmd(containerId).withForce(true).exec();
            }
            manager.deleteVpcNetwork("000000000000", REGION, "vpc-0");
            manager.shutdown();
            try {
                docker.removeNetworkCmd(primary).exec();
            } catch (NotFoundException expected) {
                // The network was never created.
            }
        }
    }

    private String defaultRoute(String containerId) {
        // BusyBox's ip prints the whole table whatever the selector, so pick the line out here.
        ContainerExec.Result result = ContainerExec.run(docker, containerId, new String[] {"ip", "route"}, 10);
        assertEquals(0, result.exitCode(), result.summary());
        return result.stdout().lines().filter(line -> line.startsWith("default "))
                .findFirst().orElseThrow(() -> new AssertionError("No default route: " + result.stdout()));
    }

    private static EmulatorConfig teardownConfig(String namespace) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.port()).thenReturn(4650);
        when(config.services().ec2().mock()).thenReturn(false);
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        when(config.services().ec2().vpcNetworks().driver()).thenReturn("bridge");
        when(config.services().ec2().vpcNetworks().fallbackPool()).thenReturn("10.240.0.0/12");
        when(config.services().ec2().vpcNetworks().fallbackPrefixLength()).thenReturn(24);
        when(config.docker().extraLabels()).thenReturn(List.of());
        when(config.docker().resourceNamespace()).thenReturn(Optional.of(namespace));
        return config;
    }

    private Cidr4 freeCidr() {
        List<Cidr4> taken = docker.listNetworksCmd().exec().stream()
                .filter(network -> network.getIpam() != null && network.getIpam().getConfig() != null)
                .flatMap(network -> network.getIpam().getConfig().stream())
                .flatMap(ipam -> Cidr4.parse(ipam.getSubnet()).stream())
                .toList();
        return IntStream.range(128, 240)
                .mapToObj(block -> Cidr4.parse("10.200." + block + ".0/24").orElseThrow())
                .filter(candidate -> taken.stream().noneMatch(candidate::overlaps))
                .findFirst().orElseThrow(() -> new AssertionError("No free test CIDR in 10.200.128.0/17"));
    }

    private String startContainer(String name) {
        return lifecycleManager.createAndStart(containerBuilder.newContainer(TestImages.BUSYBOX)
                .withName(name).withCmd(List.of("sleep", "120"))
                .build()).containerId();
    }
}
