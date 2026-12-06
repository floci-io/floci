package io.floci.aws.services.elasticache;

import io.floci.aws.services.elasticache.metrics.ElastiCacheOTelMetricsPublisher;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.services.elasticache.ElastiCacheTestConnections.command;
import static io.floci.aws.services.elasticache.ElastiCacheTestConnections.openSocket;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A real Valkey replication group's OpenTelemetry metrics, read from its server and queried with PromQL: the vended
 * metrics on the minute, and a metric its resource metrics configuration selects on the next quarter. The group's
 * user group has had a session, so the backend's default user is off and the metrics are read as its administrator.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class ElastiCacheOTelMetricsDockerNightlyIntegrationTest {

    // An account of its own, so no other test's series match.
    private static final String ACCOUNT = "929292929292";
    private static final String REGION = "us-west-1";
    private static final String GROUP_ID = "it-ec-otel";
    private static final String USER_GROUP = "it-ec-otel-users";
    private static final String DEFAULT_USER = "it-ec-otel-default";
    private static final String APP_USER = "it-ec-otel-app";
    private static final String PASSWORD = "it-ec-otel-password-0123";
    private static final String ARN = "arn:aws:elasticache:" + REGION + ":" + ACCOUNT + ":replicationgroup:"
            + GROUP_ID;
    private static final Instant MINUTE = Instant.now().truncatedTo(ChronoUnit.MINUTES);

    /** RestAssured's port is reset once the tests are done, so the cleanup names the server's own. */
    @TestHTTPResource("/")
    static URI baseUri;

    @Inject
    ElastiCacheOTelMetricsPublisher publisher;

    @Inject
    ElastiCacheService service;

    @BeforeAll
    static void requireDocker() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker must be available for a Valkey node");
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterAll
    static void cleanup() {
        cloudWatch("DeleteResourceMetricsConfiguration", "{\"ResourceArn\":\"" + ARN + "\"}");
        request("DeleteReplicationGroup").formParam("ReplicationGroupId", GROUP_ID).post("/");
        request("DeleteUserGroup").formParam("UserGroupId", USER_GROUP).post("/");
        for (String user : List.of(APP_USER, DEFAULT_USER)) {
            request("DeleteUser").formParam("UserId", user).post("/");
        }
    }

    @Test
    @Order(1)
    void createAGroupAndWriteThroughItsUserGroup() throws Exception {
        createUser(DEFAULT_USER, "default", "on ~* &* +@all");
        createUser(APP_USER, APP_USER, "on ~app:* -@all +get +set");
        request("CreateUserGroup")
                .formParam("UserGroupId", USER_GROUP)
                .formParam("Engine", "valkey")
                .formParam("UserIds.member.1", DEFAULT_USER)
                .formParam("UserIds.member.2", APP_USER)
                .post("/").then().statusCode(200);
        request("CreateReplicationGroup")
                .formParam("ReplicationGroupId", GROUP_ID)
                .formParam("ReplicationGroupDescription", "OpenTelemetry metrics")
                .formParam("Engine", "valkey")
                .formParam("TransitEncryptionEnabled", "true")
                .formParam("UserGroupIds.member.1", USER_GROUP)
                .post("/").then().statusCode(200);

        // The group is not in the default account and Region, so it is found among every account's.
        int port = service.runningGroups().stream().filter(running -> ARN.equals(running.group().getArn()))
                .findFirst().orElseThrow().group().getProxyPort();
        try (Socket socket = openSocket("localhost", port, true)) {
            assertEquals("+OK", command(socket, "AUTH", APP_USER, PASSWORD));
            assertEquals("+OK", command(socket, "SET", "app:cart", "3"));
            assertEquals("+OK", command(socket, "SET", "app:cart", "4"));
        }
    }

    @Test
    @Order(2)
    void theVendedMetricsAreReadAsTheAdministratorOnTheMinute() {
        publisher.publish(MINUTE.plusMillis(100));

        promQl().queryParam("query", "{\"valkey.command.calls\", \"valkey.command\"=\"SET\", "
                        + "\"@resource.aws.elasticache.replication_group.id\"=\"" + GROUP_ID + "\"}")
                .queryParam("time", MINUTE.getEpochSecond())
                .get("/api/v1/query")
                .then().statusCode(200)
                .body("data.result", hasSize(1))
                .body("data.result[0].value[1]", equalTo("2"))
                .body("data.result[0].metric.'valkey.command.type'", equalTo("write"))
                .body("data.result[0].metric.'valkey.command.category'", equalTo("string"))
                .body("data.result[0].metric.'valkey.role'", equalTo("primary"))
                .body("data.result[0].metric.'@resource.aws.elasticache.node.id'", equalTo(GROUP_ID + "-001"))
                .body("data.result[0].metric.'@instrumentation.cloudwatch.solution'", equalTo("vended"));
        for (String series : List.of("\"system.network.io\", \"network.io.direction\"=\"receive\"",
                "\"system.memory.usage\", \"system.memory.state\"=\"free\"",
                "\"process.cpu.time\", \"cpu.mode\"=\"user\", \"thread.type\"=\"main\"")) {
            promQl().queryParam("query", "{" + series + ", \"@resource.aws.elasticache.replication_group.id\"=\""
                            + GROUP_ID + "\"}")
                    .queryParam("time", MINUTE.getEpochSecond())
                    .get("/api/v1/query")
                    .then().statusCode(200)
                    .body("data.result", hasSize(1))
                    .body("data.result[0].value[1]", not(equalTo("0")))
                    .body("data.result[0].metric.'valkey.role'", equalTo("primary"));
        }
    }

    @Test
    @Order(3)
    void aSelectedMetricIsEmittedOnTheNextQuarterAsDetailed() {
        cloudWatch("CreateResourceMetricsConfiguration", """
                {"ResourceArn":"%s","MetricSelections":[{"IncludeMetrics":["valkey.clients.tracking"]}]}
                """.formatted(ARN)).then().statusCode(200);
        Instant quarter = MINUTE.plusSeconds(15);

        publisher.publish(quarter.plusMillis(100));

        promQl().queryParam("query", "{\"valkey.clients.tracking\", "
                        + "\"@resource.aws.elasticache.replication_group.id\"=\"" + GROUP_ID + "\"}")
                .queryParam("time", quarter.getEpochSecond())
                .get("/api/v1/query")
                .then().statusCode(200)
                .body("data.result", hasSize(1))
                .body("data.result[0].value[1]", equalTo("0"))
                .body("data.result[0].metric.'@instrumentation.cloudwatch.solution'", equalTo("detailed"));
    }

    @Test
    @Order(4)
    void aNetworkRateIsTheDistributionOfTheRatesSampledFromTheNodesContainer() {
        AtomicReference<Instant> minute = new AtomicReference<>(MINUTE);
        String receive = "{\"system.network.io.rate\", \"network.io.direction\"=\"receive\", "
                + "\"@resource.aws.elasticache.replication_group.id\"=\"" + GROUP_ID + "\"}";

        // Each minute drains the rates sampled since the one before, so the next is tried until Docker has sent two.
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofSeconds(2)).untilAsserted(() -> {
            Instant next = minute.updateAndGet(previous -> previous.plusSeconds(60));
            publisher.publish(next.plusMillis(100));
            promQl().queryParam("query", "histogram_count(" + receive + ")")
                    .queryParam("time", next.getEpochSecond())
                    .get("/api/v1/query")
                    .then().statusCode(200)
                    .body("data.result", hasSize(1))
                    .body("data.result[0].value[1]", not(equalTo("0")));
        });
    }

    private static void createUser(String userId, String userName, String accessString) {
        request("CreateUser")
                .formParam("UserId", userId)
                .formParam("UserName", userName)
                .formParam("Engine", "valkey")
                .formParam("AccessString", accessString)
                .formParam("AuthenticationMode.Type", "password")
                .formParam("AuthenticationMode.Passwords.member.1", PASSWORD)
                .post("/").then().statusCode(200);
    }

    private static RequestSpecification request(String action) {
        return given().port(baseUri.getPort()).formParam("Action", action).header("Authorization", auth("elasticache"));
    }

    private static Response cloudWatch(String operation, String body) {
        return given().port(baseUri.getPort()).contentType("application/x-amz-json-1.0")
                .header("Authorization", auth("monitoring"))
                .header("X-Amz-Target", "GraniteServiceVersion20100801." + operation)
                .body(body).post("/");
    }

    private static RequestSpecification promQl() {
        return given().port(baseUri.getPort())
                .filter(AwsRequestSigner.signedAs(ACCOUNT, "test", "monitoring").inRegion(REGION));
    }

    private static String auth(String service) {
        return "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20261204/" + REGION + "/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
