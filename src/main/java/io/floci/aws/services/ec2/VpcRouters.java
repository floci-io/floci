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
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Routers between VPCs: containers of the network helper image, each joined to the Docker networks of the VPCs it
 * routes between and holding its address on each, through which the routes to its resource (a VPC peering connection,
 * a transit gateway) go. What they share: starting, adopting and removing the containers, joining and leaving the
 * VPCs' networks, one change per resource at a time, retiring a deleted VPC, and forgetting every router on a reset.
 * What a router routes, and between which of the VPCs, is its subclass's {@link Plan}.
 *
 * <p>A router is named after its resource and labelled with this deployment's owner, so a restarted Floci adopts the
 * routers of the resources still routing, at the same addresses, and removes the others.
 */
public abstract class VpcRouters {

    private static final Logger LOG = Logger.getLogger(VpcRouters.class);

    private static final int TIMEOUT_SECONDS = 30;

    /** One VPC a router joins. */
    public record Side(String accountId, String region, String vpcId) {}

    /** A router's container and its address on each VPC's network. */
    record Router(String containerId, Map<Side, String> addresses) {

        Optional<String> addressOn(String accountId, String region, String vpcId) {
            for (Map.Entry<Side, String> side : addresses.entrySet()) {
                if (side.getKey().vpcId().equals(vpcId) && side.getKey().region().equals(region)
                        && (accountId == null || accountId.equals(side.getKey().accountId()))) {
                    return Optional.of(side.getValue());
                }
            }
            return Optional.empty();
        }
    }

    /** What a router of a resource does, given the VPCs it was asked to join: route, or not at all. */
    sealed interface Plan permits Refused, Routed {}

    /** The resource routes nothing, for {@code reason}; logged as a warning when {@code warn}. */
    record Refused(String reason, boolean warn) implements Plan {}

    /**
     * The router joins {@code sides}; {@code script} configures it, given its address on each, {@code routes}
     * describes what it routes, for the log, and {@code configured} is told those addresses once the script has run
     * and the router is recorded. {@code joined} is given the router's container once it is on the sides' networks,
     * before the script is worked out: to join any other network the script needs.
     */
    record Routed(List<Side> sides, Function<Map<Side, String>, String> script,
                  Function<Map<Side, String>, String> routes, Consumer<Map<Side, String>> configured,
                  Consumer<String> joined)
            implements Plan {

        /** As above, joining nothing else. */
        Routed(List<Side> sides, Function<Map<Side, String>, String> script,
               Function<Map<Side, String>, String> routes, Consumer<Map<Side, String>> configured) {
            this(sides, script, routes, configured, containerId -> { });
        }

        /** As above, with nothing told once it is configured. */
        Routed(List<Side> sides, Function<Map<Side, String>, String> script,
               Function<Map<Side, String>, String> routes) {
            this(sides, script, routes, addresses -> { });
        }
    }

    /** An address a router holds on a VPC's network. */
    private record Held(Side side, String address) {}

