package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.HostConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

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
 * <p>Every VPC is a network of one Docker daemon, so connections across accounts and Regions work alike. A router is
 * named after its connection and labelled with this deployment's owner, so a restarted Floci adopts the routers of the
 * connections still active, at the same addresses, and removes the others.
 */
@ApplicationScoped
public class VpcPeeringRouters {

    private static final Logger LOG = Logger.getLogger(VpcPeeringRouters.class);

    static final String COMPONENT = "vpc-peering-router";
    static final String CONNECTION_LABEL = "io.floci.ec2.vpc-peering-connection";
    private static final int TIMEOUT_SECONDS = 30;
    /** The routing table the router's tunnels look up, and only they. */
    static final int TABLE = 100;

    /** One VPC of a peering connection. */
    public record Side(String accountId, String region, String vpcId) {}

    /** A router's container and its address on each side's VPC network. */
    record Router(String containerId, Side requester, String requesterAddress, Side accepter,
                  String accepterAddress) {

        Optional<String> addressOn(String accountId, String region, String vpcId) {
            for (Side side : List.of(requester, accepter)) {
                if (side.vpcId().equals(vpcId) && side.region().equals(region)
                        && (accountId == null || accountId.equals(side.accountId()))) {
                    return Optional.of(side == requester ? requesterAddress : accepterAddress);
                }
            }
            return Optional.empty();
        }
    }

    /** An address a router holds on a VPC's network. */
    private record Held(Side side, String address) {}

    private final EmulatorConfig config;
    private final DockerClient dockerClient;
    private final SecurityGroupFirewallManager firewall;
    private final VpcNetworkManager networks;
    private final Map<String, Router> routers = new ConcurrentHashMap<>();
    /** The VPCs of each connection a router is being set up for or serves, until it is removed. */
    private final Map<String, List<Side>> sides = new ConcurrentHashMap<>();
    /**
     * VPCs deleted since Floci started (or was reset), which no router joins again: a set-up that read its connection
     * before the delete may still be on its way. Each must be recorded, peered or not, for that check to hold.
     */
    private final Set<Side> retired = ConcurrentHashMap.newKeySet();
    /** The set-ups running, with their VPCs: a reset forgets sides, but a retire must still wait for these. */
    private final Map<String, List<Side>> inFlight = new ConcurrentHashMap<>();
    /** Held by a reset, and by a set-up checking that none came since it began, then recording its router. */
    private final Object resetLock = new Object();
    /** Counts the resets: a set-up begun before one records no router after it. */
    private final AtomicLong generation = new AtomicLong();
    /**
     * The addresses each connection's router holds on its VPCs' networks, which no instance is given, until it is
     * removed.
     */
    private final Map<String, Set<Held>> held = new ConcurrentHashMap<>();
    /** Routers {@link #restoring} recorded as a previous run left them, until their {@link #ensure} configures them. */
    private final Set<String> adopted = ConcurrentHashMap.newKeySet();
    /**
     * One change per connection at a time, and only per connection: a set-up can take minutes (the image build), which
     * another connection's DeleteVpc mustn't wait on. Kept once made, one per connection accepted: a lock dropped
     * while a change waits on it would let the next change take a new one and run alongside.
     */
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    @Inject
    public VpcPeeringRouters(EmulatorConfig config, DockerClient dockerClient, SecurityGroupFirewallManager firewall,
                             VpcNetworkManager networks) {
        this.config = config;
        this.dockerClient = dockerClient;
        this.firewall = firewall;
        this.networks = networks;
    }

    /** Whether connections get routers: VPCs have Docker networks, and VPC routes are programmed. */
    public boolean enabled() {
        return networks.enabled() && config.services().ec2().vpcRouteProgramming();
    }

