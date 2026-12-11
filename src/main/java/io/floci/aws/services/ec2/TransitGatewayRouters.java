package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The data plane of transit gateways: each gateway with VPC attachments to route between gets a router, a container of
 * the network helper image joined to every attached VPC's Docker network, through which the VPC routes to the gateway
 * go. It has one IP-in-IP tunnel per attachment, reaching any address of that VPC, as a VPC peering connection's
 * router does ({@link VpcPeeringRouters}), and routes as the gateway's route tables say.
 *
 * <p>Each route table is a routing table of the router's, which what comes out of the tunnel of an attachment
 * associated with it looks up, and only that: its static routes (into the tunnel of the attachment they name, or a
 * blackhole), and the CIDR block of each attachment propagating into it, into that attachment's tunnel. The longest
 * prefix wins; a static route beats a propagated one to the same destination, as AWS prefers it. An attachment with no
 * association routes nothing. The router forwards from tunnel to tunnel only, from the sending attachment's block,
 * unchanged, so security groups see the sender's own address.
 *
 * <p>Not modelled: the Availability Zones of an attachment's subnets (every one reaches the whole VPC), appliance
 * mode, peering attachments to another gateway, Connect, VPN and Direct Connect attachments, and multicast.
 */
@ApplicationScoped
public class TransitGatewayRouters extends VpcRouters {

    private static final Logger LOG = Logger.getLogger(TransitGatewayRouters.class);

    static final String COMPONENT = "transit-gateway-router";
    static final String GATEWAY_LABEL = "io.floci.ec2.transit-gateway";
    /** The tunnel to an attachment: this and its position among the routed ones. */
    static final String TUNNEL_PREFIX = "tgw";
    /** The routing table of the first route table; the others follow it. */
    static final int FIRST_TABLE = 100;
    /** The priority of every rule sending a tunnel's traffic to its route table. */
    static final int RULE_PRIORITY = 1000;

    /** A VPC attachment of the gateway, and the route table it is associated with, null when none. */
    public record Attachment(String attachmentId, Side side, String routeTableId) {}

    /** A static route of a route table: to the attachment {@code attachmentId}, or a blackhole when that is null. */
    public record StaticRoute(String routeTableId, String destinationCidrBlock, String attachmentId) {}

    /** An attachment propagating its VPC's block into a route table. */
    public record Propagation(String routeTableId, String attachmentId) {}

    /** What a gateway routes: its available VPC attachments, and its route tables' routes and propagations. */
    public record Topology(List<Attachment> attachments, List<StaticRoute> routes, List<Propagation> propagations) {

        public Topology {
            attachments = List.copyOf(attachments);
            routes = List.copyOf(routes);
            propagations = List.copyOf(propagations);
        }

        List<Side> sides() {
            return attachments.stream().map(Attachment::side).toList();
        }
    }

    /** Per gateway, the attachments its last plan left out and why: each is logged when that changes only. */
    private final Map<String, Map<String, String>> refused = new ConcurrentHashMap<>();

    /**
     * What a router is configured with: its tunnels, the VPC each reaches, in the same order, and its route tables'
     * routes ({@link #routingTables}).
     */
    record Routing(List<Tunnel> tunnels, List<Side> sides, Map<String, Map<String, Integer>> tables) {

        /** The router's address on the network of {@code side}'s VPC; empty when it routes no such VPC. */
        Optional<String> addressOn(Side side) {
            int index = sides.indexOf(side);
            return index < 0 ? Optional.empty() : Optional.of(tunnels.get(index).address());
        }

