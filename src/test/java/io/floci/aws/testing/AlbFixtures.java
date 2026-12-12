package io.floci.aws.testing;

import io.floci.aws.services.ec2.Ec2Service;
import io.restassured.specification.RequestSpecification;
import io.vertx.core.Handler;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.WebSocket;

import java.net.ConnectException;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An application load balancer in front of a test's own target, for the classes that send traffic
 * through the real ELBv2 data plane, and the WebSocket exchange they check it with.
 */
public final class AlbFixtures {

    public static final String HEALTH_CHECK_PATH = "/__alb_fixture_health";

    private static final String DEFAULT_ACCOUNT = "000000000000";

    private AlbFixtures() {
    }

    public static String createLoadBalancer(String name) {
        return createLoadBalancer(DEFAULT_ACCOUNT, name);
    }

    public static String createLoadBalancer(String account, String name) {
        return createLoadBalancer(account, name, "application");
    }

    /** A load balancer of {@code type} (application, network or gateway) in the default VPC's first two subnets. */
    public static String createLoadBalancer(String account, String name, String type) {
        return given()
                .formParam("Action", "CreateLoadBalancer")
                .formParam("Name", name)
                .formParam("Type", type)
                .formParam("Subnets.member.1", Ec2Service.defaultSubnetId("us-east-1", "a", account))
                .formParam("Subnets.member.2", Ec2Service.defaultSubnetId("us-east-1", "b", account))
                .header("Authorization", auth(account))
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract()
                .path("CreateLoadBalancerResponse.CreateLoadBalancerResult.LoadBalancers.member.LoadBalancerArn");
    }

    /** Waits until the listener's port accepts connections, without sending a request to its target. */
    public static void awaitListenerSocket(int port) {
        await().atMost(Duration.ofSeconds(5)).ignoreException(ConnectException.class).untilAsserted(() -> {
            try (Socket socket = new Socket("127.0.0.1", port)) {
                assertTrue(socket.isConnected());
            }
        });
    }

    public static String loadBalancerDnsName(String loadBalancerArn) {
        return given()
                .formParam("Action", "DescribeLoadBalancers")
                .formParam("LoadBalancerArns.member.1", loadBalancerArn)
                .header("Authorization", auth(DEFAULT_ACCOUNT))
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract()
                .path("DescribeLoadBalancersResponse.DescribeLoadBalancersResult.LoadBalancers.member.DNSName");
    }

    /** An HTTP target group probing the dedicated health path on the test backend. */
    public static String createTargetGroup(String name, String targetType, int targetPort) {
        return createTargetGroup(DEFAULT_ACCOUNT, name, targetType, targetPort);
    }

    public static String createTargetGroup(String account, String name, String targetType, int targetPort) {
        return createTargetGroup(account, name, "HTTP", targetType, targetPort);
    }

    /**
     * A target group of {@code protocol}. An HTTP or HTTPS group probes the dedicated health path; any other
     * protocol keeps its default TCP health check.
     */
    public static String createTargetGroup(String account, String name, String protocol, String targetType,
                                           int targetPort) {
        RequestSpecification request = given()
                .formParam("Action", "CreateTargetGroup")
                .formParam("Name", name)
                .formParam("Protocol", protocol)
                .formParam("Port", targetPort)
                .formParam("TargetType", targetType)
                .header("Authorization", auth(account));
        if ("HTTP".equals(protocol) || "HTTPS".equals(protocol)) {
            request.formParam("HealthCheckPath", HEALTH_CHECK_PATH);
        }
        return request
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract()
                .path("CreateTargetGroupResponse.CreateTargetGroupResult.TargetGroups.member.TargetGroupArn");
    }

    /** Answers health probes without passing them to the application's request assertions. */
    public static Handler<HttpServerRequest> withHealthCheck(Handler<HttpServerRequest> application) {
        return request -> {
            if (HEALTH_CHECK_PATH.equals(request.path())) {
                request.response().end();
            } else {
                application.handle(request);
            }
        };
    }

    public static void registerTarget(String targetGroupArn, String targetId, int targetPort) {
        registerTarget(DEFAULT_ACCOUNT, targetGroupArn, targetId, targetPort);
    }

    public static void registerTarget(String account, String targetGroupArn, String targetId, int targetPort) {
        changeTarget(account, "RegisterTargets", targetGroupArn, targetId, targetPort);
    }

    /** Deregisters a target, which then drains for the group's deregistration delay before it leaves. */
    public static void deregisterTarget(String targetGroupArn, String targetId, int targetPort) {
        changeTarget(DEFAULT_ACCOUNT, "DeregisterTargets", targetGroupArn, targetId, targetPort);
    }

