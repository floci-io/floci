package io.floci.aws.services.ec2.net;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ContainerNetworkSettings;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.StateDirectoryId;
import io.floci.core.docker.LabelAliases;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Gives every VPC a real Docker network, so an EC2 instance's private address is an address
 * something can actually connect to rather than a number invented to look plausible.
 *
 * <h2>One network per VPC, not per subnet</h2>
 *
 * <p>A Docker network is an isolation domain: containers on one can reach each other, and
 * cannot reach containers on another. That is exactly a VPC. It is <em>not</em> a subnet:
 * subnets inside a VPC route to each other by default in AWS, so giving each subnet its own
 * Docker network would manufacture a partition that AWS does not have, and would break the
 * very common two-tier "app subnet talks to database subnet" topology in this corpus.
 *
 * <p>The per-subnet addressing that AWS gets from separate subnets is preserved anyway: the
 * network is created with the whole VPC CIDR as its IPAM pool, and each subnet allocates
 * static addresses from its own slice of that pool. A subnet CIDR is by definition inside its
 * VPC CIDR, so every such address is valid on the network. The result is one bridge per VPC
 * instead of one per subnet: the correct semantics and, incidentally, a third of the Linux
 * bridges.
 *
 * <h2>Declared CIDRs are used where they can be, substituted loudly where they cannot</h2>
 *
 * <p>The declared CIDR is used verbatim whenever it is usable, which for this corpus is
 * almost always. It is not usable when it is absent, malformed, outside RFC 1918, or already
 * claimed by another Docker network, including one of Floci's own, which is what a second
 * VPC declaring the same CIDR looks like (legal in AWS, impossible on one Docker daemon).
 * Then, and only then, an equivalent block is allocated out of a configured private pool and
 * the substitution is logged at WARN. It is never silent: a reported private IP that does not
 * mean what the caller declared is exactly the class of quiet lie this whole change exists to
 * remove, so it is either true or it is in the log.
 *
 * <h2>What this does not do</h2>
 *
 * <p>Security groups and network ACLs are untouched. Docker networks isolate between
 * networks; within one, every container can reach every other on every port. Nothing here
 * makes an assertion that traffic is <em>blocked</em> meaningful.
 *
 * <p>Between-VPC isolation is likewise only as good as the daemon underneath. It comes from
 * Docker's own {@code DOCKER-ISOLATION-STAGE} rules, which drop forwarded traffic between
 * bridge networks: Floci asks for separate networks and gets whatever the daemon does with
 * them. <strong>OrbStack does not do that.</strong> Measured on OrbStack 29.4.0, 2026-08-22:
 * two containers each attached to exactly one Docker network, on different subnets, created
 * with nothing but {@code docker network create} and {@code docker run --network}, reach each
 * other's ports in both directions. Marking the networks {@code --internal} does not change
 * it. That is a property of the host's Docker implementation and there is nothing this class
 * can do about it, so on such a host the VPC boundary is an addressing boundary only. Do not
 * read a passing "different VPCs cannot reach each other" test as evidence without checking
 * which daemon it ran on.
 *
 * <h2>Hosts where container IPs are not routable</h2>
 *
 * <p>On Docker Desktop for macOS and Windows the containers live behind a VM and none of their
 * addresses answer from the host. The private address stays correct and reachable
 * container-to-container, and the guest really holds it, but a host-side client (Terratest,
 * a shell) cannot dial it. That is the same constraint {@code ContainerNetworkReachability}
 * detects for the public address on the ec2-public-address-reachability branch, and it is why
 * SSH keeps its published host port here.
 */
@ApplicationScoped
public class VpcNetworkManager {

    private static final Logger LOG = Logger.getLogger(VpcNetworkManager.class);

    /**
     * With {@code io.floci.service=ec2}, marks a Docker network as a Floci VPC network, for
     * discovery and orphan reconciliation. The network also carries the VPC id and region as its
     * resource identity, and {@link ContainerStorageHelper#OWNER_LABEL}: several Floci instances
     * routinely share one Docker daemon, and reconciliation deletes things; scoping it by owner is
     * what stops one instance's startup from tearing down another's live networks.
     */
    public static final String COMPONENT_VALUE = "vpc-network";
    public static final String SERVICE_VALUE = "ec2";
    private static final LabelAliases ALIASES = ContainerStorageHelper.NETWORK_LABEL_ALIASES;
    private static final String NAMESPACE_LABEL = "floci_namespace";
    static final int FLOCI_GATEWAY_PRIORITY = -1;

    /**
     * Instance addresses start here inside each subnet slice. AWS reserves the first four
     * addresses of a subnet and Docker takes the first as the gateway, so starting at .10
     * clears both without arithmetic that has to stay in sync with either.
     *
     * <p>Ten addresses of headroom is cheap in a /24 and impossible in a /29, which holds eight
     * addresses in total. {@link #firstHostOffset} scales the offset down for such blocks rather
     * than leaving them with nothing at all to hand out.
     */
    static final int FIRST_HOST_OFFSET = 10;

    /** The length of the IPv4 prefixes a subnet leases, the /28 AWS delegates to a network interface. */
    public static final int PREFIX_LENGTH = 28;
    private static final long PREFIX_SIZE = 1L << (32 - PREFIX_LENGTH);

    /**
     * The smallest offset any block can start allocating at: past the network address, and past
     * the address Docker takes for the gateway.
     */
    static final int MIN_HOST_OFFSET = 2;

    /**
     * The longest prefix this manager will ever allocate a block at. A /28 is the smallest block
     * AWS itself accepts as a subnet, and about the smallest that is worth handing to a VPC:
     * past it the network, gateway and broadcast addresses are most of the block.
     */
    static final int MAX_ALLOCATABLE_PREFIX = 28;

    private final EmulatorConfig config;
    private final DockerClient dockerClient;
    private final CurrentContainerNetworkResolver currentContainerNetworkResolver;

    /** region::vpcId -> binding. Rebuilt from persisted VPCs at startup. */
    private final Map<String, VpcBinding> bindings = new ConcurrentHashMap<>();
    /** region::subnetId -> region::vpcId, so subnet-keyed calls need no VPC lookup. */
    private final Map<String, String> subnetOwner = new ConcurrentHashMap<>();

    private final Object planLock = new Object();

    /** So a misconfigured fallback prefix is reported once, not once per VPC. */
    private final AtomicBoolean warnedPrefixClamp =
            new AtomicBoolean();