    /**
     * The address of the router of {@code vpcPeeringConnectionId} on the network of the VPC {@code vpcId} of
     * {@code accountId} (any account's, when null) in {@code region}; empty when the connection has none, or the VPC
     * isn't one of its sides.
     */
    public Optional<String> address(String vpcPeeringConnectionId, String accountId, String region, String vpcId) {
        if (vpcPeeringConnectionId == null || region == null || vpcId == null) {
            return Optional.empty();
        }
        Router router = routers.get(vpcPeeringConnectionId);
        return router == null ? Optional.empty() : router.addressOn(accountId, region, vpcId);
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
        synchronized (lock(vpcPeeringConnectionId)) {
            if (!enabled()) {
                if (networks.enabled()) {
                    removeRouter(vpcPeeringConnectionId);
                }
                return false;
            }
            long startedIn = generation.get();
            // Registered before the retired check, so a retire either is seen here or finds this set-up and waits.
            sides.put(vpcPeeringConnectionId, List.of(requester, accepter));
            inFlight.put(vpcPeeringConnectionId, List.of(requester, accepter));
            try {
                if (generation.get() != startedIn) {
                    return false;
                }
                Optional<String> refusal = retired.contains(requester) || retired.contains(accepter)
                        ? Optional.of("one of its VPCs is deleted") : refusal(requester, accepter);
                if (refusal.isPresent()) {
                    LOG.warnv("VPC peering connection {0} routes no traffic: {1}", vpcPeeringConnectionId,
                            refusal.get());
                    removeRouter(vpcPeeringConnectionId);
                    return false;
                }
                Cidr4 requesterCidr = cidr(requester);
                Cidr4 accepterCidr = cidr(accepter);
                String containerId = runningRouter(vpcPeeringConnectionId).orElse(null);
                if (containerId == null) {
                    // A router gone since holds its addresses no more.
                    releaseAddresses(vpcPeeringConnectionId);
                    containerId = startRouter(vpcPeeringConnectionId, requester, accepter);
                }
                String requesterAddress = join(vpcPeeringConnectionId, requester, containerId);
                String accepterAddress = join(vpcPeeringConnectionId, accepter, containerId);
                ContainerExec.Result result = ContainerExec.run(dockerClient, containerId,
                        new String[]{"sh", "-c", script(requesterAddress, requesterCidr, accepterAddress, accepterCidr)},
                        TIMEOUT_SECONDS);
                if (result.timedOut() || result.exitCode() != 0) {
                    throw new IllegalStateException("its configuration failed: "
                            + (result.timedOut() ? "timed out" : result.summary()));
                }
                Router router = new Router(containerId, requester, requesterAddress, accepter, accepterAddress);
                synchronized (resetLock) {
                    if (generation.get() != startedIn) {
                        // Floci's state was reset meanwhile: the connection is gone, and so goes its router.
                        removeContainer(containerId);
                        releaseAddresses(vpcPeeringConnectionId);
                        return false;
                    }
                    Router previous = routers.put(vpcPeeringConnectionId, router);
                    if (adopted.remove(vpcPeeringConnectionId) || !router.equals(previous)) {
                        LOG.infov("VPC peering connection {0} routes between {1} ({2}, router {3}) and {4} ({5}, "
                                        + "router {6})", vpcPeeringConnectionId, requester.vpcId(), requesterCidr,
                                requesterAddress, accepter.vpcId(), accepterCidr, accepterAddress);
                    }
                    return true;
                }
            } catch (RuntimeException e) {
                if (generation.get() == startedIn) {
                    LOG.warnv("VPC peering connection {0} routes no traffic: its router could not be set up: {1}",
                            vpcPeeringConnectionId, e.getMessage());
                }
                removeRouter(vpcPeeringConnectionId);
                return false;
            } finally {
                inFlight.remove(vpcPeeringConnectionId);
                if (generation.get() != startedIn) {
                    sides.remove(vpcPeeringConnectionId);
                }
            }
        }
    }

    /** Removes the router of {@code vpcPeeringConnectionId}, if it has one: its routes then go nowhere. */
    public void remove(String vpcPeeringConnectionId) {
        synchronized (lock(vpcPeeringConnectionId)) {
            removeRouter(vpcPeeringConnectionId);
        }
    }

