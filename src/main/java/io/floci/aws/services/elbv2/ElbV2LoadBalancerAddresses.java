package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.VpcAddressRelayRoutes;
import io.floci.aws.services.ec2.VpcAddressRelays;
import io.floci.aws.services.ec2.VpcContainerLeases;
import io.floci.aws.services.ec2.VpcDependencyProvider;
import io.floci.aws.services.ec2.VpcRouteTableListener;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.lifecycle.Resettable;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Load balancer nodes served in their VPC, with {@code addresses-in-vpc} on. As Elastic Load Balancing "creates a
 * load balancer node in each zone that you specify", an Application or Network Load Balancer gets one address in
 * each of its subnets, the "one IP address per enabled Availability Zone" its DNS name resolves to. A relay at each
 * address listens on every listener port of the load balancer and forwards each connection to the listener's own
 * socket on Floci ({@link ElbV2DataPlane#dedicatedPort}), so two load balancers can both listen on 443, even when
 * Floci holds 443 on its own address.
 *
 * <p>A node's relay id follows from the load balancer and the subnet, so nothing but the node's address is kept: on
 * the load balancer's Availability Zone entry, so a restart serves the node again at the address it had.
 */
@ApplicationScoped
public class ElbV2LoadBalancerAddresses implements VpcDependencyProvider, ContainerTeardown, Resettable,
        VpcRouteTableListener {

    static final String SERVICE = "elbv2-node";
    /** "The DNS entry also specifies the time-to-live (TTL) of 60 seconds" (Elastic Load Balancing User Guide). */
    static final int TTL_SECONDS = 60;
    private static final int RELAY_ID_LENGTH = 20;
    private static final int LOCK_STRIPES = 64;
    private static final Set<String> TYPES_IN_VPC = Set.of("application", "network");
    private static final Logger LOG = Logger.getLogger(ElbV2LoadBalancerAddresses.class);

    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final DockerHostResolver dockerHostResolver;
    private final VpcAddressRelays relays;
    private final VpcAddressRelays.Placements placements;
    /** Locks by load balancer, striped so they stay bounded: one load balancer's nodes change one way at a time. */
    private final Object[] locks = new Object[LOCK_STRIPES];

    @Inject
    public ElbV2LoadBalancerAddresses(EmulatorConfig config, Ec2Service ec2Service, RegionResolver regionResolver,
                                      ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                      DockerHostResolver dockerHostResolver, StorageFactory storageFactory,
                                      SecurityGroupFirewallManager firewallManager,
                                      DockerBridgeAddress dockerBridgeAddress) {
        this(config, regionResolver, dockerHostResolver, ec2Service, containerBuilder, lifecycleManager,
                VpcAddressRelays.Placements.stored(storageFactory.create("elbv2", "elbv2-node-relays.json",
                        new TypeReference<Map<String, VpcAddressRelays.Placement>>() {})),
                VpcAddressRelayRoutes.of(config, ec2Service, firewallManager, dockerBridgeAddress));
    }

    private ElbV2LoadBalancerAddresses(EmulatorConfig config, RegionResolver regionResolver,
                                       DockerHostResolver dockerHostResolver, Ec2Service ec2Service,
                                       ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                       VpcAddressRelays.Placements placements, VpcAddressRelayRoutes routes) {
        this(config, regionResolver, dockerHostResolver, new VpcAddressRelays(
                new VpcContainerLeases(ec2Service, "ELBv2", lifecycleManager::getDockerClient),
                containerBuilder, lifecycleManager, config, SERVICE, config.services().ec2().socatImage(), null,
                placements, routes), placements);
    }

    ElbV2LoadBalancerAddresses(EmulatorConfig config, RegionResolver regionResolver,
                               DockerHostResolver dockerHostResolver, VpcAddressRelays relays,
                               VpcAddressRelays.Placements placements) {
        this.config = config;
        this.regionResolver = regionResolver;
        this.dockerHostResolver = dockerHostResolver;
        this.relays = relays;
        this.placements = placements;
        for (int i = 0; i < LOCK_STRIPES; i++) {
            locks[i] = new Object();
        }
    }

    /**
     * Stops programming the relays' routes as Floci shuts down; a reset keeps them, as its relays are served again.
     */
    @Override
    public void beginShutdown() {
        relays.close();
    }

    /** As {@link #beginShutdown}, should the shutdown teardown not have run. */
    @PreDestroy
    void close() {
        relays.close();
    }

    /** Whether load balancers get addresses in their VPC: the setting on, outside mock mode, with Docker-backed VPCs. */
    public boolean enabled() {
        return config.services().elbv2().addressesInVpc() && !config.services().elbv2().mock()
                && config.services().ec2().vpcNetworks().enabled() && !config.services().ec2().mock();
    }

    /**
     * Whether the load balancer has nodes in its VPC: an Application or a Network Load Balancer, with addresses in
     * the VPC on. A Gateway Load Balancer's GENEVE listeners carry no traffic in Floci, so it has none.
     */
    public boolean inVpc(LoadBalancer lb) {
        return enabled() && lb.getType() != null && TYPES_IN_VPC.contains(lb.getType());
    }

    /** The lock one load balancer's nodes change under: a serve and a removal of its nodes never interleave. */
    Object lock(String loadBalancerArn) {
        return locks[Math.floorMod(loadBalancerArn.hashCode(), LOCK_STRIPES)];
    }

    /** The relay id of the load balancer's node in {@code subnetId}, valid in a Docker name. */
    static String relayId(String loadBalancerArn, String subnetId) {
        return Digests.sha256Hex((loadBalancerArn + "\n" + subnetId).getBytes(StandardCharsets.UTF_8))
                .substring(0, RELAY_ID_LENGTH);
    }

    /**
     * Serves each of the load balancer's nodes at its address in its subnet, listening on every port of
     * {@code forwards}, and records the address on the node's Availability Zone entry: the one it held before when
     * the subnet still has it. A node that cannot be served, as when its subnet has no address to give, is logged
     * and keeps no address, and the next change to the load balancer, or a restart, tries again.
     *
     * @return whether a node's address changed, which the caller keeps
     */
    boolean serve(LoadBalancer lb, String accountId, String region, List<VpcAddressRelays.Forward> forwards) {
        boolean changed = false;
        for (AvailabilityZone zone : lb.getAvailabilityZones()) {
            if (zone.getSubnetId() == null) {
                continue;
            }
            VpcAddressRelays.Relay relay = new VpcAddressRelays.Relay(
                    relayId(lb.getLoadBalancerArn(), zone.getSubnetId()), accountId, region, lb.getVpcId(),
                    zone.getSubnetId(), forwards, relayTarget(),
                    "Load balancer " + lb.getLoadBalancerName() + " in " + zone.getZoneName());
            try {
                String address = relays.serve(relay, zone.getNodeAddress());
                if (!address.equals(zone.getNodeAddress())) {
                    zone.setNodeAddress(address);
                    changed = true;
                }
            } catch (RuntimeException e) {
                LOG.warnv(e, "{0} has no address in subnet {1} until a later change or restart serves it",
                        relay.name(), zone.getSubnetId());
            }
        }
        return changed;
    }

    // A relay reaches the listeners at Floci's address on the network it joins besides its VPC's, as EC2's instance
    // metadata reaches Floci: a listener's socket is Floci's own and isn't published, so a configured Docker host
    // override, which names Floci as other hosts reach it, doesn't lead there. The override, or the host alias, only
    // when Floci isn't on that network.
    private String relayTarget() {
        String network = relays.network().orElse(null);
        return dockerHostResolver.attachedAddressOn(network).orElseGet(() -> dockerHostResolver.resolveOn(network));
    }

    /**
     * Removes the relays of the load balancer's nodes in {@code subnetIds}, as the load balancer leaves those
     * subnets or goes. One Docker does not confirm removed stays tracked, holding its address and keeping the port
     * it forwards to from other listeners ({@link #targetsPort}), until Floci stops or a restart removes it.
     */
    void discard(String loadBalancerArn, Collection<String> subnetIds) {
        for (String subnetId : subnetIds) {
            String relayId = relayId(loadBalancerArn, subnetId);
            try {
                relays.stop(relayId);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Load balancer node relay {0} stays until Docker confirms it removed", relayId);
            }
        }
    }

    /**
     * The addresses the load balancer's nodes are served at now, in the order of its Availability Zones; with
     * {@code zoneName}, only that zone's node, as the node's own DNS name {@code <zone>.<name>} resolves.
     */
    List<String> addresses(LoadBalancer lb, String zoneName) {
        return lb.getAvailabilityZones().stream()
                .filter(zone -> zone.getSubnetId() != null
                        && (zoneName == null || zoneName.equalsIgnoreCase(zone.getZoneName())))
                .map(zone -> relays.address(relayId(lb.getLoadBalancerArn(), zone.getSubnetId())))
                .flatMap(Optional::stream)
                .toList();
    }

    /** The subnets {@code before} names that {@code after} does not. */
    static Set<String> subnetsLeft(List<AvailabilityZone> before, List<AvailabilityZone> after) {
        Set<String> kept = after.stream().map(AvailabilityZone::getSubnetId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        return before.stream().map(AvailabilityZone::getSubnetId)
                .filter(subnetId -> subnetId != null && !kept.contains(subnetId))
                .collect(Collectors.toSet());
    }

    /**
     * As Floci starts, takes up every relay an earlier Floci left ({@link VpcAddressRelays#recoverAll}): with the
     * setting on, or with relays written down from when it was, so a Floci that never served a node asks Docker
     * nothing.
     */
    void recoverRelays() {
        if (enabled() || !placements.all().isEmpty()) {
            relays.recoverAll();
        }
    }

    /** Whether a relay that may exist forwards to {@code port}, which no listener's own socket may take. */
    boolean targetsPort(int port) {
        return relays.targetsPort(port);
    }

    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        return relays.holdsSubnet(regionResolver.getAccountId(), region, subnetId);
    }

    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return relays.holdsVpc(regionResolver.getAccountId(), region, vpcId);
    }

    /** Programs the VPC routes of the load balancer nodes of the route table's VPC. */
    @Override
    public void onRouteTableUpdated(String region, RouteTable routeTable) {
        relays.routeTableUpdated(region, routeTable);
    }

    /** Programs the VPC routes of the load balancer nodes of the VPC, a target of whose routes changed. */
    @Override
    public void onVpcTargetsChanged(String accountId, String region, String vpcId) {
        relays.vpcChanged(accountId, region, vpcId);
    }

    @Override
    public void stopManagedContainers() {
        relays.stopAll();
    }

    /** No state of its own beyond the relays, which the teardown before the wipe removes. */
    @Override
    public void clear() {
    }

    /** Writes down again the relays a reset could not remove, whose placements the storage wipe took. */
    @Override
    public void afterReset() {
        relays.rewritePlacements();
    }
}
