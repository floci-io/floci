package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.VpcWorkloads;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.TransitGateway;
import software.amazon.awssdk.services.ram.RamClient;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * A transit gateway's router carries traffic between its attached VPCs as its route tables say, with the sender's own
 * address as its source: A and B, associated with the default table and propagating into it, reach each other, B from
 * another account through a RAM share; C, associated with a table whose only route is a static one to A, reaches A but
 * not B. A static route turned blackhole, and a disassociation, cut C off; once the gateway is gone, so is its router.
 * Two gateways of two accounts in two Regions, peered, carry traffic between their VPCs once each side has associated
 * the peering and routes to it.
 *
 * <p>The VPCs, the gateway and the routes are made through the EC2 API; the workloads are stand-ins on each VPC's
 * Docker network, each serving its client's address over HTTP, and given its subnet's routes as an EC2 instance is
 * ({@link VpcRoutes#resolve}, then {@link VpcRoutes#script} in its namespace).
 */
@QuarkusTest
@TestProfile(TransitGatewayDockerNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class TransitGatewayDockerNightlyIntegrationTest {

    private static final Logger LOG = Logger.getLogger(TransitGatewayDockerNightlyIntegrationTest.class);

    /** Docker-backed VPC networks under a namespace of their own. */
    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.ec2.mock", "false",
                    "floci.services.ec2.vpc-networks.enabled", "true",
                    "floci.network.security-group-enforcement.enabled", "false",
                    "floci.docker.resource-namespace", "tgw-it");
        }
    }

    private static final String OWNER = "000000000000";
    private static final String CONSUMER = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String CIDR_A = "10.181.0.0/16";
    private static final String CIDR_B = "10.182.0.0/16";
    private static final String CIDR_C = "10.183.0.0/16";
    private static final String PEER_REGION = "eu-west-1";
    private static final String CIDR_HUB = "10.184.0.0/16";
    private static final String CIDR_SPOKE = "10.185.0.0/16";

    @TestHTTPResource("/")
    URI endpoint;
    @Inject Ec2Service ec2;
    @Inject VpcNetworkManager networks;
    @Inject SecurityGroupFirewallManager firewall;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject ContainerBuilder builder;
    @Inject DockerClient docker;

    @BeforeEach
    void requireLinuxDocker() {
        DockerAvailability.assumeLinuxDocker(docker);
    }

    @Test
    void attachedVpcsReachEachOtherAsTheRouteTablesSay() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        VpcWorkloads workloads = new VpcWorkloads(ec2, networks, firewall, lifecycle, builder, docker, "floci-tgw-it-",
                "tgw-it");
        List<Runnable> cleanup = new ArrayList<>();
        Ec2Client owner = AwsTestClients.create(Ec2Client.builder(), OWNER, Region.of(REGION), endpoint);
        Ec2Client consumer = AwsTestClients.create(Ec2Client.builder(), CONSUMER, Region.of(REGION), endpoint);
        RamClient ownerRam = AwsTestClients.create(RamClient.builder(), OWNER, Region.of(REGION), endpoint);
        RamClient consumerRam = AwsTestClients.create(RamClient.builder(), CONSUMER, Region.of(REGION), endpoint);
        try {
            String vpcA = owner.createVpc(r -> r.cidrBlock(CIDR_A)).vpc().vpcId();
            cleanup.add(() -> owner.deleteVpc(r -> r.vpcId(vpcA)));
            String subnetA = owner.createSubnet(r -> r.vpcId(vpcA).cidrBlock("10.181.1.0/24")).subnet().subnetId();
            cleanup.add(() -> owner.deleteSubnet(r -> r.subnetId(subnetA)));
            String vpcB = consumer.createVpc(r -> r.cidrBlock(CIDR_B)).vpc().vpcId();
            cleanup.add(() -> consumer.deleteVpc(r -> r.vpcId(vpcB)));
            String subnetB = consumer.createSubnet(r -> r.vpcId(vpcB).cidrBlock("10.182.1.0/24")).subnet().subnetId();
            cleanup.add(() -> consumer.deleteSubnet(r -> r.subnetId(subnetB)));
            String vpcC = owner.createVpc(r -> r.cidrBlock(CIDR_C)).vpc().vpcId();
            cleanup.add(() -> owner.deleteVpc(r -> r.vpcId(vpcC)));
            String subnetC = owner.createSubnet(r -> r.vpcId(vpcC).cidrBlock("10.183.1.0/24")).subnet().subnetId();
            cleanup.add(() -> owner.deleteSubnet(r -> r.subnetId(subnetC)));

            TransitGateway gateway = owner.createTransitGateway(r -> r.description("tgw-it-" + suffix))
                    .transitGateway();
            String tgw = gateway.transitGatewayId();
            cleanup.add(() -> owner.deleteTransitGateway(r -> r.transitGatewayId(tgw)));
            String shared = ownerRam.createResourceShare(r -> r.name("tgw-it-" + suffix).principals(CONSUMER)
                    .resourceArns(gateway.transitGatewayArn()).allowExternalPrincipals(true))
                    .resourceShare().resourceShareArn();
            cleanup.add(() -> ownerRam.deleteResourceShare(r -> r.resourceShareArn(shared)));
            String invitation = consumerRam.getResourceShareInvitations(r -> r.resourceShareArns(shared))
                    .resourceShareInvitations().getFirst().resourceShareInvitationArn();
            consumerRam.acceptResourceShareInvitation(r -> r.resourceShareInvitationArn(invitation));

            // A and B on the default table, propagating into it; B from the consumer's account.
            String attachA = attach(owner, tgw, vpcA, subnetA, cleanup);
            String attachB = attach(consumer, tgw, vpcB, subnetB, cleanup);
            // Another account's VPC waits for the gateway's owner to accept it, and isn't routed until then.
            assertEquals(List.of(attachA), ec2.transitGatewayTopology(REGION, tgw).orElseThrow().attachments()
                    .stream().map(TransitGatewayRouters.Attachment::attachmentId).toList());
            owner.acceptTransitGatewayVpcAttachment(r -> r.transitGatewayAttachmentId(attachB));
            String attachC = attach(owner, tgw, vpcC, subnetC, cleanup);
            String rt1 = gateway.options().associationDefaultRouteTableId();
            // C on a table of its own, whose only route is to A; it still propagates into the default one, which
            // A's answers take.
            String rt2 = owner.createTransitGatewayRouteTable(r -> r.transitGatewayId(tgw))
                    .transitGatewayRouteTable().transitGatewayRouteTableId();
            cleanup.add(() -> owner.deleteTransitGatewayRouteTable(r -> r.transitGatewayRouteTableId(rt2)));
            owner.disassociateTransitGatewayRouteTable(r -> r.transitGatewayRouteTableId(rt1)
                    .transitGatewayAttachmentId(attachC));
            owner.associateTransitGatewayRouteTable(r -> r.transitGatewayRouteTableId(rt2)
                    .transitGatewayAttachmentId(attachC));
            cleanup.add(() -> owner.disassociateTransitGatewayRouteTable(r -> r.transitGatewayRouteTableId(rt2)
                    .transitGatewayAttachmentId(attachC)));
            owner.createTransitGatewayRoute(r -> r.transitGatewayRouteTableId(rt2).destinationCidrBlock(CIDR_A)
                    .transitGatewayAttachmentId(attachA));
            cleanup.add(() -> owner.deleteTransitGatewayRoute(r -> r.transitGatewayRouteTableId(rt2)
                    .destinationCidrBlock(CIDR_A)));

            route(owner, vpcA, CIDR_B, tgw);
            route(owner, vpcA, CIDR_C, tgw);
            route(consumer, vpcB, CIDR_A, tgw);
            route(owner, vpcC, CIDR_A, tgw);
            route(owner, vpcC, CIDR_B, tgw);
            ec2.awaitRouterUpdates();
            assertEquals(List.of(tgw), routers(workloads), "one router per gateway");

            VpcWorkloads.Workload a = workloads.start("a-" + suffix, OWNER, REGION, vpcA, subnetA);
            VpcWorkloads.Workload b = workloads.start("b-" + suffix, CONSUMER, REGION, vpcB, subnetB);
            VpcWorkloads.Workload c = workloads.start("c-" + suffix, OWNER, REGION, vpcC, subnetC);
            workloads.program(a);
            workloads.program(b);
            workloads.program(c);

            // Each side sees the other's own address: no NAT on the way.
            assertEquals(a.address(), VpcWorkloads.seen(workloads.fetch(a, b)));
            assertEquals(b.address(), VpcWorkloads.seen(workloads.fetch(b, a)));
            assertEquals(c.address(), VpcWorkloads.seen(workloads.fetch(c, a)));
            // C's table has no route to B.
            assertNotEquals(0, workloads.fetch(c, b).exitCode(), "C reached B without a route to it in its table");

            // A blackhole drops C's traffic to A.
            owner.replaceTransitGatewayRoute(r -> r.transitGatewayRouteTableId(rt2).destinationCidrBlock(CIDR_A)
                    .blackhole(true));
            ec2.awaitRouterUpdates();
            assertNotEquals(0, workloads.fetch(c, a).exitCode(), "C reached A through a blackhole");
            owner.replaceTransitGatewayRoute(r -> r.transitGatewayRouteTableId(rt2).destinationCidrBlock(CIDR_A)
                    .transitGatewayAttachmentId(attachA));
            ec2.awaitRouterUpdates();
            assertEquals(c.address(), VpcWorkloads.seen(workloads.fetch(c, a)));

            // Without an association, C's traffic goes nowhere.
            owner.disassociateTransitGatewayRouteTable(r -> r.transitGatewayRouteTableId(rt2)
                    .transitGatewayAttachmentId(attachC));
            ec2.awaitRouterUpdates();
            assertNotEquals(0, workloads.fetch(c, a).exitCode(), "C reached A without an association");
            assertEquals(a.address(), VpcWorkloads.seen(workloads.fetch(a, b)));

            // B's attachment deleted by its owner: B's route to the gateway stays, as a blackhole, and the router
            // leaves B's VPC.
            consumer.deleteTransitGatewayVpcAttachment(r -> r.transitGatewayAttachmentId(attachB));
            ec2.awaitRouterUpdates();
            workloads.program(b);
            assertEquals("blackhole " + CIDR_A, workloads.run(b, "ip -4 route show " + CIDR_A).stdout().trim());
            assertNotEquals(0, workloads.fetch(a, b).exitCode(), "A reached B after its attachment was deleted");
        } finally {
            // Attachments, routes and tables, then the gateway, subnets and VPCs, each with its network.
            workloads.removeAll();
            for (Runnable step : cleanup.reversed()) {
                try {
                    step.run();
                } catch (RuntimeException e) {
                    // Best effort: a step whose resource a failed assertion left half-made, or one deleted already,
                    // can't be undone, and what is left is in this test's resource namespace. Logged, so a leftover
                    // can be traced to its step.
                    LOG.warnv(e, "A cleanup step failed: {0}", e.getMessage());
                }
            }
            ec2.awaitRouterUpdates();
            assertEquals(List.of(), routers(workloads), "the deleted gateway's router is gone");
            owner.close();
            consumer.close();
            ownerRam.close();
            consumerRam.close();
        }
    }

    /**
     * The owner's gateway in us-east-1, with the hub VPC, peered with the consumer's in eu-west-1, with the spoke VPC:
     * nothing crosses until both sides have associated the peering and route to it; then each VPC reaches the other,
     * which sees its own address; one side's route gone cuts both ways (the answers can't come back); once the peering
     * is deleted, so are its link and both routers, each gateway left with one attachment.
     */
    @Test
    void peeredGatewaysCarryTrafficBetweenTheirVpcsAsBothSidesSay() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        VpcWorkloads workloads = new VpcWorkloads(ec2, networks, firewall, lifecycle, builder, docker, "floci-tgw-it-",
                "tgw-it");
        List<Runnable> cleanup = new ArrayList<>();
        Ec2Client owner = AwsTestClients.create(Ec2Client.builder(), OWNER, Region.of(REGION), endpoint);
        Ec2Client consumer = AwsTestClients.create(Ec2Client.builder(), CONSUMER, Region.of(PEER_REGION), endpoint);
        try {
            String hub = owner.createVpc(r -> r.cidrBlock(CIDR_HUB)).vpc().vpcId();
            cleanup.add(() -> owner.deleteVpc(r -> r.vpcId(hub)));
            String hubSubnet = owner.createSubnet(r -> r.vpcId(hub).cidrBlock("10.184.1.0/24")).subnet().subnetId();
            cleanup.add(() -> owner.deleteSubnet(r -> r.subnetId(hubSubnet)));
            String spoke = consumer.createVpc(r -> r.cidrBlock(CIDR_SPOKE)).vpc().vpcId();
            cleanup.add(() -> consumer.deleteVpc(r -> r.vpcId(spoke)));
            String spokeSubnet = consumer.createSubnet(r -> r.vpcId(spoke).cidrBlock("10.185.1.0/24")).subnet()
                    .subnetId();
            cleanup.add(() -> consumer.deleteSubnet(r -> r.subnetId(spokeSubnet)));

            TransitGateway hubGateway = owner.createTransitGateway(r -> r.description("tgw-it-hub-" + suffix))
                    .transitGateway();
            String hubTgw = hubGateway.transitGatewayId();
            cleanup.add(() -> owner.deleteTransitGateway(r -> r.transitGatewayId(hubTgw)));
            TransitGateway spokeGateway = consumer.createTransitGateway(r -> r.description("tgw-it-spoke-" + suffix))
                    .transitGateway();
            String spokeTgw = spokeGateway.transitGatewayId();
            cleanup.add(() -> consumer.deleteTransitGateway(r -> r.transitGatewayId(spokeTgw)));
            attach(owner, hubTgw, hub, hubSubnet, cleanup);
            attach(consumer, spokeTgw, spoke, spokeSubnet, cleanup);
            route(owner, hub, CIDR_SPOKE, hubTgw);
            route(consumer, spoke, CIDR_HUB, spokeTgw);

            String peering = owner.createTransitGatewayPeeringAttachment(r -> r.transitGatewayId(hubTgw)
                    .peerTransitGatewayId(spokeTgw).peerAccountId(CONSUMER).peerRegion(PEER_REGION))
                    .transitGatewayPeeringAttachment().transitGatewayAttachmentId();
            cleanup.add(() -> owner.deleteTransitGatewayPeeringAttachment(r -> r.transitGatewayAttachmentId(peering)));
            consumer.acceptTransitGatewayPeeringAttachment(r -> r.transitGatewayAttachmentId(peering));
            String hubTable = hubGateway.options().associationDefaultRouteTableId();
            String spokeTable = spokeGateway.options().associationDefaultRouteTableId();
            owner.associateTransitGatewayRouteTable(r -> r.transitGatewayRouteTableId(hubTable)
                    .transitGatewayAttachmentId(peering));
            consumer.associateTransitGatewayRouteTable(r -> r.transitGatewayRouteTableId(spokeTable)
                    .transitGatewayAttachmentId(peering));
            ec2.awaitRouterUpdates();
            assertEquals(Set.of(hubTgw, spokeTgw), Set.copyOf(routers(workloads)), "a router per peered gateway");

            VpcWorkloads.Workload a = workloads.start("hub-" + suffix, OWNER, REGION, hub, hubSubnet);
            VpcWorkloads.Workload b = workloads.start("spoke-" + suffix, CONSUMER, PEER_REGION, spoke, spokeSubnet);
            workloads.program(a);
            workloads.program(b);
            // No static route to the peering on either side yet.
            assertNotEquals(0, workloads.fetch(a, b).exitCode(), "the hub reached the spoke without routes");

            owner.createTransitGatewayRoute(r -> r.transitGatewayRouteTableId(hubTable).destinationCidrBlock(CIDR_SPOKE)
                    .transitGatewayAttachmentId(peering));
            consumer.createTransitGatewayRoute(r -> r.transitGatewayRouteTableId(spokeTable)
                    .destinationCidrBlock(CIDR_HUB).transitGatewayAttachmentId(peering));
            cleanup.add(() -> consumer.deleteTransitGatewayRoute(r -> r.transitGatewayRouteTableId(spokeTable)
                    .destinationCidrBlock(CIDR_HUB)));
            ec2.awaitRouterUpdates();
            assertEquals(a.address(), VpcWorkloads.seen(workloads.fetch(a, b)));
            assertEquals(b.address(), VpcWorkloads.seen(workloads.fetch(b, a)));

            // The hub's route to the spoke gone: neither reaches the other, as the spoke's answers can't come back.
            owner.deleteTransitGatewayRoute(r -> r.transitGatewayRouteTableId(hubTable)
                    .destinationCidrBlock(CIDR_SPOKE));
            ec2.awaitRouterUpdates();
            assertNotEquals(0, workloads.fetch(a, b).exitCode(), "the hub reached the spoke without its route");
            assertNotEquals(0, workloads.fetch(b, a).exitCode(), "the spoke's answers came back without a route");

            // Deleted: its link goes, and each gateway, left with one attachment, has no router.
            owner.deleteTransitGatewayPeeringAttachment(r -> r.transitGatewayAttachmentId(peering));
            ec2.awaitRouterUpdates();
            assertEquals(List.of(), routers(workloads), "the routers of gateways with one attachment each");
            assertEquals(List.of(), docker.listNetworksCmd().withFilter("label",
                    List.of(TransitGatewayPeeringLinks.ATTACHMENT_LABEL + "=" + peering)).exec(), "its link");
        } finally {
            workloads.removeAll();
            for (Runnable step : cleanup.reversed()) {
                try {
                    step.run();
                } catch (RuntimeException e) {
                    // Best effort, as above.
                    LOG.warnv(e, "A cleanup step failed: {0}", e.getMessage());
                }
            }
            ec2.awaitRouterUpdates();
            assertEquals(List.of(), routers(workloads), "the deleted gateways' routers are gone");
            owner.close();
            consumer.close();
        }
    }

    private static String attach(Ec2Client client, String tgw, String vpcId, String subnetId, List<Runnable> cleanup) {
        String attachment = client.createTransitGatewayVpcAttachment(r -> r.transitGatewayId(tgw).vpcId(vpcId)
                .subnetIds(subnetId)).transitGatewayVpcAttachment().transitGatewayAttachmentId();
        cleanup.add(() -> client.deleteTransitGatewayVpcAttachment(r -> r.transitGatewayAttachmentId(attachment)));
        return attachment;
    }

    /** Routes {@code destination} from {@code vpcId}'s main table to the gateway. */
    private static void route(Ec2Client client, String vpcId, String destination, String tgw) {
        String table = VpcWorkloads.mainTable(client, vpcId);
        client.createRoute(r -> r.routeTableId(table).destinationCidrBlock(destination).transitGatewayId(tgw));
    }

    /** The gateways this deployment's routers serve. */
    private static List<String> routers(VpcWorkloads workloads) {
        return workloads.routers(TransitGatewayRouters.COMPONENT, TransitGatewayRouters.GATEWAY_LABEL);
    }
}