    protected final EmulatorConfig config;
    protected final DockerClient dockerClient;
    private final SecurityGroupFirewallManager firewall;
    protected final VpcNetworkManager networks;
    /** The {@link ContainerStorageHelper#COMPONENT_LABEL} of these routers. */
    private final String component;
    /** The label naming a router's resource. */
    private final String resourceLabel;
    /** The resource, in log messages: "VPC peering connection", "transit gateway". */
    private final String noun;
    /** The nftables table whose forward chain drops everything until a router's configuration replaces it. */
    private final String forwardTable;
    private final Map<String, Router> routers = new ConcurrentHashMap<>();
    /** The VPCs of each resource a router is being set up for or serves, until it is removed. */
    private final Map<String, List<Side>> sides = new ConcurrentHashMap<>();
    /**
     * VPCs deleted since Floci started (or was reset), which no router joins again: a set-up that read its resource
     * before the delete may still be on its way. Each must be recorded, routed or not, for that check to hold.
     */
    private final Set<Side> retired = ConcurrentHashMap.newKeySet();
    /** The set-ups running, with their VPCs: a reset forgets sides, but a retire must still wait for these. */
    private final Map<String, List<Side>> inFlight = new ConcurrentHashMap<>();
    /** Held by a reset, and by a set-up checking that none came since it began, then recording its router. */
    private final Object resetLock = new Object();
    /** Counts the resets: a set-up begun before one records no router after it. */
    private final AtomicLong generation = new AtomicLong();
    /**
     * The addresses each resource's router holds on its VPCs' networks, which no instance is given, until it is
     * removed or leaves that network.
     */
    private final Map<String, Set<Held>> held = new ConcurrentHashMap<>();
    /**
     * Routers {@link #restoreRouter} recorded as a previous run left them, until their {@link #ensureRouter} configures
     * them.
     */
    private final Set<String> adopted = ConcurrentHashMap.newKeySet();
    /**
     * One change per resource at a time, and only per resource: a set-up can take minutes (the image build), which
     * another resource's DeleteVpc mustn't wait on. Kept once made, one per resource: a lock dropped while a change
     * waits on it would let the next change take a new one and run alongside.
     */
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    /** Per resource, the VPCs its router routed last; see {@link #routedSides}. */
    private final Map<String, Set<Side>> lastRouted = new ConcurrentHashMap<>();
    /** The resources whose router a previous run left could not leave a network: their next set-up replaces it. */
    private final Set<String> replace = ConcurrentHashMap.newKeySet();

    /** For the client proxy CDI makes of an application-scoped subclass, which delegates every call to the bean. */
    protected VpcRouters() {
        this(null, null, null, null, null, null, null, null);
    }

    protected VpcRouters(EmulatorConfig config, DockerClient dockerClient, SecurityGroupFirewallManager firewall,
                         VpcNetworkManager networks, String component, String resourceLabel, String noun,
                         String forwardTable) {
        this.config = config;
        this.dockerClient = dockerClient;
        this.firewall = firewall;
        this.networks = networks;
        this.component = component;
        this.resourceLabel = resourceLabel;
        this.noun = noun;
        this.forwardTable = forwardTable;
    }

    /** Whether resources get routers: VPCs have Docker networks, and VPC routes are programmed. */
    public boolean enabled() {
        return networks.enabled() && config.services().ec2().vpcRouteProgramming();
    }

    /**
     * The address of the router of {@code resourceId} on the network of the VPC {@code vpcId} of {@code accountId}
     * (any account's, when null) in {@code region}; empty when the resource has none, or the router doesn't join that
     * VPC.
     */
    public Optional<String> address(String resourceId, String accountId, String region, String vpcId) {
        if (resourceId == null || region == null || vpcId == null) {
            return Optional.empty();
        }
        Router router = routers.get(resourceId);
        return router == null ? Optional.empty() : router.addressOn(accountId, region, vpcId);
    }

