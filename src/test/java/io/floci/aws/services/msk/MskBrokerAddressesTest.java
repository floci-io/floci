package io.floci.aws.services.msk;

import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcAddressRelays;
import io.floci.aws.services.ec2.VpcRelayFixture;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.msk.model.BrokerNodeGroupInfo;
import io.floci.aws.services.msk.model.JmxExporter;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.NodeExporter;
import io.floci.aws.services.msk.model.OpenMonitoring;
import io.floci.aws.services.msk.model.Prometheus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MskBrokerAddressesTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "eu-west-1";
    private static final String ARN = "arn:aws:kafka:eu-west-1:000000000000:cluster/orders/"
            + "6a7b1c2d-3e4f-4a5b-8c9d-0e1f2a3b4c5d-1";

    private Ec2Service ec2;
    private VpcRelayFixture fixture;
    private EmulatorConfig config;
    private MskBrokerAddresses addresses;

    @BeforeEach
    void setUp() {
        ec2 = mock(Ec2Service.class);
        fixture = new VpcRelayFixture(ec2);
        when(ec2.supplyWithSubnetReferencesHeld(anyString(), any()))
                .thenAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get());
        for (String subnetId : List.of("subnet-a", "subnet-b", "subnet-c")) {
            Subnet subnet = new Subnet();
            subnet.setSubnetId(subnetId);
            subnet.setVpcId("vpc-a");
            subnet.setCidrBlock("10.0.1.0/24");
            when(ec2.requireSubnet(REGION, subnetId)).thenReturn(subnet);
            when(ec2.describeSubnets(REGION, List.of(subnetId), Map.of())).thenReturn(List.of(subnet));
        }
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().msk().enabled()).thenReturn(true);
        when(config.services().msk().mock()).thenReturn(false);
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        when(config.services().ec2().mock()).thenReturn(false);
        addresses = new MskBrokerAddresses(config, new RegionResolver(REGION, ACCOUNT),
                fixture.relays(MskBrokerAddresses.SERVICE, null), fixture.placements);
    }

    // Catches: a broker name that is not the shape MSK gives it, or one two clusters of one name share.
    @Test
    void aBrokersNameIsItsIdOnItsClustersNameWhoseIdFollowsFromTheArn() {
        MskCluster cluster = cluster(ARN, 3, List.of("subnet-a"));
        String id = MskBrokerAddresses.dnsId(ARN);

        assertTrue(id.matches("[a-z0-9]{6}"), id);
        assertEquals("orders." + id + ".c1.kafka.eu-west-1.amazonaws.com", MskBrokerAddresses.clusterHost(cluster));
        assertEquals("b-2.orders." + id + ".c1.kafka.eu-west-1.amazonaws.com",
                MskBrokerAddresses.brokerHost(cluster, 2));
        assertEquals(id, MskBrokerAddresses.dnsId(ARN), "the same cluster keeps its name");
        assertNotEquals(id, MskBrokerAddresses.dnsId(ARN.replace("-1", "-2")), "another cluster named alike");
        MskCluster china = cluster("arn:aws-cn:kafka:cn-north-1:000000000000:cluster/orders/abc-1", 1, List.of());
        assertTrue(MskBrokerAddresses.brokerHost(china, 1).endsWith(".c1.kafka.cn-north-1.amazonaws.com.cn"));
    }

    // Catches: brokers piled into one subnet instead of spread evenly over the cluster's client subnets.
    @Test
    void brokersAreInTheClientSubnetsInTurn() {
        MskCluster cluster = cluster(ARN, 4, List.of("subnet-a", "subnet-b"));

        assertEquals(List.of(1, 2, 3, 4), MskBrokerAddresses.brokerIds(cluster));
        assertEquals(List.of("subnet-a", "subnet-b", "subnet-a", "subnet-b"),
                MskBrokerAddresses.brokerIds(cluster).stream()
                        .map(brokerId -> MskBrokerAddresses.subnetOf(cluster, brokerId)).toList());
        assertNull(MskBrokerAddresses.subnetOf(cluster(ARN, 1, List.of()), 1));
    }

    // Catches: a served broker that its name does not reach, or a relay sending its node exporter port elsewhere.
    @Test
    void eachServedBrokerAnswersItsNameAndTheClustersNameAnswersEveryOne() {
        MskCluster cluster = cluster(ARN, 3, List.of("subnet-a", "subnet-b", "subnet-c"));

        addresses.serve(cluster, "172.17.0.4");

        assertEquals(Optional.of(List.of("10.0.1.20")),
                addresses.addresses(MskBrokerAddresses.brokerHost(cluster, 1)));
        assertEquals(Optional.of(List.of("10.0.1.22")),
                addresses.addresses(MskBrokerAddresses.brokerHost(cluster, 3).toUpperCase()));
        assertEquals(Optional.of(List.of("10.0.1.20", "10.0.1.21", "10.0.1.22")),
                addresses.addresses(MskBrokerAddresses.clusterHost(cluster)));
        assertEquals(Optional.of("10.0.1.21"), addresses.address(cluster, 2));
        VpcAddressRelays.Relay relay = fixture.placements.all().stream().map(VpcAddressRelays.Placement::relay)
                .filter(candidate -> candidate.id().equals(MskBrokerAddresses.relayId(ARN, 2)))
                .findFirst().orElseThrow();
        assertEquals("subnet-b", relay.subnetId());
        assertEquals("172.17.0.4", relay.targetHost());
        assertEquals(List.of(new VpcAddressRelays.Forward(11002, 11002)), relay.forwards());
        assertTrue(addresses.addresses("b-1.other.abcdef.c1.kafka.eu-west-1.amazonaws.com").isEmpty());
    }

    // Catches: a broker whose subnet is full taking its cluster's other brokers down with it.
    @Test
    void aBrokerWhoseSubnetHasNoAddressIsLeftOutAndTheOthersAreServed() {
        when(ec2.allocateVpcPrivateIp(anyString(), anyString(), eq("subnet-b"))).thenReturn(Optional.empty());
        MskCluster cluster = cluster(ARN, 2, List.of("subnet-a", "subnet-b"));

        addresses.serve(cluster, "172.17.0.4");

        assertEquals(Optional.of("10.0.1.20"), addresses.address(cluster, 1));
        assertTrue(addresses.address(cluster, 2).isEmpty());
        assertTrue(addresses.addresses(MskBrokerAddresses.brokerHost(cluster, 2)).isEmpty());
        assertEquals(Optional.of(List.of("10.0.1.20")), addresses.addresses(MskBrokerAddresses.clusterHost(cluster)));
    }

    // Catches: a deleted cluster's relays left holding their addresses, or its names still answered.
    @Test
    void aDiscardedClusterRemovesItsRelaysAndForgetsItsNames() {
        MskCluster cluster = cluster(ARN, 2, List.of("subnet-a", "subnet-b"));
        addresses.serve(cluster, "172.17.0.4");

        addresses.discard(cluster);

        assertTrue(fixture.present.isEmpty());
        assertTrue(fixture.leased.isEmpty());
        assertTrue(fixture.placements.all().isEmpty());
        assertTrue(addresses.addresses(MskBrokerAddresses.clusterHost(cluster)).isEmpty());
        assertTrue(addresses.addresses(MskBrokerAddresses.brokerHost(cluster, 1)).isEmpty());
    }

    // Catches: relays started for a cluster with no node exporter to reach, or none in a client subnet.
    @Test
    void onlyAClusterWhoseOpenMonitoringRunsTheNodeExporterInClientSubnetsIsServedInItsVpc() {
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));
        assertTrue(addresses.inVpc(cluster));

        cluster.getOpenMonitoring().getPrometheus().getNodeExporter().setEnabledInBroker(false);
        JmxExporter jmx = new JmxExporter();
        jmx.setEnabledInBroker(true);
        cluster.getOpenMonitoring().getPrometheus().setJmxExporter(jmx);
        assertFalse(addresses.inVpc(cluster), "Floci serves no JMX exporter");
        cluster.setOpenMonitoring(null);
        assertFalse(addresses.inVpc(cluster));
        assertFalse(addresses.inVpc(cluster(ARN, 1, List.of())), "no client subnet");

        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(false);
        assertFalse(addresses.inVpc(cluster(ARN, 1, List.of("subnet-a"))), "no Docker-backed VPC networks");
    }

    // Catches: a 64-character cluster name, which MSK accepts, giving its brokers a name no DNS query can carry.
    @Test
    void aClusterNameLongerThanADnsLabelIsCutToOne() {
        String name = "a".repeat(64);
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));
        cluster.setClusterName(name);

        assertEquals("a".repeat(63) + "." + MskBrokerAddresses.dnsId(ARN) + ".c1.kafka.eu-west-1.amazonaws.com",
                MskBrokerAddresses.clusterHost(cluster));
        assertEquals("orders", MskBrokerAddresses.nameLabel("orders"));
        assertEquals("é".repeat(31), MskBrokerAddresses.nameLabel("é".repeat(32)), "two octets a character");
    }

    // Catches: relays an earlier Floci left holding their addresses: one written down, and one Docker still runs that
    // never was, as a Floci without persisted storage leaves; and a Floci that can serve no broker asking Docker.
    @Test
    void aStartTakesUpTheRelaysAnEarlierFlociLeft() {
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(false);
        addresses.recoverRelays();
        verifyNoInteractions(fixture.docker);

        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        Container survivor = mock(Container.class);
        when(survivor.getId()).thenReturn("survivor");
        when(survivor.getLabels()).thenReturn(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, "never-written"));
        when(fixture.docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(survivor));
        addresses.recoverRelays();
        verify(fixture.lifecycleManager).removeIfExists("survivor");

        addresses.serve(cluster(ARN, 1, List.of("subnet-a")), "172.17.0.4");
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(false);
        MskBrokerAddresses restarted = new MskBrokerAddresses(config, new RegionResolver(REGION, ACCOUNT),
                fixture.relays(MskBrokerAddresses.SERVICE, null), fixture.placements);
        restarted.recoverRelays();

        String relayId = MskBrokerAddresses.relayId(ARN, 1);
        // Once as it was first served, to clear its name, and once as the restart takes it up.
        verify(fixture.lifecycleManager, times(2))
                .removeIfExistsStrict(argThat((String name) -> name.contains(relayId)));
        assertTrue(fixture.placements.all().isEmpty(), "the written-down relay is taken up");
    }

    // Catches: a disabled MSK listing Docker's containers at startup, with no relay of its own to take up.
    @Test
    void aDisabledMskWithNoRelayWrittenDownLeavesDockerAlone() {
        when(config.services().msk().enabled()).thenReturn(false);

        addresses.recoverRelays();

        verifyNoInteractions(fixture.docker);
    }

    // Catches: a relay written down while MSK was enabled holding its address for as long as MSK is disabled.
    @Test
    void aDisabledMskTakesUpTheRelaysWrittenDown() {
        addresses.serve(cluster(ARN, 1, List.of("subnet-a")), "172.17.0.4");
        assertFalse(fixture.placements.all().isEmpty(), "the relay is written down");
        when(config.services().msk().enabled()).thenReturn(false);
        MskBrokerAddresses restarted = new MskBrokerAddresses(config, new RegionResolver(REGION, ACCOUNT),
                fixture.relays(MskBrokerAddresses.SERVICE, null), fixture.placements);

        restarted.recoverRelays();

        assertTrue(fixture.placements.all().isEmpty(), "the written-down relay is taken up");
    }

    /** Open monitoring that has the brokers run the node exporter. */
    static OpenMonitoring nodeExporterInBroker() {
        NodeExporter nodeExporter = new NodeExporter();
        nodeExporter.setEnabledInBroker(true);
        Prometheus prometheus = new Prometheus();
        prometheus.setNodeExporter(nodeExporter);
        OpenMonitoring openMonitoring = new OpenMonitoring();
        openMonitoring.setPrometheus(prometheus);
        return openMonitoring;
    }

    private static MskCluster cluster(String arn, int brokers, List<String> clientSubnets) {
        MskCluster cluster = new MskCluster(arn, "orders", "3.6.0");
        cluster.setNumberOfBrokerNodes(brokers);
        cluster.setAccountId(ACCOUNT);
        BrokerNodeGroupInfo brokerNodeGroupInfo = new BrokerNodeGroupInfo();
        brokerNodeGroupInfo.setClientSubnets(clientSubnets);
        cluster.setBrokerNodeGroupInfo(brokerNodeGroupInfo);
        cluster.setOpenMonitoring(nodeExporterInBroker());
        return cluster;
    }
}
