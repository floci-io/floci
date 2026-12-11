package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * The data plane of VPC peering connections: each {@code active} connection gets a router, a container of the network
 * helper image joined to both VPCs' Docker networks, through which the routes to the connection go.
 *
 * <p>A plain routed hop doesn't work on Docker's bridges: Docker drops a frame bound for a container of another bridge,
 * even one addressed to the router, and masquerades a VPC's traffic leaving its bridge, so the peer would see the
 * bridge's gateway instead of the sender. So every leg is IP-in-IP between two addresses of one bridge, which Docker
 * leaves alone: a container reaches the router through a tunnel to the router's address on its own VPC's network
 * ({@link io.floci.aws.services.ec2.net.VpcRoutes#script}), and the router has one tunnel per VPC, which reaches any
 * address of it ({@code remote any}: the outer destination is the inner one). It forwards what comes out of one
 * tunnel into the other, between the two VPCs' CIDR blocks only, unchanged: no transitive routing, no edge-to-edge
 * routing, and each side's security groups see the other's real addresses, as on AWS.
 *
 * <p>Every VPC is a network of one Docker daemon, so connections across accounts and Regions work alike. The
 * containers' lifecycle is {@link VpcRouters}'.
 */
@ApplicationScoped
public class VpcPeeringRouters extends VpcRouters {

    static final String COMPONENT = "vpc-peering-router";
    static final String CONNECTION_LABEL = "io.floci.ec2.vpc-peering-connection";
    /** The routing table the router's tunnels look up, and only they. */
    static final int TABLE = 100;

    @Inject
    public VpcPeeringRouters(EmulatorConfig config, DockerClient dockerClient, SecurityGroupFirewallManager firewall,
                             VpcNetworkManager networks) {
        super(config, dockerClient, firewall, networks, COMPONENT, CONNECTION_LABEL, "VPC peering connection",
                "floci_pcx");
    }

    /**
     * Brings up the router of the active connection {@code vpcPeeringConnectionId} between {@code requester} and
     * {@code accepter}, or adopts the one a previous run of Floci left, joined again to both networks and configured
     * again. A connection whose VPCs have no Docker network, whose network uses another CIDR block than the VPC
     * declares (another network had it), or whose blocks overlap, gets none, and is logged.
     *
     * @return whether the connection has a router now
     */
    public boolean ensure(String vpcPeeringConnectionId, Side requester, Side accepter) {
        return ensureRouter(vpcPeeringConnectionId, List.of(requester, accepter), this::plan);
    }

    /**
     * Records the router a previous run of Floci left for the active connection {@code vpcPeeringConnectionId}
     * between {@code requester} and {@code accepter}, before its {@link #ensure} configures it again: its addresses,
     * read from Docker without changing anything, so routes go through it at once, and its VPCs, so {@link #retire}
     * finds it.
     */
    public void restoring(String vpcPeeringConnectionId, Side requester, Side accepter) {
        restoreRouter(vpcPeeringConnectionId, List.of(requester, accepter), this::plan);
    }

    /**
     * The router between the connection's two VPCs, unless one is deleted or can't be routed, or their blocks
     * overlap.
     */
    private Plan plan(List<Side> sides) {
        Side requester = sides.get(0);
        Side accepter = sides.get(1);
        if (isRetired(requester) || isRetired(accepter)) {
            return new Refused("one of its VPCs is deleted", true);
        }
        for (Side side : sides) {
            Optional<String> unroutable = unroutable(side);
            if (unroutable.isPresent()) {
                return new Refused(unroutable.get(), true);
            }
        }
        Cidr4 requesterCidr = cidr(requester);
        Cidr4 accepterCidr = cidr(accepter);
        if (requesterCidr.overlaps(accepterCidr)) {
            return new Refused("the CIDR blocks of " + requester.vpcId() + " and " + accepter.vpcId() + " overlap",
                    true);
        }
        return new Routed(sides,
                addresses -> script(addresses.get(requester), requesterCidr, addresses.get(accepter), accepterCidr),
                addresses -> "between " + requester.vpcId() + " (" + requesterCidr + ", router "
                        + addresses.get(requester) + ") and " + accepter.vpcId() + " (" + accepterCidr + ", router "
                        + addresses.get(accepter) + ")");
    }

    /**
     * The router's configuration: a tunnel per VPC ({@code flp0} on the requester's network, {@code flp1} on the
     * accepter's), each reaching any address of its VPC; a table, which only what comes out of a tunnel looks up,
     * routing each VPC's block into its tunnel; and a forward policy that lets through only tunnel to tunnel traffic
     * between the two blocks. Run again, it sets them up anew.
     */
    static String script(String requesterAddress, Cidr4 requesterCidr, String accepterAddress, Cidr4 accepterCidr) {
        String a = requesterCidr.toString();
        String b = accepterCidr.toString();
        return "set -e\n"
                + "for device in flp0 flp1; do ip link del \"$device\" 2>/dev/null || true; done\n"
                + "ip link add flp0 type ipip local " + requesterAddress + "\n"
                + "ip link add flp1 type ipip local " + accepterAddress + "\n"
                + "ip link set flp0 up\n"
                + "ip link set flp1 up\n"
                + "ip route replace " + a + " dev flp0 src " + requesterAddress + " table " + TABLE + "\n"
                + "ip route replace " + b + " dev flp1 src " + accepterAddress + " table " + TABLE + "\n"
                + "while ip rule del lookup " + TABLE + " 2>/dev/null; do :; done\n"
                + "ip rule add iif flp0 lookup " + TABLE + " pref " + TABLE + "\n"
                + "ip rule add iif flp1 lookup " + TABLE + " pref " + (TABLE + 1) + "\n"
                + "nft -f - <<'EOF'\n"
                + "table inet floci_pcx\n"
                + "delete table inet floci_pcx\n"
                + "table inet floci_pcx {\n"
                + "  chain forward {\n"
                + "    type filter hook forward priority 0; policy drop;\n"
                + "    iifname \"flp0\" oifname \"flp1\" ip saddr " + a + " ip daddr " + b + " accept\n"
                + "    iifname \"flp1\" oifname \"flp0\" ip saddr " + b + " ip daddr " + a + " accept\n"
                + "  }\n"
                + "}\n"
                + "EOF\n";
    }

    private Cidr4 cidr(Side side) {
        return networks.effectiveVpcCidr(side.accountId(), side.region(), side.vpcId())
                .flatMap(Cidr4::parse).orElseThrow();
    }
}