    /**
     * Brings up the router of {@code resourceId} for {@code requested}, the VPCs it is asked to join, as
     * {@code planner} plans it, or adopts the one a previous run of Floci left, joined again to the networks and
     * configured again; a router that joined a VPC no longer among the plan's leaves its network. A refused plan, or a
     * VPC deleted since, removes the router, and is logged.
     *
     * @return whether the resource has a router now
     */
    protected boolean ensureRouter(String resourceId, List<Side> requested, Function<List<Side>, Plan> planner) {
        synchronized (lock(resourceId)) {
            if (!enabled()) {
                if (networks.enabled()) {
                    removeRouter(resourceId);
                }
                return false;
            }
            long startedIn = generation.get();
            // Registered before the retired check, so a retire either is seen here or finds this set-up and waits.
            sides.put(resourceId, List.copyOf(requested));
            inFlight.put(resourceId, List.copyOf(requested));
            try {
                if (generation.get() != startedIn) {
                    return false;
                }
                Plan plan = planner.apply(requested);
                if (plan instanceof Refused refused) {
                    if (refused.warn()) {
                        LOG.warnv("{0} {1} routes no traffic: {2}", capitalized(), resourceId, refused.reason());
                    } else {
                        LOG.debugv("{0} {1} routes no traffic: {2}", capitalized(), resourceId, refused.reason());
                    }
                    removeRouter(resourceId);
                    return false;
                }
                Routed routed = (Routed) plan;
                // What it was configured with no longer holds from here: its networks and its script change.
                configuring(resourceId);
                String containerId = runningRouter(resourceId).orElse(null);
                if (containerId != null && (replace.remove(resourceId)
                        || !leave(resourceId, containerId, routed.sides()))) {
                    // It may still be on a network it was to leave, which Docker won't remove while it is: a new
                    // router takes its place, as removing the container takes it off every network.
                    LOG.infov("Replacing the router of {0} {1}, which could not leave a VPC network it no longer "
                            + "routes", noun, resourceId);
                    if (!removeContainer(containerId)) {
                        // Still there, perhaps on that network: a later update replaces it, its addresses held
                        // till then, rather than one being started beside it.
                        replace.add(resourceId);
                        throw new IllegalStateException("its router " + containerId + " could not be removed");
                    }
                    containerId = null;
                }
                if (containerId == null) {
                    // A router gone since holds its addresses no more.
                    releaseAddresses(resourceId);
                    containerId = startRouter(resourceId, routed.sides());
                }
                Map<Side, String> addresses = new LinkedHashMap<>();
                for (Side side : routed.sides()) {
                    addresses.put(side, join(resourceId, side, containerId));
                }
                routed.joined().accept(containerId);
                String script = routed.script().apply(addresses);
                if (!fitsInAnArgument(script)) {
                    // Past what Linux takes in one argument: a gateway with many routes. Run from a file instead.
                    RetryingTarCopier.copyBytes(dockerClient, containerId, "/tmp", SCRIPT_FILE,
                            script.getBytes(StandardCharsets.UTF_8), 0600);
                }
                ContainerExec.Result result = ContainerExec.run(dockerClient, containerId, command(script),
                        TIMEOUT_SECONDS);
                if (result.timedOut() || result.exitCode() != 0) {
                    throw new IllegalStateException("its configuration failed: "
                            + (result.timedOut() ? "timed out" : result.summary()));
                }
                Router router = new Router(containerId, addresses);
                synchronized (resetLock) {
                    if (generation.get() != startedIn) {
                        // Floci's state was reset meanwhile: the resource is gone, and so goes its router.
                        removeContainer(containerId);
                        releaseAddresses(resourceId);
                        return false;
                    }
                    Router previous = routers.put(resourceId, router);
                    lastRouted.put(resourceId, Set.copyOf(addresses.keySet()));
                    routed.configured().accept(addresses);
                    if (adopted.remove(resourceId) || !router.equals(previous)) {
                        LOG.infov("{0} {1} routes {2}", capitalized(), resourceId, routed.routes().apply(addresses));
                    }
                    return true;
                }
            } catch (RuntimeException e) {
                if (generation.get() == startedIn) {
                    LOG.warnv("{0} {1} routes no traffic: its router could not be set up: {2}", capitalized(),
                            resourceId, e.getMessage());
                }
                removeRouter(resourceId);
                return false;
            } finally {
                inFlight.remove(resourceId);
                if (generation.get() != startedIn) {
                    sides.remove(resourceId);
                }
            }
        }
    }

    /**
     * Called as an update of the router of {@code resourceId} begins to change it, before it leaves or joins a
     * network or its script runs: what a subclass recorded of its last configuration no longer holds. Nothing here.
     */
    protected void configuring(String resourceId) {
    }

    /** The file a configuration too long for one argument is run from, in {@code /tmp}. */
    static final String SCRIPT_FILE = "floci-router.sh";
    /** Well within Linux's limit on one argument of an exec, 128 KiB. */
    static final int MAX_SCRIPT_ARGUMENT_BYTES = 64 * 1024;