    /**
     * Retires the deleted VPC {@code side}: removes every router joined to its network, or being set up to join it,
     * after waiting for that set-up, and keeps any later {@link #ensure} from joining it. The connection may be
     * deleted already, and Docker won't remove a network a router holds an endpoint on.
     *
     * @return the connections whose routers were removed
     */
    public List<String> retire(Side side) {
        retired.add(side);
        Set<String> found = new HashSet<>();
        for (Map<String, List<Side>> connections : List.of(inFlight, sides)) {
            connections.forEach((id, joined) -> {
                if (joined.contains(side)) {
                    found.add(id);
                }
            });
        }
        List<String> removed = List.copyOf(found);
        removed.forEach(this::remove);
        return removed;
    }

    /**
     * Forgets every router and connection at once, as Floci's state is reset, so nothing left of them is routed through
     * or waited on; {@link #retainOnly} with none active then removes their containers.
     */
    public void reset() {
        synchronized (resetLock) {
            generation.incrementAndGet();
            routers.clear();
            sides.clear();
            adopted.clear();
            retired.clear();
        }
    }

    /**
     * Removes the routers of this deployment whose connection isn't among {@code active}: one a previous run of Floci
     * left for a connection since deleted, or every one, as Floci's state is reset. Not to run alongside
     * {@link #ensure}, which could set one up meanwhile: Floci runs it at startup, before any, and on the thread they
     * run on.
     */
    public void retainOnly(Collection<String> active) {
        // The routers set up before this runs: Floci runs it before any set-up, or after those queued, on their thread.
        Set<String> dropped = new HashSet<>(sides.keySet());
        dropped.addAll(routers.keySet());
        dropped.addAll(held.keySet());
        dropped.removeAll(active);
        dropped.forEach(this::remove);
        if (!networks.enabled()) {
            return;
        }
        try {
            List<Container> listed = dockerClient.listContainersCmd().withShowAll(true)
                    .withLabelFilter(Map.of(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT,
                            ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                    .exec();
            for (Container container : listed) {
                String connection = container.getLabels() == null ? null : container.getLabels().get(CONNECTION_LABEL);
                if (connection == null || !active.contains(connection)) {
                    removeContainer(container.getId());
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not list the VPC peering routers a previous run left: {0}", e.getMessage());
        }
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

    /** Why the connection between {@code requester} and {@code accepter} can't route, if it can't. */
    private Optional<String> refusal(Side requester, Side accepter) {
        for (Side side : List.of(requester, accepter)) {
            if (networks.effectiveVpcCidr(side.accountId(), side.region(), side.vpcId()).isEmpty()) {
                return Optional.of("VPC " + side.vpcId() + " in " + side.region() + " has no Docker network");
            }
            if (networks.isSubstituted(side.accountId(), side.region(), side.vpcId())) {
                return Optional.of("VPC " + side.vpcId() + " in " + side.region()
                        + " has a Docker network with another CIDR block than it declares");
            }
        }
        if (cidr(requester).overlaps(cidr(accepter))) {
            return Optional.of("the CIDR blocks of " + requester.vpcId() + " and " + accepter.vpcId() + " overlap");
        }
        return Optional.empty();
    }

    private Cidr4 cidr(Side side) {
        return networks.effectiveVpcCidr(side.accountId(), side.region(), side.vpcId())
                .flatMap(Cidr4::parse).orElseThrow();
    }

    /** Joins the router to {@code side}'s network, holding its address there: no instance of the VPC is given it. */
    private String join(String vpcPeeringConnectionId, Side side, String containerId) {
        String address = networks.attachContainerHoldingAddress(side.accountId(), side.region(), side.vpcId(),
                containerId).orElseThrow(() -> new IllegalStateException("it could not join the network of "
                + side.vpcId() + " in " + side.region()));
        held.computeIfAbsent(vpcPeeringConnectionId, id -> ConcurrentHashMap.newKeySet()).add(new Held(side, address));
        return address;
    }

    /** Holds the address an adopted router has on {@code side}'s network, as {@link #join} does. */
    private void hold(String vpcPeeringConnectionId, Side side, String address) {
        if (networks.holdAddress(side.accountId(), side.region(), side.vpcId(), address)) {
            held.computeIfAbsent(vpcPeeringConnectionId, id -> ConcurrentHashMap.newKeySet())
                    .add(new Held(side, address));
        }
    }

    private void releaseAddresses(String vpcPeeringConnectionId) {
        Set<Held> addresses = held.remove(vpcPeeringConnectionId);
        if (addresses != null) {
            addresses.forEach(address -> networks.releaseAddress(address.side().accountId(), address.side().region(),
                    address.side().vpcId(), address.address()));
        }
    }

    private String addressOn(InspectContainerResponse inspect, Side side) {
        String network = networks.networkNameFor(side.accountId(), side.region(), side.vpcId()).orElseThrow();
        ContainerNetwork attached = inspect.getNetworkSettings() == null
                || inspect.getNetworkSettings().getNetworks() == null
                ? null : inspect.getNetworkSettings().getNetworks().get(network);
        if (attached == null || attached.getIpAddress() == null || attached.getIpAddress().isBlank()) {
            throw new IllegalStateException("it has no address on " + network);
        }
        return attached.getIpAddress();
    }

    /**
     * Records the router a previous run of Floci left for the active connection {@code vpcPeeringConnectionId}
     * between {@code requester} and {@code accepter}, before its {@link #ensure} configures it again: its addresses,
     * read from Docker without changing anything, so routes go through it at once, and its VPCs, so {@link #retire}
     * finds it.
     */
    public void restoring(String vpcPeeringConnectionId, Side requester, Side accepter) {
        synchronized (lock(vpcPeeringConnectionId)) {
            sides.putIfAbsent(vpcPeeringConnectionId, List.of(requester, accepter));
            try {
                if (refusal(requester, accepter).isPresent()) {
                    return;
                }
                InspectContainerResponse inspect = dockerClient.inspectContainerCmd(
                        containerName(vpcPeeringConnectionId)).exec();
                if (inspect.getState() != null && Boolean.TRUE.equals(inspect.getState().getRunning())
                        && ours(inspect, vpcPeeringConnectionId)) {
                    Router router = new Router(inspect.getId(), requester, addressOn(inspect, requester), accepter,
                            addressOn(inspect, accepter));
                    hold(vpcPeeringConnectionId, requester, router.requesterAddress());
                    hold(vpcPeeringConnectionId, accepter, router.accepterAddress());
                    routers.putIfAbsent(vpcPeeringConnectionId, router);
                    adopted.add(vpcPeeringConnectionId);
                }
            } catch (RuntimeException e) {
                // None to adopt as it is: ensure starts one.
                LOG.debugv("No router of VPC peering connection {0} to adopt as it is: {1}", vpcPeeringConnectionId,
                        e.getMessage());
            }
        }
    }

    /** Whether {@code inspect} is this deployment's router of {@code vpcPeeringConnectionId}, by its labels. */
    private boolean ours(InspectContainerResponse inspect, String vpcPeeringConnectionId) {
        Map<String, String> labels = inspect.getConfig() == null ? null : inspect.getConfig().getLabels();
        return labels != null && COMPONENT.equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))
                && vpcPeeringConnectionId.equals(labels.get(CONNECTION_LABEL))
                && ContainerStorageHelper.ownerIdentity(config).equals(labels.get(ContainerStorageHelper.OWNER_LABEL));
    }

    /** The router a previous ensure or run of Floci started for the connection, if it is still running. */
    private Optional<String> runningRouter(String vpcPeeringConnectionId) {
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerName(vpcPeeringConnectionId))
                    .exec();
            if (!ours(inspect, vpcPeeringConnectionId)) {
                throw new IllegalStateException("a container that isn't its router is named "
                        + containerName(vpcPeeringConnectionId) + "; remove that container and restart Floci for the "
                        + "connection to route");
            }
            if (inspect.getState() != null && Boolean.TRUE.equals(inspect.getState().getRunning())) {
                return Optional.of(inspect.getId());
            }
            removeContainer(inspect.getId());
        } catch (NotFoundException expected) {
            // No router yet, or a previous one removed: ensure starts one.
        }
        return Optional.empty();
    }

    private String startRouter(String vpcPeeringConnectionId, Side requester, Side accepter) {
        String image = firewall.networkHelperImage();
        Map<String, String> labels = new HashMap<>(ContainerStorageHelper.defaultLabels(config));
        labels.put(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        labels.put(ContainerStorageHelper.SERVICE_LABEL, "ec2");
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT);
        labels.put(CONNECTION_LABEL, vpcPeeringConnectionId);
        labels.put(ContainerStorageHelper.RESOURCE_ID_LABEL, vpcPeeringConnectionId);
        HostConfig hostConfig = HostConfig.newHostConfig()
                .withCapAdd(Capability.NET_ADMIN)
                // A decapsulated packet's source is checked against the tunnel it came out of by the table only
                // the tunnels look up, which reverse path filtering doesn't read.
                .withSysctls(Map.of("net.ipv4.ip_forward", "1",
                        "net.ipv4.conf.all.rp_filter", "0",
                        "net.ipv4.conf.default.rp_filter", "0"));
        String containerId = dockerClient.createContainerCmd(image)
                .withName(containerName(vpcPeeringConnectionId))
                .withHostConfig(hostConfig)
                .withLabels(labels)
                // Forwarding is on from the start, so nothing is forwarded until the script's policy replaces this one.
                .withCmd("sh", "-c", "nft 'add table inet floci_pcx; add chain inet floci_pcx forward"
                        + " { type filter hook forward priority 0; policy drop; }' && exec sleep 2147483647")
                .exec().getId();
        dockerClient.startContainerCmd(containerId).exec();
        LOG.infov("Started the router of VPC peering connection {0} between {1} and {2}: {3}",
                vpcPeeringConnectionId, requester.vpcId(), accepter.vpcId(), containerId);
        return containerId;
    }

    private void removeRouter(String vpcPeeringConnectionId) {
        sides.remove(vpcPeeringConnectionId);
        adopted.remove(vpcPeeringConnectionId);
        Router router = routers.remove(vpcPeeringConnectionId);
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerName(vpcPeeringConnectionId))
                    .exec();
            if (ours(inspect, vpcPeeringConnectionId)) {
                removeContainer(inspect.getId());
            } else if (router != null && !router.containerId().equals(inspect.getId())) {
                removeContainer(router.containerId());
            }
        } catch (NotFoundException e) {
            if (router != null) {
                removeContainer(router.containerId());
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not look up the router of VPC peering connection {0}: {1}", vpcPeeringConnectionId,
                    e.getMessage());
            if (router != null) {
                removeContainer(router.containerId());
            }
        }
        releaseAddresses(vpcPeeringConnectionId);
    }

    private void removeContainer(String containerId) {
        try {
            dockerClient.removeContainerCmd(containerId).withForce(true).exec();
            LOG.infov("Removed VPC peering router {0}", containerId);
        } catch (NotFoundException expected) {
            // Removed already, by Docker or an earlier removal: nothing is left to remove.
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove VPC peering router {0}: {1}", containerId, e.getMessage());
        }
    }

    String containerName(String vpcPeeringConnectionId) {
        return ContainerStorageHelper.dockerName(config, "vpc-router-" + config.port() + "-"
                + Objects.requireNonNull(vpcPeeringConnectionId));
    }

    private Object lock(String vpcPeeringConnectionId) {
        return locks.computeIfAbsent(vpcPeeringConnectionId, id -> new Object());
    }
}
