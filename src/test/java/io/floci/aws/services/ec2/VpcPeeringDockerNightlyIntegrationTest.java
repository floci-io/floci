package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A VPC peering connection's router carries traffic between its two VPCs, across accounts and Regions, with the
 * sender's own address as its source, and nothing else: not from a third VPC peered with one of them (no edge-to-edge
 * routing), not from a container its routes weren't programmed into, and nothing once the connection is deleted, when
 * the route to it is a blackhole. A restarted Floci adopts the routers of the connections still active.
 *
 * <p>The VPCs, connections and routes are made through the EC2 API; the workloads are stand-ins on each VPC's Docker
 * network, each serving its client's address over HTTP, and given its subnet's routes as an EC2 instance is
 * ({@link VpcRoutes#resolve}, then {@link VpcRoutes#script} in its namespace).
 */
@QuarkusTest
@TestProfile(VpcPeeringDockerNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class VpcPeeringDockerNightlyIntegrationTest {

    /** Docker-backed VPC networks under a namespace of their own. */
    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.ec2.mock", "false",
                    "floci.services.ec2.vpc-networks.enabled", "true",
                    "floci.network.security-group-enforcement.enabled", "false",
                    "floci.docker.resource-namespace", "vpc-peering-it");
        }
    }

    private static final String REQUESTER = "000000000000";
    private static final String ACCEPTER = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String PEER_REGION = "eu-west-1";
    private static final String CIDR_A = "10.171.0.0/16";
    private static final String CIDR_B = "10.172.0.0/16";
    private static final String CIDR_C = "10.173.0.0/16";

    @TestHTTPResource("/")
    URI endpoint;
    @Inject EmulatorConfig config;
    @Inject Ec2Service ec2;
    @Inject VpcNetworkManager networks;
    @Inject SecurityGroupFirewallManager firewall;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject ContainerBuilder builder;
    @Inject DockerClient docker;

    /** A stand-in workload: its container, and where it is. */
    private record Workload(String containerId, String accountId, String region, String vpcId, String subnetId,
                            String address) {}

    @BeforeEach
    void requireLinuxDocker() {
        try {
            Assumptions.assumeTrue("linux".equalsIgnoreCase(docker.infoCmd().exec().getOsType()));
        } catch (Exception e) {
            Assumptions.abort("Docker daemon is unavailable");
        }
    }

    @Test
    void peeredVpcsReachEachOtherThroughTheirRouterOnly() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        List<Workload> workloads = new ArrayList<>();
        List<Runnable> cleanup = new ArrayList<>();
        Ec2Client requester = AwsTestClients.create(Ec2Client.builder(), REQUESTER, Region.of(REGION), endpoint);
        Ec2Client accepter = AwsTestClients.create(Ec2Client.builder(), ACCEPTER, Region.of(PEER_REGION), endpoint);
        try {
            String vpcA = requester.createVpc(r -> r.cidrBlock(CIDR_A)).vpc().vpcId();
            cleanup.add(() -> requester.deleteVpc(r -> r.vpcId(vpcA)));
            String subnetA = requester.createSubnet(r -> r.vpcId(vpcA).cidrBlock("10.171.1.0/24")).subnet().subnetId();
            cleanup.add(() -> requester.deleteSubnet(r -> r.subnetId(subnetA)));
            String vpcB = accepter.createVpc(r -> r.cidrBlock(CIDR_B)).vpc().vpcId();
            cleanup.add(() -> accepter.deleteVpc(r -> r.vpcId(vpcB)));
            String subnetB = accepter.createSubnet(r -> r.vpcId(vpcB).cidrBlock("10.172.1.0/24")).subnet().subnetId();
            cleanup.add(() -> accepter.deleteSubnet(r -> r.subnetId(subnetB)));
            String vpcC = requester.createVpc(r -> r.cidrBlock(CIDR_C)).vpc().vpcId();
            cleanup.add(() -> requester.deleteVpc(r -> r.vpcId(vpcC)));
            String subnetC = requester.createSubnet(r -> r.vpcId(vpcC).cidrBlock("10.173.1.0/24")).subnet().subnetId();
            cleanup.add(() -> requester.deleteSubnet(r -> r.subnetId(subnetC)));

            // A and B across accounts and Regions, A and C in one account.
            String pcxAb = requester.createVpcPeeringConnection(r -> r.vpcId(vpcA).peerVpcId(vpcB)
                    .peerOwnerId(ACCEPTER).peerRegion(PEER_REGION)).vpcPeeringConnection().vpcPeeringConnectionId();
            accepter.acceptVpcPeeringConnection(r -> r.vpcPeeringConnectionId(pcxAb));
            String pcxAc = requester.createVpcPeeringConnection(r -> r.vpcId(vpcA).peerVpcId(vpcC))
                    .vpcPeeringConnection().vpcPeeringConnectionId();
            requester.acceptVpcPeeringConnection(r -> r.vpcPeeringConnectionId(pcxAc));

            String tableA = mainTable(requester, vpcA);
            requester.createRoute(r -> r.routeTableId(tableA).destinationCidrBlock(CIDR_B).vpcPeeringConnectionId(pcxAb));
            requester.createRoute(r -> r.routeTableId(tableA).destinationCidrBlock(CIDR_C).vpcPeeringConnectionId(pcxAc));
            String tableB = mainTable(accepter, vpcB);
            accepter.createRoute(r -> r.routeTableId(tableB).destinationCidrBlock(CIDR_A).vpcPeeringConnectionId(pcxAb));
            String tableC = mainTable(requester, vpcC);
            requester.createRoute(r -> r.routeTableId(tableC).destinationCidrBlock(CIDR_A).vpcPeeringConnectionId(pcxAc));
            // C's way to B through A's other peering, which AWS doesn't route (edge-to-edge).
            requester.createRoute(r -> r.routeTableId(tableC).destinationCidrBlock(CIDR_B).vpcPeeringConnectionId(pcxAc));
            ec2.awaitPeeringRouterUpdates();
            assertEquals(2, routers().size(), "one router per active connection");

            Workload a = workload("a-" + suffix, REQUESTER, REGION, vpcA, subnetA, workloads);
            Workload b = workload("b-" + suffix, ACCEPTER, PEER_REGION, vpcB, subnetB, workloads);
            Workload c = workload("c-" + suffix, REQUESTER, REGION, vpcC, subnetC, workloads);
            Workload unrouted = workload("u-" + suffix, REQUESTER, REGION, vpcA, subnetA, workloads);
            program(a);
            program(b);
            program(c);

            // Each side sees the other's own address: no NAT on the way.
            assertEquals(a.address(), seen(fetch(a, b)));
            assertEquals(b.address(), seen(fetch(b, a)));
            assertEquals(c.address(), seen(fetch(c, a)));
            // No transit through A, and no way without the routes.
            assertNotEquals(0, fetch(c, b).exitCode(), "C reached B through A's peering");
            assertNotEquals(0, fetch(unrouted, b).exitCode(), "a container without the route reached B");

            // Deleted, the connection has no router, and the route to it is a blackhole.
            requester.deleteVpcPeeringConnection(r -> r.vpcPeeringConnectionId(pcxAb));
            ec2.awaitPeeringRouterUpdates();
            assertEquals(List.of(pcxAc), routers());
            program(a);
            assertEquals("blackhole " + CIDR_B, run(a, "ip -4 route show " + CIDR_B).stdout().trim());
            // Its tunnel goes with it; the one to A and C's router stays.
            String routerAc = ec2.vpcPeeringRouterAddress(pcxAc, REQUESTER, REGION, vpcA).orElseThrow();
            assertEquals(VpcRoutes.tunnelDevice(routerAc),
                    run(a, "ip -o link | grep -o 'flp[0-9a-f]*'").stdout().trim());
            assertNotEquals(0, fetch(a, b).exitCode(), "A reached B after the connection was deleted");
            assertEquals(c.address(), seen(fetch(c, a)));

            // A restarted Floci adopts the router of the connection still active, at the addresses its routes use.
            VpcPeeringRouters restarted = new VpcPeeringRouters(config, docker, firewall, networks);
            restarted.retainOnly(Set.of(pcxAc));
            restarted.restoring(pcxAc, new VpcPeeringRouters.Side(REQUESTER, REGION, vpcA),
                    new VpcPeeringRouters.Side(REQUESTER, REGION, vpcC));
            assertEquals(Optional.of(routerAc), restarted.address(pcxAc, REQUESTER, REGION, vpcA),
                    "routes go through the running router before it is configured again");
            assertTrue(restarted.ensure(pcxAc, new VpcPeeringRouters.Side(REQUESTER, REGION, vpcA),
                    new VpcPeeringRouters.Side(REQUESTER, REGION, vpcC)));
            assertEquals(Optional.of(routerAc), restarted.address(pcxAc, REQUESTER, REGION, vpcA));
            assertEquals(List.of(pcxAc), routers());
            assertEquals(c.address(), seen(fetch(c, a)));

            requester.deleteVpcPeeringConnection(r -> r.vpcPeeringConnectionId(pcxAc));
            ec2.awaitPeeringRouterUpdates();
            assertEquals(List.of(), routers());
        } finally {
            // Subnets, then VPCs, each with its network, and the routers of the connections still active.
            workloads.forEach(workload -> lifecycle.removeIfExists(workload.containerId()));
            for (Runnable step : cleanup.reversed()) {
                try {
                    step.run();
                } catch (RuntimeException ignored) {
                    // Best effort: a step whose resource a failed assertion left half-made can't undo it, and what is
                    // left is in this test's resource namespace, so the other steps still run.
                }
            }
            requester.close();
            accepter.close();
        }
    }

    private static String mainTable(Ec2Client client, String vpcId) {
        return client.describeRouteTables(r -> r.filters(Filter.builder().name("vpc-id").values(vpcId).build(),
                        Filter.builder().name("association.main").values("true").build()))
                .routeTables().getFirst().routeTableId();
    }

    /** A container on {@code vpcId}'s network serving, at {@code /cgi-bin/addr} on port 8080, its client's address. */
    private Workload workload(String name, String accountId, String region, String vpcId, String subnetId,
                              List<Workload> workloads) {
        String containerId = lifecycle.createAndStart(builder.newContainer(TestImages.BUSYBOX)
                .withName("floci-pcx-it-" + name)
                .withEntrypoint(List.of("sh", "-c"))
                .withCmd(List.of("mkdir -p /www/cgi-bin"
                        + " && printf '#!/bin/sh\\necho Content-Type: text/plain\\necho\\necho $REMOTE_ADDR\\n'"
                        + " > /www/cgi-bin/addr && chmod +x /www/cgi-bin/addr && exec httpd -f -p 8080 -h /www"))
                .build()).containerId();
        String address = null;
        try {
            assertEquals(true, networks.attachContainer(accountId, region, vpcId, containerId));
            String network = networks.networkNameFor(accountId, region, vpcId).orElseThrow();
            address = docker.inspectContainerCmd(containerId).exec().getNetworkSettings().getNetworks().get(network)
                    .getIpAddress();
        } finally {
            workloads.add(new Workload(containerId, accountId, region, vpcId, subnetId, address));
        }
        return workloads.getLast();
    }

    /** Gives {@code workload} its subnet's routes, as an EC2 instance gets them. */
    private void program(Workload workload) {
        List<VpcRoutes.Entry> routes = RequestScopes.callAs(workload.accountId(), workload.region(),
                () -> VpcRoutes.resolve("test workload", workload.accountId(), workload.region(),
                        VpcRoutes.applicableTables(workload.vpcId(), List.of(workload.subnetId()),
                                ec2.describeRouteTables(workload.accountId(), workload.region(), List.of(),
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

    /** The connections this deployment's routers serve. */
    private List<String> routers() {
        return docker.listContainersCmd().withShowAll(true)
                .withLabelFilter(Map.of(ContainerStorageHelper.COMPONENT_LABEL, VpcPeeringRouters.COMPONENT))
                .exec().stream()
                .map(Container::getLabels)
                .filter(labels -> labels.get(VpcPeeringRouters.CONNECTION_LABEL) != null
                        && "vpc-peering-it".equals(labels.get("floci_namespace")))
                .map(labels -> labels.get(VpcPeeringRouters.CONNECTION_LABEL))
                .sorted()
                .toList();
    }
}
