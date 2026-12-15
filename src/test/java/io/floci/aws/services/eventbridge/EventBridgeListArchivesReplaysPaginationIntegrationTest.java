package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.Archive;
import software.amazon.awssdk.services.eventbridge.model.EventBridgeException;
import software.amazon.awssdk.services.eventbridge.model.ListArchivesRequest;
import software.amazon.awssdk.services.eventbridge.model.ListArchivesResponse;
import software.amazon.awssdk.services.eventbridge.model.ListReplaysRequest;
import software.amazon.awssdk.services.eventbridge.model.ListReplaysResponse;
import software.amazon.awssdk.services.eventbridge.model.Replay;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class EventBridgeListArchivesReplaysPaginationIntegrationTest {

    private static final String ACCOUNT = "741665000003";
    private static final Region REGION = Region.EU_NORTH_1;
    private final String prefix = "page-" + UUID.randomUUID() + "-";
    private final List<String> archives = new ArrayList<>();
    private String busArn;
    private EventBridgeClient client;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void openClient() {
        client = client(ACCOUNT, REGION);
        busArn = client.createEventBus(request -> request.name(prefix + "bus")).eventBusArn();
    }

    @AfterEach
    void cleanUp() {
        try {
            for (String name : archives) {
                client.deleteArchive(request -> request.archiveName(name));
            }
            client.deleteEventBus(request -> request.name(prefix + "bus"));
        } finally {
            client.close();
        }
    }

    @Test
    void sdkCallsWalkArchivesInNameOrder() {
        createArchive(prefix + "c");
        createArchive(prefix + "a");
        createArchive(prefix + "b");
        ListArchivesRequest request = ListArchivesRequest.builder().namePrefix(prefix).limit(1).build();
        ListArchivesResponse first = client.listArchives(request);
        assertEquals(List.of(prefix + "a"), names(first));
        assertNotNull(first.nextToken());
        ListArchivesResponse second = client.listArchives(request.toBuilder().nextToken(first.nextToken()).build());
        assertEquals(List.of(prefix + "b"), names(second));
        ListArchivesResponse last = client.listArchives(request.toBuilder().nextToken(second.nextToken()).build());
        assertEquals(List.of(prefix + "c"), names(last));
        assertNull(last.nextToken());
    }

    @Test
    void archiveTokenCannotCrossPrefixOrAccount() {
        createArchive(prefix + "a");
        createArchive(prefix + "b");
        String token = client.listArchives(request -> request.namePrefix(prefix).limit(1)).nextToken();
        assertNotNull(token);
        assertInvalidToken(() -> client.listArchives(request -> request.namePrefix(prefix + "a").limit(1).nextToken(token)));
        try (EventBridgeClient other = client("741665000004", REGION)) {
            assertInvalidToken(() -> other.listArchives(request -> request.namePrefix(prefix).limit(1).nextToken(token)));
        }
    }

    @Test
    void blankFiltersCountAsAbsentForTheSameCursor() {
        createArchive(prefix + "a");
        createArchive(prefix + "b");
        String token = client.listArchives(request -> request.namePrefix(" ").eventSourceArn(" ").limit(1)).nextToken();
        assertNotNull(token);
        ListArchivesResponse next = client.listArchives(request -> request.limit(1).nextToken(token));
        assertEquals(1, next.archives().size());
    }

    @Test
    void sdkCallsWalkReplaysInNameOrder() {
        String archiveArn = createArchive(prefix + "archive");
        startReplay(archiveArn, prefix + "r2");
        startReplay(archiveArn, prefix + "r1");
        startReplay(archiveArn, prefix + "r3");
        ListReplaysRequest request = ListReplaysRequest.builder().namePrefix(prefix).limit(2).build();
        ListReplaysResponse first = client.listReplays(request);
        assertEquals(List.of(prefix + "r1", prefix + "r2"), replayNames(first));
        assertNotNull(first.nextToken());
        ListReplaysResponse last = client.listReplays(request.toBuilder().nextToken(first.nextToken()).build());
        assertEquals(List.of(prefix + "r3"), replayNames(last));
        assertNull(last.nextToken());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ListArchives", "ListReplays"})
    void outOfRangeLimitsReturnValidationException(String action) {
        for (String limit : List.of("0", "101")) {
            assertEquals("ValidationException", raw(action, "{\"Limit\":" + limit + "}", 400).get("__type"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ListArchives", "ListReplays"})
    void malformedCursorsReturnInvalidToken(String action) {
        assertEquals("InvalidToken", raw(action, "{\"NextToken\":\"not-a-cursor\"}", 400).get("__type"));
    }

    private String createArchive(String name) {
        archives.add(name);
        return client.createArchive(request -> request.archiveName(name).eventSourceArn(busArn)).archiveArn();
    }

    private void startReplay(String archiveArn, String name) {
        Instant now = Instant.now();
        client.startReplay(request -> request.replayName(name).eventSourceArn(archiveArn)
                .eventStartTime(now.minusSeconds(60)).eventEndTime(now.minusSeconds(30))
                .destination(destination -> destination.arn(busArn)));
    }

    private static List<String> names(ListArchivesResponse response) {
        return response.archives().stream().map(Archive::archiveName).toList();
    }

    private static List<String> replayNames(ListReplaysResponse response) {
        return response.replays().stream().map(Replay::replayName).toList();
    }

    private static void assertInvalidToken(Runnable call) {
        EventBridgeException error = assertThrows(EventBridgeException.class, call::run);
        assertEquals(400, error.statusCode());
        assertEquals("InvalidToken", error.awsErrorDetails().errorCode());
    }

    private EventBridgeClient client(String account, Region region) {
        return EventBridgeClient.builder().endpointOverride(URI.create("http://localhost:" + RestAssured.port))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).region(region)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test"))).build();
    }

    private Map<String, Object> raw(String action, String body, int status) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSEvents." + action)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260101/" + REGION.id() + "/events/aws4_request")
                .body(body).post("/").then().statusCode(status).extract().jsonPath().getMap("");
    }
}
