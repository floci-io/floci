package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TransitGatewayRoutersTest {

    private static final VpcRouters.Side A = new VpcRouters.Side("000000000000", "us-east-1", "vpc-a");
    private static final VpcRouters.Side B = new VpcRouters.Side("111111111111", "us-east-1", "vpc-b");
    private static final VpcRouters.Side C = new VpcRouters.Side("000000000000", "us-east-1", "vpc-c");
    private static final VpcRouters.Side D = new VpcRouters.Side("000000000000", "us-east-1", "vpc-d");

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final VpcNetworkManager networks = mock(VpcNetworkManager.class);
    private TransitGatewayRouters routers;

    @BeforeEach
    void setUp() {
        when(config.services().ec2().vpcRouteProgramming()).thenReturn(true);
        when(networks.enabled()).thenReturn(true);
        when(networks.detach(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        when(docker.inspectContainerCmd(anyString()).exec()).thenThrow(new NotFoundException("no such container"));
        routers = new TransitGatewayRouters(config, docker, mock(SecurityGroupFirewallManager.class), networks,
                mock(ContainerLifecycleManager.class));
    }

    /**
     * A and B associated with the first table, both propagating, with a static route to a /24 of B's, a blackhole for
     * the rest of B's block, and another blackhole; C with the second, which routes A's block only. Each table is
     * looked up by its own tunnels only, and each tunnel takes in only what comes in on its own address's interface.
     */
    @Test
    void eachRouteTableIsATableOnlyItsAssociatedTunnelsLookUp() {
        List<TransitGatewayRouters.Tunnel> tunnels = List.of(
                tunnel("tgw-attach-a", "10.1.0.2", "10.1.0.0/16", "tgw-rtb-1"),
                tunnel("tgw-attach-b", "10.2.0.2", "10.2.0.0/16", "tgw-rtb-1"),
                tunnel("tgw-attach-c", "10.3.0.2", "10.3.0.0/16", "tgw-rtb-2"));
        List<TransitGatewayRouters.StaticRoute> routes = List.of(
                new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "10.2.7.0/24", "tgw-attach-b"),
                // The same destination as B's propagated block: the static route wins.
                new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "10.2.0.0/16", null),
                new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "10.9.0.0/16", null),
                new TransitGatewayRouters.StaticRoute("tgw-rtb-2", "10.1.0.0/16", "tgw-attach-a"),
                // To an attachment the router doesn't route: a blackhole.
                new TransitGatewayRouters.StaticRoute("tgw-rtb-2", "10.4.0.0/16", "tgw-attach-gone"));
        List<TransitGatewayRouters.Propagation> propagations = List.of(
                new TransitGatewayRouters.Propagation("tgw-rtb-1", "tgw-attach-a"),
                new TransitGatewayRouters.Propagation("tgw-rtb-1", "tgw-attach-b"));

        assertEquals("""
                set -e
                for device in $(ip -o link show type ipip | sed -n 's/^[0-9]*: \\(tgw[p0-9]*\\)[@:].*/\\1/p'); do \
                ip link del "$device"; done
                ip route flush table all proto 252 2>/dev/null || true
                while ip rule del pref 1000 2>/dev/null; do :; done
                ip link add tgw0 type ipip local 10.1.0.2
                ip link set tgw0 up
                ip link add tgw1 type ipip local 10.2.0.2
                ip link set tgw1 up
                ip link add tgw2 type ipip local 10.3.0.2
                ip link set tgw2 up
                ip route replace 10.1.0.0/16 dev tgw0 src 10.1.0.2 table 100 proto 252
                ip route replace blackhole 10.2.0.0/16 table 100 proto 252
                ip route replace 10.2.7.0/24 dev tgw1 src 10.2.0.2 table 100 proto 252
                ip route replace blackhole 10.9.0.0/16 table 100 proto 252
                ip route replace 10.1.0.0/16 dev tgw0 src 10.1.0.2 table 101 proto 252
                ip route replace blackhole 10.4.0.0/16 table 101 proto 252
                ip rule add iif tgw0 lookup 100 pref 1000
                ip rule add iif tgw1 lookup 100 pref 1000
                ip rule add iif tgw2 lookup 101 pref 1000
                interface_of() { ip -o -4 addr show to "$1/32" | sed -n '1s/^[0-9]*: *\\([^ ]*\\) .*/\\1/p'; }
                tgw0_in=$(interface_of 10.1.0.2)
                tgw1_in=$(interface_of 10.2.0.2)
                tgw2_in=$(interface_of 10.3.0.2)
                nft -f - <<EOF
                table inet floci_tgw
                delete table inet floci_tgw
                table inet floci_tgw {
                  chain ingress {
                    type filter hook prerouting priority -150; policy accept;
                    ip protocol 4 ip daddr 10.1.0.2 iifname != "${tgw0_in:-none}" drop
                    ip protocol 4 ip daddr 10.2.0.2 iifname != "${tgw1_in:-none}" drop
                    ip protocol 4 ip daddr 10.3.0.2 iifname != "${tgw2_in:-none}" drop
                  }
                  chain forward {
                    type filter hook forward priority 0; policy drop;
                    iifname "tgw0" oifname "tgw*" ip saddr 10.1.0.0/16 accept
                    iifname "tgw1" oifname "tgw*" ip saddr 10.2.0.0/16 accept
                    iifname "tgw2" oifname "tgw*" ip saddr 10.3.0.0/16 accept
                  }
                }
                EOF
                """, TransitGatewayRouters.script(tunnels, routes, propagations));
    }

    /**
     * The tables of {@link #eachRouteTableIsATableOnlyItsAssociatedTunnelsLookUp} carry a packet where their most
     * specific route sends it into the tunnel of the VPC that holds its destination, one way: C's table routes A's
     * block, A's doesn't route C's.
     */
    @Test
    void aPacketIsCarriedWhereTheSendersTableRoutesItIntoTheTunnelOfItsDestination() {
        List<TransitGatewayRouters.Tunnel> tunnels = List.of(
                tunnel("tgw-attach-a", "10.1.0.2", "10.1.0.0/16", "tgw-rtb-1"),
                tunnel("tgw-attach-b", "10.2.0.2", "10.2.0.0/16", "tgw-rtb-1"),
                tunnel("tgw-attach-c", "10.3.0.2", "10.3.0.0/16", "tgw-rtb-2"),
                tunnel("tgw-attach-d", "10.4.0.2", "10.4.0.0/16", null));
        TransitGatewayRouters.Routing routing = new TransitGatewayRouters.Routing(tunnels, List.of(A, B, C, D),
                TransitGatewayRouters.routingTables(tunnels, List.of(
                        new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "10.2.7.0/24", "tgw-attach-b"),
                        new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "10.2.0.0/16", null),
                        new TransitGatewayRouters.StaticRoute("tgw-rtb-2", "10.1.0.0/16", "tgw-attach-a"),
                        new TransitGatewayRouters.StaticRoute("tgw-rtb-2", "0.0.0.0/0", "tgw-attach-d")),
                        List.of(new TransitGatewayRouters.Propagation("tgw-rtb-1", "tgw-attach-a"),
                                new TransitGatewayRouters.Propagation("tgw-rtb-1", "tgw-attach-b"))));

        // The static /24 to B, and B's propagated block back to A.
        assertTrue(routing.carries(A, ip("10.1.0.9"), B, ip("10.2.7.5")));
        assertTrue(routing.carries(B, ip("10.2.7.5"), A, ip("10.1.0.9")));
        // The rest of B's block is a blackhole for A.
        assertFalse(routing.carries(A, ip("10.1.0.9"), B, ip("10.2.1.5")));
        // One way: C's table routes A's block, A's has no route to C's.
        assertTrue(routing.carries(C, ip("10.3.0.9"), A, ip("10.1.0.9")));
        assertFalse(routing.carries(A, ip("10.1.0.9"), C, ip("10.3.0.9")));
        // A wide route reaches its attachment's block: C's 0.0.0.0/0 to D.
        assertTrue(routing.carries(C, ip("10.3.0.9"), D, ip("10.4.3.3")));
        // D has no association, so nothing of D's is routed; a sender outside its own block isn't let through.
        assertFalse(routing.carries(D, ip("10.4.3.3"), C, ip("10.3.0.9")));
        assertFalse(routing.carries(A, ip("10.9.0.9"), B, ip("10.2.7.5")));
        // A VPC the router doesn't route.
        assertFalse(routing.carries(A, ip("10.1.0.9"), new VpcRouters.Side("000000000000", "us-east-1",
                "vpc-e"), ip("10.5.0.9")));
    }

    /** No router, nothing carried. */
    @Test
    void aGatewayWithoutARouterCarriesNothing() {
        assertFalse(routers.carriesBothWays("tgw-1", A, ip("10.1.0.9"), B, ip("10.2.0.9")));
    }

    /**
     * A peering attachment is a tunnel to the other gateway's router over their link: a static route to it sends into
     * that tunnel whatever its destination, what comes out of it looks up the table this side associated it with, and
     * is let through into this gateway's VPC attachments only, not on over another peering. Only what comes in on the
     * link reaches the tunnel, not a packet a VPC's workload sends to the link's address or nests in its own tunnel.
     */
    @Test
    void aPeeringIsATunnelToTheOtherRouterWhoseTrafficItsSidesTableRoutes() {
        String script = TransitGatewayRouters.script(List.of(
                        tunnel("tgw-attach-a", "10.1.0.2", "10.1.0.0/16", "tgw-rtb-1"),
                        tunnel("tgw-attach-b", "10.2.0.2", "10.2.0.0/16", "tgw-rtb-1")),
                List.of(new TransitGatewayRouters.Link("tgw-attach-p", "169.254.0.2", "169.254.0.3", "tgw-rtb-2"),
                        new TransitGatewayRouters.Link("tgw-attach-q", "169.254.0.11", "169.254.0.10", null)),
                List.of(new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "10.11.0.0/16", "tgw-attach-p"),
                        new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "0.0.0.0/0", "tgw-attach-q")),
                List.of(new TransitGatewayRouters.Propagation("tgw-rtb-2", "tgw-attach-a")));

        assertEquals(List.of(
                        "ip link add tgwp0 type ipip local 169.254.0.2 remote 169.254.0.3",
                        "ip link set tgwp0 up",
                        "ip link add tgwp1 type ipip local 169.254.0.11 remote 169.254.0.10",
                        "ip link set tgwp1 up",
                        "ip route replace 10.11.0.0/16 dev tgwp0 table 100 proto 252",
                        "ip route replace 0.0.0.0/0 dev tgwp1 table 100 proto 252",
                        "ip rule add iif tgwp0 lookup 101 pref 1000",
                        "tgwp0_in=$(interface_of 169.254.0.2)",
                        "tgwp1_in=$(interface_of 169.254.0.11)",
                        "ip protocol 4 ip daddr 169.254.0.2 iifname != \"${tgwp0_in:-none}\" drop",
                        "ip protocol 4 ip daddr 169.254.0.11 iifname != \"${tgwp1_in:-none}\" drop",
                        "iifname \"tgwp0\" oifname { \"tgw0\", \"tgw1\" } accept",
                        "iifname \"tgwp1\" oifname { \"tgw0\", \"tgw1\" } accept"),
                script.lines().map(String::strip).filter(line -> line.contains("tgwp")).toList());
    }

    /**
     * A packet crosses a peering where the sender's table sends it into the link and the other side's table, the one
     * associated with the peering there, sends it on into the tunnel of the VPC that holds its destination.
     */
    @Test
    void aPacketCrossesAPeeringWhereBothSidesTablesRouteIt() {
        List<TransitGatewayRouters.Tunnel> nearTunnels = List.of(
                tunnel("tgw-attach-a", "10.1.0.2", "10.1.0.0/16", "tgw-rtb-1"));
        List<TransitGatewayRouters.Link> nearLinks = List.of(
                new TransitGatewayRouters.Link("tgw-attach-p", "169.254.0.2", "169.254.0.3", "tgw-rtb-2"));
        TransitGatewayRouters.Routing near = new TransitGatewayRouters.Routing(nearTunnels, List.of(A), nearLinks,
                TransitGatewayRouters.routingTables(nearTunnels, nearLinks,
                        List.of(new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "10.2.0.0/16", "tgw-attach-p")),
                        List.of(new TransitGatewayRouters.Propagation("tgw-rtb-2", "tgw-attach-a"))));
        List<TransitGatewayRouters.Tunnel> farTunnels = List.of(
                tunnel("tgw-attach-b", "10.2.0.2", "10.2.0.0/16", "tgw-rtb-9"));
        List<TransitGatewayRouters.Link> farLinks = List.of(
                new TransitGatewayRouters.Link("tgw-attach-p", "169.254.0.3", "169.254.0.2", "tgw-rtb-8"));
        TransitGatewayRouters.Routing far = new TransitGatewayRouters.Routing(farTunnels, List.of(B), farLinks,
                TransitGatewayRouters.routingTables(farTunnels, farLinks,
                        List.of(new TransitGatewayRouters.StaticRoute("tgw-rtb-8", "10.2.7.0/24", null)),
                        List.of(new TransitGatewayRouters.Propagation("tgw-rtb-8", "tgw-attach-b"))));

        assertTrue(near.carriesOut(A, ip("10.1.0.9"), "tgw-attach-p", ip("10.2.0.9")));
        assertTrue(far.carriesIn("tgw-attach-p", B, ip("10.2.0.9")));
        // The far side's table drops a /24 of B's; the near side's has no route to 10.3.0.0/16.
        assertFalse(far.carriesIn("tgw-attach-p", B, ip("10.2.7.9")));
        assertFalse(near.carriesOut(A, ip("10.1.0.9"), "tgw-attach-p", ip("10.3.0.9")));
        // Nothing of B's goes back: its table has no route into the peering.
        assertFalse(far.carriesOut(B, ip("10.2.0.9"), "tgw-attach-p", ip("10.1.0.9")));
        // A sender outside its own block, and a peering the router has no link of.
        assertFalse(near.carriesOut(A, ip("10.9.0.9"), "tgw-attach-p", ip("10.2.0.9")));
        assertFalse(near.carriesOut(A, ip("10.1.0.9"), "tgw-attach-q", ip("10.2.0.9")));
        assertTrue(near.carriesIn("tgw-attach-p", A, ip("10.1.0.9")));
    }

    /** No routers, nothing carried over a peering. */
    @Test
    void peeredGatewaysWithoutRoutersCarryNothing() {
        assertFalse(routers.carriesBothWaysOverPeering("tgw-1", A, ip("10.1.0.9"), "tgw-attach-p", "tgw-2", B,
                ip("10.2.0.9")));
    }

    /**
     * A gateway with one VPC attachment and an available peering gets a router: it joins the peering's link, made on a
     * free block, at its end's address, and tunnels to the other end's.
     */
    @Test
    void aGatewayWithOneAttachmentAndAPeeringGetsARouterOnTheLink() {
        network(A, "10.1.0.0/16");
        // Inspecting any container finds this router, on A's network only.
        leftOn(Map.of("net-a", address("10.1.0.2")));
        when(networks.attachContainerHoldingAddress(A.accountId(), A.region(), A.vpcId(), "router-container"))
                .thenReturn(Optional.of("10.1.0.2"));
        when(docker.inspectNetworkCmd().withNetworkId(anyString()).exec())
                .thenThrow(new NotFoundException("no such network"));
        when(docker.listNetworksCmd().exec()).thenReturn(List.of());
        succeedingScripts();
        TransitGatewayRouters.Topology topology = new TransitGatewayRouters.Topology(
                List.of(new TransitGatewayRouters.Attachment("tgw-attach-a", A, "tgw-rtb-1")),
                List.of(new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "10.2.0.0/16", "tgw-attach-p")), List.of(),
                List.of(new TransitGatewayRouters.Peering("tgw-attach-p", false, "tgw-rtb-1")));
        TransitGatewayPeeringLinks.Ends ends = TransitGatewayPeeringLinks.ends(
                TransitGatewayPeeringLinks.freeBlock("tgw-attach-p", List.of()).orElseThrow());

        routers.restoring("tgw-1", topology);
        assertTrue(routers.ensure("tgw-1", topology));

        ArgumentCaptor<String> command = ArgumentCaptor.forClass(String.class);
        verify(docker.execCreateCmd("router-container")).withCmd(eq("sh"), eq("-c"), command.capture());
        String script = command.getValue();
        assertTrue(script.contains("ip link add tgwp0 type ipip local " + ends.accepter() + " remote "
                + ends.requester() + "\n"), script);
        assertTrue(script.contains("ip route replace 10.2.0.0/16 dev tgwp0 table 100 proto 252\n"), script);
    }

    /**
     * The router carries a packet by its route tables only once it runs them: an update that opens the way carries
     * nothing until its script has run, one whose script fails carries nothing after, and a gateway carries nothing
     * while its router is being changed, as the script first takes the routes it had away.
     */
    @Test
    void aGatewayCarriesOnlyWhatItsRouterRunsAlready() throws Exception {
        network(A, "10.1.0.0/16");
        network(B, "10.2.0.0/16");
        leftOn(Map.of("net-a", address("10.1.0.2"), "net-b", address("10.2.0.2")));
        when(networks.attachContainerHoldingAddress(A.accountId(), A.region(), A.vpcId(), "router-container"))
                .thenReturn(Optional.of("10.1.0.2"));
        when(networks.attachContainerHoldingAddress(B.accountId(), B.region(), B.vpcId(), "router-container"))
                .thenReturn(Optional.of("10.2.0.2"));
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger runs = new AtomicInteger();
        ExecStartCmd start = mock(ExecStartCmd.class);
        when(docker.execStartCmd(any())).thenReturn(start);
        when(start.exec(any())).thenAnswer(invocation -> {
            if (runs.incrementAndGet() == 2) {
                running.countDown();
                release.await(10, TimeUnit.SECONDS);
            }
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            callback.onComplete();
            return callback;
        });
        // The third update's script fails.
        when(docker.inspectExecCmd(any()).exec().getExitCodeLong()).thenReturn(0L, 0L, 1L);
        TransitGatewayRouters.Topology closed = topology(A, B);
        TransitGatewayRouters.Topology open = new TransitGatewayRouters.Topology(closed.attachments(), List.of(),
                List.of(new TransitGatewayRouters.Propagation("tgw-rtb-1", "tgw-attach-vpc-a"),
                        new TransitGatewayRouters.Propagation("tgw-rtb-1", "tgw-attach-vpc-b")));
        routers.restoring("tgw-1", closed);

        // Adopted, not configured yet: what a previous run left it with isn't known.
        assertEquals(Optional.of("10.1.0.2"), routers.address("tgw-1", A.accountId(), A.region(), A.vpcId()));
        assertFalse(routers.carriesBothWays("tgw-1", A, ip("10.1.0.9"), B, ip("10.2.0.9")));
        assertTrue(routers.ensure("tgw-1", closed));
        assertFalse(routers.carriesBothWays("tgw-1", A, ip("10.1.0.9"), B, ip("10.2.0.9")));

        try (ExecutorService updates = Executors.newSingleThreadExecutor()) {
            Future<Boolean> update = updates.submit(() -> routers.ensure("tgw-1", open));
            assertTrue(running.await(5, TimeUnit.SECONDS));
            try {
                // The router still at its addresses, its script running.
                assertEquals(Optional.of("10.1.0.2"),
                        routers.address("tgw-1", A.accountId(), A.region(), A.vpcId()));
                assertFalse(routers.carriesBothWays("tgw-1", A, ip("10.1.0.9"), B, ip("10.2.0.9")));
            } finally {
                release.countDown();
            }
            assertTrue(update.get(10, TimeUnit.SECONDS));
        }
        assertTrue(routers.carriesBothWays("tgw-1", A, ip("10.1.0.9"), B, ip("10.2.0.9")));

        assertFalse(routers.ensure("tgw-1", open));
        assertFalse(routers.carriesBothWays("tgw-1", A, ip("10.1.0.9"), B, ip("10.2.0.9")));
    }

    /** No rule sends an unassociated attachment's traffic anywhere: the forward policy drops it. */
    @Test
    void anAttachmentWithoutAnAssociationRoutesNothing() {
        String script = TransitGatewayRouters.script(List.of(
                        tunnel("tgw-attach-a", "10.1.0.2", "10.1.0.0/16", "tgw-rtb-1"),
                        tunnel("tgw-attach-b", "10.2.0.2", "10.2.0.0/16", null)),
                List.of(), List.of(new TransitGatewayRouters.Propagation("tgw-rtb-1", "tgw-attach-b")));

        assertEquals(List.of("ip rule add iif tgw0 lookup 100 pref 1000"),
                script.lines().filter(line -> line.startsWith("ip rule add")).toList());
    }

    @Test
    void aGatewayWithOneAttachmentToRouteGetsNoRouter() {
        network(A, "10.1.0.0/16");
        // B's network uses another block than it declares, and C's overlaps A's.
        network(B, "172.31.0.0/16");
        when(networks.isSubstituted(B.accountId(), B.region(), B.vpcId())).thenReturn(true);
        network(C, "10.1.128.0/17");

        assertFalse(routers.ensure("tgw-1", topology(A, B, C)));
        assertEquals(Optional.empty(), routers.address("tgw-1", A.accountId(), A.region(), A.vpcId()));
        verify(docker, never()).createContainerCmd(anyString());
        verify(networks, never()).attachContainerHoldingAddress(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aRetiredVpcIsNotRouted() {
        network(A, "10.1.0.0/16");
        network(B, "10.2.0.0/16");

        routers.retire(B);

        assertFalse(routers.ensure("tgw-1", topology(A, B)));
        verify(docker, never()).createContainerCmd(anyString());
    }

    /**
     * A tunnel reaches its own VPC only: with {@code remote any} a packet for an address outside the VPC's block would
     * go out of the router's default network. So a static route reaches the part of its destination that the target
     * VPC's block covers, and drops the rest.
     */
    @Test
    void aStaticRouteReachesOnlyTheBlockOfItsAttachmentsVpc() {
        String script = TransitGatewayRouters.script(List.of(
                        tunnel("tgw-attach-a", "10.1.0.2", "10.1.0.0/16", "tgw-rtb-1"),
                        tunnel("tgw-attach-b", "10.2.0.2", "10.2.0.0/16", "tgw-rtb-1")),
                List.of(new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "0.0.0.0/0", "tgw-attach-b"),
                        new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "10.9.0.0/16", "tgw-attach-b"),
                        new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "10.2.7.0/24", "tgw-attach-b")),
                List.of());

        assertEquals(List.of(
                        "ip route replace blackhole 0.0.0.0/0 table 100 proto 252",
                        "ip route replace blackhole 10.9.0.0/16 table 100 proto 252",
                        "ip route replace 10.2.7.0/24 dev tgw1 src 10.2.0.2 table 100 proto 252",
                        "ip route replace 10.2.0.0/16 dev tgw1 src 10.2.0.2 table 100 proto 252"),
                script.lines().filter(line -> line.startsWith("ip route replace")).toList());
    }

    /**
     * A wide route reaches its attachment's block only where no more specific route of the table between them takes
     * that block: with {@code 0.0.0.0/0} to A and a blackhole {@code 10.0.0.0/8}, AWS drops A's addresses.
     */
    @Test
    void aMoreSpecificBlackholeKeepsAWideRouteFromItsAttachmentsBlock() {
        assertEquals(List.of(
                        "ip route replace blackhole 0.0.0.0/0 table 100 proto 252",
                        "ip route replace blackhole 10.0.0.0/8 table 100 proto 252"),
                routeLines(List.of(new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "0.0.0.0/0", "tgw-attach-a"),
                        new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "10.0.0.0/8", null))));
    }

    /** With {@code 0.0.0.0/0} to A and {@code 10.0.0.0/8} to B, A's addresses go the /8's way: to B, whose tunnel
     * reaches B's block only. */
    @Test
    void aMoreSpecificRouteToAnotherAttachmentTakesTheBlock() {
        assertEquals(List.of(
                        "ip route replace blackhole 0.0.0.0/0 table 100 proto 252",
                        "ip route replace blackhole 10.0.0.0/8 table 100 proto 252",
                        "ip route replace 10.2.0.0/16 dev tgw1 src 10.2.0.2 table 100 proto 252"),
                routeLines(List.of(new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "0.0.0.0/0", "tgw-attach-a"),
                        new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "10.0.0.0/8", "tgw-attach-b"))));
    }

    /** Route tables never take the kernel's own tables, 253 to 255, which every lookup reaches. */
    @Test
    void routeTablesSkipTheKernelsOwnTables() {
        List<TransitGatewayRouters.Tunnel> tunnels = new ArrayList<>();
        for (int i = 0; i < 160; i++) {
            tunnels.add(tunnel("tgw-attach-" + String.format("%03d", i), "10." + i + ".0.2", "10." + i + ".0.0/16",
                    String.format("tgw-rtb-%03d", i)));
        }

        List<Integer> tables = TransitGatewayRouters.script(tunnels, List.of(), List.of()).lines()
                .filter(line -> line.startsWith("ip rule add")).map(line -> Integer.valueOf(line.split(" ")[6]))
                .toList();

        assertEquals(160, Set.copyOf(tables).size());
        assertEquals(List.of(), tables.stream().filter(table -> table >= 253 && table <= 255).toList());
        assertEquals(252, TransitGatewayRouters.tableNumber(152));
        assertEquals(256, TransitGatewayRouters.tableNumber(153));
    }

    /**
     * A configuration past what Linux takes in one exec argument, as a gateway with thousands of routes has, runs from
     * a file copied into the router; a short one runs inline.
     */
    @Test
    void aConfigurationTooLongForOneArgumentRunsFromAFile() {
        List<TransitGatewayRouters.StaticRoute> routes = new ArrayList<>();
        for (int i = 0; i < 3000; i++) {
            routes.add(new TransitGatewayRouters.StaticRoute("tgw-rtb-1", "10.2." + (i % 256) + "." + (i / 256 * 16)
                    + "/28", "tgw-attach-b"));
        }
        String script = TransitGatewayRouters.script(List.of(
                tunnel("tgw-attach-a", "10.1.0.2", "10.1.0.0/16", "tgw-rtb-1"),
                tunnel("tgw-attach-b", "10.2.0.2", "10.2.0.0/16", "tgw-rtb-1")), routes, List.of());

        assertTrue(script.getBytes(StandardCharsets.UTF_8).length > 128 * 1024);
        assertEquals(List.of("sh", "/tmp/" + VpcRouters.SCRIPT_FILE), List.of(VpcRouters.command(script)));
        assertEquals(List.of("sh", "-c", "true"), List.of(VpcRouters.command("true")));
    }

    private static List<String> routeLines(List<TransitGatewayRouters.StaticRoute> routes) {
        return TransitGatewayRouters.script(List.of(
                        tunnel("tgw-attach-a", "10.1.0.2", "10.1.0.0/16", "tgw-rtb-1"),
                        tunnel("tgw-attach-b", "10.2.0.2", "10.2.0.0/16", "tgw-rtb-1")), routes, List.of())
                .lines().filter(line -> line.startsWith("ip route replace")).toList();
    }

    /** An attachment whose block overlaps a routed one's waits: it doesn't cut off the one routed already. */
    @Test
    void theAttachmentsRoutedAlreadyKeepTheirBlocks() {
        TransitGatewayRouters.Attachment newcomer = new TransitGatewayRouters.Attachment("tgw-attach-a", B, null);
        TransitGatewayRouters.Attachment routed = new TransitGatewayRouters.Attachment("tgw-attach-b", A, null);
        TransitGatewayRouters.Attachment other = new TransitGatewayRouters.Attachment("tgw-attach-c", C, null);
        Map<VpcRouters.Side, String> blocks = Map.of(A, "10.1.0.0/16", B, "10.1.128.0/17",
                C, "10.3.0.0/16");

        TransitGatewayRouters.Selection selection = TransitGatewayRouters.select(List.of(newcomer, routed, other),
                Set.of(A, C), side -> Optional.empty(), side -> Cidr4.parse(blocks.get(side)).orElseThrow());

        assertEquals(List.of(routed, other), selection.routed());
        assertEquals(Set.of("tgw-attach-a"), selection.refused().keySet());
    }

    /** Said once as a warning, not on every update while it stays so. */
    @Test
    void anUnroutableAttachmentIsWarnedAboutOnce() {
        network(A, "10.1.0.0/16");
        network(B, "172.31.0.0/16");
        when(networks.isSubstituted(B.accountId(), B.region(), B.vpcId())).thenReturn(true);

        List<LogRecord> logs = LogCapture.capture(
                TransitGatewayRouters.class, () -> {
                    routers.ensure("tgw-1", topology(A, B));
                    routers.ensure("tgw-1", topology(A, B));
                });

        assertEquals(1, logs.stream().filter(log -> log.getLevel().intValue()
                        >= Level.WARNING.intValue())
                .filter(log -> LogCapture.formatted(log).contains("tgw-attach-vpc-b")).count());
    }

    /**
     * A router a previous run left on the network of a VPC the gateway no longer routes leaves it, so Docker can
     * remove that network with its VPC.
     */
    @Test
    void anAdoptedRouterLeavesTheNetworksOfVpcsItNoLongerRoutes() {
        network(A, "10.1.0.0/16");
        network(B, "10.2.0.0/16");
        leftOn(Map.of("net-a", address("10.1.0.2"), "net-b", address("10.2.0.2"), "net-x", address("10.5.0.2"),
                "bridge", address("172.17.0.2")));

        routers.restoring("tgw-1", topology(A, B));

        assertEquals(Optional.of("10.1.0.2"), routers.address("tgw-1", A.accountId(), A.region(), A.vpcId()));
        verify(networks).leaveVpcNetwork("net-x", "router-container");
        verify(networks).leaveVpcNetwork("bridge", "router-container");
        verify(networks, never()).leaveVpcNetwork("net-a", "router-container");
        verify(networks, never()).leaveVpcNetwork("net-b", "router-container");
    }

    /**
     * After a restart, the attachments the router a previous run left routes keep their place, read from the networks
     * it is on: a newer attachment whose block overlaps one of theirs, and whose id sorts first, doesn't take it.
     */
    @Test
    void aRestartKeepsTheAttachmentsTheAdoptedRouterRoutes() {
        network(A, "10.1.0.0/16");
        network(B, "10.1.128.0/17");
        network(C, "10.3.0.0/16");
        leftOn(Map.of("net-a", address("10.1.0.2"), "net-c", address("10.3.0.2")));
        TransitGatewayRouters.Topology topology = new TransitGatewayRouters.Topology(List.of(
                new TransitGatewayRouters.Attachment("tgw-attach-0new", B, "tgw-rtb-1"),
                new TransitGatewayRouters.Attachment("tgw-attach-1old", A, "tgw-rtb-1"),
                new TransitGatewayRouters.Attachment("tgw-attach-2old", C, "tgw-rtb-1")), List.of(), List.of());

        routers.restoring("tgw-1", topology);

        assertEquals(Optional.of("10.1.0.2"), routers.address("tgw-1", A.accountId(), A.region(), A.vpcId()));
        assertEquals(Optional.of("10.3.0.2"), routers.address("tgw-1", C.accountId(), C.region(), C.vpcId()));
        assertEquals(Optional.empty(), routers.address("tgw-1", B.accountId(), B.region(), B.vpcId()));
    }

    /**
     * A router that can't be adopted as it is, as it isn't on the network of a VPC it is to route now, still leaves the
     * networks of the VPCs it no longer routes; ensure then joins it to the new one.
     */
    @Test
    void aRouterThatCantBeAdoptedStillLeavesTheNetworksItNoLongerRoutes() {
        network(A, "10.1.0.0/16");
        network(B, "10.2.0.0/16");
        leftOn(Map.of("net-a", address("10.1.0.2"), "net-x", address("10.5.0.2")));

        routers.restoring("tgw-1", topology(A, B));

        assertEquals(Optional.empty(), routers.address("tgw-1", A.accountId(), A.region(), A.vpcId()));
        verify(networks).leaveVpcNetwork("net-x", "router-container");
        verify(networks, never()).leaveVpcNetwork("net-a", "router-container");
    }

    /**
     * Deleting one VPC of a gateway's doesn't make the router forget what it routes: the update that follows keeps A,
     * routed already, over B, whose block overlaps A's and whose attachment's id sorts first.
     */
    @Test
    void deletingAnotherVpcKeepsTheAttachmentsTheRouterRoutes() {
        network(A, "10.1.0.0/16");
        network(B, "10.1.128.0/17");
        network(C, "10.3.0.0/16");
        network(D, "10.4.0.0/16");
        leftOn(Map.of("net-a", address("10.1.0.2"), "net-c", address("10.3.0.2"), "net-d", address("10.4.0.2")));
        TransitGatewayRouters.Topology topology = new TransitGatewayRouters.Topology(List.of(
                new TransitGatewayRouters.Attachment("tgw-attach-0b", B, "tgw-rtb-1"),
                new TransitGatewayRouters.Attachment("tgw-attach-1a", A, "tgw-rtb-1"),
                new TransitGatewayRouters.Attachment("tgw-attach-2c", C, "tgw-rtb-1"),
                new TransitGatewayRouters.Attachment("tgw-attach-3d", D, "tgw-rtb-1")), List.of(), List.of());
        routers.restoring("tgw-1", topology);
        when(networks.attachContainerHoldingAddress(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.of("10.9.9.9"));
        // C joins last, by its id: failing there ends the update before its script runs.
        when(networks.attachContainerHoldingAddress(C.accountId(), C.region(), C.vpcId(), "router-container"))
                .thenReturn(Optional.empty());

        routers.retire(D);
        routers.ensure("tgw-1", topology);

        verify(networks).attachContainerHoldingAddress(A.accountId(), A.region(), A.vpcId(), "router-container");
        verify(networks, never()).attachContainerHoldingAddress(B.accountId(), B.region(), B.vpcId(),
                "router-container");
    }

    /** A deleted VPC is forgotten among what a router routed, also when it has no router now, as it was refused. */
    @Test
    void aDeletedVpcIsForgottenAmongWhatARefusedRouterRouted() {
        network(A, "10.1.0.0/16");
        network(D, "10.4.0.0/16");
        leftOn(Map.of("net-a", address("10.1.0.2"), "net-d", address("10.4.0.2")));
        routers.restoring("tgw-1", topology(A, D));
        routers.ensure("tgw-1", topology(A));

        routers.retire(D);

        assertEquals(Set.of(A), routers.routedSides("tgw-1"));
    }

    /** A restore that a reset overtakes leaves nothing of the gateway behind, so retiring its VPC finds nothing. */
    @Test
    void aRestoreOvertakenByAResetLeavesNothingBehind() {
        network(A, "10.1.0.0/16");
        network(B, "10.2.0.0/16");
        leftOn(Map.of("net-a", address("10.1.0.2"), "net-b", address("10.2.0.2")));
        when(networks.networkNameFor(A.accountId(), A.region(), A.vpcId())).thenAnswer(invocation -> {
            routers.reset();
            return Optional.of("net-a");
        });

        routers.restoring("tgw-1", topology(A, B));

        assertEquals(List.of(), routers.retire(A));
        assertEquals(Set.of(), routers.routedSides("tgw-1"));
    }

    /** Deleting a VPC a router never routed doesn't wait for that router's update to finish. */
    @Test
    void deletingAnUnrelatedVpcDoesntWaitForAnotherRoutersUpdate() throws Exception {
        network(A, "10.1.0.0/16");
        network(B, "10.2.0.0/16");
        leftOn(Map.of("net-a", address("10.1.0.2"), "net-b", address("10.2.0.2")));
        routers.restoring("tgw-1", topology(A, B));
        CountDownLatch planning = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(networks.effectiveVpcCidr(A.accountId(), A.region(), A.vpcId())).thenAnswer(invocation -> {
            planning.countDown();
            release.await(10, TimeUnit.SECONDS);
            return Optional.of("10.1.0.0/16");
        });
        try (ExecutorService updates = Executors.newSingleThreadExecutor()) {
            Future<Boolean> update = updates.submit(() -> routers.ensure("tgw-1", topology(A, B)));
            assertTrue(planning.await(5, TimeUnit.SECONDS));
            try {
                assertEquals(List.of(), CompletableFuture.supplyAsync(() -> routers.retire(C))
                        .get(2, TimeUnit.SECONDS));
            } finally {
                release.countDown();
            }
            update.get(60, TimeUnit.SECONDS);
        }
    }

    /**
     * A router a previous run left that Docker fails to take off a network it no longer routes isn't adopted, and its
     * next update replaces it: it may still be on that network, which Docker won't remove while it is.
     */
    @Test
    void aRouterThatFailsToLeaveANetworkAtRestoreIsReplaced() {
        network(A, "10.1.0.0/16");
        network(B, "10.2.0.0/16");
        leftOn(Map.of("net-a", address("10.1.0.2"), "net-b", address("10.2.0.2"), "net-x", address("10.5.0.2")));
        when(networks.leaveVpcNetwork("net-x", "router-container")).thenReturn(VpcNetworkManager.Departure.FAILED);

        routers.restoring("tgw-1", topology(A, B));
        assertEquals(Optional.empty(), routers.address("tgw-1", A.accountId(), A.region(), A.vpcId()));
        routers.ensure("tgw-1", topology(A, B));

        // Removed and started anew; removed again here, as joining the stubbed networks fails later.
        verify(docker, atLeastOnce()).removeContainerCmd("router-container");
        verify(docker).createContainerCmd(any());
    }

    /**
     * A router Docker fails to take off the network of a VPC it no longer routes is replaced, and keeps its address
     * there until then, so the VPC's network isn't left with an endpoint nothing tracks.
     */
    @Test
    void aRouterThatFailsToLeaveANetworkIsReplaced() {
        network(A, "10.1.0.0/16");
        network(B, "10.2.0.0/16");
        network(C, "10.3.0.0/16");
        leftOn(Map.of("net-a", address("10.1.0.2"), "net-b", address("10.2.0.2")));
        routers.restoring("tgw-1", topology(A, B));
        when(networks.detach(B.accountId(), B.region(), B.vpcId(), "router-container")).thenReturn(false);

        routers.ensure("tgw-1", topology(A, C));

        // B's address is given back only once the router holding it is removed, and a new one is started.
        InOrder order = inOrder(docker, networks);
        order.verify(docker).removeContainerCmd("router-container");
        order.verify(networks).releaseAddress(B.accountId(), B.region(), B.vpcId(), "10.2.0.2");
        order.verify(docker).createContainerCmd(any());
    }

    /**
     * A router Docker fails to remove to replace it is still there, perhaps on the network it couldn't leave: it keeps
     * its addresses and stays marked for replacement, and no other is started in its place, until a later update
     * removes it.
     */
    @Test
    void aRouterDockerFailsToRemoveIsReplacedByALaterUpdate() {
        network(A, "10.1.0.0/16");
        network(B, "10.2.0.0/16");
        network(C, "10.3.0.0/16");
        leftOn(Map.of("net-a", address("10.1.0.2"), "net-b", address("10.2.0.2")));
        routers.restoring("tgw-1", topology(A, B));
        when(networks.detach(B.accountId(), B.region(), B.vpcId(), "router-container")).thenReturn(false);
        RemoveContainerCmd remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
        // The update's replacement and its cleanup fail; the next update's removal works.
        doThrow(new InternalServerErrorException("removal in progress"))
                .doThrow(new InternalServerErrorException("removal in progress"))
                .doNothing().when(remove).exec();
        when(docker.removeContainerCmd("router-container")).thenReturn(remove);

        routers.ensure("tgw-1", topology(A, C));

        verify(networks, never()).releaseAddress(B.accountId(), B.region(), B.vpcId(), "10.2.0.2");
        verify(docker, never()).createContainerCmd(any());

        routers.ensure("tgw-1", topology(A, C));

        InOrder order = inOrder(remove, networks, docker);
        order.verify(remove).exec();
        order.verify(networks).releaseAddress(B.accountId(), B.region(), B.vpcId(), "10.2.0.2");
        order.verify(docker).createContainerCmd(any());
    }

    /** Every router script run exits 0. */
    private void succeedingScripts() {
        ExecStartCmd start = mock(ExecStartCmd.class);
        when(docker.execStartCmd(any())).thenReturn(start);
        when(start.exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            callback.onComplete();
            return callback;
        });
        when(docker.inspectExecCmd(any()).exec().getExitCodeLong()).thenReturn(0L);
    }

    /** A running router of tgw-1 left by a previous run, on {@code joined}; A to D's networks are net-a to net-d. */
    private void leftOn(Map<String, ContainerNetwork> joined) {
        for (VpcRouters.Side side : List.of(A, B, C, D)) {
            when(networks.networkNameFor(side.accountId(), side.region(), side.vpcId()))
                    .thenReturn(Optional.of("net-" + side.vpcId().substring(4)));
        }
        when(networks.holdAddress(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        when(networks.leaveVpcNetwork(anyString(), anyString())).thenReturn(VpcNetworkManager.Departure.LEFT);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(inspect.getId()).thenReturn("router-container");
        when(inspect.getState().getRunning()).thenReturn(true);
        Map<String, String> labels = Map.of(ContainerStorageHelper.COMPONENT_LABEL, TransitGatewayRouters.COMPONENT,
                TransitGatewayRouters.GATEWAY_LABEL, "tgw-1",
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        when(inspect.getConfig().getLabels()).thenReturn(labels);
        when(inspect.getNetworkSettings().getNetworks()).thenReturn(joined);
        InspectContainerCmd command = docker.inspectContainerCmd(routers.containerName("tgw-1"));
        doReturn(inspect).when(command).exec();
    }

    private static long ip(String address) {
        return Cidr4.parse(address + "/32").orElseThrow().network();
    }

    private static ContainerNetwork address(String ip) {
        ContainerNetwork network =
                mock(ContainerNetwork.class);
        when(network.getIpAddress()).thenReturn(ip);
        return network;
    }

    private static TransitGatewayRouters.Tunnel tunnel(String attachmentId, String address, String block,
                                                       String routeTableId) {
        return new TransitGatewayRouters.Tunnel(attachmentId, address, Cidr4.parse(block).orElseThrow(),
                routeTableId);
    }

    private static TransitGatewayRouters.Topology topology(VpcRouters.Side... sides) {
        return new TransitGatewayRouters.Topology(List.of(sides).stream()
                .map(side -> new TransitGatewayRouters.Attachment("tgw-attach-" + side.vpcId(), side, "tgw-rtb-1"))
                .toList(), List.of(), List.of());
    }

    private void network(VpcRouters.Side side, String cidr) {
        when(networks.effectiveVpcCidr(side.accountId(), side.region(), side.vpcId())).thenReturn(Optional.of(cidr));
    }
}
