package io.floci.aws.services.elbv2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.HostConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.VpcWorkloads;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.core.parsetools.RecordParser;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.InvalidConfigurationRequestException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ProtocolEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetTypeEnum;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * #5870: with {@code addresses-in-vpc} on, each Application and Network Load Balancer gets an address in each of its
 * subnets, which Floci's DNS server answers its DNS name with. Two Network Load Balancers both listen on 443, each
 * relaying TCP to its own target, and one also listens on Floci's own port; two Application Load Balancers both listen
 * on 80, each answering with its own fixed response whatever Host header the client sends. A client on the VPC's
 * Docker network, the stand-in for a container in the same VPC, reaches each through each of its addresses, and a
 * deleted listener's port is no longer served there. A client in a peered VPC reaches a Network Load Balancer's node
 * too, through the peering connection's router.
 *
 * <p>A Docker end-to-end check: it runs real relay, target and client containers. The client connects by address, as
 * Floci's DNS server is not reachable from containers on every runner. The tests share the default VPC, whose Docker
 * network goes once they have all run.
 */
@QuarkusTest
@TestProfile(ElbV2AddressesInVpcDockerNightlyIntegrationTest.Profile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class ElbV2AddressesInVpcDockerNightlyIntegrationTest {

    /** Load balancer addresses in the VPC, a live data plane, and Docker-backed VPC networks of their own. */
    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.elbv2.addresses-in-vpc", "true",
                    "floci.services.elbv2.mock", "false",
                    "floci.services.ec2.mock", "false",
                    "floci.services.ec2.vpc-networks.enabled", "true",
                    "floci.network.security-group-enforcement.enabled", "false",
                    "floci.docker.resource-namespace", "elbv2-addresses-in-vpc-it");
        }
    }

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String PEERED_CIDR_A = "10.181.0.0/16";
    private static final String PEERED_CIDR_B = "10.182.0.0/16";

    @Inject
    Vertx vertx;

    @Inject
    DockerClient dockerClient;

    @Inject
    ElbV2DnsRecordSource dnsRecordSource;

    @Inject
    VpcNetworkManager vpcNetworkManager;

    @Inject
    EmulatorConfig config;

    @Inject
    Ec2Service ec2Service;

    @Inject
    SecurityGroupFirewallManager firewall;

    @Inject
    ContainerLifecycleManager lifecycle;

    @Inject
    ContainerBuilder builder;

    /** The VPCs the tests served load balancers in, whose Docker networks go after the last test. */
    private final Set<String> vpcIds = new LinkedHashSet<>();

    @BeforeEach
    void requireDocker() {
        assumeTrue(DockerAvailability.answers(dockerClient), "Docker must be available for the addresses-in-VPC check");
    }

    @ParameterizedTest
    @EnumSource(value = ProtocolEnum.class, names = {"TCP", "TLS"})
    void networkListenerDecryptsTrafficOnlyAtItsVpcAddress(ProtocolEnum targetProtocol) throws Exception {
        List<String> containers = new ArrayList<>();
        String host = "node-" + suffix() + ".example.test";
        CertificateGenerator.GeneratedCertificate pair = new CertificateGenerator()
                .generateSelfSignedCertificate(host, List.of(host), KeyAlgorithm.RSA_2048);
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             AcmClient acm = AwsTestClients.create(AcmClient.builder(), ACCOUNT, Region.US_EAST_1);
             ElasticLoadBalancingV2Client elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(),
                     ACCOUNT, Region.US_EAST_1)) {
            Subnet subnet = defaultSubnets(ec2).getFirst();
            vpcIds.add(subnet.vpcId());
            NetServerOptions targetOptions = new NetServerOptions();
            if (targetProtocol == ProtocolEnum.TLS) {
                CertificateGenerator.GeneratedCertificate targetPair = new CertificateGenerator()
                        .generateSelfSignedCertificate("target.example.test", List.of(), KeyAlgorithm.RSA_2048);
                targetOptions.setSsl(true).setKeyCertOptions(new PemKeyCertOptions()
                        .setCertValue(Buffer.buffer(targetPair.certificatePem()))
                        .setKeyValue(Buffer.buffer(targetPair.privateKeyPem())));
            }
            NetServer target = vertx.createNetServer(targetOptions).connectHandler(socket ->
                    socket.handler(RecordParser.newFixed(4, bytes -> socket.end(bytes)))).listen(0, "127.0.0.1")
                    .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            List<Executable> cleanup = new ArrayList<>();
            try {
                String arn = acm.importCertificate(r -> r.certificate(SdkBytes.fromUtf8String(pair.certificatePem()))
                        .privateKey(SdkBytes.fromUtf8String(pair.privateKeyPem()))).certificateArn();
                cleanup.addFirst(() -> acm.deleteCertificate(r -> r.certificateArn(arn)));
                String tg = elb.createTargetGroup(r -> r.name("echo-" + suffix()).protocol(targetProtocol)
                        .port(target.actualPort()).vpcId(subnet.vpcId()).targetType(TargetTypeEnum.IP))
                        .targetGroups().getFirst().targetGroupArn();
                cleanup.addFirst(() -> elb.deleteTargetGroup(r -> r.targetGroupArn(tg)));
                LoadBalancer lb = elb.createLoadBalancer(r -> r.name("tls-" + suffix()).type(LoadBalancerTypeEnum.NETWORK)
                        .scheme("internal").subnets(subnet.subnetId())).loadBalancers().getFirst();
                String lbArn = lb.loadBalancerArn();
                cleanup.addFirst(() -> elb.deleteLoadBalancer(r -> r.loadBalancerArn(lbArn)));
                elb.registerTargets(r -> r.targetGroupArn(tg).targets(t -> t.id("127.0.0.1")));
                String listener = elb.createListener(r -> r.loadBalancerArn(lbArn).protocol(ProtocolEnum.TLS)
                        .port(443).certificates(c -> c.certificateArn(arn))
                        .defaultActions(a -> a.type(ActionTypeEnum.FORWARD).targetGroupArn(tg)))
                        .listeners().getFirst().listenerArn();

                InvalidConfigurationRequestException failure = assertThrows(InvalidConfigurationRequestException.class,
                        () -> elb.createListener(r -> r.loadBalancerArn(lbArn).protocol(ProtocolEnum.TLS)
                                .port(8443).defaultActions(a -> a.type(ActionTypeEnum.FORWARD).targetGroupArn(tg))));
                assertEquals(400, failure.statusCode());
                assertEquals("You must provide exactly one certificate.", failure.awsErrorDetails().errorMessage());

                String network = vpcNetworkManager.networkNameFor(ACCOUNT, REGION, subnet.vpcId()).orElseThrow();
                String client = start(containers, network, "tail", "-f", "/dev/null");
                String address = addresses(lb.dnsName()).getFirst();
                for (int port : List.of(443, 8443)) {
                    if (port == 8443) {
                        elb.modifyListener(r -> r.listenerArn(listener).port(port));
                    }
                    String destination = "OPENSSL:" + address + ":" + port
                            + ",verify=1,cafile=/tmp/ca.pem,commonname=" + host + ",connect-timeout=3";
                    ContainerExec.Result result = ContainerExec.run(dockerClient, client, new String[]{"sh", "-c",
                            "printf %s \"$1\" >/tmp/ca.pem && printf ping | socat -T 5 -,ignoreeof \"$2\"", "probe",
                            pair.certificatePem(), destination}, 15);
                    assertEquals(0, result.exitCode(), result.summary());
                    assertEquals("ping", result.stdout());
                }
            } finally {
                cleanup.addFirst(() -> target.close().toCompletionStage().toCompletableFuture()
                        .get(10, TimeUnit.SECONDS));
                containers.forEach(id -> cleanup.addFirst(() ->
                        dockerClient.removeContainerCmd(id).withForce(true).exec()));
                assertAll(cleanup);
            }
        }
    }

    @Test
    void twoNetworkLoadBalancersBothRelay443AtTheirOwnAddresses() throws Exception {
        List<String> containers = new ArrayList<>();
        List<String> loadBalancers = new ArrayList<>();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             ElasticLoadBalancingV2Client elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(),
                     ACCOUNT, Region.US_EAST_1)) {
            try {
                List<Subnet> subnets = defaultSubnets(ec2);
                String vpcId = subnets.getFirst().vpcId();
                vpcIds.add(vpcId);
                // The load balancers come first: their nodes are what puts the VPC's Docker network in place.
                Map<String, LoadBalancer> byGreeting = new LinkedHashMap<>();
                for (String greeting : List.of("first", "second")) {
                    LoadBalancer lb = elb.createLoadBalancer(r -> r.name("nlb-" + greeting + "-" + suffix())
                            .type(LoadBalancerTypeEnum.NETWORK).scheme("internal")
                            .subnets(subnets.stream().map(Subnet::subnetId).toList())).loadBalancers().getFirst();
                    loadBalancers.add(lb.loadBalancerArn());
                    byGreeting.put(greeting, lb);
                }
                String network = vpcNetworkManager.networkNameFor(ACCOUNT, REGION, vpcId).orElseThrow();
                String client = start(containers, network, "tail", "-f", "/dev/null");
                for (Map.Entry<String, LoadBalancer> entry : byGreeting.entrySet()) {
                    String greeting = entry.getKey();
                    LoadBalancer lb = entry.getValue();
                    String target = start(containers, network, "socat",
                            "TCP-LISTEN:9000,fork,reuseaddr", "SYSTEM:echo " + greeting);
                    String targetGroup = elb.createTargetGroup(r -> r.name("tg-" + greeting + "-" + suffix())
                            .protocol(ProtocolEnum.TCP).port(9000).vpcId(vpcId).targetType(TargetTypeEnum.IP))
                            .targetGroups().getFirst().targetGroupArn();
                    elb.registerTargets(r -> r.targetGroupArn(targetGroup)
                            .targets(t -> t.id(addressOn(target, network)).port(9000)));
                    elb.createListener(r -> r.loadBalancerArn(lb.loadBalancerArn()).protocol(ProtocolEnum.TCP)
                            .port(443).defaultActions(a -> a.type(ActionTypeEnum.FORWARD)
                                    .targetGroupArn(targetGroup)));
                    if ("first".equals(greeting)) {
                        elb.createListener(r -> r.loadBalancerArn(lb.loadBalancerArn()).protocol(ProtocolEnum.TCP)
                                .port(config.port()).defaultActions(a -> a.type(ActionTypeEnum.FORWARD)
                                        .targetGroupArn(targetGroup)));
                    }
                }

                List<String> firstAddresses = addresses(byGreeting.get("first").dnsName());
                List<String> secondAddresses = addresses(byGreeting.get("second").dnsName());
                assertEquals(subnets.size(), firstAddresses.size());
                assertEquals(subnets.size(), secondAddresses.size());
                assertTrue(firstAddresses.stream().noneMatch(secondAddresses::contains));
                for (String address : firstAddresses) {
                    assertEquals("first", tcpGreeting(client, address, 443));
                    assertEquals("first", tcpGreeting(client, address, config.port()));
                }
                for (String address : secondAddresses) {
                    assertEquals("second", tcpGreeting(client, address, 443));
                }

                String flociPortListener = elb.describeListeners(r -> r.loadBalancerArn(
                        byGreeting.get("first").loadBalancerArn())).listeners().stream()
                        .filter(listener -> listener.port() == config.port()).findFirst().orElseThrow()
                        .listenerArn();
                elb.deleteListener(r -> r.listenerArn(flociPortListener));
                String address = firstAddresses.getFirst();
                await("port " + config.port() + " closes at " + address).atMost(Duration.ofMinutes(1))
                        .pollInterval(Duration.ofSeconds(1))
                        .until(() -> exec(client, "socat", "-u", "-T", "3",
                                "TCP:" + address + ":" + config.port() + ",connect-timeout=3", "-").exitCode() != 0);
                assertEquals("first", tcpGreeting(client, address, 443));
            } finally {
                for (String arn : loadBalancers) {
                    elb.deleteLoadBalancer(r -> r.loadBalancerArn(arn));
                }
                containers.forEach(id -> dockerClient.removeContainerCmd(id).withForce(true).exec());
            }
        }
    }

    @Test
    void twoApplicationLoadBalancersBothServe80WhateverTheHostHeader() throws Exception {
        List<String> containers = new ArrayList<>();
        List<String> loadBalancers = new ArrayList<>();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             ElasticLoadBalancingV2Client elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(),
                     ACCOUNT, Region.US_EAST_1)) {
            try {
                List<Subnet> subnets = defaultSubnets(ec2);
                String vpcId = subnets.getFirst().vpcId();
                vpcIds.add(vpcId);
                List<List<String>> served = new ArrayList<>();
                for (String body : List.of("alpha", "beta")) {
                    LoadBalancer lb = elb.createLoadBalancer(r -> r.name("alb-" + body + "-" + suffix())
                            .type(LoadBalancerTypeEnum.APPLICATION).scheme("internal")
                            .subnets(subnets.stream().map(Subnet::subnetId).toList())).loadBalancers().getFirst();
                    loadBalancers.add(lb.loadBalancerArn());
                    elb.createListener(r -> r.loadBalancerArn(lb.loadBalancerArn()).protocol(ProtocolEnum.HTTP)
                            .port(80).defaultActions(a -> a.type(ActionTypeEnum.FIXED_RESPONSE)
                                    .fixedResponseConfig(f -> f.statusCode("200").contentType("text/plain")
                                            .messageBody(body))));
                    served.add(addresses(lb.dnsName()));
                }

                String network = vpcNetworkManager.networkNameFor(ACCOUNT, REGION, vpcId).orElseThrow();
                String client = start(containers, network, "tail", "-f", "/dev/null");
                assertNotEquals(served.get(0), served.get(1));
                for (String address : served.get(0)) {
                    assertTrue(httpGet(client, address).endsWith("alpha"));
                }
                for (String address : served.get(1)) {
                    assertTrue(httpGet(client, address).endsWith("beta"));
                }
            } finally {
                for (String arn : loadBalancers) {
                    elb.deleteLoadBalancer(r -> r.loadBalancerArn(arn));
                }
                containers.forEach(id -> dockerClient.removeContainerCmd(id).withForce(true).exec());
            }
        }
    }

    /**
     * A client in a peered VPC reaches a Network Load Balancer's node at its address: the node's relay has its
     * subnet's routes, so its replies go back through the peering connection's router, not to the Docker host.
     */
    @Test
    void aClientInAPeeredVpcReachesANetworkLoadBalancerNode() throws Exception {
        String suffix = suffix();
        VpcWorkloads workloads = new VpcWorkloads(ec2Service, vpcNetworkManager, firewall, lifecycle, builder,
                dockerClient, "floci-elb-pcx-it-", "elbv2-addresses-in-vpc-it");
        List<Runnable> cleanup = new ArrayList<>();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             ElasticLoadBalancingV2Client elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(),
                     ACCOUNT, Region.US_EAST_1)) {
            try {
                String vpcA = ec2.createVpc(r -> r.cidrBlock(PEERED_CIDR_A)).vpc().vpcId();
                cleanup.add(() -> ec2.deleteVpc(r -> r.vpcId(vpcA)));
                String subnetA = ec2.createSubnet(r -> r.vpcId(vpcA).cidrBlock("10.181.1.0/24")).subnet().subnetId();
                cleanup.add(() -> ec2.deleteSubnet(r -> r.subnetId(subnetA)));
                String vpcB = ec2.createVpc(r -> r.cidrBlock(PEERED_CIDR_B)).vpc().vpcId();
                cleanup.add(() -> ec2.deleteVpc(r -> r.vpcId(vpcB)));
                String subnetB = ec2.createSubnet(r -> r.vpcId(vpcB).cidrBlock("10.182.1.0/24")).subnet().subnetId();
                cleanup.add(() -> ec2.deleteSubnet(r -> r.subnetId(subnetB)));
                String pcx = ec2.createVpcPeeringConnection(r -> r.vpcId(vpcA).peerVpcId(vpcB))
                        .vpcPeeringConnection().vpcPeeringConnectionId();
                ec2.acceptVpcPeeringConnection(r -> r.vpcPeeringConnectionId(pcx));
                cleanup.add(() -> ec2.deleteVpcPeeringConnection(r -> r.vpcPeeringConnectionId(pcx)));
                ec2.createRoute(r -> r.routeTableId(VpcWorkloads.mainTable(ec2, vpcA))
                        .destinationCidrBlock(PEERED_CIDR_B).vpcPeeringConnectionId(pcx));
                ec2.createRoute(r -> r.routeTableId(VpcWorkloads.mainTable(ec2, vpcB))
                        .destinationCidrBlock(PEERED_CIDR_A).vpcPeeringConnectionId(pcx));
                await("the peering connection's router").atMost(Duration.ofMinutes(1))
                        .pollInterval(Duration.ofSeconds(1))
                        .until(() -> ec2Service.vpcPeeringRouterAddress(pcx, ACCOUNT, REGION, vpcA).isPresent()
                                && ec2Service.vpcPeeringRouterAddress(pcx, ACCOUNT, REGION, vpcB).isPresent());

                VpcWorkloads.Workload target = workloads.start("target-" + suffix, ACCOUNT, REGION, vpcA, subnetA);
                VpcWorkloads.Workload client = workloads.start("client-" + suffix, ACCOUNT, REGION, vpcB, subnetB);
                workloads.program(client);
                String targetGroup = elb.createTargetGroup(r -> r.name("tg-pcx-" + suffix).protocol(ProtocolEnum.TCP)
                        .port(8080).vpcId(vpcA).targetType(TargetTypeEnum.IP)).targetGroups().getFirst()
                        .targetGroupArn();
                cleanup.add(() -> elb.deleteTargetGroup(r -> r.targetGroupArn(targetGroup)));
                elb.registerTargets(r -> r.targetGroupArn(targetGroup).targets(t -> t.id(target.address()).port(8080)));
                LoadBalancer lb = elb.createLoadBalancer(r -> r.name("nlb-pcx-" + suffix)
                        .type(LoadBalancerTypeEnum.NETWORK).scheme("internal").subnets(subnetA))
                        .loadBalancers().getFirst();
                cleanup.add(() -> elb.deleteLoadBalancer(r -> r.loadBalancerArn(lb.loadBalancerArn())));
                elb.createListener(r -> r.loadBalancerArn(lb.loadBalancerArn()).protocol(ProtocolEnum.TCP).port(80)
                        .defaultActions(a -> a.type(ActionTypeEnum.FORWARD).targetGroupArn(targetGroup)));

                String address = addresses(lb.dnsName()).getFirst();
                await("the node at " + address + " answers the peered VPC").atMost(Duration.ofMinutes(1))
                        .pollInterval(Duration.ofSeconds(2))
                        .until(() -> workloads.run(client, "wget -q -T 3 -O - http://" + address
                                + ":80/cgi-bin/addr").exitCode() == 0);
            } finally {
                // The load balancer, its target group, the connection, then subnets and VPCs, each with its network.
                workloads.removeAll();
                for (Runnable step : cleanup.reversed()) {
                    try {
                        step.run();
                    } catch (RuntimeException ignored) {
                        // Best effort: what a failed assertion left half-made stays in this test's resource namespace.
                    }
                }
            }
        }
    }

    @AfterAll
    void removeVpcNetworks() {
        for (String vpcId : vpcIds) {
            vpcNetworkManager.deleteVpcNetwork(ACCOUNT, REGION, vpcId);
        }
    }

    /** The default VPC's subnets in its first two Availability Zones. */
    private static List<Subnet> defaultSubnets(Ec2Client ec2) {
        List<Subnet> subnets = ec2.describeSubnets(r -> r.filters(f -> f.name("default-for-az").values("true")))
                .subnets().stream()
                .sorted(Comparator.comparing(Subnet::availabilityZone))
                .limit(2)
                .toList();
        assertEquals(2, subnets.size(), "the default VPC must have two default subnets");
        return subnets;
    }

    private List<String> addresses(String dnsName) {
        DnsAnswer answer = await(dnsName + " resolves").atMost(Duration.ofMinutes(1))
                .until(() -> dnsRecordSource.resolveAuthoritative(dnsName, 1).orElseThrow(),
                        found -> !found.addresses().isEmpty());
        return answer.addresses();
    }

    /** Starts a container of EC2's socat image on {@code network} running {@code command}. */
    private String start(List<String> containers, String network, String... command) {
        String id = dockerClient.createContainerCmd(config.services().ec2().socatImage())
                .withEntrypoint(command[0])
                .withCmd(List.of(command).subList(1, command.length))
                .withHostConfig(HostConfig.newHostConfig().withNetworkMode(network))
                .exec().getId();
        containers.add(id);
        dockerClient.startContainerCmd(id).exec();
        return id;
    }

    private String addressOn(String container, String network) {
        return dockerClient.inspectContainerCmd(container).exec().getNetworkSettings().getNetworks().get(network)
                .getIpAddress();
    }

    /** What the target behind {@code address}:{@code port} greets the client with, once it answers. */
    private String tcpGreeting(String client, String address, int port) {
        return await("TCP through " + address + ":" + port).atMost(Duration.ofMinutes(1))
                .pollInterval(Duration.ofSeconds(1))
                .until(() -> {
                    ContainerExec.Result result = exec(client, "socat", "-u", "-T", "3",
                            "TCP:" + address + ":" + port + ",connect-timeout=3", "-");
                    return result.exitCode() == 0 ? result.stdout().strip() : null;
                }, output -> output != null && !output.isEmpty());
    }

    /** The response to a GET of {@code /} on {@code address}:80 with a Host header neither load balancer names. */
    private String httpGet(String client, String address) {
        return await("HTTP through " + address).atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(1))
                .until(() -> {
                    ContainerExec.Result result = exec(client, "sh", "-c",
                            "printf 'GET / HTTP/1.1\\r\\nHost: unrelated.example\\r\\nConnection: close\\r\\n\\r\\n'"
                                    + " | socat -T 3 - TCP:" + address + ":80,connect-timeout=3");
                    return result.exitCode() == 0 ? result.stdout().strip() : null;
                }, output -> output != null && output.startsWith("HTTP/1.1 200"));
    }

    private ContainerExec.Result exec(String client, String... command) {
        return ContainerExec.runMerged(dockerClient, client, command, 30);
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 6);
    }
}