        /**
         * Whether it carries a packet from {@code fromAddress} in the VPC of {@code from} to {@code toAddress} in the
         * VPC of {@code to}, one way: the packet comes out of the tunnel of {@code from}'s attachment, from that VPC's
         * block, and the most specific route of the route table associated with that attachment sends it into the
         * tunnel of {@code to}'s attachment, whose block holds it.
         */
        boolean carries(Side from, long fromAddress, Side to, long toAddress) {
            int in = sides.indexOf(from);
            int out = sides.indexOf(to);
            if (in < 0 || out < 0 || in == out) {
                return false;
            }
            Tunnel source = tunnels.get(in);
            Map<String, Integer> table = source.routeTableId() == null ? null : tables.get(source.routeTableId());
            if (table == null || !source.block().containsAddress(fromAddress)
                    || !tunnels.get(out).block().containsAddress(toAddress)) {
                return false;
            }
            Integer best = null;
            int bestPrefix = -1;
            for (Map.Entry<String, Integer> route : table.entrySet()) {
                Optional<Cidr4> destination = Cidr4.parse(route.getKey());
                if (destination.isPresent() && destination.get().containsAddress(toAddress)
                        && destination.get().prefix() > bestPrefix) {
                    best = route.getValue();
                    bestPrefix = destination.get().prefix();
                }
            }
            return best != null && best == out;
        }
    }

    /**
     * Per gateway, what its router's last update that succeeded configured it with; none while an update changes it
     * ({@link #configuring}).
     */
    private final Map<String, Routing> routing = new ConcurrentHashMap<>();

    /** For the client proxy. */
    protected TransitGatewayRouters() {
    }

    @Inject
    public TransitGatewayRouters(EmulatorConfig config, DockerClient dockerClient,
                                 SecurityGroupFirewallManager firewall, VpcNetworkManager networks) {
        super(config, dockerClient, firewall, networks, COMPONENT, GATEWAY_LABEL, "transit gateway", "floci_tgw");
    }

    /**
     * Brings the router of {@code transitGatewayId} to {@code topology}: set up, or adopted from a previous run of
     * Floci, joined to the network of every attachment's VPC it can route and configured anew; taken off the networks
     * of the VPCs no longer attached; removed when fewer than two attachments can be routed. An attachment whose VPC
     * is deleted, has no Docker network, or one of another block than it declares, or whose block overlaps an
     * attachment's routed already, is left out and logged.
     *
     * @return whether the gateway has a router now
     */
    public boolean ensure(String transitGatewayId, Topology topology) {
        Topology sorted = sorted(topology);
        return ensureRouter(transitGatewayId, sorted.sides(), sides -> plan(transitGatewayId, sorted));
    }

    /**
     * Records the router a previous run of Floci left for {@code transitGatewayId}, before its {@link #ensure}
     * configures it again: its addresses, read from Docker, so routes go through it at once.
     */
    public void restoring(String transitGatewayId, Topology topology) {
        Topology sorted = sorted(topology);
        restoreRouter(transitGatewayId, sorted.sides(), sides -> plan(transitGatewayId, sorted));
    }

    /**
     * Forgets, with the router, which attachments it left out. {@link #retire} doesn't: the update that follows a
     * VPC's deletion then warns only about what changed.
     */
    @Override
    public void remove(String transitGatewayId) {
        super.remove(transitGatewayId);
        refused.remove(transitGatewayId);
        routing.remove(transitGatewayId);
    }

    @Override
    public void reset() {
        super.reset();
        refused.clear();
        routing.clear();
    }

    /** The attachments in the order of their ids, which numbers their tunnels. */
    private static Topology sorted(Topology topology) {
        return new Topology(topology.attachments().stream()
                .sorted(Comparator.comparing(Attachment::attachmentId)).toList(),
                topology.routes(), topology.propagations());
    }

