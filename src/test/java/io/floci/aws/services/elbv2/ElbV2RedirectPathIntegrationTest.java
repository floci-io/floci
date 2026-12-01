package io.floci.aws.services.elbv2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Action;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.RedirectActionConfig;

import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@TestProfile(RdsMockProfile.class)
class ElbV2RedirectPathIntegrationTest {

    private final List<Executable> cleanup = new ArrayList<>();
    private ElasticLoadBalancingV2Client elb;
    private String loadBalancerArn;

    @TestHTTPResource
    URI endpoint;

    @BeforeEach
    void createLoadBalancer() {
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.EU_WEST_1, endpoint);
        cleanup.add(ec2::close);
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), "test", Region.EU_WEST_1, endpoint);
        cleanup.add(elb::close);
        String vpc = ec2.createVpc(r -> r.cidrBlock("10.85.0.0/16")).vpc().vpcId();
        cleanup.add(() -> ec2.deleteVpc(r -> r.vpcId(vpc)));
        List<String> subnets = new ArrayList<>();
        for (int index = 0; index < 2; index++) {
            String cidr = "10.85." + index + ".0/24";
            String zone = "eu-west-1" + (char) ('a' + index);
            String subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock(cidr).availabilityZone(zone))
                    .subnet().subnetId();
            subnets.add(subnet);
            cleanup.add(() -> ec2.deleteSubnet(r -> r.subnetId(subnet)));
        }
        String name = "redir-" + UUID.randomUUID().toString().substring(0, 8);
        loadBalancerArn = elb.createLoadBalancer(r -> r.name(name).type("application").subnets(subnets))
                .loadBalancers().getFirst().loadBalancerArn();
        cleanup.add(() -> elb.deleteLoadBalancer(r -> r.loadBalancerArn(loadBalancerArn)));
    }

    @AfterEach
    void removeOnlyThisTestsResources() {
        assertAll(cleanup.reversed());
    }

    @Test
    void pathPlaceholderOmitsTheLeadingSlash() throws Exception {
        int port = redirectListener(RedirectActionConfig.builder().protocol("HTTPS").port("443")
                .host("#{host}").path("/#{path}").query("#{query}").statusCode("HTTP_301").build());

        assertEquals("https://127.0.0.1:443/workflows?a=1", location(port, "/workflows?a=1"));
        assertEquals("https://127.0.0.1:443/", location(port, "/"));
    }

    @Test
    void pathPlaceholderKeepsAPrefixAndNestedSegments() throws Exception {
        int port = redirectListener(RedirectActionConfig.builder().path("/new/#{path}")
                .statusCode("HTTP_302").build());

        assertEquals("http://127.0.0.1:" + port + "/new/a/b", location(port, "/a/b"));
    }

    @Test
    void redirectWithoutAPathKeepsTheRequestPath() throws Exception {
        int port = redirectListener(RedirectActionConfig.builder().protocol("HTTPS").statusCode("HTTP_302").build());

        assertEquals("https://127.0.0.1:" + port + "/workflows", location(port, "/workflows"));
    }

    private int redirectListener(RedirectActionConfig redirect) throws Exception {
        int port = FreePorts.anyInterfacePort();
        String listener = elb.createListener(r -> r.loadBalancerArn(loadBalancerArn).protocol("HTTP").port(port)
                        .defaultActions(Action.builder().type("redirect").redirectConfig(redirect).build()))
                .listeners().getFirst().listenerArn();
        cleanup.add(() -> elb.deleteListener(r -> r.listenerArn(listener)));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            try (Socket socket = new Socket("127.0.0.1", port)) {
                assertTrue(socket.isConnected());
            }
        });
        return port;
    }

    private String location(int port, String target) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + target)).build();
        HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
        return response.headers().firstValue("Location").orElseThrow();
    }
}
