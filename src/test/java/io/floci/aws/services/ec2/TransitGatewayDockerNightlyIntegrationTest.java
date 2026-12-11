package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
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
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.TransitGateway;
import software.amazon.awssdk.services.ram.RamClient;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * A transit gateway's router carries traffic between its attached VPCs as its route tables say, with the sender's own
 * address as its source: A and B, associated with the default table and propagating into it, reach each other, B from
 * another account through a RAM share; C, associated with a table whose only route is a static one to A, reaches A but
 * not B. A static route turned blackhole, and a disassociation, cut C off; once the gateway is gone, so is its router.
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

    @TestHTTPResource("/")
    URI endpoint;
    @Inject Ec2Service ec2;
    @Inject VpcNetworkManager networks;
    @Inject SecurityGroupFirewallManager firewall;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject ContainerBuilder builder;
    @Inject DockerClient docker;

    /** A stand-in workload: its container, and where it is. */
    private record Workload(String containerId, String accountId, String vpcId, String subnetId, String address) {}

    @BeforeEach
    void requireLinuxDocker() {
        DockerAvailability.assumeLinuxDocker(docker);
    }

    @Test
    void attachedVpcsReachEachOtherAsTheRouteTablesSay() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        List<Workload> workloads = new ArrayList<>();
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
            assertEquals(List.of(tgw), routers(), "one router per gateway");

            Workload a = workload("a-" + suffix, OWNER, vpcA, subnetA, workloads);
            Workload b = workload("b-" + suffix, CONSUMER, vpcB, subnetB, workloads);
            Workload c = workload("c-" + suffix, OWNER, vpcC, subnetC, workloads);
            program(a);
            program(b);
            program(c);

            // Each side sees the other's own address: no NAT on the way.
            assertEquals(a.address(), seen(fetch(a, b)));
            assertEquals(b.address(), seen(fetch(b, a)));
            assertEquals(c.address(), seen(fetch(c, a)));
            // C's table has no route to B.
            assertNotEquals(0, fetch(c, b).exitCode(), "C reached B without a route to it in its table");

            // A blackhole drops C's traffic to A.
            owner.replaceTransitGatewayRoute(r -> r.transitGatewayRouteTableId(rt2).destinationCidrBlock(CIDR_A)
                    .blackhole(true));
            ec2.awaitRouterUpdates();
            assertNotEquals(0, fetch(c, a).exitCode(), "C reached A through a blackhole");
            owner.replaceTransitGatewayRoute(r -> r.transitGatewayRouteTableId(rt2).destinationCidrBlock(CIDR_A)
                    .transitGatewayAttachmentId(attachA));
            ec2.awaitRouterUpdates();
            assertEquals(c.address(), seen(fetch(c, a)));

            // Without an association, C's traffic goes nowhere.
            owner.disassociateTransitGatewayRouteTable(r -> r.transitGatewayRouteTableId(rt2)
                    .transitGatewayAttachmentId(attachC));
            ec2.awaitRouterUpdates();
            assertNotEquals(0, fetch(c, a).exitCode(), "C reached A without an association");
            assertEquals(a.address(), seen(fetch(a, b)));

            // B's attachment deleted by its owner: B's route to the gateway stays, as a blackhole, and the router
            // leaves B's VPC.
            consumer.deleteTransitGatewayVpcAttachment(r -> r.transitGatewayAttachmentId(attachB));
            ec2.awaitRouterUpdates();
            program(b);
            assertEquals("blackhole " + CIDR_A, run(b, "ip -4 route show " + CIDR_A).stdout().trim());
            assertNotEquals(0, fetch(a, b).exitCode(), "A reached B after its attachment was deleted");
        } finally {
            // Attachments, routes and tables, then the gateway, subnets and VPCs, each with its network.
            workloads.forEach(workload -> lifecycle.removeIfExists(workload.containerId()));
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
            assertEquals(List.of(), routers(), "the deleted gateway's router is gone");
            owner.close();
            consumer.close();
            ownerRam.close();
            consumerRam.close();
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
        String table = client.describeRouteTables(r -> r.filters(Filter.builder().name("vpc-id").values(vpcId).build(),
                        Filter.builder().name("association.main").values("true").build()))
                .routeTables().getFirst().routeTableId();
        client.createRoute(r -> r.routeTableId(table).destinationCidrBlock(destination).transitGatewayId(tgw));
    }

    /** A container on {@code vpcId}'s network serving, at {@code /cgi-bin/addr} on port 8080, its client's address. */
    private Workload workload(String name, String accountId, String vpcId, String subnetId, List<Workload> workloads) {
        String containerId = lifecycle.createAndStart(builder.newContainer(TestImages.BUSYBOX)
                .withName("floci-tgw-it-" + name)
                .withEntrypoint(List.of("sh", "-c"))
                .withCmd(List.of("mkdir -p /www/cgi-bin"
                        + " && printf '#!/bin/sh\\necho Content-Type: text/plain\\necho\\necho $REMOTE_ADDR\\n'"
                        + " > /www/cgi-bin/addr && chmod +x /www/cgi-bin/addr && exec httpd -f -p 8080 -h /www"))
                .build()).containerId();
        String address = null;
        try {
            assertEquals(true, networks.attachContainer(accountId, REGION, vpcId, containerId));
            String network = networks.networkNameFor(accountId, REGION, vpcId).orElseThrow();
            address = docker.inspectContainerCmd(containerId).exec().getNetworkSettings().getNetworks().get(network)
                    .getIpAddress();
        } finally {
            workloads.add(new Workload(containerId, accountId, vpcId, subnetId, address));
        }
        return workloads.getLast();
    }

    /** Gives {@code workload} its subnet's routes, as an EC2 instance gets them. */
    private void program(Workload workload) {
        List<VpcRoutes.Entry> routes = RequestScopes.callAs(workload.accountId(), REGION,
                () -> VpcRoutes.resolve("test workload", workload.accountId(), REGION,
                        VpcRoutes.applicableTables(workload.vpcId(), List.of(workload.subnetId()),
                                ec2.describeRouteTables(workload.accountId(), REGION, List.of(),
                                        Map.of("vpc-id", List.of(workload.vpcId())))),
                        ec2, true));
        ContainerExec.Result result = firewall.runInNamespace(workload.containerId(),
                VpcRoutes.script(routes, List.of()), 60);
        assertEquals(0, result.exitCode(), result.summary());
    }

    private ContainerExec.Result fetch(Workload from, Workload to) {
        return run(from, "wget -q -T 5 -O - http://" + to.address() + ":8080/cgi-bin/addr");
    }

    /** The client address a workload answered with; its {@code httpd} writes an IPv4 one as IPv6-mapped. */
    private static String seen(ContainerExec.Result fetched) {
        assertEquals(0, fetched.exitCode(), fetched.summary());
        return fetched.stdout().trim().replaceAll("^\\[(::ffff:)?|]$", "");
    }

    private ContainerExec.Result run(Workload workload, String command) {
        return ContainerExec.run(docker, workload.containerId(), new String[]{"sh", "-c", command}, 30);
    }

    /** The gateways this deployment's routers serve. */
    private List<String> routers() {
        return docker.listContainersCmd().withShowAll(true)
                .withLabelFilter(Map.of(ContainerStorageHelper.COMPONENT_LABEL, TransitGatewayRouters.COMPONENT))
                .exec().stream()
                .map(Container::getLabels)
                .filter(labels -> labels.get(TransitGatewayRouters.GATEWAY_LABEL) != null
                        && "tgw-it".equals(labels.get("floci_namespace")))
                .map(labels -> labels.get(TransitGatewayRouters.GATEWAY_LABEL))
                .sorted()
                .toList();
    }
}