    /**
     * Of {@code attachments}, in the order of their ids: the ones the router routes, with their VPCs' blocks, and why
     * each other one isn't routed. One is left out when {@code unroutable} says why, or when its block overlaps one
     * routed already. The attachments the router routes now are taken first, so a new one whose block overlaps
     * theirs doesn't cut them off.
     *
     * @param current the VPCs the router routes now
     */
    static Selection select(List<Attachment> attachments, Set<Side> current,
                            Function<Side, Optional<String>> unroutable, Function<Side, Cidr4> cidr) {
        List<Attachment> routed = new ArrayList<>();
        Map<String, Cidr4> blocks = new LinkedHashMap<>();
        Map<String, String> refused = new LinkedHashMap<>();
        List<Attachment> byPriority = new ArrayList<>(attachments);
        byPriority.sort(Comparator.comparing((Attachment attachment) -> !current.contains(attachment.side())));
        for (Attachment attachment : byPriority) {
            Optional<String> reason = unroutable.apply(attachment.side());
            if (reason.isEmpty()) {
                Cidr4 block = cidr.apply(attachment.side());
                reason = blocks.entrySet().stream().filter(other -> other.getValue().overlaps(block)).findFirst()
                        .map(other -> "the CIDR block of " + attachment.side().vpcId() + " overlaps attachment "
                                + other.getKey() + "'s");
                if (reason.isEmpty()) {
                    routed.add(attachment);
                    blocks.put(attachment.attachmentId(), block);
                    continue;
                }
            }
            refused.put(attachment.attachmentId(), reason.get());
        }
        routed.sort(Comparator.comparing(Attachment::attachmentId));
        return new Selection(routed, blocks, refused);
    }

    /** The attachments a router routes, in the order of their ids, their blocks, and why each other one isn't. */
    record Selection(List<Attachment> routed, Map<String, Cidr4> blocks, Map<String, String> refused) {}

    private Plan plan(String transitGatewayId, Topology topology) {
        Selection selection = select(topology.attachments(), routedSides(transitGatewayId),
                side -> isRetired(side) ? Optional.of("VPC " + side.vpcId() + " is deleted") : unroutable(side),
                this::cidr);
        Map<String, String> before = refused.put(transitGatewayId, Map.copyOf(selection.refused()));
        selection.refused().forEach((attachmentId, reason) -> {
            if (before == null || !reason.equals(before.get(attachmentId))) {
                LOG.warnv("Transit gateway {0} routes nothing to or from attachment {1}: {2}", transitGatewayId,
                        attachmentId, reason);
            }
        });
        List<Attachment> routed = selection.routed();
        Map<String, Cidr4> blocks = selection.blocks();
        if (routed.size() < 2) {
            return new Refused("it has fewer than two attachments to route between", false);
        }
        List<Side> sides = routed.stream().map(Attachment::side).toList();
        Function<Map<Side, String>, Routing> routingOf = addresses -> {
            List<Tunnel> tunnels = routed.stream().map(attachment -> new Tunnel(attachment.attachmentId(),
                    addresses.get(attachment.side()), blocks.get(attachment.attachmentId()),
                    attachment.routeTableId())).toList();
            return new Routing(tunnels, sides, routingTables(tunnels, topology.routes(), topology.propagations()));
        };
        return new Routed(sides,
                addresses -> {
                    Routing configuration = routingOf.apply(addresses);
                    return script(configuration.tunnels(), configuration.tables());
                },
                addresses -> "between " + routed.stream().map(attachment -> attachment.attachmentId() + " ("
                        + attachment.side().vpcId() + ", " + blocks.get(attachment.attachmentId()) + ", router "
                        + addresses.get(attachment.side()) + ")").collect(Collectors.joining(", ")),
                // Only once the script has run: until then the router doesn't route as it says.
                addresses -> routing.put(transitGatewayId, routingOf.apply(addresses)));
    }

    /** The tunnel to a routed attachment: the router's address on its VPC's network, the VPC's block, its table. */
    record Tunnel(String attachmentId, String address, Cidr4 block, String routeTableId) {}

    /**
     * The kernel routing table of the {@code index}th route table, from {@value #FIRST_TABLE}, past the kernel's own
     * tables 253 to 255 (default, main and local), which every packet's lookup reaches.
     */
    static int tableNumber(int index) {
        int number = FIRST_TABLE + index;
        return number < 253 ? number : number + 3;
    }

