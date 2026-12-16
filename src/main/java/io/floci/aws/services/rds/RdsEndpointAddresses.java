package io.floci.aws.services.rds;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.ContainerTeardown;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.VpcAddressRelayRoutes;
import io.floci.aws.services.ec2.VpcAddressRelays;
import io.floci.aws.services.ec2.VpcContainerLeases;
import io.floci.aws.services.ec2.VpcDependencyProvider;
import io.floci.aws.services.ec2.VpcRouteTableListener;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbEndpoint;
import io.floci.aws.services.rds.model.DbInstance;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * DB instance endpoints served in their VPC, with {@code endpoints-in-vpc} on. As RDS places an instance in a subnet
 * of its DB subnet group, an instance's endpoint gets its own address in the subnet of its Availability Zone, where it
 * serves the Port it was created with, or its engine's default, under the name RDS gives it,
 * {@code <instance>.<identifier>.<region>.rds.<dnsSuffix>}. A relay at that address forwards each connection to the
 * instance's auth proxy, so IAM authentication, TLS and the master login work as they do on the proxy port, and two
 * instances can both serve 5432.
 *
 * <p>A DB cluster's instances are served the same way, on the cluster's port, and the cluster's endpoint names
 * resolve to them, as Aurora points its endpoints at its instances: the cluster endpoint at the writer, the reader
 * endpoint at a reader, and a custom endpoint at one of the instances it holds ({@link ClusterName}).
 *
 * <p>The endpoint keeps its relay id, subnet and address on the instance record: a restart serves it again at the
 * same address, and a blue/green switchover moves them with the endpoint, as it moves the proxy port. Without
 * Docker-backed VPC networks, in mock mode, or with the setting off, instances keep the proxy endpoint on Floci's
 * address.
 */