    static boolean fitsInAnArgument(String script) {
        return script.getBytes(StandardCharsets.UTF_8).length <= MAX_SCRIPT_ARGUMENT_BYTES;
    }

    /** The command that runs {@code script}: inline, or from {@value #SCRIPT_FILE} when it doesn't fit. */
    static String[] command(String script) {
        return fitsInAnArgument(script) ? new String[]{"sh", "-c", script} : new String[]{"sh", "/tmp/" + SCRIPT_FILE};
    }

    /** Removes the router of {@code resourceId}, if it has one: its routes then go nowhere. */
    public void remove(String resourceId) {
        synchronized (lock(resourceId)) {
            removeRouter(resourceId);
            lastRouted.remove(resourceId);
        }
    }

    /**
     * Retires the deleted VPC {@code side}: removes every router joined to its network, or being set up to join it,
     * after waiting for that set-up, and keeps any later {@link #ensureRouter} from joining it. The resource may be
     * deleted already, and Docker won't remove a network a router holds an endpoint on.
     *
     * What each router routed is kept, less {@code side}, so the update that follows the deletion keeps the
     * attachments routed already: only {@link #remove} and {@link #reset} forget it.
     *
     * @return the resources whose routers were removed
     */
    public List<String> retire(Side side) {
        retired.add(side);
        Set<String> found = new HashSet<>();
        for (Map<String, List<Side>> resources : List.of(inFlight, sides)) {
            resources.forEach((id, joined) -> {
                if (joined.contains(side)) {
                    found.add(id);
                }
            });
        }
        List<String> removed = List.copyOf(found);
        // Only the routers that routed the VPC: another's lock may be held through a whole set-up.
        Set<String> remembered = new HashSet<>(removed);
        lastRouted.forEach((id, routed) -> {
            if (routed.contains(side)) {
                remembered.add(id);
            }
        });
        for (String id : remembered) {
            // Under the resource's lock, after any set-up holding it: one that finished meanwhile would put the
            // deleted VPC back among what it routed.
            synchronized (lock(id)) {
                if (removed.contains(id)) {
                    // Not remove(): what the router routed is kept, and so is what a subclass keeps of its last
                    // plan, for the update that follows the deletion.
                    removeRouter(id);
                }
                lastRouted.computeIfPresent(id, (key, routed) -> routed.contains(side) ? routed.stream()
                        .filter(other -> !other.equals(side)).collect(Collectors.toUnmodifiableSet()) : routed);
            }
        }
        return removed;
    }

    /**
     * The VPCs the router of {@code resourceId} routes now, or routed last: since its last set-up, even one refused or
     * failed since, or, after a restart, those whose networks the router a previous run left is on. None when it never
     * had one, or was removed.
     */
    protected Set<Side> routedSides(String resourceId) {
        Router router = routers.get(resourceId);
        return router != null ? Set.copyOf(router.addresses().keySet()) : lastRouted.getOrDefault(resourceId, Set.of());
    }

    /** Whether {@code side} is a VPC deleted since Floci started or was reset, which no router joins. */
    protected boolean isRetired(Side side) {
        return retired.contains(side);
    }

    /**
     * Forgets every router and resource at once, as Floci's state is reset, so nothing left of them is routed through
     * or waited on; {@link #retainOnly} with none routing then removes their containers.
     */
    public void reset() {
        synchronized (resetLock) {
            generation.incrementAndGet();
            routers.clear();
            lastRouted.clear();
            replace.clear();
            sides.clear();
            adopted.clear();
            retired.clear();
        }
    }

