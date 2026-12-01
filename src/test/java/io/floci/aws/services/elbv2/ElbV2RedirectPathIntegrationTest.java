package io.floci.aws.services.elbv2;

import io.floci.aws.testing.AlbFixtures;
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
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Action;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.RedirectActionConfig;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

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
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), "test", Region.US_EAST_1, endpoint);
        cleanup.add(elb::close);
        loadBalancerArn = AlbFixtures.createLoadBalancer("redir-" + UUID.randomUUID().toString().substring(0, 8));
        cleanup.add(() -> AlbFixtures.deleteLoadBalancer(loadBalancerArn));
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
        AlbFixtures.awaitListenerSocket(port);
        return port;
    }

    private String location(int port, String target) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + target)).build();
        HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
        return response.headers().firstValue("Location").orElseThrow();
    }
}
