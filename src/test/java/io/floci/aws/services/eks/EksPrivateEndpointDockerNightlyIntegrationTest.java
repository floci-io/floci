package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.VpcRouters;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterIdentity;
import io.floci.aws.services.eks.model.OidcIdentity;
import io.floci.aws.services.eks.model.ResourcesVpcConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksTestNode;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.TransitGateway;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A cluster with only private endpoint access, in VPC A, is reached from VPC B, peered with A or attached with it to
 * the same transit gateway, at port 443 of the address its endpoint's host name resolves to, with a certificate for
 * that name; a container of B without the route to the connection or the gateway doesn't reach it, and once private
 * access is off, neither does the one with it. It pulls k3s and runs a cluster, so it runs with the nightly checks.
 */
@QuarkusTest
@TestProfile(EksPrivateEndpointDockerNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class EksPrivateEndpointDockerNightlyIntegrationTest {

    /** Docker-backed VPC networks under a namespace of their own, and clusters run for real. */
    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.ec2.mock", "false",
                    "floci.services.ec2.vpc-networks.enabled", "true",
                    "floci.network.security-group-enforcement.enabled", "false",
                    "floci.services.eks.mock", "false",
                    "floci.docker.resource-namespace", "eks-private-it");
        }
    }

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String CLIENT_IMAGE = "alpine:3.21";
    private static final Duration API_SERVER_TIMEOUT = Duration.ofMinutes(4);

    @TestHTTPResource("/")
    URI endpoint;
    @Inject Ec2Service ec2;
    @Inject VpcNetworkManager networks;
    @Inject SecurityGroupFirewallManager firewall;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject ContainerBuilder builder;
    @Inject DockerClient docker;
    @Inject EksClusterManager eks;

    @BeforeEach
    void requireLinuxDocker() {
        DockerAvailability.assumeLinuxDocker(docker);
    }

    /**
     * Sets up what joins {@code vpcA} and {@code vpcB}, adding its cleanup to {@code cleanup}, and returns what to check
     * once B reaches the node, given what B's routed container gets from the node's API server.
     */
    @FunctionalInterface
    private interface Connector {
        Consumer<Supplier<String>> connect(Ec2Client client, String vpcA, String vpcB, List<String> subnets,
                                           List<Runnable> cleanup);
    }

    @Test
    void aPeeredVpcReachesAPrivateClustersApiServerAtItsEndpoint() throws Exception {
        reachesAPrivateCluster("10.174", "10.175", (client, vpcA, vpcB, subnets, cleanup) -> {
            String pcx = client.createVpcPeeringConnection(r -> r.vpcId(vpcA).peerVpcId(vpcB))
                    .vpcPeeringConnection().vpcPeeringConnectionId();
            cleanup.add(() -> client.deleteVpcPeeringConnection(r -> r.vpcPeeringConnectionId(pcx)));
            client.acceptVpcPeeringConnection(r -> r.vpcPeeringConnectionId(pcx));
            client.createRoute(r -> r.routeTableId(mainTable(client, vpcA)).destinationCidrBlock("10.175.0.0/16")
                    .vpcPeeringConnectionId(pcx));
            client.createRoute(r -> r.routeTableId(mainTable(client, vpcB)).destinationCidrBlock("10.174.0.0/16")
                    .vpcPeeringConnectionId(pcx));
            // The connection's router, which the cluster's routes to B go through, set up off the request thread.
            await("the connection's router").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(1))
                    .until(() -> ec2.vpcPeeringRouterAddress(pcx, ACCOUNT, REGION, vpcA).isPresent());
            return reach -> { };
        });
    }

    /**
     * Through a transit gateway both VPCs are attached to, associated with its default route table and propagating
     * into it: its route tables carry B's traffic to the node and the node's back, as the EKS endpoint check reads them.
     * A blackhole for A's block stops both the traffic and the carrying; once it is gone, the router carries again
     * only once it forwards again.
     */
    @Test
    void aVpcAttachedToTheSameTransitGatewayReachesAPrivateClustersApiServerAtItsEndpoint() throws Exception {
        reachesAPrivateCluster("10.176", "10.177", (client, vpcA, vpcB, subnets, cleanup) -> {
            TransitGateway created = client.createTransitGateway(r -> r.description("eks-private-it"))
                    .transitGateway();
            String gateway = created.transitGatewayId();
            String table = created.options().associationDefaultRouteTableId();
            cleanup.add(() -> client.deleteTransitGateway(r -> r.transitGatewayId(gateway)));
            for (int i = 0; i < 2; i++) {
                String vpcId = i == 0 ? vpcA : vpcB;
                String subnetId = subnets.get(i);
                String attachment = client.createTransitGatewayVpcAttachment(r -> r.transitGatewayId(gateway)
                        .vpcId(vpcId).subnetIds(subnetId)).transitGatewayVpcAttachment().transitGatewayAttachmentId();
                cleanup.add(() -> client.deleteTransitGatewayVpcAttachment(r -> r.transitGatewayAttachmentId(
                        attachment)));
            }
            client.createRoute(r -> r.routeTableId(mainTable(client, vpcA)).destinationCidrBlock("10.177.0.0/16")
                    .transitGatewayId(gateway));
            client.createRoute(r -> r.routeTableId(mainTable(client, vpcB)).destinationCidrBlock("10.176.0.0/16")
                    .transitGatewayId(gateway));
            // The gateway's router, set up off the request thread.
            await("the gateway's router").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(1))
                    .until(() -> ec2.transitGatewayRouterAddress(gateway, ACCOUNT, REGION, vpcA).isPresent()
                            && ec2.transitGatewayRouterAddress(gateway, ACCOUNT, REGION, vpcB).isPresent());
            VpcRouters.Side a = new VpcRouters.Side(ACCOUNT, REGION, vpcA);
            VpcRouters.Side b = new VpcRouters.Side(ACCOUNT, REGION, vpcB);
            BooleanSupplier carried = () -> ec2.transitGatewayCarriesBothWays(gateway, b, ip("10.177.1.9"), a,
                    ip("10.176.1.9"));
            return reach -> {
                // The router as configured carries what just reached the node, both ways.
                assertTrue(carried.getAsBoolean());
                // A's block blackholed in the gateway's route table: B's traffic to the node stops there.
                client.createTransitGatewayRoute(r -> r.transitGatewayRouteTableId(table)
                        .destinationCidrBlock("10.176.0.0/16").blackhole(true));
                await("the blackhole configured").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(1))
                        .until(() -> !carried.getAsBoolean());
                await("B cut off").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofSeconds(2))
                        .untilAsserted(() -> assertEquals("", reach.get(), "B reached the node through a blackhole"));
                // Carried again only once the router is configured without it: B reaches the node at once.
                client.deleteTransitGatewayRoute(r -> r.transitGatewayRouteTableId(table)
                        .destinationCidrBlock("10.176.0.0/16"));
                await("the blackhole gone").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofMillis(200))
                        .until(carried::getAsBoolean);
                assertTrue(reach.get().matches("HTTP/1[.]1 (200|401)"), "B not reached while carried");
            };
        });
    }

    /** Runs a private cluster in A ({@code prefixA}.0.0/16) and reaches it from B, joined to A by {@code connector}. */
    private void reachesAPrivateCluster(String prefixA, String prefixB, Connector connector) throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        List<String> clients = new ArrayList<>();
        List<Runnable> cleanup = new ArrayList<>();
        Cluster cluster = null;
        Ec2Client client = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.of(REGION), endpoint);
        try {
            String vpcA = client.createVpc(r -> r.cidrBlock(prefixA + ".0.0/16")).vpc().vpcId();
            cleanup.add(() -> client.deleteVpc(r -> r.vpcId(vpcA)));
            String subnetA = client.createSubnet(r -> r.vpcId(vpcA).cidrBlock(prefixA + ".1.0/24")).subnet().subnetId();
            cleanup.add(() -> client.deleteSubnet(r -> r.subnetId(subnetA)));
            String vpcB = client.createVpc(r -> r.cidrBlock(prefixB + ".0.0/16")).vpc().vpcId();
            cleanup.add(() -> client.deleteVpc(r -> r.vpcId(vpcB)));
            String subnetB = client.createSubnet(r -> r.vpcId(vpcB).cidrBlock(prefixB + ".1.0/24")).subnet().subnetId();
            cleanup.add(() -> client.deleteSubnet(r -> r.subnetId(subnetB)));
            Consumer<Supplier<String>> connected = connector.connect(client, vpcA, vpcB, List.of(subnetA, subnetB), cleanup);

            cluster = privateCluster("private-" + suffix, vpcA, subnetA);
            EksTestNode.start(docker, eks, cluster, API_SERVER_TIMEOUT);
            String containerId = cluster.getContainerId();
            // Its port 443, and its routes to B through the router, are set up once its API server has answered.
            await("guest setup").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(1))
                    .until(() -> !eks.awaitingGuestSetup(containerId));
            String host = EksService.privateEndpointHost(cluster).orElseThrow();
            String address = cluster.getNodePrivateIp();
            assertEquals(Optional.of(List.of(address)),
                    eks.resolveAuthoritative(host.toLowerCase(Locale.ROOT), 1).map(DnsAnswer::addresses));
            // A caller in the cluster's VPC is given the private endpoint; one in the peered VPC, or in none (the
            // Docker host's), the published one.
            assertEquals("https://" + host, EksService.reportedEndpoint(cluster,
                    Optional.of(new ClientVpc(ACCOUNT, REGION, vpcA))));
            assertEquals(cluster.getEndpoint(), EksService.reportedEndpoint(cluster,
                    Optional.of(new ClientVpc(ACCOUNT, REGION, vpcB))));
            assertEquals(cluster.getEndpoint(), EksService.reportedEndpoint(cluster, Optional.empty()));

            String routed = client("routed-" + suffix, vpcB, clients);
            program(routed, vpcB, subnetB);
            String unrouted = client("unrouted-" + suffix, vpcB, clients);
            await("the API server answers B through the router").atMost(Duration.ofSeconds(30))
                    .pollInterval(Duration.ofSeconds(2))
                    .untilAsserted(() -> assertTrue(status(routed, address).matches("HTTP/1[.]1 (200|401)"),
                            () -> "from B: " + status(routed, address)));
            connected.accept(() -> status(routed, address));
            assertEquals("", status(unrouted, address), "a container of B without the route reached the API server");

            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) {
                // The host holds an address on A's bridge, as Floci running natively does.
                assertCertificateNames(cluster, address, host);
            }

            // Private access turned off, as UpdateClusterConfig saves it: the node no longer answers on port 443.
            Cluster updated = privateCluster(cluster.getName(), vpcA, subnetA);
            updated.getResourcesVpcConfig().setEndpointPrivateAccess(false);
            updated.getResourcesVpcConfig().setEndpointPublicAccess(true);
            eks.endpointAccessChanged(updated);
            assertEquals(Optional.empty(), eks.resolveAuthoritative(host, 1));
            // The node stops answering off the caller's thread.
            await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(2)).untilAsserted(() ->
                    assertEquals("", status(routed, address), "the API server answered on 443 with private access off"));
        } finally {
            // Each step runs whatever an earlier one threw, and the client is closed last.
            List<Runnable> teardown = new ArrayList<>();
            Cluster started = cluster;
            if (started != null) {
                teardown.add(() -> eks.stopCluster(started));
            }
            clients.forEach(id -> teardown.add(() -> lifecycle.removeIfExists(id)));
            teardown.addAll(cleanup.reversed());
            try {
                for (Runnable step : teardown) {
                    try {
                        step.run();
                    } catch (RuntimeException ignored) {
                        // Best effort: what a failed assertion left is in this test's resource namespace.
                    }
                }
            } finally {
                client.close();
            }
        }
    }

    private static long ip(String address) {
        return Cidr4.parse(address + "/32").orElseThrow().network();
    }

    /** A cluster in {@code subnetId} with only private endpoint access, and an issuer that names its endpoint. */
    private static Cluster privateCluster(String name, String vpcId, String subnetId) {
        Cluster cluster = EksTestNode.cluster(ACCOUNT, name);
        cluster.setIdentity(new ClusterIdentity(new OidcIdentity(
                "https://oidc.eks." + REGION + ".amazonaws.com/id/" + UUID.randomUUID().toString()
                        .replace("-", "").toUpperCase(Locale.ROOT))));
        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setVpcId(vpcId);
        vpc.setSubnetIds(List.of(subnetId));
        vpc.setEndpointPrivateAccess(true);
        vpc.setEndpointPublicAccess(false);
        cluster.setResourcesVpcConfig(vpc);
        return cluster;
    }

    private static String mainTable(Ec2Client client, String vpcId) {
        return client.describeRouteTables(r -> r.filters(Filter.builder().name("vpc-id").values(vpcId).build(),
                        Filter.builder().name("association.main").values("true").build()))
                .routeTables().getFirst().routeTableId();
    }

    /** A container on {@code vpcId}'s network that a test runs commands in. */
    private String client(String name, String vpcId, List<String> clients) {
        String containerId = lifecycle.createAndStart(builder.newContainer(CLIENT_IMAGE)
                .withName("floci-eks-private-it-" + name)
                .withEntrypoint(List.of("sleep"))
                .withCmd(List.of("600"))
                .build()).containerId();
        clients.add(containerId);
        assertEquals(true, networks.attachContainer(ACCOUNT, REGION, vpcId, containerId));
        return containerId;
    }

    /** Gives the container its subnet's routes, as an EC2 instance gets them. */
    private void program(String containerId, String vpcId, String subnetId) {
        List<VpcRoutes.Entry> routes = RequestScopes.callAs(ACCOUNT, REGION,
                () -> VpcRoutes.resolve("test client", ACCOUNT, REGION,
                        VpcRoutes.applicableTables(vpcId, List.of(subnetId),
                                ec2.describeRouteTables(ACCOUNT, REGION, List.of(),
                                        Map.of("vpc-id", List.of(vpcId)))),
                        ec2, true));
        ContainerExec.Result result = firewall.runInNamespace(containerId, VpcRoutes.script(routes, List.of()), 60);
        assertEquals(0, result.exitCode(), result.summary());
    }

    /**
     * The status line the API server answers {@code /version} with at port 443 of {@code address}; empty if none
     * within 10 seconds. Bounded as a whole: a dropped SYN, as at a blackhole, isn't covered by wget's own timeout.
     */
    private String status(String containerId, String address) {
        return ContainerExec.run(docker, containerId, new String[]{"sh", "-c",
                "timeout 10 wget --no-check-certificate -S -T 5 -O /dev/null https://" + address + "/version 2>&1"
                        + " | grep -oE 'HTTP/1[.]1 [0-9]{3}' | head -n 1"}, 30).stdout().trim();
    }

    /** A TLS handshake with port 443 of {@code address} verifies the certificate against {@code host}. */
    private static void assertCertificateNames(Cluster cluster, String address, String host) throws Exception {
        KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null, null);
        trusted.setCertificateEntry("cluster", CertificateFactory.getInstance("X.509").generateCertificate(
                new ByteArrayInputStream(Base64.getDecoder().decode(cluster.getCertificateAuthority().getData()))));
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        Socket plain = new Socket();
        plain.connect(new InetSocketAddress(address, 443), 5000);
        try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(plain, host, 443, true)) {
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setServerNames(List.of(new SNIHostName(host)));
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(parameters);
            socket.startHandshake();
        }
    }
}