    /**
     * Whether the router of {@code transitGatewayId} carries a packet from {@code address} in the VPC of {@code side}
     * to {@code otherAddress} in the VPC of {@code other}, and one back, by the one configuration its last update that
     * succeeded ran ({@link Routing#carries}). False while an update changes it, or once it is gone: then the router's
     * address on either VPC's network isn't the one that configuration has there.
     */
    public boolean carriesBothWays(String transitGatewayId, Side side, long address, Side other, long otherAddress) {
        Routing configured = transitGatewayId == null ? null : routing.get(transitGatewayId);
        return configured != null && side != null && other != null
                && configured.addressOn(side).equals(address(transitGatewayId, side.accountId(), side.region(),
                        side.vpcId()))
                && configured.addressOn(other).equals(address(transitGatewayId, other.accountId(), other.region(),
                        other.vpcId()))
                && configured.carries(side, address, other, otherAddress)
                && configured.carries(other, otherAddress, side, address);
    }

    /** What the router was configured with no longer holds once an update begins to change it. */
    @Override
    protected void configuring(String transitGatewayId) {
        routing.remove(transitGatewayId);
    }

    /**
     * The router's configuration, given its {@code tunnels}, one per routed attachment, in order ({@code tgw0},
     * {@code tgw1}, ...): the tunnels; a routing table per route table ({@link #tableNumber}, in the order of their
     * ids), with its routes ({@link #routingTables}); a rule sending what comes out of an associated attachment's
     * tunnel to its table; and a forward policy letting through only tunnel to tunnel traffic from the sending
     * attachment's block. Run again, it sets them up anew.
     */
    static String script(List<Tunnel> tunnels, List<StaticRoute> routes, List<Propagation> propagations) {
        return script(tunnels, routingTables(tunnels, routes, propagations));
    }

    /**
     * The routes of each route table, by its id, in the order of the ids: each destination, and the index among
     * {@code tunnels} of the tunnel it goes into, or null for a blackhole. A propagation sends its attachment's block
     * into that tunnel, and a static route to the same destination replaces it. A static route to an attachment that
     * isn't routed is a blackhole; one whose destination reaches beyond the attachment's VPC block goes into its
     * tunnel for what that block covers, unless a more specific route of the table covering the block takes it, and is
     * a blackhole for the rest.
     */
    static Map<String, Map<String, Integer>> routingTables(List<Tunnel> tunnels, List<StaticRoute> routes,
                                                          List<Propagation> propagations) {
        Map<String, Integer> tunnelOf = new LinkedHashMap<>();
        for (int i = 0; i < tunnels.size(); i++) {
            tunnelOf.put(tunnels.get(i).attachmentId(), i);
        }
        TreeSet<String> routeTableIds = new TreeSet<>();
        tunnels.stream().map(Tunnel::routeTableId).filter(id -> id != null).forEach(routeTableIds::add);
        routes.forEach(route -> routeTableIds.add(route.routeTableId()));
        propagations.forEach(propagation -> routeTableIds.add(propagation.routeTableId()));
        Map<String, Map<String, Integer>> tables = new LinkedHashMap<>();
        for (String routeTableId : routeTableIds) {
            // Propagated first, so a static route to the same destination replaces it.
            Map<String, Integer> via = new LinkedHashMap<>();
            // The static routes wider than their attachment's block: the wide destination, and that tunnel.
            Map<Cidr4, Integer> wide = new LinkedHashMap<>();
            for (Propagation propagation : propagations) {
                Integer tunnel = tunnelOf.get(propagation.attachmentId());
                if (routeTableId.equals(propagation.routeTableId()) && tunnel != null) {
                    via.put(tunnels.get(tunnel).block().toString(), tunnel);
                }
            }
            for (StaticRoute route : routes) {
                Optional<Cidr4> destination = Cidr4.parse(route.destinationCidrBlock());
                if (!routeTableId.equals(route.routeTableId()) || destination.isEmpty()) {
                    continue;
                }
                Integer tunnel = route.attachmentId() == null ? null : tunnelOf.get(route.attachmentId());
                if (tunnel == null || tunnels.get(tunnel).block().contains(destination.get())) {
                    via.put(destination.get().toString(), tunnel);
                    continue;
                }
                // A tunnel reaches its own VPC only: with remote any, a packet for an address outside the VPC's block
                // would leave through the router's own network. So the destination is dropped, and what the block
                // covers goes into the tunnel, below, once the table's other routes are known.
                via.put(destination.get().toString(), null);
                if (destination.get().contains(tunnels.get(tunnel).block())) {
                    wide.put(destination.get(), tunnel);
                }
            }
            for (Map.Entry<Cidr4, Integer> route : wide.entrySet()) {
                Cidr4 block = tunnels.get(route.getValue()).block();
                // Only where the wide route is the table's most specific one covering the block: a route between
                // them, such as a blackhole 10.0.0.0/8 under 0.0.0.0/0, takes the block's addresses on AWS.
                boolean narrower = via.keySet().stream().map(Cidr4::parse).flatMap(Optional::stream)
                        .anyMatch(other -> !other.equals(route.getKey()) && !other.equals(block)
                                && route.getKey().contains(other) && other.contains(block));
                if (!narrower) {
                    via.putIfAbsent(block.toString(), route.getValue());
                }
            }
            tables.put(routeTableId, via);
        }
        return tables;
    }