    private final ScheduledExecutorService retries = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ec2-vpc-network-teardown");
        t.setDaemon(true);
        return t;
    });

    @Inject
    public VpcNetworkManager(EmulatorConfig config, DockerClient dockerClient,
                             CurrentContainerNetworkResolver currentContainerNetworkResolver) {
        this.config = config;
        this.dockerClient = dockerClient;
        this.currentContainerNetworkResolver = currentContainerNetworkResolver;
    }

    VpcNetworkManager(EmulatorConfig config, DockerClient dockerClient) {
        this(config, dockerClient, null);
    }

    @PreDestroy
    void shutdown() {
        retries.shutdownNow();
    }

    public boolean enabled() {
        return config.services().ec2().vpcNetworks().enabled() && !config.services().ec2().mock();
    }

    // ─── Declaration: CreateVpc / CreateSubnet ────────────────────────────────

    /**
     * Records a VPC declaration without contacting Docker. Its address plan is resolved when
     * a consumer first needs an effective CIDR or private address; the network itself is only
     * created on attachment. Management requests must not wait for the Docker daemon.
     */
    public void declareVpc(String accountId, String region, String vpcId, String declaredCidr) {
        if (!enabled() || region == null || vpcId == null) {
            return;
        }
        String account = accountId == null ? config.defaultAccountId() : accountId;
        String key = key(account, region, vpcId);
        String networkName = networkName(account, region, vpcId);
        String accountLess = networkName(config.defaultAccountId(), region, vpcId);
        if (!isDefaultAccount(account) && previousRunNames(account, region, vpcId).contains(accountLess)) {
            // The network an older version created for another account's VPC under the account-less name: keep
            // using it, so what a previous run attached to it stays reachable across the upgrade.
            networkName = accountLess;
        }
        bindings.putIfAbsent(key, new VpcBinding(account, region, vpcId, declaredCidr, networkName));
    }

    /** Records a subnet declaration inside an already-declared VPC. */
    public void declareSubnet(String accountId, String region, String vpcId, String subnetId, String declaredCidr) {
        if (!enabled() || region == null || vpcId == null || subnetId == null) {
            return;
        }
        VpcBinding vpc = bindings.get(key(accountId, region, vpcId));
        if (vpc == null) {
            return;
        }
        synchronized (vpc.declarationLock) {
            if (!vpc.subnetDeclarations.containsKey(subnetId)) {
                vpc.subnetDeclarations.put(subnetId, declaredCidr);
            }
            if (vpc.planned && !vpc.subnets.containsKey(subnetId)) {
                vpc.subnets.put(subnetId, planSubnet(vpc, subnetId, declaredCidr));
            }
            subnetOwner.put(key(accountId, region, subnetId), key(accountId, region, vpcId));
        }
    }

    private VpcBinding plannedVpc(String accountId, String region, String vpcId) {
        VpcBinding vpc = bindings.get(key(accountId, region, vpcId));
        if (vpc == null || vpc.planned) {
            return vpc;
        }
        synchronized (planLock) {
            if (!vpc.planned) {
                planVpc(vpc);
                synchronized (vpc.declarationLock) {
                    vpc.subnetDeclarations.forEach((subnetId, cidr) ->
                            vpc.subnets.put(subnetId, planSubnet(vpc, subnetId, cidr)));
                    vpc.planned = true;
                }
            }
        }
        return vpc;
    }

    private void planVpc(VpcBinding vpc) {
        String accountId = vpc.accountId;
        String region = vpc.region;
        String vpcId = vpc.vpcId;
        String declaredCidr = vpc.declaredCidr;
        Optional<Cidr4> declared = Cidr4.parse(declaredCidr);
        String rejection = rejectionReason(accountId, region, vpcId, declared, declaredCidr, List.of());
        Cidr4 effective;
        if (rejection == null) {
            effective = declared.orElseThrow();
        }
        else {
            effective = allocateFromFallbackPool(accountId, region, vpcId, declared.map(Cidr4::prefix).orElse(null));
            if (effective == null) {
                LOG.warnv("VPC {0} in {1}: declared CIDR {2} is unusable ({3}) and the fallback pool {4} "
                                + "is exhausted. This VPC gets no Docker network; its instances keep "
                                + "synthesised private addresses that nothing can connect to.",
                        vpcId, region, String.valueOf(declaredCidr), rejection,
                        config.services().ec2().vpcNetworks().fallbackPool());
            }
            else {
                LOG.warnv("VPC {0} in {1}: declared CIDR {2} is unusable ({3}). Substituting {4} from the "
                                + "fallback pool. Reported private IPs for this VPC will NOT match the "
                                + "declared CIDR.",
                        vpcId, region, String.valueOf(declaredCidr), rejection, effective);
            }
        }
        vpc.effective = effective;
        vpc.substituted = rejection != null;
        if (effective != null) {
            vpc.ofOtherStates.addAll(addressesOfOtherStates(vpc.networkName));
        }
    }

    /**
     * @return null when the block can be used as declared, otherwise a human-readable reason
     *         it cannot, which goes verbatim into the substitution WARN.
     */
    private String rejectionReason(String accountId, String region, String vpcId, Optional<Cidr4> declared, String declaredText,
                                   Collection<Cidr4> extraTaken) {
        if (declared.isEmpty()) {
            return declaredText == null || declaredText.isBlank()
                    ? "no CIDR was declared" : "not a parseable IPv4 CIDR";
        }
        Cidr4 cidr = declared.get();
        if (!cidr.isRfc1918()) {
            return "outside RFC 1918 private space (10/8, 172.16/12, 192.168/16)";
        }
        Optional<String> clash = firstClash(accountId, region, vpcId, cidr, extraTaken);
        return clash.orElse(null);
    }

    private Optional<String> firstClash(String accountId, String region, String vpcId, Cidr4 candidate, Collection<Cidr4> extraTaken) {
        for (Cidr4 taken : extraTaken) {
            if (candidate.overlaps(taken)) {
                return Optional.of("overlaps an address range already in use (" + taken + ")");
            }
        }
        for (VpcBinding other : bindings.values()) {
            if (other.effective != null && candidate.overlaps(other.effective)) {
                return Optional.of("already used by VPC " + other.vpcId + " (" + other.effective
                        + "): two VPCs may declare the same CIDR in AWS, but one Docker daemon "
                        + "cannot route two identical ranges");
            }
        }
        for (Cidr4 taken : dockerNetworkSubnets(accountId, region, vpcId)) {
            if (candidate.overlaps(taken)) {
                return Optional.of("overlaps an existing Docker network (" + taken + ")");
            }
        }
        return Optional.empty();
    }

    private SubnetBinding planSubnet(VpcBinding vpc, String subnetId, String declaredCidr) {
        Optional<Cidr4> declared = Cidr4.parse(declaredCidr);
        List<Cidr4> siblings = vpc.subnets.values().stream().map(s -> s.effective).filter(c -> c != null).toList();

        if (vpc.effective == null) {
            return new SubnetBinding(subnetId, declared.orElse(null), null, true, vpc);
        }
        // The common, quiet path: the VPC kept its declared CIDR and the subnet sits inside it.
        if (!vpc.substituted && declared.isPresent()
                && vpc.effective.contains(declared.get())
                && siblings.stream().noneMatch(s -> s.overlaps(declared.get()))) {
            return bindSubnet(vpc, subnetId, declared.get(), declared.get(), false);
        }

        int desiredPrefix = declared.map(Cidr4::prefix).orElse(24);
        Cidr4 slice = allocateSubBlock(vpc.effective, desiredPrefix, siblings);
        if (slice == null) {
            LOG.warnv("Subnet {0} in VPC {1}: no free /{2} slice remains inside {3}; instances in this "
                            + "subnet fall back to synthesised private addresses.",
                    subnetId, vpc.vpcId, String.valueOf(desiredPrefix), vpc.effective);
            return new SubnetBinding(subnetId, declared.orElse(null), null, true, vpc);
        }
        LOG.warnv("Subnet {0} in VPC {1}: declared CIDR {2} cannot be used ({3}). Substituting {4}: "
                        + "reported private IPs for this subnet will NOT match the declared CIDR.",
                subnetId, vpc.vpcId, String.valueOf(declaredCidr),
                vpc.substituted ? "its VPC's CIDR was itself substituted for " + vpc.effective
                        : "it does not sit inside the VPC range " + vpc.effective + " or collides with a sibling subnet",
                slice);
        return bindSubnet(vpc, subnetId, declared.orElse(null), slice, true);
    }

    /**
     * Binds a subnet to a range it can actually allocate out of.
     *
     * <p>A block too small to hold one host address is refused here rather than accepted and then
     * quietly allocating nothing: a subnet with no Docker-backed range is an ordinary, handled
     * state (its instances keep synthesised addresses), whereas a subnet that claims a range and
     * then returns empty from every {@link #allocatePrivateIp} looks like exhaustion and is not.
     */
    private SubnetBinding bindSubnet(VpcBinding vpc, String subnetId, Cidr4 declared,
                                     Cidr4 effective, boolean substituted) {
        if (effective != null && usableAddressCount(effective) == 0) {
            LOG.warnv("Subnet {0} in VPC {1}: {2} is too small to hold a usable address ({3} address(es) "
                            + "in total, of which the network address, the Docker gateway and the "
                            + "broadcast address are already spoken for). Instances in this subnet fall "
                            + "back to synthesised private addresses.",
                    subnetId, vpc.vpcId, effective, String.valueOf(effective.size()));
            return new SubnetBinding(subnetId, declared, null, true, vpc);
        }
        return new SubnetBinding(subnetId, declared, effective, substituted, vpc);
    }

    /**
     * Where allocation starts inside {@code block}: the usual {@link #FIRST_HOST_OFFSET} of
     * headroom when the block can spare it, and {@link #MIN_HOST_OFFSET} when it cannot.
     */
    static long firstHostOffset(Cidr4 block) {
        return block.size() >= FIRST_HOST_OFFSET + 2 ? FIRST_HOST_OFFSET : MIN_HOST_OFFSET;
    }

    /** How many addresses {@code block} can hand to instances, once reserved ones are removed. */
    static long usableAddressCount(Cidr4 block) {
        return Math.max(0, block.size() - 1 - firstHostOffset(block));
    }

    /** First block of {@code desiredPrefix} inside {@code parent} that no member of {@code taken} overlaps. */
    static Cidr4 allocateSubBlock(Cidr4 parent, int desiredPrefix, Collection<Cidr4> taken) {
        int prefix = Math.max(desiredPrefix, parent.prefix());
        Cidr4 candidate = new Cidr4(parent.network(), prefix);
        long blocks = 1L << (prefix - parent.prefix());
        for (long i = 0; i < blocks; i++) {
            Cidr4 block = candidate.shifted(i);
            boolean clash = taken.stream().anyMatch(block::overlaps);
            if (!clash) {
                return block;
            }
        }
        return null;
    }

    private Cidr4 allocateFromFallbackPool(String accountId, String region, String vpcId, Integer declaredPrefix) {
        EmulatorConfig.VpcNetworksConfig cfg = config.services().ec2().vpcNetworks();
        Optional<Cidr4> pool = Cidr4.parse(cfg.fallbackPool());
        if (pool.isEmpty() || !pool.get().isRfc1918()) {
            LOG.errorv("floci.services.ec2.vpc-networks.fallback-pool ({0}) is not a valid RFC 1918 CIDR; "
                    + "no substitution is possible.", cfg.fallbackPool());
            return null;
        }
        int prefix = clampAllocatablePrefix(cfg.fallbackPrefixLength(), pool.get());
        if (declaredPrefix != null && declaredPrefix > prefix) {
            // A VPC that declared a /24 gets a /24: the substitute should be the size that was
            // asked for, not a /16 that wastes fifteen sixteenths of the pool per VPC.
            prefix = Math.min(declaredPrefix, MAX_ALLOCATABLE_PREFIX);
        }
        List<Cidr4> taken = new ArrayList<>(dockerNetworkSubnets(accountId, region, vpcId));
        bindings.values().stream().map(b -> b.effective).filter(c -> c != null).forEach(taken::add);
        return allocateSubBlock(pool.get(), prefix, taken);
    }

    /**
     * {@code floci.services.ec2.vpc-networks.fallback-prefix-length} is a plain int with no bounds
     * declared on it, and both ends of its range are useless in different ways: shorter than the
     * pool's own prefix asks for a block the pool does not contain, and longer than
     * {@link #MAX_ALLOCATABLE_PREFIX} asks for a block with no room for a host, which used to mean
     * every substituted VPC allocated exactly nothing and said nothing about it.
     *
     * <p>Neither is worth refusing to start over, since the whole fallback path is already a
     * degraded one; the value is clamped into the range that can work, and the clamp is logged.
     */
    private int clampAllocatablePrefix(int configured, Cidr4 pool) {
        int clamped = Math.min(Math.max(configured, pool.prefix()), MAX_ALLOCATABLE_PREFIX);
        if (clamped != configured && warnedPrefixClamp.compareAndSet(false, true)) {
            LOG.warnv("floci.services.ec2.vpc-networks.fallback-prefix-length is /{0}, which cannot serve "
                            + "instance addresses out of the pool {1}. Using /{2} instead; valid values run "
                            + "from the pool''s own prefix (/{3}) to /{4}.",
                    String.valueOf(configured), pool, String.valueOf(clamped),
                    String.valueOf(pool.prefix()), String.valueOf(MAX_ALLOCATABLE_PREFIX));
        }
        return clamped;
    }

    // ─── Address allocation ──────────────────────────────────────────────────

    /**
     * The next free address inside the subnet's effective range.
     *
     * @return the address, or empty when the subnet has no Docker-backed range, in which case
     *         the caller keeps its existing synthesised address rather than reporting nothing.
     */
    public Optional<String> allocatePrivateIp(String accountId, String region, String subnetId) {
        if (!enabled() || subnetId == null) {
            return Optional.empty();
        }
        SubnetBinding subnet = subnetBinding(accountId, region, subnetId);
        if (subnet == null || subnet.effective == null) {
            return Optional.empty();
        }
        synchronized (subnet) {
            long limit = subnet.effective.size() - 1;
            // Sweep forward from the last hand-out first, so a fresh subnet allocates in the
            // readable order .10, .11, .12; only once the range is walked does it come back for
            // addresses released by terminated instances, which keeps a long-running survey from
            // exhausting a /24 after 245 launches.
            for (long pass = 0; pass < 2; pass++) {
                long from = pass == 0 ? subnet.nextOffset : subnet.firstOffset;
                long to = pass == 0 ? limit : Math.min(subnet.nextOffset, limit);
                for (long offset = from; offset < to; offset++) {
                    Optional<String> address = subnet.effective.addressAt(offset);
                    if (address.isPresent() && !subnet.taken(address.get())) {
                        subnet.leased.add(address.get());
                        subnet.nextOffset = offset + 1;
                        return address;
                    }
                }
            }
        }
        LOG.warnv("Subnet {0} range {1} is exhausted; further instances get no Docker-backed address.",
                subnetId, subnet.effective);
        return Optional.empty();
    }

    /**
     * Claims one specific address in a subnet's range, rather than picking the next free one.
     *
     * <p>This exists for restart. The lease table lives only in memory, so a restarted emulator
     * rebuilds it empty while the containers of persisted, still-running instances go on holding
     * the addresses a previous run handed them. Re-reserving those addresses is what stops the
     * next {@link #allocatePrivateIp} from handing a live container's address to a new instance.
     *
     * <p>Refusal is normal and never exceptional: a persisted instance may sit in a subnet whose
     * effective range has since been substituted, or two persisted instances may claim the same
     * address. Both return false and leave the caller's other reservations intact: the
     * alternative is a restart that aborts on inherited state it cannot change.
     *
     * @return true when the address is now leased; false when the subnet has no Docker-backed
     *         range, the address is unparseable or outside that range, or it is already leased
     */
    public boolean reservePrivateIp(String accountId, String region, String subnetId, String address) {
        return lease(accountId, region, subnetId, address, true);
    }

    /**
     * Leases the address a launch named for itself (RunInstances {@code PrivateIpAddress}), so
     * the next {@link #allocatePrivateIp} never hands it to another instance.
     *
     * <p>Unlike {@link #reservePrivateIp}, it leaves the allocation cursor where it is, so the
     * addresses the subnet picks on its own keep their order, and it logs no refusal: the caller
     * has already found the address free, so a lease it meets is one its holder never returned,
     * or one a failed launch returns only once its container is detached.
     *
     * @return true when the address is now leased; false when the subnet has no Docker-backed
     *         range, the address is unparseable or outside that range, or it is already leased
     */
    public boolean claimPrivateIp(String accountId, String region, String subnetId, String address) {
        return lease(accountId, region, subnetId, address, false);
    }

    /**
     * @param restoring whether a restart is re-reserving an address a persisted instance holds,
     *                  which warns on refusal and moves the cursor past the address
     */
    private boolean lease(String accountId, String region, String subnetId, String address, boolean restoring) {
        if (!enabled() || subnetId == null || address == null) {
            return false;
        }
        SubnetBinding subnet = subnetBinding(accountId, region, subnetId);
        if (subnet == null || subnet.effective == null) {
            return false;
        }
        Optional<Cidr4> parsed = Cidr4.parse(address + "/32");
        if (parsed.isEmpty() || !subnet.effective.containsAddress(parsed.get().network())) {
            if (restoring) {
                LOG.warnv("Cannot reserve {0} in subnet {1}: it is outside the subnet''s effective range {2}. "
                                + "Its holder keeps it, and this manager will not hand it out either, since "
                                + "it is not an address it allocates from.",
                        String.valueOf(address), subnetId, String.valueOf(subnet.effective));
            }
            return false;
        }
        synchronized (subnet) {
            if (subnet.held.contains(address) || !restoring && subnet.ofOtherStates.contains(address)
                    || !subnet.leased.add(address)) {
                if (restoring) {
                    LOG.warnv("Address {0} in subnet {1} is claimed by more than one instance; the later "
                            + "claim is ignored.", address, subnetId);
                }
                return false;
            }
            long offset = parsed.get().network() - subnet.effective.network();
            if (restoring) {
                // Its recorded holder is this Floci's, whatever state directory made the container.
                subnet.ofOtherStates.remove(address);
                subnet.nextOffset = Math.max(subnet.nextOffset, offset + 1);
            }
            return true;
        }
    }

    /**
     * Leases up to {@code count} IPv4 /28 prefixes of the subnet's effective range none of whose addresses is leased or in
     * {@code held}, which names what else holds addresses there, the containers on the VPC's network among them (see
     * {@link #networkEndpointAddresses}). The highest such prefixes are taken: Floci and Docker give a container
     * attached without an address of its own the lowest free address of the VPC's range, so prefixes from the top of
     * the subnet stay clear of those. A prefix keeps clear of the subnet's last address, which AWS reserves, and of the
     * addresses below the first one the subnet hands out.
     *
     * @return the prefixes leased, fewer than {@code count} when the subnet has no other free one, none when it has no
     *         Docker-backed range
     */
    public List<Cidr4> allocatePrefixes(String accountId, String region, String subnetId, int count, Set<String> held) {
        if (!enabled() || subnetId == null || count <= 0) {
            return List.of();
        }
        SubnetBinding subnet = subnetBinding(accountId, region, subnetId);
        if (subnet == null || subnet.effective == null) {
            return List.of();
        }
        List<Cidr4> leased = new ArrayList<>();
        synchronized (subnet) {
            for (long start = (subnet.effective.size() - PREFIX_SIZE - 1) / PREFIX_SIZE * PREFIX_SIZE;
                 start >= subnet.firstOffset && leased.size() < count; start -= PREFIX_SIZE) {
                List<String> addresses = prefixAddresses(subnet.effective.network() + start);
                if (addresses.stream().noneMatch(address -> subnet.taken(address) || held.contains(address))) {
                    subnet.leased.addAll(addresses);
                    leased.add(Cidr4.parse(addresses.getFirst() + "/" + PREFIX_LENGTH).orElseThrow());
                }
            }
        }
        if (leased.size() < count) {
            LOG.warnv("Subnet {0} range {1} has {2} of the {3} free /{4} prefixes asked for.",
                    subnetId, subnet.effective, leased.size(), count, PREFIX_LENGTH);
        }
        return leased;
    }

    /**
     * Re-claims a prefix a persisted container holder (an EKS cluster node) leased before a restart.
     *
     * @param held what else holds addresses in the subnet, as {@link #allocatePrefixes} takes it
     * @return false, with a warning, when the prefix is not a /28 of the subnet's effective range, or one of its
     *         addresses is leased already or held
     */
    public boolean reservePrefix(String accountId, String region, String subnetId, Cidr4 prefix, Set<String> held) {
        if (!enabled() || subnetId == null || prefix == null) {
            return false;
        }
        SubnetBinding subnet = subnetBinding(accountId, region, subnetId);
        if (subnet == null || subnet.effective == null) {
            return false;
        }
        if (prefix.prefix() != PREFIX_LENGTH || !subnet.effective.contains(prefix)) {
            LOG.warnv("Cannot reserve prefix {0} in subnet {1}: it is not a /{2} of the subnet''s effective range {3}.",
                    prefix, subnetId, PREFIX_LENGTH, subnet.effective);
            return false;
        }
        List<String> addresses = prefixAddresses(prefix.network());
        synchronized (subnet) {
            if (addresses.stream().anyMatch(address -> subnet.taken(address) || held.contains(address))) {
                LOG.warnv("Cannot reserve prefix {0} in subnet {1}: another holder has one of its addresses.",
                        prefix, subnetId);
                return false;
            }
            subnet.leased.addAll(addresses);
            return true;
        }
    }

    public void releasePrefix(String accountId, String region, String subnetId, Cidr4 prefix) {
        if (prefix != null) {
            prefixAddresses(prefix.network()).forEach(address -> releasePrivateIp(accountId, region, subnetId, address));
        }
    }

    /**
     * The IPv4 addresses Docker gave the containers on the subnet's VPC network: none before the network exists, and
     * empty when Docker cannot say, in which case nothing that needs to know is placed. It asks Docker, so a caller
     * holding a lock others wait on reads it before taking that lock.
     */
    public Optional<Set<String>> networkEndpointAddresses(String accountId, String region, String subnetId) {
        String vpcKey = subnetOwner.get(key(accountId, region, subnetId));
        VpcBinding vpc = vpcKey == null ? null : bindings.get(vpcKey);
        if (!enabled() || vpc == null || vpc.networkName == null) {
            return Optional.of(Set.of());
        }
        return endpointAddresses(vpc.networkName);
    }

    /** {@link #networkEndpointAddresses} for the network named {@code networkName}. */
    private Optional<Set<String>> endpointAddresses(String networkName) {
        Network network;
        try {
            network = dockerClient.inspectNetworkCmd().withNetworkId(networkName).exec();
        } catch (NotFoundException notCreatedYet) {
            return Optional.of(Set.of());
        } catch (RuntimeException e) {
            LOG.warnv("Could not inspect VPC network {0}, so the addresses its containers hold are unknown: {1}",
                    networkName, e.getMessage());
            return Optional.empty();
        }
        return Optional.of(endpointAddresses(network));
    }

    private static Set<String> endpointAddresses(Network network) {
        Set<String> addresses = new HashSet<>();
        if (network != null && network.getContainers() != null) {
            for (Network.ContainerNetworkConfig container : network.getContainers().values()) {
                String address = container.getIpv4Address();
                if (address != null && !address.isBlank()) {
                    addresses.add(address.contains("/") ? address.substring(0, address.indexOf('/')) : address);
                }
            }
        }
        return addresses;
    }

    /**
     * The address a container attached with none of its own takes on the VPC's network: the lowest of the VPC's range
     * that no subnet leases and no container on the network holds. Docker would otherwise choose one itself, without
     * knowing what Floci leased, and could take an address of a prefix a node's pods hold. Empty when the range has
     * none left, and Docker chooses then.
     */
    private static Optional<String> unleasedAddress(VpcBinding vpc, Set<String> attached) {
        Set<String> leased = new HashSet<>(vpc.held);
        leased.addAll(vpc.ofOtherStates);
        vpc.subnets.values().forEach(subnet -> leased.addAll(subnet.leased));
        for (long offset = MIN_HOST_OFFSET; offset < vpc.effective.size() - 1; offset++) {
            String address = Cidr4.format(vpc.effective.network() + offset);
            if (!leased.contains(address) && !attached.contains(address)) {
                return Optional.of(address);
            }
        }
        return Optional.empty();
    }

    /**
     * Connects a container to the VPC's network at {@link #unleasedAddress}, or where Docker puts it when the range has
     * none left or Docker refuses that one, which another attachment can take between the two.
     *
     * <p>Floci's own container connects below the default gateway priority of 0, so this network never takes its
     * default route. At equal priority Docker may move the default gateway to whichever network it prefers, and a
     * published port stops answering once replies leave by the VPC bridge, so the response to the request in
     * flight is lost.
     *
     * @param holding whether the address is held ({@link #hold}) before Docker is asked, so no allocation hands it out
     *                meanwhile, and given back when Docker refuses it
     * @return the address the container was connected at, empty when Docker picked it
     */
    private Optional<String> connectUnplaced(VpcBinding vpc, String containerId, Set<String> attached,
                                             boolean flociItself, boolean holding) {
        Set<String> skipped = new HashSet<>(attached);
        Optional<String> address = unleasedAddress(vpc, skipped);
        // One leased or held since the endpoints were listed is passed over.
        while (holding && address.isPresent() && !hold(vpc, address.get(), false)) {
            skipped.add(address.get());
            address = unleasedAddress(vpc, skipped);
        }
        if (address.isPresent()) {
            try {
                dockerClient.connectToNetworkCmd()
                        .withContainerId(containerId)
                        .withNetworkId(vpc.networkName)
                        .withContainerNetwork(containerNetwork(flociItself)
                                .withIpamConfig(new ContainerNetwork.Ipam().withIpv4Address(address.get())))
                        .exec();
                return address;
            } catch (RuntimeException refused) {
                if (holding) {
                    vpc.held.remove(address.get());
                }
                LOG.debugv("Docker refused container {0} at {1} on VPC network {2}, so it picks the address: {3}",
                        containerId, address.get(), vpc.networkName, refused.getMessage());
            }
        }
        ConnectToNetworkCmd connect = dockerClient.connectToNetworkCmd()
                .withContainerId(containerId)
                .withNetworkId(vpc.networkName);
        (flociItself ? connect.withContainerNetwork(containerNetwork(true)) : connect).exec();
        return Optional.empty();
    }

    private static ContainerNetwork containerNetwork(boolean flociItself) {
        return flociItself ? new GatewayPriorityNetwork(FLOCI_GATEWAY_PRIORITY) : new ContainerNetwork();
    }

    /** The addresses of the /28 prefix starting at {@code network}. */
    public static List<String> prefixAddresses(long network) {
        List<String> addresses = new ArrayList<>();
        for (long offset = 0; offset < PREFIX_SIZE; offset++) {
            addresses.add(Cidr4.format(network + offset));
        }
        return addresses;
    }

    public void releasePrivateIp(String accountId, String region, String subnetId, String address) {
        String vpcKey = subnetOwner.get(key(accountId, region, subnetId));
        VpcBinding vpc = vpcKey == null ? null : bindings.get(vpcKey);
        SubnetBinding subnet = vpc == null ? null : vpc.subnets.get(subnetId);
        if (subnet != null && address != null) {
            subnet.leased.remove(address);
        }
    }

    // ─── Materialisation: attaching a container ──────────────────────────────

    /**
     * Creates the VPC's Docker network if it does not exist yet, and attaches the container to
     * it at {@code address}.
     *
     * <p>The container keeps its default bridge attachment as well. That is deliberate: EC2
     * containers publish SSH on a host port, and on macOS Docker Desktop setting a network mode
     * alongside port bindings suppresses publishing entirely (see ContainerLifecycleManager).
     * Attaching as a second network keeps published ports working while making the VPC address
     * the one Floci reports, and the one instances in the same VPC use to reach each other.
     *
     * @return the network name on success, empty when the instance stays on the bridge only
     */
    public Optional<String> attach(String accountId, String region, String vpcId, String subnetId,
                                   String containerId, String address) {
        if (!enabled() || containerId == null || address == null) {
            return Optional.empty();
        }
        VpcBinding vpc = plannedVpc(accountId, region, vpcId);
        if (vpc == null || vpc.effective == null) {
            return Optional.empty();
        }
        // Only attach an address this manager actually planned. A synthesised address from
        // Ec2Service's fallback would be outside the network's IPAM pool, and Docker would
        // reject it, noisily, and after the container is already up. Or, with the subnet full, it
        // is one a stopped container of another data directory needs to start again.
        SubnetBinding subnet = subnetBinding(accountId, region, subnetId);
        Optional<Cidr4> parsed = Cidr4.parse(address + "/32");
        if (subnet == null || subnet.effective == null || parsed.isEmpty()
                || !subnet.effective.containsAddress(parsed.get().network())
                || subnet.ofOtherStates.contains(address)) {
            return Optional.empty();
        }
        String networkName = materialise(vpc);
        if (networkName == null) {
            return Optional.empty();
        }
        try {
            dockerClient.connectToNetworkCmd()
                    .withContainerId(containerId)
                    .withNetworkId(networkName)
                    .withContainerNetwork(new ContainerNetwork()
                            .withIpamConfig(new ContainerNetwork.Ipam().withIpv4Address(address)))
                    .exec();
            LOG.infov("Attached container {0} to VPC network {1} at {2}", containerId, networkName, address);
            return Optional.of(networkName);
        } catch (Exception e) {
            LOG.warnv("Could not attach container {0} to VPC network {1} at {2}: {3}. The instance keeps "
                            + "its bridge address and its reported private IP will not be reachable.",
                    containerId, networkName, address, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Attaches an existing container to the VPC's Docker network without allocating a static
     * private IP address (for instance, an EKS cluster container reaching VPC targets).
     *
     * @return true if the container is attached to the VPC network, false otherwise
     */
    public boolean attachContainer(String accountId, String region, String vpcId, String containerId) {
        VpcBinding vpc = networkToAttach(accountId, region, vpcId, containerId);
        if (vpc == null) {
            return false;
        }
        try {
            if (endpointOn(containerId, vpc.networkName).isPresent()) {
                return true;
            }
            connectUnplaced(vpc, containerId, endpointAddresses(vpc.networkName).orElse(Set.of()), false, false);
            LOG.infov("Attached container {0} to VPC network {1}", containerId, vpc.networkName);
            return true;
        } catch (Exception e) {
            LOG.warnv("Could not attach container {0} to VPC network {1}: {2}",
                    containerId, vpc.networkName, e.getMessage());
            return false;
        }
    }

    /**
     * {@link #attachContainer}, keeping the address the container takes on the VPC's network from every instance, prefix
     * and other attachment until {@link #releaseAddress}: for a container that stays on the network without being an
     * instance (a VPC peering connection's router), which a subnet starting at the VPC's own block would otherwise hand
     * to an instance, whose attachment Docker then refuses. A container attached already keeps the address it has.
     *
     * @return the address held, empty when the container isn't attached
     */
    public Optional<String> attachContainerHoldingAddress(String accountId, String region, String vpcId,
                                                          String containerId) {
        VpcBinding vpc = networkToAttach(accountId, region, vpcId, containerId);
        if (vpc == null) {
            return Optional.empty();
        }
        String networkName = vpc.networkName;
        try {
            Optional<String> current = addressOn(containerId, networkName);
            if (current.isPresent()) {
                holdOrWarn(vpc, current.get(), containerId);
                return current;
            }
            Optional<String> placed = connectUnplaced(vpc, containerId,
                    endpointAddresses(networkName).orElse(Set.of()), false, true);
            if (placed.isEmpty()) {
                placed = addressOn(containerId, networkName);
                if (placed.isEmpty() || !hold(vpc, placed.get(), false)) {
                    // Docker's pick is one an instance has leased, its container not attached yet: it gives way.
                    disconnect(networkName, containerId);
                    LOG.warnv("Container {0} left VPC network {1}: Docker gave it {2}, which it can''t hold",
                            containerId, networkName, placed.orElse("no address"));
                    return Optional.empty();
                }
            }
            LOG.infov("Attached container {0} to VPC network {1} at {2}", containerId, networkName, placed.get());
            return placed;
        } catch (RuntimeException e) {
            LOG.warnv("Could not attach container {0} to VPC network {1}: {2}", containerId, networkName,
                    e.getMessage());
            return Optional.empty();
        }
    }

    /** The VPC whose Docker network a container joins without an address of its own, its network made; else null. */
    private VpcBinding networkToAttach(String accountId, String region, String vpcId, String containerId) {
        if (!enabled() || containerId == null || vpcId == null) {
            return null;
        }
        VpcBinding vpc = plannedVpc(accountId, region, vpcId);
        if (vpc == null || vpc.effective == null) {
            return null;
        }
        return materialise(vpc) == null ? null : vpc;
    }

    /**
     * Keeps {@code address}, which a container attached through {@link #attachContainerHoldingAddress} holds on the VPC's
     * network, from every instance, prefix and other attachment, as a restart finds it there.
     *
     * @return false when a subnet has it leased already
     */
    public boolean holdAddress(String accountId, String region, String vpcId, String address) {
        if (!enabled() || vpcId == null || address == null) {
            return false;
        }
        VpcBinding vpc = plannedVpc(accountId, region, vpcId);
        return vpc != null && hold(vpc, address, true);
    }

    /** Gives back an address {@link #attachContainerHoldingAddress} or {@link #holdAddress} held. */
    public void releaseAddress(String accountId, String region, String vpcId, String address) {
        VpcBinding vpc = vpcId == null ? null : bindings.get(key(accountId, region, vpcId));
        if (vpc != null && address != null) {
            vpc.held.remove(address);
        }
    }

    /**
     * Holds {@code address} in {@code vpc}, under the lock of the subnet whose range has it, which allocations of that
     * subnet take too, and under the VPC's declaration lock, so no subnet planned meanwhile misses it.
     *
     * @param again whether the caller holds it already (a container attached at it), or it must be newly held
     * @return false when that subnet has it leased, or, not {@code again}, another holder has it
     */
    private static boolean hold(VpcBinding vpc, String address, boolean again) {
        Optional<Cidr4> parsed = Cidr4.parse(address + "/32");
        if (parsed.isEmpty()) {
            return false;
        }
        synchronized (vpc.declarationLock) {
            for (SubnetBinding subnet : vpc.subnets.values()) {
                if (subnet.effective != null && subnet.effective.containsAddress(parsed.get().network())) {
                    synchronized (subnet) {
                        return !subnet.leased.contains(address) && (vpc.held.add(address) || again);
                    }
                }
            }
            return vpc.held.add(address) || again;
        }
    }

    private static void holdOrWarn(VpcBinding vpc, String address, String containerId) {
        if (!hold(vpc, address, true)) {
            LOG.warnv("Container {0} holds {1} on VPC {2}''s network, which a subnet has leased too; Docker refuses "
                    + "the other holder''s attachment", containerId, address, vpc.vpcId);
        }
    }

    /** The container's endpoint on the network {@code networkName}, if it is attached. */
    private Optional<ContainerNetwork> endpointOn(String containerId, String networkName) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings() == null
                ? null : inspect.getNetworkSettings().getNetworks();
        return networks == null || !networks.containsKey(networkName)
                ? Optional.empty() : Optional.ofNullable(networks.get(networkName));
    }

    /** The address the container has on the network {@code networkName}, if it is attached. */
    private Optional<String> addressOn(String containerId, String networkName) {
        return endpointOn(containerId, networkName).map(ContainerNetwork::getIpAddress)
                .filter(address -> !address.isBlank());
    }

    /**
     * Disconnects a container from its VPC network, for a launch that failed after {@link #attach}
     * succeeded. Docker holds the endpoint, and so the address, until the container is removed
     * or disconnected, so the lease cannot be returned to the pool before this runs: the next
     * launch would be handed the same address and Docker would refuse it.
     *
     * <p>A container that was never attached, or whose network is already gone, is not an error
     * here; both are the ordinary shape of a launch that failed early.
     *
     * @return false only when Docker failed to disconnect a container still on the network
     */
    public boolean detach(String accountId, String region, String vpcId, String containerId) {
        if (!enabled() || containerId == null) {
            return true;
        }
        VpcBinding vpc = bindings.get(key(accountId, region, vpcId));
        if (vpc == null || !vpc.created) {
            return true;
        }
        return disconnect(vpc.networkName, containerId) != Disconnect.FAILED;
    }

    /**
     * Disconnects a container from the network {@code networkName} when that is a VPC network of this deployment, by
     * its labels: for a router a previous run of Floci left on a VPC it no longer routes, whose network Docker would
     * otherwise refuse to remove.
     *
     * @return what came of it; a failure is logged
     */
    public Departure leaveVpcNetwork(String networkName, String containerId) {
        if (!enabled() || networkName == null || containerId == null) {
            return Departure.NOT_LEFT;
        }
        try {
            Map<String, String> labels = dockerClient.inspectNetworkCmd().withNetworkId(networkName).exec()
                    .getLabels();
            if (labels == null || !COMPONENT_VALUE.equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))
                    || !ownedByThisDeployment(labels)) {
                return Departure.NOT_LEFT;
            }
        } catch (NotFoundException e) {
            // No network of that name: none to leave.
            return Departure.NOT_LEFT;
        } catch (RuntimeException e) {
            // It may be a VPC network the container is still on: not knowing, it hasn't left it.
            LOG.warnv("Could not inspect network {0}, which container {1} may still be on: {2}", networkName,
                    containerId, e.getMessage());
            return Departure.FAILED;
        }
        return switch (disconnect(networkName, containerId)) {
            case DISCONNECTED -> Departure.LEFT;
            case ALREADY_OFF -> Departure.NOT_LEFT;
            case FAILED -> {
                LOG.warnv("Could not take container {0} off VPC network {1}, which it no longer uses", containerId,
                        networkName);
                yield Departure.FAILED;
            }
        };
    }

    /** What came of {@link #leaveVpcNetwork}. */
    public enum Departure {
        /** Docker took the container off the network now. */
        LEFT,
        /** Not a VPC network of this deployment's, or the container was off it already, or gone. */
        NOT_LEFT,
        /** Docker failed to inspect the network or to take the container off it: it may still be on it. */
        FAILED
    }

    /** What a disconnect came to. */
    private enum Disconnect {
        /** Docker took the container off the network. */
        DISCONNECTED,
        /** Docker found it off already, or found the container or the network gone. */
        ALREADY_OFF,
        FAILED
    }

    /** @return what came of it; a failure is logged at debug, as most callers expect some */
    private Disconnect disconnect(String networkId, String containerId) {
        try {
            dockerClient.disconnectFromNetworkCmd()
                    .withNetworkId(networkId)
                    .withContainerId(containerId)
                    .withForce(true)
                    .exec();
            return Disconnect.DISCONNECTED;
        } catch (NotFoundException e) {
            LOG.debugv("{0} is off VPC network {1} already: {2}", containerId, networkId, e.getMessage());
            return Disconnect.ALREADY_OFF;
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().contains("is not connected")) {
                LOG.debugv("{0} is off VPC network {1} already: {2}", containerId, networkId, e.getMessage());
                return Disconnect.ALREADY_OFF;
            }
            LOG.debugv("Could not disconnect {0} from VPC network {1}: {2}",
                    containerId, networkId, e.getMessage());
            return Disconnect.FAILED;
        }
    }

    /** @return the network name, or null when creation failed */
    private String materialise(VpcBinding vpc) {
        synchronized (vpc) {
            if (bindings.get(key(vpc.accountId, vpc.region, vpc.vpcId)) != vpc) {
                return null;
            }
            if (vpc.created) {
                attachCurrentContainer(vpc, null);
                return vpc.networkName;
            }
            Network existing = null;
            try {
                existing = dockerClient.inspectNetworkCmd().withNetworkId(vpc.networkName).exec();
            } catch (NotFoundException notThereYet) {
                // expected: first instance in this VPC
            } catch (Exception e) {
                LOG.debugv("Could not inspect VPC network {0}: {1}", vpc.networkName, e.getMessage());
            }
            if (existing != null) {
                List<Cidr4> actual = ipamSubnets(existing);
                if (actual.contains(vpc.effective)) {
                    vpc.created = true;
                    attachCurrentContainer(vpc, existing);
                    return vpc.networkName;
                }
                // A leftover under this VPC's own name, routing a range this VPC does not plan
                // from. Adopting it would hand out addresses from vpc.effective on a bridge that
                // routes something else: the exact quiet lie this class exists to remove.
                //
                // It is removed and recreated rather than re-planned onto the leftover's own
                // subnet, for two reasons. Addresses have already been allocated from
                // vpc.effective by the time materialise runs (attach validates the address
                // against the subnet plan before calling it), and after a restart some of them
                // are leases held by live containers, so the plan cannot be moved out from under
                // them. And the name carries this emulator's port and region, so the network is
                // by construction Floci's own: recreating it cannot destroy a user's network.
                LOG.warnv("Docker network {0} for VPC {1} already exists with subnet {2}, but this VPC "
                                + "allocates addresses from {3}. Removing the stale network and "
                                + "recreating it on the planned range; anything still attached to it is "
                                + "disconnected first.",
                        vpc.networkName, vpc.vpcId,
                        actual.isEmpty() ? "no readable IPAM configuration" : actual.toString(),
                        vpc.effective);
                if (!removeStaleNetwork(existing, vpc)) {
                    return null;
                }
            }
            try {
                dockerClient.createNetworkCmd()
                        .withName(vpc.networkName)
                        .withDriver(config.services().ec2().vpcNetworks().driver())
                        .withIpam(new Network.Ipam().withConfig(
                                new Network.Ipam.Config().withSubnet(vpc.effective.toString())))
                        .withLabels(networkLabels(vpc))
                        .exec();
                vpc.created = true;
                attachCurrentContainer(vpc, null);
                LOG.infov("Created Docker network {0} for VPC {1} ({2}){3}",
                        vpc.networkName, vpc.vpcId, vpc.effective,
                        vpc.substituted ? " [substituted; declared " + vpc.declared + "]" : "");
                return vpc.networkName;
            } catch (Exception e) {
                LOG.warnv("Could not create Docker network {0} for VPC {1} ({2}): {3}. Instances in this VPC "
                                + "stay on the shared bridge and are neither isolated nor addressed from the "
                                + "declared CIDR.",
                        vpc.networkName, vpc.vpcId, vpc.effective, e.getMessage());
                return null;
            }
        }
    }

    private void attachCurrentContainer(VpcBinding vpc, Network network) {
        if (currentContainerNetworkResolver == null) {
            return;
        }
        Optional<String> currentContainerId = currentContainerNetworkResolver.resolveContainerId();
        if (currentContainerId.isEmpty() || currentContainerId.get().equals(vpc.flociContainerId)) {
            return;
        }
        String containerId = currentContainerId.get();
        Map<String, Network.ContainerNetworkConfig> containers = network == null ? null : network.getContainers();
        if (containers != null && containers.containsKey(containerId)) {
            vpc.flociContainerId = containerId;
            currentContainerNetworkResolver.membershipChanged();
            return;
        }
        try {
            connectUnplaced(vpc, containerId, network != null ? endpointAddresses(network)
                    : endpointAddresses(vpc.networkName).orElse(Set.of()), true, false);
            vpc.flociContainerId = containerId;
            LOG.infov("Attached Floci container {0} to VPC network {1}", containerId, vpc.networkName);
            currentContainerNetworkResolver.membershipChanged();
        } catch (Exception e) {
            LOG.warnv("Could not attach Floci container {0} to VPC network {1}: {2}. ELBv2 and other "
                            + "in-process services cannot reach private targets on this VPC.",
                    containerId, vpc.networkName, e.getMessage());
        }
    }

    /**
     * @return false when the stale network is still there afterwards, in which case the caller
     *         must not adopt it: an instance on the shared bridge with an unreachable private IP
     *         is a documented degradation, whereas an instance holding an address the network
     *         does not route is a wrong answer.
     */
    private boolean removeStaleNetwork(Network existing, VpcBinding vpc) {
        String id = existing.getId() == null ? vpc.networkName : existing.getId();
        try {
            if (holdsInstanceOfAnotherState(id)) {
                LOG.warnv("Docker network {0} of VPC {1} has another range, and stays for the instances of another data"
                                + " directory there. Instances in this VPC stay on the shared bridge.",
                        vpc.networkName, vpc.vpcId);
                return false;
            }
            disconnectAll(existing);
            dockerClient.removeNetworkCmd(id).exec();
            return true;
        } catch (NotFoundException alreadyGone) {
            return true;
        } catch (Exception e) {
            LOG.warnv("Could not remove the stale Docker network {0} for VPC {1}: {2}. Instances in this "
                            + "VPC stay on the shared bridge rather than being given addresses the "
                            + "network does not route.",
                    vpc.networkName, vpc.vpcId, e.getMessage());
            return false;
        }
    }

    /** Every IPv4 range the network's IPAM configuration declares, in declaration order. */
    private static List<Cidr4> ipamSubnets(Network network) {
        if (network.getIpam() == null || network.getIpam().getConfig() == null) {
            return List.of();
        }
        List<Cidr4> subnets = new ArrayList<>();
        for (Network.Ipam.Config ipam : network.getIpam().getConfig()) {
            Cidr4.parse(ipam.getSubnet()).ifPresent(subnets::add);
        }
        return subnets;
    }

    /**
     * Whether a VPC network belongs to this deployment. A network created before the owner label
     * took the resource namespace carries only the legacy {@code floci_vpc_owner_port} key, holding
     * the bare API port that every deployment on that port wrote; such a network is this
     * deployment's when its {@code floci_namespace} label also names this deployment's namespace
     * (none when unset), which is the same identity {@link ContainerStorageHelper#ownerIdentity}
     * encodes for networks created since.
     */
    private boolean ownedByThisDeployment(Map<String, String> labels) {
        if (labels.containsKey(ContainerStorageHelper.OWNER_LABEL)) {
            return ALIASES.matches(labels, ContainerStorageHelper.OWNER_LABEL,
                    ContainerStorageHelper.ownerIdentity(config));
        }
        String legacyOwner = ALIASES.legacyValue(labels, ContainerStorageHelper.OWNER_LABEL);
        return String.valueOf(config.port()).equals(legacyOwner)
                && Objects.equals(labels.get(NAMESPACE_LABEL),
                        ContainerStorageHelper.defaultLabels(config).get(NAMESPACE_LABEL));
    }

    private Map<String, String> networkLabels(VpcBinding vpc) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.defaultLabels(config));
        labels.putAll(ContainerStorageHelper.resourceIdentityLabels(SERVICE_VALUE, vpc.vpcId, vpc.accountId,
                vpc.region));
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT_VALUE);
        labels.put(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        return ALIASES.withLegacyAliases(labels);
    }

    // ─── Teardown ────────────────────────────────────────────────────────────

    public void forgetSubnet(String accountId, String region, String subnetId) {
        String vpcKey = subnetOwner.remove(key(accountId, region, subnetId));
        if (vpcKey == null) {
            return;
        }
        VpcBinding vpc = bindings.get(vpcKey);
        if (vpc != null) {
            synchronized (vpc.declarationLock) {
                vpc.subnetDeclarations.remove(subnetId);
                vpc.subnets.remove(subnetId);
            }
        }
    }

    /** Drops the VPC's plan and removes its Docker network, retrying while endpoints drain. */
    public void deleteVpcNetwork(String accountId, String region, String vpcId) {
        VpcBinding vpc = bindings.remove(key(accountId, region, vpcId));
        if (vpc == null) {
            return;
        }
        synchronized (vpc.declarationLock) {
            vpc.subnetDeclarations.keySet().forEach(subnetId -> subnetOwner.remove(key(accountId, region, subnetId)));
        }
        // A network this process never materialised can still exist: one a previous run created
        // for a VPC none of whose instances has started since. Startup reconciliation noted it,
        // under its own name, which an older version spelled differently from vpc.networkName.
        // An upgrade can leave both spellings behind, so every one noted is removed.
        Set<String> previousRunNetworks = networksFromPreviousRun.remove(key(accountId, region, vpcId));
        Set<String> networkNames = new LinkedHashSet<>();
        synchronized (vpc) {
            // An in-flight Docker create must finish before its network is collected for removal.
            // The retired binding cannot create another network.
            if (vpc.created) {
                networkNames.add(vpc.networkName);
            }
        }
        if (previousRunNetworks != null) {
            networkNames.addAll(previousRunNetworks);
        }
        if (networkNames.isEmpty()) {
            return;
        }
        String flociContainerId = vpc.flociContainerId;
        if (flociContainerId == null && currentContainerNetworkResolver != null) {
            flociContainerId = currentContainerNetworkResolver.resolveContainerId().orElse(null);
        }
        for (String networkName : networkNames) {
            removeNetworkWithRetry(networkName, flociContainerId, 1);
        }
    }

    private void removeNetworkWithRetry(String networkName, String flociContainerId, int attempt) {
        if (flociContainerId != null && disconnect(networkName, flociContainerId) == Disconnect.DISCONNECTED
                && currentContainerNetworkResolver != null) {
            currentContainerNetworkResolver.membershipChanged();
        }
        try {
            if (holdsInstanceOfAnotherState(networkName)) {
                LOG.infov("Kept Docker network {0} for the instances of another data directory there", networkName);
                return;
            }
            dockerClient.removeNetworkCmd(networkName).exec();
            LOG.infov("Removed Docker network {0}", networkName);
        } catch (NotFoundException alreadyGone) {
            // nothing to do
        } catch (Exception e) {
            // Containers terminated moments earlier still hold endpoints for a beat.
            if (attempt < 5 && !retries.isShutdown()) {
                retries.schedule(() -> removeNetworkWithRetry(networkName, flociContainerId, attempt + 1),
                        2, TimeUnit.SECONDS);
                return;
            }
            LOG.warnv("Could not remove Docker network {0} after {1} attempts: {2}. It will be reconciled "
                    + "at the next startup.", networkName, String.valueOf(attempt), e.getMessage());
        }
    }

    // ─── Startup reconciliation ──────────────────────────────────────────────

    /** Network names by VPC, for VPCs still declared at startup whose networks a previous run created. */
    private final Map<String, Set<String>> networksFromPreviousRun = new ConcurrentHashMap<>();

    /** The accounts that still declare a VPC of an id in a Region, as startup reconciliation asks. */
    @FunctionalInterface
    public interface DeclaredVpcs {
        Set<String> accountsDeclaring(String region, String vpcId);
    }

    /**
     * The account a surviving network belongs to: the account it is labelled with, when that account still declares
     * the VPC; for a network an older version labelled with none, as it keyed networks by Region and id alone, the
     * account declaring the VPC, the default account first. Null when no account declares it.
     */
    private String declaringAccount(Map<String, String> labels, Set<String> declaring) {
        String labelled = ALIASES.labelValue(labels, ContainerStorageHelper.ACCOUNT_LABEL);
        if (labelled != null && !labelled.isBlank()) {
            return declaring.contains(labelled) ? labelled : null;
        }
        if (declaring.contains(config.defaultAccountId())) {
            return config.defaultAccountId();
        }
        return declaring.stream().sorted().findFirst().orElse(null);
    }

    /** The names of the networks a previous run left for an account's VPC, noted by startup reconciliation. */
    private Set<String> previousRunNames(String accountId, String region, String vpcId) {
        return networksFromPreviousRun.getOrDefault(key(accountId, region, vpcId), Set.of());
    }

    /**
     * Removes VPC networks this Floci left behind on a previous run.
     *
     * <p>A crashed or SIGKILLed run leaves its bridges and its IPAM reservations on the daemon,
     * and the next run's identical CIDRs then collide with its own corpses: a repeat failure
     * mode in this project, and one that looks like a genuine collision, so it would silently
     * push every VPC into the fallback pool.
     *
     * <p>Only networks labelled with this deployment's own owner identity (resource namespace and
     * API port) are considered. Several Floci instances share a daemon here; scoping by owner is
     * what makes the deletion safe.
     *
     * <p>The networks of VPCs that are still declared are kept and remembered, so deleting such a
     * VPC later removes its network even though this run never materialised it. That listing runs
     * with {@code reconcile-on-startup} off too; only the removal of orphans is behind the flag.
     *
     * @param stillDeclared answers which accounts declare a VPC of an id in a Region in the restored state; a network
     *                      an older version labelled with no account belongs to one of them, the default account first
     */
    public void reconcileOrphans(DeclaredVpcs stillDeclared) {
        if (!enabled()) {
            return;
        }
        boolean reap = config.services().ec2().vpcNetworks().reconcileOnStartup();
        int removed = 0;
        try {
            List<Network> networks = ALIASES.listByLabels(
                    Map.of(ContainerStorageHelper.SERVICE_LABEL, SERVICE_VALUE,
                            ContainerStorageHelper.COMPONENT_LABEL, COMPONENT_VALUE),
                    filter -> dockerClient.listNetworksCmd()
                            .withFilter("label", filter.entrySet().stream()
                                    .map(entry -> entry.getKey() + "=" + entry.getValue())
                                    .toList())
                            .exec(),
                    Network::getId);
            for (Network network : networks) {
                Map<String, String> labels = network.getLabels() == null ? Map.of() : network.getLabels();
                if (!ALIASES.consistent(network.getName(), labels) || !ownedByThisDeployment(labels)) {
                    continue;
                }
                String vpcId = ALIASES.labelValue(labels, ContainerStorageHelper.RESOURCE_ID_LABEL);
                String region = ALIASES.labelValue(labels, ContainerStorageHelper.REGION_LABEL);
                String accountId = vpcId == null || region == null ? null
                        : declaringAccount(labels, stillDeclared.accountsDeclaring(region, vpcId));
                if (accountId != null) {
                    networksFromPreviousRun.computeIfAbsent(key(accountId, region, vpcId), k -> ConcurrentHashMap.newKeySet())
                            .add(network.getName());
                    continue;
                }
                if (!reap) {
                    continue;
                }
                try {
                    // Within the try: a network whose containers cannot be listed stays, and the others still go.
                    if (holdsInstanceOfAnotherState(network.getId())) {
                        continue;
                    }
                    disconnectAll(network);
                    dockerClient.removeNetworkCmd(network.getId()).exec();
                    removed++;
                    LOG.infov("Reconciled orphaned VPC network {0} (vpc {1}) left by a previous run",
                            network.getName(), String.valueOf(vpcId));
                } catch (Exception e) {
                    LOG.warnv("Could not remove orphaned VPC network {0}: {1}", network.getName(), e.getMessage());
                }
            }
        } catch (Exception e) {
            LOG.warnv("Could not reconcile orphaned VPC networks: {0}", e.getMessage());
        }
        if (removed > 0) {
            LOG.infov("Removed {0} orphaned VPC network(s)", String.valueOf(removed));
        }
    }

    /**
     * Whether a container is on the network, running or not, that {@link StateDirectoryId#keptByAnotherState another
     * data directory keeps}, such as a stopped instance: Docker does not start a container again whose network is gone.
     * Without one the network goes, as the other Floci makes it again when it needs it, and its range is free.
     */
    private boolean holdsInstanceOfAnotherState(String network) {
        return dockerClient.listContainersCmd().withShowAll(true).withNetworkFilter(List.of(network)).exec().stream()
                .anyMatch(container -> StateDirectoryId.keptByAnotherState(config, container.getLabels()));
    }

    /**
     * The addresses on the network {@code networkName} of the containers there that were created on another data
     * directory, none when there is no such network or Docker can't say. The default VPC's network has one name for every
     * data directory, so this Floci's instances join it beside them. Docker refuses an address that a running container
     * has, such as a stopped instance's network helper, and starts no container whose address another one has by then.
     * That one the network's own inspection leaves out while it is stopped, so the containers are asked.
     */
    private Set<String> addressesOfOtherStates(String networkName) {
        Set<String> addresses = new HashSet<>();
        try {
            for (Container container : dockerClient.listContainersCmd().withShowAll(true)
                    .withNetworkFilter(List.of(networkName)).exec()) {
                if (!StateDirectoryId.ofAnotherState(config, container.getLabels())) {
                    continue;
                }
                ContainerNetworkSettings settings = container.getNetworkSettings();
                ContainerNetwork endpoint = settings == null || settings.getNetworks() == null
                        ? null : settings.getNetworks().get(networkName);
                if (endpoint != null) {
                    Stream.of(Optional.ofNullable(endpoint.getIpamConfig()).map(ContainerNetwork.Ipam::getIpv4Address),
                                    Optional.ofNullable(endpoint.getIpAddress()))
                            .flatMap(Optional::stream).filter(address -> !address.isBlank()).forEach(addresses::add);
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not list the containers of other data directories on Docker network {0}: {1}. An"
                    + " instance of this Floci can take the address of a stopped one of theirs, which then does not start.",
                    networkName, e.getMessage());
        }
        return addresses;
    }

    /**
     * Detaches whatever is still on the network so it can be removed.
     *
     * <p>The container map has to be re-read with an inspect: Docker's network <em>list</em>
     * endpoint leaves it empty, so a crashed run's containers, the exact case this exists for,
     * are invisible in the listing and the removal then fails with "has active endpoints". Floci's own
     * container may be among them, which is a membership change like any other.
     */
    private void disconnectAll(Network listed) {
        Network network;
        try {
            network = dockerClient.inspectNetworkCmd().withNetworkId(listed.getId()).exec();
        } catch (Exception e) {
            LOG.debugv("Could not inspect {0} before removal: {1}", listed.getName(), e.getMessage());
            return;
        }
        Map<String, Network.ContainerNetworkConfig> containers = network.getContainers();
        if (containers == null) {
            return;
        }
        boolean disconnected = false;
        for (String containerId : containers.keySet()) {
            disconnected |= disconnect(listed.getId(), containerId) == Disconnect.DISCONNECTED;
        }
        // Docker lists endpoints by full container id, which Floci's hostname need not be, so any disconnect may
        // have been Floci's own.
        if (disconnected && currentContainerNetworkResolver != null) {
            currentContainerNetworkResolver.membershipChanged();
        }
    }

    // ─── Introspection, for tests and reporting ──────────────────────────────

    public Optional<String> effectiveVpcCidr(String accountId, String region, String vpcId) {
        VpcBinding vpc = plannedVpc(accountId, region, vpcId);
        return vpc == null || vpc.effective == null ? Optional.empty() : Optional.of(vpc.effective.toString());
    }

    public Optional<String> effectiveSubnetCidr(String accountId, String region, String subnetId) {
        SubnetBinding subnet = subnetBinding(accountId, region, subnetId);
        return subnet == null || subnet.effective == null
                ? Optional.empty() : Optional.of(subnet.effective.toString());
    }

    public Optional<String> networkNameFor(String accountId, String region, String vpcId) {
        VpcBinding vpc = bindings.get(key(accountId, region, vpcId));
        return vpc == null ? Optional.empty() : Optional.of(vpc.networkName);
    }

    public boolean isSubstituted(String accountId, String region, String vpcId) {
        VpcBinding vpc = plannedVpc(accountId, region, vpcId);
        return vpc != null && vpc.substituted;
    }

    /**
     * The Docker network of an account's VPC. The default account's keeps the name it always had, so its networks
     * outlive an upgrade; any other account's carries the account, as two accounts' default VPCs share one id.
     */
    String networkName(String accountId, String region, String vpcId) {
        String account = isDefaultAccount(accountId) ? "" : accountId + "-";
        return ContainerStorageHelper.dockerName(config,
                "vpc-" + config.port() + "-" + account + region + "-" + vpcId);
    }

    private boolean isDefaultAccount(String accountId) {
        return accountId == null || accountId.equals(config.defaultAccountId());
    }

    /** The account a VPC network was created for; the default account for one an older version labelled with none. */
    private String accountOf(Map<String, String> labels) {
        String account = ALIASES.labelValue(labels, ContainerStorageHelper.ACCOUNT_LABEL);
        return account == null || account.isBlank() ? config.defaultAccountId() : account;
    }

    private SubnetBinding subnetBinding(String accountId, String region, String subnetId) {
        String vpcKey = subnetOwner.get(key(accountId, region, subnetId));
        if (vpcKey == null) {
            return null;
        }
        VpcBinding vpc = bindings.get(vpcKey);
        if (vpc != null) {
            vpc = plannedVpc(vpc.accountId, vpc.region, vpc.vpcId);
        }
        return vpc == null ? null : vpc.subnets.get(subnetId);
    }

    /**
     * Every IPv4 range the daemon has already reserved, so a declared CIDR can be checked before use.
     *
     * @param ownAccount the account of the VPC being planned
     * @param ownRegion the Region of the VPC being planned
     * @param ownVpcId the VPC being planned; this instance's surviving network for that same VPC is
     *                 excluded, so a Floci restart re-planning a VPC whose bridge is still up does
     *                 not read its own network as a collision and substitute a CIDR it already has.
     *                 Two Regions, and two accounts, can hold a VPC with the same id (the default
     *                 VPC's), so the network must be for that VPC of the same account in the same Region
     */
    private Set<Cidr4> dockerNetworkSubnets(String ownAccount, String ownRegion, String ownVpcId) {
        Set<Cidr4> taken = new LinkedHashSet<>();
        try {
            for (Network network : dockerClient.listNetworksCmd().exec()) {
                Map<String, String> labels = network.getLabels() == null ? Map.of() : network.getLabels();
                if (ownVpcId != null && ALIASES.matches(labels, ContainerStorageHelper.RESOURCE_ID_LABEL, ownVpcId)
                        && ALIASES.matches(labels, ContainerStorageHelper.REGION_LABEL, ownRegion)
                        && (accountOf(labels).equals(ownAccount) || previousRunNames(ownAccount, ownRegion, ownVpcId)
                                .contains(network.getName()))
                        && ownedByThisDeployment(labels)) {
                    continue;
                }
                if (network.getIpam() == null || network.getIpam().getConfig() == null) {
                    continue;
                }
                for (Network.Ipam.Config ipam : network.getIpam().getConfig()) {
                    Cidr4.parse(ipam.getSubnet()).ifPresent(taken::add);
                }
            }
        } catch (Exception e) {
            // A daemon that cannot be listed cannot be collided with either; proceeding with the
            // declared CIDR is the honest choice, and createNetwork still refuses a real overlap.
            LOG.debugv("Could not list Docker networks for CIDR collision check: {0}", e.getMessage());
        }
        return taken;
    }

    /**
     * The key of a VPC or subnet of an account in a Region. Two accounts' default VPCs share one id
     * ({@code vpc-default-<region>}), so the account is part of it: without it they shared one binding and one
     * Docker network.
     */
    private String key(String accountId, String region, String id) {
        return (accountId == null ? config.defaultAccountId() : accountId) + "::" + region + "::" + id;
    }

    /**
     * docker-java's {@link ContainerNetwork} has no {@code GwPriority} (Engine API 1.48). Engines
     * older than that ignore the field, which leaves them where they were before it was sent.
     */
    static final class GatewayPriorityNetwork extends ContainerNetwork {
        @JsonProperty("GwPriority")
        private final int gwPriority;

        GatewayPriorityNetwork(int gwPriority) {
            this.gwPriority = gwPriority;
        }

        int getGwPriority() {
            return gwPriority;
        }
    }

    private static final class VpcBinding {
        final String accountId;
        final String region;
        final String vpcId;
        final String declaredCidr;
        final Cidr4 declared;
        Cidr4 effective;
        boolean substituted;
        final String networkName;
        final Object declarationLock = new Object();
        final Map<String, String> subnetDeclarations = new LinkedHashMap<>();
        final Map<String, SubnetBinding> subnets = new ConcurrentHashMap<>();
        /**
         * Addresses of the network that containers attached through {@link #attachContainerHoldingAddress} keep, which
         * no subnet hands out, a subnet planned later included, until {@link #releaseAddress}.
         */
        final Set<String> held = ConcurrentHashMap.newKeySet();
        /**
         * The {@link #addressesOfOtherStates}, which nothing new gets. A data directory whose ID is a new one finds its
         * own containers' among them, so {@link #reservePrivateIp} gives a recorded holder its address all the same.
         */
        final Set<String> ofOtherStates = ConcurrentHashMap.newKeySet();
        volatile boolean planned;
        volatile boolean created;
        volatile String flociContainerId;

        VpcBinding(String accountId, String region, String vpcId, String declaredCidr, String networkName) {
            this.accountId = accountId;
            this.region = region;
            this.vpcId = vpcId;
            this.declaredCidr = declaredCidr;
            this.declared = Cidr4.parse(declaredCidr).orElse(null);
            this.networkName = networkName;
        }
    }

    private static final class SubnetBinding {
        final String subnetId;
        final Cidr4 declared;
        final Cidr4 effective;
        final boolean substituted;
        final Set<String> leased = ConcurrentHashMap.newKeySet();
        /** Its VPC's {@link VpcBinding#held}. */
        final Set<String> held;
        /** Its VPC's {@link VpcBinding#ofOtherStates}. */
        final Set<String> ofOtherStates;
        /** Scaled to the block: a /29 cannot spare the ten addresses a /24 hands over freely. */
        final long firstOffset;
        long nextOffset;

        SubnetBinding(String subnetId, Cidr4 declared, Cidr4 effective, boolean substituted, VpcBinding vpc) {
            this.subnetId = subnetId;
            this.held = vpc.held;
            this.ofOtherStates = vpc.ofOtherStates;
            this.declared = declared;
            this.effective = effective;
            this.substituted = substituted;
            this.firstOffset = effective == null ? FIRST_HOST_OFFSET : firstHostOffset(effective);
            this.nextOffset = this.firstOffset;
        }

        /** Whether the subnet must not hand out {@code address}: leased, or a container of its VPC's network has it. */
        boolean taken(String address) {
            return leased.contains(address) || held.contains(address) || ofOtherStates.contains(address);
        }
    }
}