    /**
     * Removes the routers of this deployment whose resource isn't among {@code active}: one a previous run of Floci
     * left for a resource since deleted, or every one, as Floci's state is reset. Not to run alongside
     * {@link #ensureRouter}, which could set one up meanwhile: Floci runs it at startup, before any, and on the thread
     * they run on.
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
                    .withLabelFilter(Map.of(ContainerStorageHelper.COMPONENT_LABEL, component,
                            ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                    .exec();
            for (Container container : listed) {
                String resource = container.getLabels() == null ? null : container.getLabels().get(resourceLabel);
                if (resource == null || !active.contains(resource)) {
                    removeContainer(container.getId());
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not list the {0} routers a previous run left: {1}", noun, e.getMessage());
        }
    }

    /**
     * Records the router a previous run of Floci left for {@code resourceId}, which still routes between
     * {@code requested} as {@code planner} plans it, before its {@link #ensureRouter} configures it again: its
     * addresses, read from Docker without changing anything, so routes go through it at once, and its VPCs, so
     * {@link #retire} finds it.
     */
    protected void restoreRouter(String resourceId, List<Side> requested, Function<List<Side>, Plan> planner) {
        synchronized (lock(resourceId)) {
            // Registered before the generation is read, so a reset in between clears it.
            sides.putIfAbsent(resourceId, List.copyOf(requested));
            long startedIn = generation.get();
            try {
                InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerName(resourceId)).exec();
                if (inspect.getState() == null || !Boolean.TRUE.equals(inspect.getState().getRunning())
                        || !ours(inspect, resourceId)) {
                    return;
                }
                // The VPCs it routed, by the networks it is on, so the plan keeps them as it would a live router's.
                Map<String, ContainerNetwork> joined = inspect.getNetworkSettings() == null
                        || inspect.getNetworkSettings().getNetworks() == null
                        ? Map.of() : inspect.getNetworkSettings().getNetworks();
                Set<Side> routedThen = requested.stream()
                        .filter(side -> networks.networkNameFor(side.accountId(), side.region(), side.vpcId())
                                .map(joined::containsKey).orElse(false))
                        .collect(Collectors.toUnmodifiableSet());
                synchronized (resetLock) {
                    if (generation.get() != startedIn) {
                        // Floci's state was reset meanwhile: nothing of the resource is left to restore.
                        sides.remove(resourceId);
                        return;
                    }
                    lastRouted.put(resourceId, routedThen);
                }
                if (!(planner.apply(requested) instanceof Routed routed)) {
                    return;
                }
                // Before reading its addresses, which fails when it isn't on a network it is to route now: ensure
                // then joins it there, but knows nothing of the networks it is to leave.
                if (!leaveOthers(inspect, routed.sides())) {
                    // Not adopted: ensure replaces it, as it may still be on a network it was to leave.
                    replace.add(resourceId);
                    return;
                }
                Map<Side, String> addresses = new LinkedHashMap<>();
                for (Side side : routed.sides()) {
                    addresses.put(side, addressOn(inspect, side));
                }
                synchronized (resetLock) {
                    if (generation.get() != startedIn) {
                        sides.remove(resourceId);
                        return;
                    }
                    addresses.forEach((side, address) -> hold(resourceId, side, address));
                    routers.putIfAbsent(resourceId, new Router(inspect.getId(), addresses));
                    adopted.add(resourceId);
                }
            } catch (NotFoundException expected) {
                // None left to adopt: ensure starts one.
            } catch (RuntimeException e) {
                // None to adopt as it is: ensure starts one.
                LOG.debugv("No router of {0} {1} to adopt as it is: {2}", noun, resourceId, e.getMessage());
            }
        }
    }

    /** Why {@code side} can't be routed, if it can't: its VPC has no Docker network of the block it declares. */
    protected Optional<String> unroutable(Side side) {
        if (networks.effectiveVpcCidr(side.accountId(), side.region(), side.vpcId()).isEmpty()) {
            return Optional.of("VPC " + side.vpcId() + " in " + side.region() + " has no Docker network");
        }
        if (networks.isSubstituted(side.accountId(), side.region(), side.vpcId())) {
            return Optional.of("VPC " + side.vpcId() + " in " + side.region()
                    + " has a Docker network with another CIDR block than it declares");
        }
        return Optional.empty();
    }

    /** The CIDR block of {@code side}'s VPC network, for a side {@link #unroutable} found routable. */
    protected Cidr4 cidr(Side side) {
        return networks.effectiveVpcCidr(side.accountId(), side.region(), side.vpcId())
                .flatMap(Cidr4::parse).orElseThrow();
    }

    /** Joins the router to {@code side}'s network, holding its address there: no instance of the VPC is given it. */
    private String join(String resourceId, Side side, String containerId) {
        String address = networks.attachContainerHoldingAddress(side.accountId(), side.region(), side.vpcId(),
                containerId).orElseThrow(() -> new IllegalStateException("it could not join the network of "
                + side.vpcId() + " in " + side.region()));
        held.computeIfAbsent(resourceId, id -> ConcurrentHashMap.newKeySet()).add(new Held(side, address));
        return address;
    }

    /**
     * Takes the router off the networks of the VPCs it joined that aren't among {@code staying}, giving back its
     * address there.
     */
    private boolean leave(String resourceId, String containerId, List<Side> staying) {
        Set<Held> addresses = held.get(resourceId);
        if (addresses == null) {
            return true;
        }
        boolean left = true;
        for (Held address : List.copyOf(addresses)) {
            if (!staying.contains(address.side())) {
                if (!networks.detach(address.side().accountId(), address.side().region(), address.side().vpcId(),
                        containerId)) {
                    // Still held, so the router's replacement gives it back.
                    left = false;
                    continue;
                }
                networks.releaseAddress(address.side().accountId(), address.side().region(), address.side().vpcId(),
                        address.address());
                addresses.remove(address);
            }
        }
        return left;
    }

    /**
     * Takes a router a previous run of Floci left off the VPC networks it is on other than those of {@code staying}:
     * a VPC it routed then, and doesn't now, or that is gone, whose network Docker would otherwise not remove.
     */
    private boolean leaveOthers(InspectContainerResponse inspect, List<Side> staying) {
        Map<String, ContainerNetwork> joined = inspect.getNetworkSettings() == null
                ? null : inspect.getNetworkSettings().getNetworks();
        if (joined == null) {
            return true;
        }
        boolean left = true;
        Set<String> kept = new HashSet<>();
        staying.forEach(side -> networks.networkNameFor(side.accountId(), side.region(), side.vpcId())
                .ifPresent(kept::add));
        for (String network : List.copyOf(joined.keySet())) {
            if (kept.contains(network)) {
                continue;
            }
            // Anything else: not a VPC network, or off it already.
            VpcNetworkManager.Departure departure = networks.leaveVpcNetwork(network, inspect.getId());
            if (departure == VpcNetworkManager.Departure.LEFT) {
                LOG.infov("The router of {0} {1} left network {2}, which it no longer routes", noun,
                        inspect.getConfig().getLabels().get(resourceLabel), network);
            } else if (departure == VpcNetworkManager.Departure.FAILED) {
                left = false;
            }
        }
        return left;
    }

    /** Holds the address an adopted router has on {@code side}'s network, as {@link #join} does. */
    private void hold(String resourceId, Side side, String address) {
        if (networks.holdAddress(side.accountId(), side.region(), side.vpcId(), address)) {
            held.computeIfAbsent(resourceId, id -> ConcurrentHashMap.newKeySet()).add(new Held(side, address));
        }
    }

    private void releaseAddresses(String resourceId) {
        Set<Held> addresses = held.remove(resourceId);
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

    /** Whether {@code inspect} is this deployment's router of {@code resourceId}, by its labels. */
    private boolean ours(InspectContainerResponse inspect, String resourceId) {
        Map<String, String> labels = inspect.getConfig() == null ? null : inspect.getConfig().getLabels();
        return labels != null && component.equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))
                && resourceId.equals(labels.get(resourceLabel))
                && ContainerStorageHelper.ownerIdentity(config).equals(labels.get(ContainerStorageHelper.OWNER_LABEL));
    }

    /** The router a previous ensure or run of Floci started for the resource, if it is still running. */
    private Optional<String> runningRouter(String resourceId) {
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerName(resourceId)).exec();
            if (!ours(inspect, resourceId)) {
                throw new IllegalStateException("a container that isn't its router is named "
                        + containerName(resourceId) + "; remove that container and restart Floci for the " + noun
                        + " to route");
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

    private String startRouter(String resourceId, List<Side> joining) {
        String image = firewall.networkHelperImage();
        Map<String, String> labels = new HashMap<>(ContainerStorageHelper.defaultLabels(config));
        labels.put(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        labels.put(ContainerStorageHelper.SERVICE_LABEL, "ec2");
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, component);
        labels.put(resourceLabel, resourceId);
        labels.put(ContainerStorageHelper.RESOURCE_ID_LABEL, resourceId);
        HostConfig hostConfig = HostConfig.newHostConfig()
                .withCapAdd(Capability.NET_ADMIN)
                // A decapsulated packet's source is checked against the tunnel it came out of by the table only
                // the tunnels look up, which reverse path filtering doesn't read.
                .withSysctls(Map.of("net.ipv4.ip_forward", "1",
                        "net.ipv4.conf.all.rp_filter", "0",
                        "net.ipv4.conf.default.rp_filter", "0"));
        ContainerStorageHelper.applyServiceMemory(config, labels, hostConfig);
        String containerId = dockerClient.createContainerCmd(image)
                .withName(containerName(resourceId))
                .withHostConfig(hostConfig)
                .withLabels(labels)
                // Forwarding is on from the start, so nothing is forwarded until the script's policy replaces this one.
                .withCmd("sh", "-c", "nft 'add table inet " + forwardTable + "; add chain inet " + forwardTable
                        + " forward { type filter hook forward priority 0; policy drop; }' && exec sleep 2147483647")
                .exec().getId();
        dockerClient.startContainerCmd(containerId).exec();
        LOG.infov("Started the router of {0} {1} on {2}: {3}", noun, resourceId,
                joining.stream().map(Side::vpcId).toList(), containerId);
        return containerId;
    }

    private void removeRouter(String resourceId) {
        sides.remove(resourceId);
        adopted.remove(resourceId);
        Router router = routers.remove(resourceId);
        boolean removed = true;
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerName(resourceId)).exec();
            if (ours(inspect, resourceId)) {
                removed = removeContainer(inspect.getId());
            } else if (router != null && !router.containerId().equals(inspect.getId())) {
                removed = removeContainer(router.containerId());
            }
        } catch (NotFoundException e) {
            if (router != null) {
                removed = removeContainer(router.containerId());
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not look up the router of {0} {1}: {2}", noun, resourceId, e.getMessage());
            // Unknown whether one is left: as with a removal that failed, the next update replaces any.
            removed = router != null && removeContainer(router.containerId());
        }
        if (removed) {
            releaseAddresses(resourceId);
        } else {
            // A router Docker didn't remove may still be on a VPC network: it keeps its addresses, and the next
            // update replaces it rather than reusing it with an endpoint nothing tracks.
            replace.add(resourceId);
        }
    }

    /** Removes a router container; whether it is gone, which it is too when Docker knows none by that id. */
    private boolean removeContainer(String containerId) {
        try {
            dockerClient.removeContainerCmd(containerId).withForce(true).exec();
            LOG.infov("Removed {0} router {1}", noun, containerId);
            return true;
        } catch (NotFoundException expected) {
            // Removed already, by Docker or an earlier removal: nothing is left to remove.
            return true;
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove {0} router {1}: {2}", noun, containerId, e.getMessage());
            return false;
        }
    }

    String containerName(String resourceId) {
        return ContainerStorageHelper.dockerName(config, "vpc-router-" + config.port() + "-"
                + Objects.requireNonNull(resourceId));
    }

    private String capitalized() {
        return Character.toUpperCase(noun.charAt(0)) + noun.substring(1);
    }

    private Object lock(String resourceId) {
        return locks.computeIfAbsent(resourceId, id -> new Object());
    }
}
