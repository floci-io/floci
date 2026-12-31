package io.floci.aws.services.msk;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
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
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.NodeExporter;
import io.floci.aws.services.msk.model.OpenMonitoring;
import io.floci.aws.services.msk.model.Prometheus;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

/**
 * A cluster's brokers, by the DNS names MSK gives them, served in their VPC while its open monitoring has them run the
 * node exporter. As "MSK distributes the broker nodes evenly over the subnets that you specify" (MSK developer guide),
 * broker {@code n} is in the cluster's client subnets in turn, and as a broker is reached on its own address in its
 * subnet, a relay at an address of that subnet forwards {@value #NODE_EXPORTER_PORT}, where "Amazon MSK uses ... port
 * 11002 for the Node Exporter", to the cluster's broker on Floci's network, where its node exporter answers. Every
 * broker of a cluster is the one Redpanda broker Floci runs for it, so each relay reaches the same node exporter.
 *
 * <p>Floci's DNS server answers a served broker's name with its relay's address, and the cluster's own name, the
 * broker's without {@code b-<n>.}, with every served broker's, as the AMP user guide has a scraper find all brokers
 * through "the cluster's base DNS name". A relay's id follows from the cluster and the broker, so nothing is kept
 * beyond the relays' placements.
 */
@ApplicationScoped
public class MskBrokerAddresses implements VpcDependencyProvider, ContainerTeardown, Resettable,
        VpcRouteTableListener {

    static final String SERVICE = "msk-broker";
    /** "Amazon MSK uses port 11001 for the JMX Exporter and port 11002 for the Node Exporter" (MSK developer guide). */
    public static final int NODE_EXPORTER_PORT = 11002;
    private static final int RELAY_ID_LENGTH = 20;
    private static final int DNS_ID_LENGTH = 6;
    /** RFC 1035's limit on a label of a DNS name, in octets. */
    private static final int MAX_LABEL_OCTETS = 63;
    private static final String DNS_ID_CHARACTERS = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final int LOCK_STRIPES = 64;
    private static final Logger LOG = Logger.getLogger(MskBrokerAddresses.class);

    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final VpcAddressRelays relays;
    private final VpcAddressRelays.Placements placements;
    /** The relays behind each served name, lowercase: a broker's name has its own, the cluster's name every one. */
    private final Map<String, List<String>> relayIdsByHost = new ConcurrentHashMap<>();
    /** Locks by cluster, striped so they stay bounded: one cluster's brokers are served or discarded at a time. */
    private final Object[] locks = new Object[LOCK_STRIPES];

    @Inject
    public MskBrokerAddresses(EmulatorConfig config, Ec2Service ec2Service, RegionResolver regionResolver,
                              ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                              StorageFactory storageFactory, SecurityGroupFirewallManager firewallManager,
                              DockerBridgeAddress dockerBridgeAddress) {
        this(config, regionResolver, ec2Service, containerBuilder, lifecycleManager,
                VpcAddressRelays.Placements.stored(storageFactory.create("msk", "msk-broker-relays.json",
                        new TypeReference<Map<String, VpcAddressRelays.Placement>>() {})),
                VpcAddressRelayRoutes.of(config, ec2Service, firewallManager, dockerBridgeAddress));
    }

    private MskBrokerAddresses(EmulatorConfig config, RegionResolver regionResolver, Ec2Service ec2Service,
                               ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                               VpcAddressRelays.Placements placements, VpcAddressRelayRoutes routes) {
        // The relays join the network the brokers are on, where they reach a broker at its address.
        this(config, regionResolver, new VpcAddressRelays(
                new VpcContainerLeases(ec2Service, "MSK", lifecycleManager::getDockerClient),
                containerBuilder, lifecycleManager, config, SERVICE, config.services().ec2().socatImage(),
                config.docker().network().orElse(null), placements, routes), placements);
    }

    MskBrokerAddresses(EmulatorConfig config, RegionResolver regionResolver, VpcAddressRelays relays,
                       VpcAddressRelays.Placements placements) {
        this.config = config;
        this.regionResolver = regionResolver;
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

    /**
     * The cluster's own DNS name, {@code <clusterName>.<id>.c1.kafka.<region>.<dnsSuffix>}, which a broker's name
     * extends with {@code b-<n>.}. The MSK developer guide's names, such as
     * {@code b-1.myTestCluster.123z8u.c2.kafka.us-east-1.amazonaws.com}, give two clusters of one name different
     * ids, so the id follows from the cluster's ARN, six letters and digits as in those names, and stays the same
     * across restarts without being stored. No source says what the {@code c<d>} label stands for; Floci uses
     * {@code c1}. A cluster name may be 64 characters long, one more than a DNS label holds, so its label is the
     * name's first 63 octets; the id still tells two such clusters apart.
     */
    public static String clusterHost(MskCluster cluster) {
        String region = AwsArnUtils.parse(cluster.getClusterArn()).region();
        return nameLabel(cluster.getClusterName()) + "." + dnsId(cluster.getClusterArn()) + ".c1.kafka." + region
                + "." + AwsRegions.dnsSuffixFor(region);
    }

    /** The cluster name as a DNS label: as long a start of it as fits {@value #MAX_LABEL_OCTETS} octets. */
    static String nameLabel(String clusterName) {
        String label = clusterName;
        while (label.getBytes(StandardCharsets.UTF_8).length > MAX_LABEL_OCTETS) {
            label = label.substring(0, label.offsetByCodePoints(label.length(), -1));
        }
        return label;
    }

    /** Broker {@code brokerId}'s DNS name, {@code b-<brokerId>.} and its cluster's. */
    public static String brokerHost(MskCluster cluster, int brokerId) {
        return "b-" + brokerId + "." + clusterHost(cluster);
    }

    static String dnsId(String clusterArn) {
        byte[] digest = Digests.sha256(clusterArn.getBytes(StandardCharsets.UTF_8));
        StringBuilder id = new StringBuilder(DNS_ID_LENGTH);
        for (int i = 0; i < DNS_ID_LENGTH; i++) {
            id.append(DNS_ID_CHARACTERS.charAt(Math.floorMod(digest[i], DNS_ID_CHARACTERS.length())));
        }
        return id.toString();
    }

    /** The cluster's broker ids, 1 to its number of broker nodes, as its brokers' names count them. */
    public static List<Integer> brokerIds(MskCluster cluster) {
        return IntStream.rangeClosed(1, cluster.getNumberOfBrokerNodes()).boxed().toList();
    }

    /**
     * The client subnet broker {@code brokerId} is in: the cluster's client subnets in turn, as MSK distributes the
     * brokers evenly over them; null for a cluster that names none.
     */
    public static String subnetOf(MskCluster cluster, int brokerId) {
        List<String> subnets = cluster.getBrokerNodeGroupInfo() != null
                ? cluster.getBrokerNodeGroupInfo().getClientSubnets() : null;
        if (subnets == null || subnets.isEmpty()) {
            return null;
        }
        return subnets.get(Math.floorMod(brokerId - 1, subnets.size()));
    }

    /** The cluster's broker instance type, such as {@code kafka.m5.large}; null when it names none. */
    public static String instanceType(MskCluster cluster) {
        return cluster.getBrokerNodeGroupInfo() == null ? null : cluster.getBrokerNodeGroupInfo().getInstanceType();
    }

    /**
     * Whether the cluster's brokers are Express brokers, by their instance type: the MSK developer guide names Express
     * instance types {@code express.<size>}, such as {@code express.m7g.large}.
     */
    public static boolean expressBrokers(MskCluster cluster) {
        String instanceType = instanceType(cluster);
        return instanceType != null && instanceType.startsWith("express.");
    }

    /** Whether the cluster's open monitoring has its brokers run the node exporter. */
    public static boolean runsNodeExporter(MskCluster cluster) {
        NodeExporter nodeExporter = Optional.ofNullable(cluster.getOpenMonitoring())
                .map(OpenMonitoring::getPrometheus)
                .map(Prometheus::getNodeExporter)
                .orElse(null);
        return nodeExporter != null && Boolean.TRUE.equals(nodeExporter.getEnabledInBroker());
    }

    /** Whether brokers can be served in their VPC: outside mock mode, with Docker-backed VPC networks. */
    public boolean enabled() {
        return !config.services().msk().mock()
                && config.services().ec2().vpcNetworks().enabled() && !config.services().ec2().mock();
    }

    /** Whether the cluster's brokers are served in their VPC: they run the node exporter, in client subnets. */
    public boolean inVpc(MskCluster cluster) {
        return enabled() && runsNodeExporter(cluster) && subnetOf(cluster, 1) != null;
    }

    /**
     * Serves each broker of the cluster at an address of its subnet, relayed to the cluster's broker at
     * {@code brokerAddress} on Floci's network, and makes the names of those served known. A broker whose subnet has
     * no address to give is left out, and logged, as is one Docker does not serve.
     */
    public void serve(MskCluster cluster, String brokerAddress) {
        String region = AwsArnUtils.parse(cluster.getClusterArn()).region();
        String accountId = cluster.getAccountId() != null ? cluster.getAccountId()
                : AwsArnUtils.accountOrDefault(cluster.getClusterArn(), regionResolver.getAccountId());
        synchronized (lock(cluster.getClusterArn())) {
            List<String> served = new ArrayList<>();
            for (int brokerId : brokerIds(cluster)) {
                String relayId = relayId(cluster.getClusterArn(), brokerId);
                String name = "broker b-" + brokerId + " of cluster " + cluster.getClusterName();
                try {
                    relays.serve(new VpcAddressRelays.Relay(relayId, accountId, region, null,
                            subnetOf(cluster, brokerId), NODE_EXPORTER_PORT, brokerAddress, NODE_EXPORTER_PORT,
                            name), null);
                    relayIdsByHost.put(brokerHost(cluster, brokerId).toLowerCase(Locale.ROOT), List.of(relayId));
                    served.add(relayId);
                } catch (RuntimeException e) {
                    LOG.warnv(e, "MSK {0} is not served in its VPC", name);
                }
            }
            if (!served.isEmpty()) {
                relayIdsByHost.put(clusterHost(cluster).toLowerCase(Locale.ROOT), List.copyOf(served));
            }
        }
    }

    /**
     * Forgets the cluster's names and removes its brokers' relays, as the cluster goes. One Docker does not confirm
     * removed stays tracked, holding its address, until Floci stops or a restart removes it.
     */
    public void discard(MskCluster cluster) {
        synchronized (lock(cluster.getClusterArn())) {
            relayIdsByHost.remove(clusterHost(cluster).toLowerCase(Locale.ROOT));
            for (int brokerId : brokerIds(cluster)) {
                relayIdsByHost.remove(brokerHost(cluster, brokerId).toLowerCase(Locale.ROOT));
                String relayId = relayId(cluster.getClusterArn(), brokerId);
                try {
                    relays.stop(relayId);
                } catch (RuntimeException e) {
                    LOG.warnv(e, "MSK broker relay {0} stays until Docker confirms it removed", relayId);
                }
            }
        }
    }

    /** The address broker {@code brokerId} is served at in its subnet, while a relay serves it. */
    public Optional<String> address(MskCluster cluster, int brokerId) {
        return relays.address(relayId(cluster.getClusterArn(), brokerId));
    }

    /**
     * The addresses a served name resolves to, those of its brokers served now; empty when the name is no served
     * broker's or cluster's.
     *
     * @param host the name, without a trailing dot, in any case
     */
    Optional<List<String>> addresses(String host) {
        List<String> relayIds = relayIdsByHost.get(host.toLowerCase(Locale.ROOT));
        if (relayIds == null) {
            return Optional.empty();
        }
        return Optional.of(relayIds.stream().map(relays::address).flatMap(Optional::stream).toList());
    }

    static String relayId(String clusterArn, int brokerId) {
        return Digests.sha256Hex(clusterArn + "#" + brokerId).substring(0, RELAY_ID_LENGTH);
    }

    /**
     * As Floci starts, takes up every relay an earlier Floci left ({@link VpcAddressRelays#recoverAll}), whose
     * brokers it does not run again: those written down, and those Docker still runs that never were, as a Floci
     * stopped without persisted storage leaves them. Only when MSK is enabled and brokers can be served in their VPC,
     * or relays are written down from when they could, so a Floci that can serve none asks Docker nothing.
     */
    void recoverRelays() {
        if ((config.services().msk().enabled() && enabled()) || !placements.all().isEmpty()) {
            relays.recoverAll();
        }
    }

    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        return relays.holdsSubnet(regionResolver.getAccountId(), region, subnetId);
    }

    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return relays.holdsVpc(regionResolver.getAccountId(), region, vpcId);
    }

    /** Programs the VPC routes of the broker relays of the route table's VPC. */
    @Override
    public void onRouteTableUpdated(String region, RouteTable routeTable) {
        relays.routeTableUpdated(region, routeTable);
    }

    /** Programs the VPC routes of the broker relays of the VPC, a target of whose routes changed. */
    @Override
    public void onVpcTargetsChanged(String accountId, String region, String vpcId) {
        relays.vpcChanged(accountId, region, vpcId);
    }

    @Override
    public void stopManagedContainers() {
        relays.stopAll();
        relayIdsByHost.clear();
    }

    /** Forgets every name, as the clusters go with the wipe; the teardown before it removed the relays. */
    @Override
    public void clear() {
        relayIdsByHost.clear();
    }

    /** Writes down again the relays a reset could not remove, whose placements the storage wipe took. */
    @Override
    public void afterReset() {
        relays.rewritePlacements();
    }

    private Object lock(String clusterArn) {
        return locks[Math.floorMod(clusterArn.hashCode(), LOCK_STRIPES)];
    }
}