    private static void changeTarget(String account, String action, String targetGroupArn, String targetId,
                                     int targetPort) {
        given()
                .formParam("Action", action)
                .formParam("TargetGroupArn", targetGroupArn)
                .formParam("Targets.member.1.Id", targetId)
                .formParam("Targets.member.1.Port", targetPort)
                .header("Authorization", auth(account))
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }

    /** Sets how long a target deregistered from {@code targetGroupArn} drains before it leaves. */
    public static void setDeregistrationDelay(String targetGroupArn, long seconds) {
        modifyTargetGroupAttribute(targetGroupArn, "deregistration_delay.timeout_seconds", String.valueOf(seconds));
    }

    public static void modifyTargetGroupAttribute(String targetGroupArn, String key, String value) {
        given()
                .formParam("Action", "ModifyTargetGroupAttributes")
                .formParam("TargetGroupArn", targetGroupArn)
                .formParam("Attributes.member.1.Key", key)
                .formParam("Attributes.member.1.Value", value)
                .header("Authorization", auth(DEFAULT_ACCOUNT))
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }

    /**
     * The ids of the targets registered with {@code targetGroupArn}, in the order DescribeTargetHealth lists them.
     * A draining target is deregistered already and is left out.
     */
    public static List<String> targetIds(String account, String targetGroupArn) {
        return given()
                .formParam("Action", "DescribeTargetHealth")
                .formParam("TargetGroupArn", targetGroupArn)
                .header("Authorization", auth(account))
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract()
                .xmlPath()
                .getList("DescribeTargetHealthResponse.DescribeTargetHealthResult.TargetHealthDescriptions.member"
                        + ".findAll { it.TargetHealth.State != 'draining' }.Target.Id", String.class);
    }

    /** An HTTP listener on {@code port} that forwards every request to {@code targetGroupArn}. */
    public static String createListener(String loadBalancerArn, String targetGroupArn, int port) {
        return createListener(DEFAULT_ACCOUNT, loadBalancerArn, targetGroupArn, port);
    }

    public static String createListener(String account, String loadBalancerArn, String targetGroupArn, int port) {
        return given()
                .formParam("Action", "CreateListener")
                .formParam("LoadBalancerArn", loadBalancerArn)
                .formParam("Protocol", "HTTP")
                .formParam("Port", port)
                .formParam("DefaultActions.member.1.Type", "forward")
                .formParam("DefaultActions.member.1.TargetGroupArn", targetGroupArn)
                .header("Authorization", auth(account))
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract()
                .path("CreateListenerResponse.CreateListenerResult.Listeners.member.ListenerArn");
    }

    public static void forwardDefaultActionTo(String listenerArn, String targetGroupArn) {
        given()
                .formParam("Action", "ModifyListener")
                .formParam("ListenerArn", listenerArn)
                .formParam("DefaultActions.member.1.Type", "forward")
                .formParam("DefaultActions.member.1.TargetGroupArn", targetGroupArn)
                .header("Authorization", auth(DEFAULT_ACCOUNT))
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }

    public static void deleteListener(String listenerArn) {
        deleteListener(DEFAULT_ACCOUNT, listenerArn);
    }

    public static void deleteListener(String account, String listenerArn) {
        delete(account, "DeleteListener", "ListenerArn", listenerArn);
    }

    public static void deleteTargetGroup(String targetGroupArn) {
        deleteTargetGroup(DEFAULT_ACCOUNT, targetGroupArn);
    }

    public static void deleteTargetGroup(String account, String targetGroupArn) {
        delete(account, "DeleteTargetGroup", "TargetGroupArn", targetGroupArn);
    }

    public static void deleteLoadBalancer(String loadBalancerArn) {
        deleteLoadBalancer(DEFAULT_ACCOUNT, loadBalancerArn);
    }

    public static void deleteLoadBalancer(String account, String loadBalancerArn) {
        delete(account, "DeleteLoadBalancer", "LoadBalancerArn", loadBalancerArn);
    }

    /** Sends {@code text} on the socket and returns the next text message it receives. */
    public static String exchange(WebSocket socket, String text) throws Exception {
        CompletableFuture<String> reply = new CompletableFuture<>();
        socket.textMessageHandler(reply::complete);
        socket.writeTextMessage(text);
        return reply.get(5, TimeUnit.SECONDS);
    }

    private static void delete(String account, String action, String arnParameter, String arn) {
        if (arn == null) {
            return;
        }
        given()
                .formParam("Action", action)
                .formParam(arnParameter, arn)
                .header("Authorization", auth(account))
            .when()
                .post("/")
            .then()
                .statusCode(anyOf(equalTo(200), equalTo(204)));
    }

    private static String auth(String account) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20261101/us-east-1/elasticloadbalancing/aws4_request";
    }
}
