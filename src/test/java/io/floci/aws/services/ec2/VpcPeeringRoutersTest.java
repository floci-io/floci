package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VpcPeeringRoutersTest {

    private static final VpcPeeringRouters.Side REQUESTER =
            new VpcPeeringRouters.Side("000000000000", "us-east-1", "vpc-a");
    private static final VpcPeeringRouters.Side ACCEPTER =
            new VpcPeeringRouters.Side("111111111111", "eu-west-1", "vpc-b");

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final VpcNetworkManager networks = mock(VpcNetworkManager.class);
    private VpcPeeringRouters routers;

    @BeforeEach
    void setUp() {
        when(config.services().ec2().vpcRouteProgramming()).thenReturn(true);
        when(networks.enabled()).thenReturn(true);
        when(docker.inspectContainerCmd(anyString()).exec()).thenThrow(new NotFoundException("no such container"));
        routers = new VpcPeeringRouters(config, docker, mock(SecurityGroupFirewallManager.class), networks);
    }

    @Test
    void theRouterForwardsOnlyBetweenItsTunnelsAndTheTwoBlocks() {
        assertEquals("""
                set -e
                for device in flp0 flp1; do ip link del "$device" 2>/dev/null || true; done
                ip link add flp0 type ipip local 10.1.0.2
                ip link add flp1 type ipip local 10.2.0.2
                ip link set flp0 up
                ip link set flp1 up
                ip route replace 10.1.0.0/16 dev flp0 src 10.1.0.2 table 100
                ip route replace 10.2.0.0/16 dev flp1 src 10.2.0.2 table 100
                while ip rule del lookup 100 2>/dev/null; do :; done
                ip rule add iif flp0 lookup 100 pref 100
                ip rule add iif flp1 lookup 100 pref 101
                nft -f - <<'EOF'
                table inet floci_pcx
                delete table inet floci_pcx
                table inet floci_pcx {
                  chain forward {
                    type filter hook forward priority 0; policy drop;
                    iifname "flp0" oifname "flp1" ip saddr 10.1.0.0/16 ip daddr 10.2.0.0/16 accept
                    iifname "flp1" oifname "flp0" ip saddr 10.2.0.0/16 ip daddr 10.1.0.0/16 accept
                  }
                }
                EOF
                """, VpcPeeringRouters.script("10.1.0.2", Cidr4.parse("10.1.0.0/16").orElseThrow(), "10.2.0.2",
                Cidr4.parse("10.2.0.0/16").orElseThrow()));
    }

    @Test
    void overlappingBlocksGetNoRouter() {
        network(REQUESTER, "10.1.0.0/16", false);
        network(ACCEPTER, "10.1.128.0/17", false);

        assertNoRouter();
    }

    /** Another network had the block a VPC declares: routes to that block would reach nothing of it. */
    @Test
    void aVpcWhoseNetworkUsesAnotherBlockGetsNoRouter() {
        network(REQUESTER, "10.1.0.0/16", false);
        network(ACCEPTER, "172.31.0.0/16", true);

        assertNoRouter();
    }

    @Test
    void aVpcWithoutANetworkGetsNoRouter() {
        network(REQUESTER, "10.1.0.0/16", false);
        when(networks.effectiveVpcCidr(ACCEPTER.accountId(), ACCEPTER.region(), ACCEPTER.vpcId()))
                .thenReturn(Optional.empty());

        assertNoRouter();
    }

    @Test
    void nothingRoutesWithRouteProgrammingOff() {
        when(config.services().ec2().vpcRouteProgramming()).thenReturn(false);
        network(REQUESTER, "10.1.0.0/16", false);
        network(ACCEPTER, "10.2.0.0/16", false);

        assertFalse(routers.enabled());
        assertNoRouter();
    }

    /** A VPC deleted since: its network is going, and a router on it would keep Docker from removing it. */
    @Test
    void aRetiredVpcGetsNoRouter() {
        network(REQUESTER, "10.1.0.0/16", false);
        network(ACCEPTER, "10.2.0.0/16", false);

        assertEquals(List.of(), routers.retire(ACCEPTER));

        assertNoRouter();
    }

    /** After a restart: at once, at the addresses it has, as long as its labels say it is this connection's. */
    @Test
    void aRestartRoutesThroughTheRunningRouterOfTheConnectionOnly() {
        restoreTheRouterAfterTwoOthers();

        assertEquals(Optional.of("10.1.0.2"), routers.address("pcx-1", REQUESTER.accountId(), REQUESTER.region(),
                REQUESTER.vpcId()));
        assertEquals(Optional.of("10.2.0.2"), routers.address("pcx-1", ACCEPTER.accountId(), ACCEPTER.region(),
                ACCEPTER.vpcId()));
    }

    /** Restores pcx-1 three times: past another deployment's router and another connection's, then its own. */
    private void restoreTheRouterAfterTwoOthers() {
        network(REQUESTER, "10.1.0.0/16", false);
        network(ACCEPTER, "10.2.0.0/16", false);
        when(networks.networkNameFor(REQUESTER.accountId(), REQUESTER.region(), REQUESTER.vpcId()))
                .thenReturn(Optional.of("net-a"));
        when(networks.networkNameFor(ACCEPTER.accountId(), ACCEPTER.region(), ACCEPTER.vpcId()))
                .thenReturn(Optional.of("net-b"));
        InspectContainerResponse ours = router(Map.of(ContainerStorageHelper.COMPONENT_LABEL, VpcPeeringRouters.COMPONENT,
                VpcPeeringRouters.CONNECTION_LABEL, "pcx-1",
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)));
        InspectContainerResponse foreign = router(Map.of(ContainerStorageHelper.COMPONENT_LABEL,
                VpcPeeringRouters.COMPONENT, VpcPeeringRouters.CONNECTION_LABEL, "pcx-1",
                ContainerStorageHelper.OWNER_LABEL, "another-floci"));
        InspectContainerCmd inspect = docker.inspectContainerCmd(routers.containerName("pcx-1"));
        InspectContainerResponse otherConnections = router(Map.of(ContainerStorageHelper.COMPONENT_LABEL,
                VpcPeeringRouters.COMPONENT, VpcPeeringRouters.CONNECTION_LABEL, "pcx-2",
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)));
        doReturn(foreign, otherConnections, ours).when(inspect).exec();
        when(networks.holdAddress(anyString(), anyString(), anyString(), anyString())).thenReturn(true);

        routers.restoring("pcx-1", REQUESTER, ACCEPTER);
        assertEquals(Optional.empty(), routers.address("pcx-1", REQUESTER.accountId(), REQUESTER.region(),
                REQUESTER.vpcId()));
        routers.restoring("pcx-1", REQUESTER, ACCEPTER);
        assertEquals(Optional.empty(), routers.address("pcx-1", REQUESTER.accountId(), REQUESTER.region(),
                REQUESTER.vpcId()));

        routers.restoring("pcx-1", REQUESTER, ACCEPTER);
    }

    /** No instance of either VPC is given the router's address while it is there, and every one is once it is gone. */
    @Test
    void aRouterHoldsItsAddressesUntilItIsRemoved() {
        restoreTheRouterAfterTwoOthers();
        verify(networks).holdAddress(REQUESTER.accountId(), REQUESTER.region(), REQUESTER.vpcId(), "10.1.0.2");
        verify(networks).holdAddress(ACCEPTER.accountId(), ACCEPTER.region(), ACCEPTER.vpcId(), "10.2.0.2");
        verify(networks, never()).releaseAddress(anyString(), anyString(), anyString(), anyString());

        routers.remove("pcx-1");

        verify(networks).releaseAddress(REQUESTER.accountId(), REQUESTER.region(), REQUESTER.vpcId(), "10.1.0.2");
        verify(networks).releaseAddress(ACCEPTER.accountId(), ACCEPTER.region(), ACCEPTER.vpcId(), "10.2.0.2");
    }

    /** Forgotten at once, but their addresses held until {@link VpcPeeringRouters#retainOnly} removes them. */
    @Test
    void aResetGivesBackTheAddressesAsItsRoutersAreRemoved() {
        restoreTheRouterAfterTwoOthers();

        routers.reset();
        verify(networks, never()).releaseAddress(anyString(), anyString(), anyString(), anyString());
        routers.retainOnly(List.of());

        verify(networks).releaseAddress(REQUESTER.accountId(), REQUESTER.region(), REQUESTER.vpcId(), "10.1.0.2");
        verify(networks).releaseAddress(ACCEPTER.accountId(), ACCEPTER.region(), ACCEPTER.vpcId(), "10.2.0.2");
    }

    /** Forgotten at once, so nothing routes through a router of a connection the reset deleted. */
    @Test
    void aResetForgetsTheRouters() {
        restoreTheRouterAfterTwoOthers();
        assertEquals(Optional.of("10.1.0.2"), routers.address("pcx-1", REQUESTER.accountId(), REQUESTER.region(),
                REQUESTER.vpcId()));

        routers.reset();

        assertEquals(Optional.empty(), routers.address("pcx-1", REQUESTER.accountId(), REQUESTER.region(),
                REQUESTER.vpcId()));
        assertEquals(List.of(), routers.retire(REQUESTER));
    }

    /** Off, Docker may not be there at all. */
    @Test
    void nothingTouchesDockerWithVpcNetworksOff() {
        when(networks.enabled()).thenReturn(false);
        clearInvocations(docker);

        assertFalse(routers.ensure("pcx-1", REQUESTER, ACCEPTER));
        verify(docker, never()).inspectContainerCmd(anyString());
    }

    private static InspectContainerResponse router(Map<String, String> labels) {
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(inspect.getId()).thenReturn("router-container");
        when(inspect.getState().getRunning()).thenReturn(true);
        when(inspect.getConfig().getLabels()).thenReturn(labels);
        ContainerNetwork onA = mock(ContainerNetwork.class);
        when(onA.getIpAddress()).thenReturn("10.1.0.2");
        ContainerNetwork onB = mock(ContainerNetwork.class);
        when(onB.getIpAddress()).thenReturn("10.2.0.2");
        when(inspect.getNetworkSettings().getNetworks()).thenReturn(Map.of("net-a", onA, "net-b", onB));
        return inspect;
    }

    private void network(VpcPeeringRouters.Side side, String cidr, boolean substituted) {
        when(networks.effectiveVpcCidr(side.accountId(), side.region(), side.vpcId())).thenReturn(Optional.of(cidr));
        when(networks.isSubstituted(side.accountId(), side.region(), side.vpcId())).thenReturn(substituted);
    }

    private void assertNoRouter() {
        assertFalse(routers.ensure("pcx-1", REQUESTER, ACCEPTER));
        assertEquals(Optional.empty(), routers.address("pcx-1", REQUESTER.accountId(), REQUESTER.region(),
                REQUESTER.vpcId()));
        verify(docker, never()).createContainerCmd(anyString());
        verify(networks, never()).attachContainerHoldingAddress(anyString(), anyString(), anyString(), anyString());
    }
}