@ApplicationScoped
public class RdsEndpointAddresses implements VpcDependencyProvider, ContainerTeardown, Resettable,
        VpcRouteTableListener {

    static final String SERVICE = "rds-endpoint";
    private static final Logger LOG = Logger.getLogger(RdsEndpointAddresses.class);

    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final DockerHostResolver dockerHostResolver;
    private final VpcAddressRelays relays;
    /**
     * The relay id of each endpoint name Floci knows, lowercase: Floci's DNS server answers from it, an instance's
     * name staying known while it is stopped, until it is deleted or taken out of its VPC.
     */
    private final Map<String, String> relayIdsByHost = new ConcurrentHashMap<>();
    /** The endpoint names of each DB cluster in its VPC, lowercase, and the instances they resolve to. */
    private final Map<String, ClusterName> clusterNamesByHost = new ConcurrentHashMap<>();
    /** The resource whose listener each relay of an endpoint added to a DB proxy forwards to, by relay id. */
    private final Map<String, String> ownersByRelayId = new ConcurrentHashMap<>();

    /**
     * A DB cluster endpoint name and the instances it resolves to: one of {@code hosts}, at random among those served,
     * as Aurora's custom endpoints "distribute connections across instances passively, using DNS to return the IP
     * address of one of the instances randomly"; with none of them served, one of {@code otherwise}, as the reader
     * endpoint of a cluster with no available replica "connects to the primary instance" (Aurora user guide).
     *
     * @param clusterResourceId the cluster's {@code DbClusterResourceId}
     * @param hosts             the endpoint names of the instances, as {@link #endpoint} gives them
     * @param otherwise         the endpoint names of the instances to resolve to when none of {@code hosts} is served
     */
    public record ClusterName(String clusterResourceId, List<String> hosts, List<String> otherwise) {
    }

    @Inject
    public RdsEndpointAddresses(EmulatorConfig config, Ec2Service ec2Service, RegionResolver regionResolver,
                                ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                DockerHostResolver dockerHostResolver, StorageFactory storageFactory,
                                SecurityGroupFirewallManager firewallManager,
                                DockerBridgeAddress dockerBridgeAddress) {
        this(config, regionResolver, dockerHostResolver, new VpcAddressRelays(
                new VpcContainerLeases(ec2Service, "RDS endpoint", lifecycleManager::getDockerClient),
                containerBuilder, lifecycleManager, config, SERVICE, config.services().ec2().socatImage(),
                config.services().rds().dockerNetwork().orElse(null),
                VpcAddressRelays.Placements.stored(storageFactory.create("rds", "rds-endpoint-relays.json",
                        new TypeReference<Map<String, VpcAddressRelays.Placement>>() {})),
                VpcAddressRelayRoutes.of(config, ec2Service, firewallManager, dockerBridgeAddress)));
    }

    RdsEndpointAddresses(EmulatorConfig config, RegionResolver regionResolver, DockerHostResolver dockerHostResolver,
                         VpcAddressRelays relays) {
        this.config = config;
        this.regionResolver = regionResolver;
        this.dockerHostResolver = dockerHostResolver;
        this.relays = relays;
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

    /** Whether new endpoints go in their VPC: the setting on, outside mock mode, with Docker-backed VPC networks. */
    public boolean enabled() {
        return config.services().rds().endpointsInVpc() && !config.services().rds().mock()
                && config.services().ec2().vpcNetworks().enabled() && !config.services().ec2().mock();
    }

    /**
     * Gives a standalone instance an endpoint in its VPC, served in the subnet of its Availability Zone, or the
     * first subnet of its DB subnet group when none is in it. False, leaving the instance as it was, when endpoints
     * do not go in their VPC or the instance has no subnet.
     */
    public boolean assign(DbInstance instance) {
        String subnetId = enabled() ? subnetFor(instance) : null;
        if (subnetId == null) {
            return false;
        }
        instance.setVpcEndpointId(newRelayId());
        instance.setVpcEndpointSubnetId(subnetId);
        instance.setVpcEndpointAddress(null);
        return true;
    }

    /** A relay id no endpoint has, valid in a Docker name. */
    public static String newRelayId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }

    /**
     * Stops the relay of an endpoint that has moved on to another relay, as a move to another subnet does once the
     * new relay serves.
     *
     * @throws IllegalStateException when Docker does not confirm the relay removed
     */
    public void stopRelay(String relayId) {
        relays.stop(relayId);
    }

    /**
     * Takes an instance's endpoint out of its VPC: its relay goes, and with it the address and the name.
     *
     * @throws IllegalStateException when Docker does not confirm the relay removed; the instance is left as it was
     */
    public void unassign(DbInstance instance) {
        forget(instance);
        instance.setVpcEndpointId(null);
        instance.setVpcEndpointSubnetId(null);
        instance.setVpcEndpointAddress(null);
    }

    static String subnetFor(DbInstance instance) {
        Map<String, String> subnets = instance.getSubnetAvailabilityZones();
        if (subnets == null || subnets.isEmpty()) {
            return null;
        }
        return subnets.entrySet().stream()
                .filter(subnet -> Objects.equals(subnet.getValue(), instance.getAvailabilityZone()))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(subnets.keySet().iterator().next());
    }

    /** Whether the instance's endpoint is served in its VPC. */
    public static boolean inVpc(DbInstance instance) {
        return instance.getVpcEndpointId() != null;
    }

    /** The endpoint an instance in its VPC reports: its RDS name, and the port it serves. */
    public static DbEndpoint endpoint(DbInstance instance, String accountId, String region) {
        return new DbEndpoint(AwsEndpoints.rdsInstanceHost(instance.getDbInstanceIdentifier(), accountId, region),
                servedPort(instance));
    }

    /** The Port the instance was created with, or its engine's default. */
    public static int servedPort(DbInstance instance) {
        return instance.getRequestedPort() != null ? instance.getRequestedPort() : instance.getEngine().defaultPort();
    }

    /**
     * Whether a DB cluster's endpoints are in its VPC: endpoints go in their VPC and the cluster has a subnet for its
     * instances to be served in.
     */
    public boolean inVpc(DbCluster cluster) {
        return enabled() && cluster.getSubnetAvailabilityZones() != null
                && !cluster.getSubnetAvailabilityZones().isEmpty();
    }

    /** The cluster endpoint a DB cluster in its VPC reports: its RDS name, and the port its instances serve. */
    public static DbEndpoint clusterEndpoint(DbCluster cluster, String accountId, String region) {
        return new DbEndpoint(AwsEndpoints.rdsClusterEndpointHost(cluster.getDbClusterIdentifier(), "cluster",
                accountId, region), servedPort(cluster));
    }

    /** The reader endpoint a DB cluster in its VPC reports. */
    public static DbEndpoint readerEndpoint(DbCluster cluster, String accountId, String region) {
        return new DbEndpoint(AwsEndpoints.rdsClusterEndpointHost(cluster.getDbClusterIdentifier(), "cluster-ro",
                accountId, region), servedPort(cluster));
    }

    /** The name of a custom endpoint of a DB cluster in its VPC. */
    public static String customEndpointHost(String endpointId, String accountId, String region) {
        return AwsEndpoints.rdsClusterEndpointHost(endpointId, "cluster-custom", accountId, region);
    }

    /**
     * The port a DB cluster's instances serve: the Port it was created with, or its engine's default. An instance of
     * the cluster serves it too, as the API reference says an Aurora instance's port "is managed by the cluster".
     */
    public static int servedPort(DbCluster cluster) {
        return cluster.getRequestedPort() != null ? cluster.getRequestedPort() : cluster.getEngine().defaultPort();
    }

    /**
     * Serves the instance's endpoint at its address, relayed to its auth proxy on {@code proxyPort}, records the
     * address on the instance, the one it held before when the subnet still has it, and makes its name known.
     *
     * @throws IllegalStateException when the subnet has no address to give, or Docker does not confirm an earlier
     *                               relay of the endpoint removed
     */
    public void serve(DbInstance instance, String accountId, String region, int proxyPort) {
        removeStaleRelays(instance);
        String address = relays.serve(relay(instance, accountId, region, proxyPort), instance.getVpcEndpointAddress());
        instance.setVpcEndpointAddress(address);
        remember(instance, accountId, region);
    }

    /**
     * As Floci starts, takes up every relay an earlier Floci left: removed, or held with its address when Docker does
     * not confirm that ({@link VpcAddressRelays#recoverAll}).
     */
    public void recoverRelays() {
        relays.recoverAll();
    }

    /** Whether a relay that may exist forwards to the proxy port {@code port}, which no other database may get. */
    public boolean targetsPort(int port) {
        return relays.targetsPort(port);
    }

    private VpcAddressRelays.Relay relay(DbInstance instance, String accountId, String region, int proxyPort) {
        return new VpcAddressRelays.Relay(instance.getVpcEndpointId(), accountId, region, instance.getVpcId(),
                instance.getVpcEndpointSubnetId(), servedPort(instance), relayTarget(), proxyPort,
                "DB instance " + instance.getDbInstanceIdentifier());
    }

    // The relay reaches the proxy at Floci's address on the network it joins besides its VPC's, as RDS's database
    // containers on that network are reached.
    private String relayTarget() {
        return dockerHostResolver.resolveOn(relays.network().orElse(null));
    }

    /**
     * Serves an endpoint that is not an instance's, such as a DB proxy's, at an address of {@code subnetId} on
     * {@code port}, relayed to the Floci listener on {@code proxyPort}, and returns the address: {@code
     * preferredAddress}, the one it held before, when the subnet still has it.
     *
     * @param relayId the endpoint's relay id, from {@link #newRelayId}
     * @param name    the endpoint, for the log
     * @throws IllegalStateException as {@link #serve(DbInstance, String, String, int)} does
     */
    public String serve(String relayId, String accountId, String region, String vpcId, String subnetId, int port,
                        int proxyPort, String name, String preferredAddress) {
        return relays.serve(new VpcAddressRelays.Relay(relayId, accountId, region, vpcId, subnetId, port,
                relayTarget(), proxyPort, name), preferredAddress);
    }

    /**
     * Makes {@code host}, as {@link AwsEndpoints} gives it, the name of the endpoint the relay {@code relayId} serves,
     * in place of any name it had. The endpoint reaches the listener of {@code ownerResourceId}, such as a DB proxy,
     * so an IAM token generated for the name is good there ({@link #reaches}).
     */
    public void remember(String host, String relayId, String ownerResourceId) {
        relayIdsByHost.values().removeIf(relayId::equals);
        relayIdsByHost.put(host, relayId);
        ownersByRelayId.put(relayId, ownerResourceId);
    }

    /**
     * Forgets the name of the endpoint the relay {@code relayId} serves and removes the relay, as its endpoint goes.
     * One Docker does not confirm removed stays tracked, holding its address and keeping the port it forwards to from
     * other databases ({@link #targetsPort}), until Floci stops or a restart removes it.
     */
    public void discard(String relayId) {
        relayIdsByHost.values().removeIf(relayId::equals);
        ownersByRelayId.remove(relayId);
        try {
            relays.stop(relayId);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Relay {0} stays until Docker confirms it removed", relayId);
        }
    }

    /**
     * Makes the instance's endpoint name known under its identifier now, for one not served yet, such as a stopped
     * instance after a restart, or one whose identifier a blue/green switchover changed.
     */
    public void remember(DbInstance instance, String accountId, String region) {
        String id = instance.getVpcEndpointId();
        relayIdsByHost.values().removeIf(id::equals);
        relayIdsByHost.put(endpoint(instance, accountId, region).address().toLowerCase(Locale.ROOT), id);
    }

    /**
     * Stops serving the instance's endpoint; the record keeps its address for the next {@link #serve}, and its name
     * stays known.
     *
     * @throws IllegalStateException when Docker does not confirm the relay removed: it still serves, and a later stop
     *                               tries again
     */
    public void stop(DbInstance instance) {
        relays.stop(instance.getVpcEndpointId());
    }

    /**
     * Stops serving the instance's endpoint for good, as the instance goes: its relay, the relays it moved off, and
     * then its name.
     *
     * @throws IllegalStateException when Docker does not confirm one of the relays removed; the name stays known, and
     *                               the relays not removed stay with the instance
     */
    public void forget(DbInstance instance) {
        stop(instance);
        removeStaleRelays(instance);
        if (!instance.getStaleVpcEndpointIds().isEmpty()) {
            throw new IllegalStateException("Docker did not confirm the relays " + instance.getStaleVpcEndpointIds()
                    + " of DB instance " + instance.getDbInstanceIdentifier() + " removed");
        }
        String id = instance.getVpcEndpointId();
        relayIdsByHost.values().removeIf(id::equals);
    }

    /**
     * Removes the relays the instance's endpoint moved off, as a serve, a delete and a restart do. Those Docker does
     * not confirm removed stay with the instance for the next try.
     */
    public void removeStaleRelays(DbInstance instance) {
        instance.getStaleVpcEndpointIds().removeIf(relayId -> {
            try {
                relays.stop(relayId);
                return true;
            } catch (RuntimeException e) {
                LOG.warnv(e, "DB instance {0} keeps relay {1} until it can be removed",
                        instance.getDbInstanceIdentifier(), relayId);
                return false;
            }
        });
    }

    /** Whether a relay is tracked under {@code relayId}, one that serves or one whose start Docker left unclear. */
    public boolean tracks(String relayId) {
        return relays.address(relayId).isPresent();
    }

    /** Whether a relay serves the instance's endpoint now. */
    public boolean serving(DbInstance instance) {
        return relays.address(instance.getVpcEndpointId()).isPresent();
    }

    /**
     * Makes a DB cluster's endpoint names known, each resolving to the instances {@code names} gives it, in place of
     * the names it had before: adding or deleting an instance, a failover and a change to a custom endpoint route the
     * cluster's names again.
     *
     * @param names each name of the cluster, as {@link AwsEndpoints} gives it, and the instances it resolves to
     */
    public void route(String clusterResourceId, Map<String, ClusterName> names) {
        // The new names first, so a lookup between the two steps finds every name the cluster keeps.
        clusterNamesByHost.putAll(names);
        clusterNamesByHost.entrySet().removeIf(entry -> entry.getValue().clusterResourceId().equals(clusterResourceId)
                && !names.containsKey(entry.getKey()));
    }

    /** Forgets a DB cluster's endpoint names, as the cluster goes. */
    public void forgetCluster(String clusterResourceId) {
        clusterNamesByHost.values().removeIf(name -> name.clusterResourceId().equals(clusterResourceId));
    }

    /**
     * Whether {@code host} names an endpoint that reaches the listener of {@code resourceId}: one of the endpoint names
     * of the DB cluster of that resource id, which resolve to its instances, or the name of an endpoint added to the
     * DB proxy of that id. An IAM token generated for the name is good at the listener.
     */
    public boolean reaches(String resourceId, String host) {
        String lower = host.toLowerCase(Locale.ROOT);
        ClusterName name = clusterNamesByHost.get(lower);
        if (name != null) {
            return name.clusterResourceId().equals(resourceId);
        }
        String relayId = relayIdsByHost.get(lower);
        return relayId != null && resourceId.equals(ownersByRelayId.get(relayId));
    }

    /** Whether {@code host} is the name of an endpoint in its VPC Floci knows, served or stopped. */
    public boolean names(String host) {
        String lower = host.toLowerCase(Locale.ROOT);
        return relayIdsByHost.containsKey(lower) || clusterNamesByHost.containsKey(lower);
    }

    /**
     * The address the endpoint named {@code host} is served at now: an instance's own, or, for a DB cluster endpoint
     * name, that of one of the instances it resolves to. Empty while none of them is served, or when the name is
     * unknown.
     */
    public Optional<String> addressOf(String host) {
        String lower = host.toLowerCase(Locale.ROOT);
        ClusterName clusterName = clusterNamesByHost.get(lower);
        if (clusterName == null) {
            return relays.address(relayIdsByHost.get(lower));
        }
        Optional<String> address = anyServed(clusterName.hosts());
        return address.isPresent() ? address : anyServed(clusterName.otherwise());
    }

    private Optional<String> anyServed(List<String> hosts) {
        List<String> served = hosts.stream()
                .map(relayIdsByHost::get)
                .map(relays::address)
                .flatMap(Optional::stream)
                .toList();
        return served.isEmpty() ? Optional.empty()
                : Optional.of(served.get(ThreadLocalRandom.current().nextInt(served.size())));
    }

    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        return relays.holdsSubnet(regionResolver.getAccountId(), region, subnetId);
    }

    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return relays.holdsVpc(regionResolver.getAccountId(), region, vpcId);
    }

    /** Programs the VPC routes of the endpoints of the route table's VPC. */
    @Override
    public void onRouteTableUpdated(String region, RouteTable routeTable) {
        relays.routeTableUpdated(region, routeTable);
    }

    /** Programs the VPC routes of the endpoints of the VPC, a target of whose routes changed. */
    @Override
    public void onVpcTargetsChanged(String accountId, String region, String vpcId) {
        relays.vpcChanged(accountId, region, vpcId);
    }

    @Override
    public void stopManagedContainers() {
        relays.stopAll();
    }

    /** A reset wipes the instances, clusters and proxies whose names the index holds. */
    @Override
    public void clear() {
        relayIdsByHost.clear();
        clusterNamesByHost.clear();
        ownersByRelayId.clear();
    }

    /** Writes down again the relays a reset could not remove, whose placements the storage wipe took. */
    @Override
    public void afterReset() {
        relays.rewritePlacements();
    }
}