    /** As above, with each route table's routes worked out ({@link #routingTables}). */
    private static String script(List<Tunnel> tunnels, Map<String, Map<String, Integer>> tables) {
        Map<String, Integer> tableOf = new LinkedHashMap<>();
        for (String routeTableId : tables.keySet()) {
            tableOf.put(routeTableId, tableNumber(tableOf.size()));
        }
        StringBuilder script = new StringBuilder("set -e\n")
                .append("for device in $(ip -o link show type ipip | sed -n 's/^[0-9]*: \\(").append(TUNNEL_PREFIX)
                .append("[0-9]*\\)[@:].*/\\1/p'); do ip link del \"$device\"; done\n")
                .append("ip route flush table all proto ").append(VpcRoutes.ROUTE_PROTOCOL).append(" 2>/dev/null")
                .append(" || true\n")
                .append("while ip rule del pref ").append(RULE_PRIORITY).append(" 2>/dev/null; do :; done\n");
        for (int i = 0; i < tunnels.size(); i++) {
            script.append("ip link add ").append(TUNNEL_PREFIX).append(i).append(" type ipip local ")
                    .append(tunnels.get(i).address()).append("\n")
                    .append("ip link set ").append(TUNNEL_PREFIX).append(i).append(" up\n");
        }
        for (Map.Entry<String, Map<String, Integer>> table : tables.entrySet()) {
            int number = tableOf.get(table.getKey());
            table.getValue().forEach((destination, tunnel) -> script.append("ip route replace ")
                    .append(tunnel == null ? "blackhole " + destination : destination + " " + device(tunnels, tunnel))
                    .append(" table ").append(number).append(" proto ").append(VpcRoutes.ROUTE_PROTOCOL)
                    .append("\n"));
        }
        for (int i = 0; i < tunnels.size(); i++) {
            Integer table = tunnels.get(i).routeTableId() == null ? null : tableOf.get(tunnels.get(i).routeTableId());
            if (table != null) {
                script.append("ip rule add iif ").append(TUNNEL_PREFIX).append(i).append(" lookup ").append(table)
                        .append(" pref ").append(RULE_PRIORITY).append("\n");
            }
        }
        script.append("nft -f - <<'EOF'\n")
                .append("table inet floci_tgw\n")
                .append("delete table inet floci_tgw\n")
                .append("table inet floci_tgw {\n")
                .append("  chain forward {\n")
                .append("    type filter hook forward priority 0; policy drop;\n");
        for (int i = 0; i < tunnels.size(); i++) {
            script.append("    iifname \"").append(TUNNEL_PREFIX).append(i).append("\" oifname \"")
                    .append(TUNNEL_PREFIX).append("*\" ip saddr ").append(tunnels.get(i).block()).append(" accept\n");
        }
        return script.append("  }\n")
                .append("}\n")
                .append("EOF\n")
                .toString();
    }

    /** The route through tunnel {@code index}: its device, from the router's address on that VPC's network. */
    private static String device(List<Tunnel> tunnels, int index) {
        return "dev " + TUNNEL_PREFIX + index + " src " + tunnels.get(index).address();
    }
}
