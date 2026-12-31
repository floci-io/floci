package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.EventBridgeException;
import software.amazon.awssdk.services.eventbridge.model.EventBus;
import software.amazon.awssdk.services.eventbridge.model.ListEventBusesResponse;
import software.amazon.awssdk.services.eventbridge.model.ListTargetsByRuleResponse;
import software.amazon.awssdk.services.eventbridge.model.Target;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class EventBridgeListTargetsAndBusesPaginationIntegrationTest {

    private static final String ACCOUNT = "741665000002";
    private static final Region REGION = Region.EU_NORTH_1;
    private final String prefix = "paging-" + UUID.randomUUID() + "-";
    private final List<String> buses = new ArrayList<>();
    private final List<String> rules = new ArrayList<>();
    private EventBridgeClient client;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void openClient() {
        client = EventBridgeClient.builder().endpointOverride(URI.create("http://localhost:" + RestAssured.port))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCOUNT, "test")))
                .build();
    }

    @AfterEach
    void cleanUp() {
        try {
            for (String rule : rules) {
                client.removeTargets(request -> request.rule(rule).ids("t1", "t2", "t3").force(true));
                client.deleteRule(request -> request.name(rule));
            }
            for (String bus : buses) {
                client.deleteEventBus(request -> request.name(bus));
            }
        } finally {
            client.close();
        }
    }

    @Test
    void listTargetsByRuleWalksTargetsOnePageAtATime() {
        String rule = prefix + "rule";
        client.putRule(request -> request.name(rule).scheduleExpression("rate(1 minute)"));
        rules.add(rule);
        client.putTargets(request -> request.rule(rule).targets(
                target("t3"), target("t1"), target("t2")));

        List<String> seen = new ArrayList<>();
        ListTargetsByRuleResponse first = client.listTargetsByRule(request -> request.rule(rule).limit(2));
        first.targets().forEach(target -> seen.add(target.id()));
        assertNotNull(first.nextToken());
        ListTargetsByRuleResponse last = client.listTargetsByRule(
                request -> request.rule(rule).limit(2).nextToken(first.nextToken()));
        last.targets().forEach(target -> seen.add(target.id()));
        assertNull(last.nextToken());

        assertEquals(List.of("t1", "t2", "t3"), seen);
    }

    @Test
    void listEventBusesWalksBusesOnePageAtATime() {
        for (String suffix : List.of("c", "a", "b")) {
            client.createEventBus(request -> request.name(prefix + suffix));
            buses.add(prefix + suffix);
        }

        ListEventBusesResponse first = client.listEventBuses(request -> request.namePrefix(prefix).limit(2));
        assertEquals(List.of(prefix + "a", prefix + "b"), first.eventBuses().stream().map(EventBus::name).toList());
        assertNotNull(first.nextToken());
        ListEventBusesResponse last = client.listEventBuses(
                request -> request.namePrefix(prefix).limit(2).nextToken(first.nextToken()));
        assertEquals(List.of(prefix + "c"), last.eventBuses().stream().map(EventBus::name).toList());
        assertNull(last.nextToken());
    }

    @Test
    void outOfRangeLimitIsAValidationError() {
        EventBridgeException error = assertThrows(EventBridgeException.class,
                () -> client.listEventBuses(request -> request.limit(101)));
        assertEquals("ValidationException", error.awsErrorDetails().errorCode());
    }

    @Test
    void listTargetsByRuleRefusesAnOutOfRangeLimitAndAnotherRulesToken() {
        String first = prefix + "first";
        String second = prefix + "second";
        for (String rule : List.of(first, second)) {
            client.putRule(request -> request.name(rule).scheduleExpression("rate(1 minute)"));
            rules.add(rule);
            client.putTargets(request -> request.rule(rule).targets(target("t1"), target("t2")));
        }
        String token = client.listTargetsByRule(request -> request.rule(first).limit(1)).nextToken();

        EventBridgeException foreign = assertThrows(EventBridgeException.class,
                () -> client.listTargetsByRule(request -> request.rule(second).limit(1).nextToken(token)));
        assertEquals("InvalidToken", foreign.awsErrorDetails().errorCode());
        EventBridgeException limit = assertThrows(EventBridgeException.class,
                () -> client.listTargetsByRule(request -> request.rule(first).limit(101)));
        assertEquals("ValidationException", limit.awsErrorDetails().errorCode());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
        "ListEventBuses|{'NextToken':true}",
        "ListEventBuses|{'NextToken':[]}",
        "ListTargetsByRule|{'Rule':'any','NextToken':7}"})
    void aNonStringNextTokenIsASerializationError(String operation, String body) {
        given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSEvents." + operation)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260101/"
                        + REGION.id() + "/events/aws4_request")
                .body(body.replace('\'', '"')).post("/")
                .then().statusCode(400).body("__type", equalTo("SerializationException"));
    }

    private static Target target(String id) {
        return Target.builder().id(id).arn("arn:aws:sqs:eu-north-1:" + ACCOUNT + ":" + id).build();
    }
}
