package io.floci.aws.services.apigateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.services.apigateway.ApiGatewayMethodParameters.methodDeclaring;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Covers the REST (v1) VPC Link operations and stage-level response caching, both previously absent.
 *
 * <p>Floci has no real VPC, so a VPC_LINK integration routes straight to its URI. What is enforced
 * is the misconfiguration AWS also rejects: naming a link that does not exist.
 *
 * <p>Caching follows AWS's two-level switch: the stage needs a cache cluster and the method needs
 * caching enabled, and the entry is keyed by the integration's {@code cacheKeyParameters}.
 */
@QuarkusTest
class ApiGatewayVpcLinkAndCachingTest {

    private static HttpServer backend;
    private static int backendPort;
    /** Counts backend hits, so a cache hit is observable as the absence of one. */
    private static final AtomicInteger backendHits = new AtomicInteger();

    private final List<String> createdApis = new ArrayList<>();
    private final List<String> createdLinks = new ArrayList<>();

    @BeforeAll
    static void startBackend() throws IOException {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", ApiGatewayVpcLinkAndCachingTest::handle);
        backend.start();
        backendPort = backend.getAddress().getPort();
    }

    @AfterAll
    static void stopBackend() {
        if (backend != null) backend.stop(0);
    }

    private static void handle(HttpExchange exchange) throws IOException {
        int hit = backendHits.incrementAndGet();
        byte[] response = ("{\"hit\":" + hit + "}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, response.length);
        exchange.getResponseBody().write(response);
        exchange.close();
    }

    @AfterEach
    void cleanup() {
        for (String apiId : createdApis) {
            given().when().delete("/restapis/" + apiId).then().statusCode(202);
        }
        createdApis.clear();
        for (String linkId : createdLinks) {
            given().when().delete("/vpclinks/" + linkId);
        }
        createdLinks.clear();
    }

    private String createVpcLink(String name) {
        String id = given().contentType(ContentType.JSON)
                .body("{\"name\":\"" + name + "\",\"targetArns\":"
                        + "[\"arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/net/nlb/abc\"]}")
                .when().post("/vpclinks")
                .then().statusCode(202).body("id", notNullValue())
                .extract().path("id");
        createdLinks.add(id);
        return id;
    }

    /** A deployed API with a GET /widget method; caller supplies integration and stage extras. */
    private String createApi(String name, String integrationExtras, String stageExtras) {
        String apiId = given().contentType(ContentType.JSON)
                .body("{\"name\":\"" + name + "\"}")
                .when().post("/restapis").then().statusCode(201).extract().path("id");
        createdApis.add(apiId);

        String rootId = given().when().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");
        String resourceId = given().contentType(ContentType.JSON)
                .body("{\"pathPart\":\"widget\"}")
                .when().post("/restapis/" + apiId + "/resources/" + rootId)
                .then().statusCode(201).extract().path("id");

        given().contentType(ContentType.JSON)
                .body(methodDeclaring("NONE", List.of("method.request.querystring.tenant")))
                .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET")
                .then().statusCode(201);

        given().contentType(ContentType.JSON)
                .body("{\"type\":\"HTTP_PROXY\",\"httpMethod\":\"GET\","
                        + "\"uri\":\"http://127.0.0.1:" + backendPort + "/widget\"" + integrationExtras + "}")
                .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET/integration")
                .then().statusCode(201);

        String deploymentId = given().contentType(ContentType.JSON).body("{}")
                .when().post("/restapis/" + apiId + "/deployments")
                .then().statusCode(201).extract().path("id");
        given().contentType(ContentType.JSON)
                .body("{\"stageName\":\"test\",\"deploymentId\":\"" + deploymentId + "\"" + stageExtras + "}")
                .when().post("/restapis/" + apiId + "/stages")
                .then().statusCode(201);

        return apiId;
    }

    /**
     * A deployed API with GET /alpha and GET /beta, both proxying to the same backend with caching
     * on. When {@code cacheNamespace} is non-null both integrations declare it, which is how AWS
     * lets separate resources return the same cached data.
     */
    private String createTwoResourceApi(String name, String cacheNamespace) {
        String apiId = given().contentType(ContentType.JSON)
                .body("{\"name\":\"" + name + "\"}")
                .when().post("/restapis").then().statusCode(201).extract().path("id");
        createdApis.add(apiId);

        String rootId = given().when().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");

        String namespaceField = cacheNamespace == null
                ? "" : ",\"cacheNamespace\":\"" + cacheNamespace + "\"";
        for (String pathPart : List.of("alpha", "beta")) {
            String resourceId = given().contentType(ContentType.JSON)
                    .body("{\"pathPart\":\"" + pathPart + "\"}")
                    .when().post("/restapis/" + apiId + "/resources/" + rootId)
                    .then().statusCode(201).extract().path("id");

            given().contentType(ContentType.JSON).body("{\"authorizationType\":\"NONE\"}")
                    .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET")
                    .then().statusCode(201);

            given().contentType(ContentType.JSON)
                    .body("{\"type\":\"HTTP_PROXY\",\"httpMethod\":\"GET\","
                            + "\"uri\":\"http://127.0.0.1:" + backendPort + "/widget\""
                            + namespaceField + "}")
                    .when().put("/restapis/" + apiId + "/resources/" + resourceId
                            + "/methods/GET/integration")
                    .then().statusCode(201);
        }

        String deploymentId = given().contentType(ContentType.JSON).body("{}")
                .when().post("/restapis/" + apiId + "/deployments")
                .then().statusCode(201).extract().path("id");
        given().contentType(ContentType.JSON)
                .body("{\"stageName\":\"test\",\"deploymentId\":\"" + deploymentId + "\","
                        + "\"cacheClusterEnabled\":true}")
                .when().post("/restapis/" + apiId + "/stages")
                .then().statusCode(201);

        patchStage(apiId, replaceOp("/~1alpha/GET/caching/enabled", "true"),
                replaceOp("/~1beta/GET/caching/enabled", "true")).statusCode(200);

        return apiId;
    }

    private static ValidatableResponse patchStage(String apiId, String... operations) {
        return patchNamedStage(apiId, "test", operations);
    }

    private static ValidatableResponse patchNamedStage(String apiId, String stageName, String... operations) {
        return given().contentType(ContentType.JSON)
                .body("{\"patchOperations\":[" + String.join(",", operations) + "]}")
                .when().patch("/restapis/" + apiId + "/stages/" + stageName).then();
    }

    /** CreateDeployment to {@code stageName}, with the request's extra fields. */
    private static void deployTo(String apiId, String stageName, String extras) {
        given().contentType(ContentType.JSON)
                .body("{\"stageName\":\"" + stageName + "\"" + extras + "}")
                .when().post("/restapis/" + apiId + "/deployments")
                .then().statusCode(201);
    }

    private static void getWidget(String apiId, String stageName, int expectedHit) {
        given().when().get("/execute-api/" + apiId + "/" + stageName + "/widget")
                .then().statusCode(200).body("hit", equalTo(expectedHit));
    }

    private static String replaceOp(String path, String value) {
        return "{\"op\":\"replace\",\"path\":\"" + path + "\",\"value\":\"" + value + "\"}";
    }

    /** Turns on caching for GET /widget on the stage. */
    private void enableMethodCaching(String apiId, int ttlSeconds) {
        patchStage(apiId, replaceOp("/~1widget/GET/caching/enabled", "true"),
                replaceOp("/~1widget/GET/caching/ttlInSeconds", String.valueOf(ttlSeconds))).statusCode(200);
    }

    @Test
    void vpcLinkCrudRoundTrips() {
        String linkId = createVpcLink("crud-link");

        given().when().get("/vpclinks/" + linkId)
                .then().statusCode(200)
                .body("name", equalTo("crud-link"))
                .body("status", equalTo("AVAILABLE"))
                .body("targetArns", contains(
                        "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/net/nlb/abc"));

        given().when().get("/vpclinks").then().statusCode(200).body("item.id", contains(linkId));

        given().contentType(ContentType.JSON)
                .body("{\"patchOperations\":[{\"op\":\"replace\",\"path\":\"/name\",\"value\":\"renamed\"}]}")
                .when().patch("/vpclinks/" + linkId)
                .then().statusCode(200).body("name", equalTo("renamed"));

        given().when().delete("/vpclinks/" + linkId).then().statusCode(202);
        given().when().get("/vpclinks/" + linkId).then().statusCode(404);
        createdLinks.remove(linkId);
    }

    @Test
    void createVpcLinkRequiresATargetArn() {
        given().contentType(ContentType.JSON).body("{\"name\":\"no-targets\"}")
                .when().post("/vpclinks").then().statusCode(400);
    }

    @Test
    void vpcLinkIntegrationRoutesWhenTheLinkExists() {
        String linkId = createVpcLink("routing-link");
        String apiId = createApi("vpclink-ok",
                ",\"connectionType\":\"VPC_LINK\",\"connectionId\":\"" + linkId + "\"", "");

        given().when().get("/execute-api/" + apiId + "/test/widget").then().statusCode(200);
    }

    @Test
    void v1VpcLinkIntegrationResolvesStageVariable() {
        String linkId = createVpcLink("stage-variable-v1-link");
        String apiId = createApi("vpclink-stage-variable-v1",
                ",\"connectionType\":\"VPC_LINK\",\"connectionId\":\"${stageVariables.vpcLinkId}\"",
                ",\"variables\":{\"vpcLinkId\":\"" + linkId + "\"}");

        given().when().get("/restapis/" + apiId + "/stages/test")
                .then().statusCode(200).body("variables.vpcLinkId", equalTo(linkId));
        given().when().get("/execute-api/" + apiId + "/test/widget").then().statusCode(200);
    }

    @Test
    void v2VpcLinkIntegrationResolvesStageVariable() {
        String linkId = given().contentType(ContentType.JSON)
                .body("{\"name\":\"stage-variable-v2-link\",\"subnetIds\":[\"subnet-test\"],"
                        + "\"securityGroupIds\":[\"sg-test\"]}")
                .when().post("/v2/vpclinks").then().statusCode(201)
                .extract().path("vpcLinkId");
        try {
            String apiId = createApi("vpclink-stage-variable-v2",
                    ",\"connectionType\":\"VPC_LINK\",\"connectionId\":\"${stageVariables.vpcLinkId}\"",
                    ",\"variables\":{\"vpcLinkId\":\"" + linkId + "\"}");

            given().when().get("/restapis/" + apiId + "/stages/test")
                    .then().statusCode(200).body("variables.vpcLinkId", equalTo(linkId));
            given().when().get("/execute-api/" + apiId + "/test/widget").then().statusCode(200);
        } finally {
            given().when().delete("/v2/vpclinks/" + linkId).then().statusCode(202);
        }
    }

    @Test
    void vpcLinkIntegrationIsRejectedWhenTheLinkIsUnknown() {
        String apiId = createApi("vpclink-missing",
                ",\"connectionType\":\"VPC_LINK\",\"connectionId\":\"does-not-exist\"", "");

        given().when().get("/execute-api/" + apiId + "/test/widget").then().statusCode(502);
    }

    @Test
    void cachingServesTheSecondRequestWithoutHittingTheBackend() {
        backendHits.set(0);
        String apiId = createApi("cache-on", "", ",\"cacheClusterEnabled\":true");
        enableMethodCaching(apiId, 300);

        getWidget(apiId, "test", 1);
        getWidget(apiId, "test", 1);

        assertEquals(1, backendHits.get(), "second request should have been served from the cache");
    }

    @Test
    void aCacheTurnedOnByUpdateStageServesTheSecondRequest() {
        backendHits.set(0);
        String apiId = createApi("cache-patched-on", "", "");
        enableMethodCaching(apiId, 300);

        patchStage(apiId, replaceOp("/cacheClusterEnabled", "true"), replaceOp("/cacheClusterSize", "0.5"))
                .statusCode(200).body("cacheClusterEnabled", equalTo(true)).body("cacheClusterSize", equalTo("0.5"));
        given().when().get("/execute-api/" + apiId + "/test/widget").then().statusCode(200);
        given().when().get("/execute-api/" + apiId + "/test/widget").then().statusCode(200);

        assertEquals(1, backendHits.get(), "the cache UpdateStage turned on should serve the second request");
    }

    @Test
    void updateStageTurnsTheCacheOnOnlyWithASizeAwsOffers() {
        String apiId = createApi("cache-patched-size", "", "");

        patchStage(apiId, replaceOp("/cacheClusterEnabled", "true"))
                .statusCode(400).body("message", equalTo("Invalid stage cache size: null"));
        // With the cache off AWS keeps any size, and checks it once the cache goes on.
        patchStage(apiId, replaceOp("/cacheClusterSize", "2"))
                .statusCode(200).body("cacheClusterEnabled", equalTo(false)).body("cacheClusterSize", equalTo("2"));
        patchStage(apiId, replaceOp("/cacheClusterEnabled", "true"))
                .statusCode(400).body("message", equalTo("Invalid stage cache size: 2"));
        patchStage(apiId, replaceOp("/cacheClusterEnabled", "true"), replaceOp("/cacheClusterSize", "1.6"))
                .statusCode(200).body("cacheClusterEnabled", equalTo(true)).body("cacheClusterSize", equalTo("1.6"));
        patchStage(apiId, replaceOp("/cacheClusterSize", "2"))
                .statusCode(400).body("message", equalTo("Invalid stage cache size: 2"));
        // Turning the cache off keeps its size.
        patchStage(apiId, replaceOp("/cacheClusterEnabled", "false"))
                .statusCode(200).body("cacheClusterEnabled", equalTo(false)).body("cacheClusterSize", equalTo("1.6"));
    }

    @Test
    void eachStageAnswersFromItsOwnCache() {
        backendHits.set(0);
        String apiId = createApi("cache-two-stages", "", ",\"cacheClusterEnabled\":true");
        enableMethodCaching(apiId, 300);
        deployTo(apiId, "prod", ",\"cacheClusterEnabled\":true");
        patchNamedStage(apiId, "prod", replaceOp("/~1widget/GET/caching/enabled", "true")).statusCode(200);

        getWidget(apiId, "test", 1);
        getWidget(apiId, "prod", 2);
        getWidget(apiId, "test", 1);
        getWidget(apiId, "prod", 2);
    }

    @Test
    void aCacheTurnedOffAndOnAgainStartsEmpty() {
        backendHits.set(0);
        String apiId = createApi("cache-off-on", "", ",\"cacheClusterEnabled\":true");
        enableMethodCaching(apiId, 300);
        getWidget(apiId, "test", 1);

        deployTo(apiId, "test", ",\"cacheClusterEnabled\":false");
        deployTo(apiId, "test", ",\"cacheClusterEnabled\":true");

        getWidget(apiId, "test", 2);
        getWidget(apiId, "test", 2);
    }

    @Test
    void aResizedCacheStartsEmpty() {
        backendHits.set(0);
        // "API Gateway changes caching capacity by removing the existing cache instance and creating a new
        // one with a modified capacity. All existing cached data is deleted."
        String apiId = createApi("cache-resized", "", ",\"cacheClusterEnabled\":true");
        enableMethodCaching(apiId, 300);
        getWidget(apiId, "test", 1);

        patchStage(apiId, replaceOp("/cacheClusterSize", "1.6")).statusCode(200);

        getWidget(apiId, "test", 2);
        getWidget(apiId, "test", 2);
    }

    @Test
    void flushStageCacheEmptiesThatStagesCacheOnly() {
        backendHits.set(0);
        String apiId = createApi("cache-flushed", "", ",\"cacheClusterEnabled\":true");
        enableMethodCaching(apiId, 300);
        deployTo(apiId, "prod", ",\"cacheClusterEnabled\":true");
        patchNamedStage(apiId, "prod", replaceOp("/~1widget/GET/caching/enabled", "true")).statusCode(200);
        getWidget(apiId, "test", 1);
        getWidget(apiId, "prod", 2);

        given().when().delete("/restapis/" + apiId + "/stages/test/cache/data").then().statusCode(202);

        getWidget(apiId, "test", 3);
        getWidget(apiId, "test", 3);
        getWidget(apiId, "prod", 2);
    }

    @Test
    void flushStageCacheIsAcceptedForAStageWithoutACacheCluster() {
        String apiId = createApi("cache-flush-off", "", "");

        given().when().delete("/restapis/" + apiId + "/stages/test/cache/data").then().statusCode(202);
        given().when().delete("/restapis/" + apiId + "/stages/test/cache/data").then().statusCode(202);
    }

    @Test
    void aStageCreatedAgainStartsWithAnEmptyCache() {
        backendHits.set(0);
        String apiId = createApi("cache-stage-again", "", ",\"cacheClusterEnabled\":true");
        enableMethodCaching(apiId, 300);
        getWidget(apiId, "test", 1);

        given().when().delete("/restapis/" + apiId + "/stages/test").then().statusCode(202);
        deployTo(apiId, "test", ",\"cacheClusterEnabled\":true");
        enableMethodCaching(apiId, 300);

        getWidget(apiId, "test", 2);
    }

    @Test
    void aFailedUpdateStageChangesNothing() {
        // AWS applies a patch whole or not at all: one operation it refuses leaves the operations before it unapplied.
        String apiId = createApi("patch-all-or-nothing", "", "");

        patchStage(apiId, replaceOp("/description", "changed"), replaceOp("/variables/a", "1"),
                replaceOp("/cacheClusterEnabled", "true"), replaceOp("/cacheClusterSize", "0.5"),
                replaceOp("/*/*/metrics/enabled", "true"), replaceOp("/*/*/throttling/burstLimit", "abc"))
                .statusCode(400).body("message", equalTo("Invalid throttling setting"));

        given().when().get("/restapis/" + apiId + "/stages/test").then().statusCode(200)
                .body("description", nullValue())
                .body("variables.a", nullValue())
                .body("cacheClusterEnabled", equalTo(false))
                .body("methodSettings.'*/*'", nullValue());
    }

    @Test
    void updateStageRefusesANonNumericThrottlingOrCacheTtl() {
        String apiId = createApi("patch-bad-numbers", "", "");

        patchStage(apiId, replaceOp("/*/*/throttling/rateLimit", "fast"))
                .statusCode(400).body("message", equalTo("Invalid throttling setting"));
        patchStage(apiId, replaceOp("/~1widget/GET/caching/ttlInSeconds", "x")).statusCode(400)
                .body("message", equalTo("Invalid time-to-live setting, must be an integer no greater than 3600"));

        given().when().get("/restapis/" + apiId + "/stages/test").then().statusCode(200)
                .body("methodSettings.'*/*'", nullValue())
                .body("methodSettings.'~1widget/GET'", nullValue());
    }

    @Test
    void updateStageRefusesACacheTtlAbove3600() {
        // AWS refuses 3601 and stores 3600 and negative TTLs (measured).
        String apiId = createApi("patch-ttl-bound", "", "");

        patchStage(apiId, replaceOp("/*/*/caching/ttlInSeconds", "3601")).statusCode(400)
                .body("message", equalTo("Invalid time-to-live setting, must be an integer no greater than 3600"));
        given().when().get("/restapis/" + apiId + "/stages/test").then().statusCode(200)
                .body("methodSettings.'*/*'", nullValue());

        patchStage(apiId, replaceOp("/*/*/caching/ttlInSeconds", "3600")).statusCode(200)
                .body("methodSettings.'*/*'.cacheTtlInSeconds", equalTo(3600));
        patchStage(apiId, replaceOp("/*/*/caching/ttlInSeconds", "-1")).statusCode(200)
                .body("methodSettings.'*/*'.cacheTtlInSeconds", equalTo(-1));
    }

    @Test
    void aFailedUpdateStageKeepsTheStagesCachedResponses() {
        backendHits.set(0);
        String apiId = createApi("cache-failed-patch", "", ",\"cacheClusterEnabled\":true");
        enableMethodCaching(apiId, 300);
        getWidget(apiId, "test", 1);

        patchStage(apiId, replaceOp("/cacheClusterEnabled", "false"), replaceOp("/*/*/throttling/burstLimit", "abc"))
                .statusCode(400);

        getWidget(apiId, "test", 1);
    }

    @Test
    void cachingIsOffWhenTheStageHasNoCacheCluster() {
        backendHits.set(0);
        // Method-level caching alone is not enough: AWS needs the stage's cache cluster too.
        String apiId = createApi("cache-no-cluster", "", "");
        enableMethodCaching(apiId, 300);

        given().when().get("/execute-api/" + apiId + "/test/widget").then().statusCode(200);
        given().when().get("/execute-api/" + apiId + "/test/widget").then().statusCode(200);

        assertEquals(2, backendHits.get(), "without a cache cluster every request reaches the backend");
    }

    @Test
    void aTtlOfZeroTurnsTheMethodsCachingOff() {
        backendHits.set(0);
        // The caching guide: "TTL=0 means caching is disabled."
        String apiId = createApi("cache-ttl-zero", "", ",\"cacheClusterEnabled\":true");
        enableMethodCaching(apiId, 0);

        given().when().get("/execute-api/" + apiId + "/test/widget").then().statusCode(200);
        given().when().get("/execute-api/" + apiId + "/test/widget").then().statusCode(200);

        assertEquals(2, backendHits.get(), "with a TTL of 0 every request reaches the backend");
    }

    @Test
    void cacheKeyParametersSeparateEntries() {
        backendHits.set(0);
        String apiId = createApi("cache-keys",
                ",\"cacheKeyParameters\":[\"method.request.querystring.tenant\"]",
                ",\"cacheClusterEnabled\":true");
        enableMethodCaching(apiId, 300);

        given().when().get("/execute-api/" + apiId + "/test/widget?tenant=a").then().statusCode(200);
        given().when().get("/execute-api/" + apiId + "/test/widget?tenant=a").then().statusCode(200);
        // A different value for a declared cache key parameter is a different entry.
        given().when().get("/execute-api/" + apiId + "/test/widget?tenant=b").then().statusCode(200);

        assertEquals(2, backendHits.get(), "tenant=a should be cached, tenant=b should miss");
    }

    @Test
    void aMappedIntegrationParameterKeySeparatesEntriesByTheValueItMaps() {
        backendHits.set(0);
        String apiId = createApi("cache-mapped-key",
                ",\"requestParameters\":{\"integration.request.querystring.t\":\"method.request.querystring.tenant\"}"
                        + ",\"cacheKeyParameters\":[\"integration.request.querystring.t\"]",
                ",\"cacheClusterEnabled\":true");
        enableMethodCaching(apiId, 300);

        given().when().get("/execute-api/" + apiId + "/test/widget?tenant=a").then().statusCode(200);
        given().when().get("/execute-api/" + apiId + "/test/widget?tenant=a").then().statusCode(200);
        given().when().get("/execute-api/" + apiId + "/test/widget?tenant=b").then().statusCode(200);

        assertEquals(2, backendHits.get(), "tenant=a should be cached, tenant=b should miss");
    }

    @Test
    void aMappedKeyReadsTheValueTheMappingGivesWhateverItsSource() {
        backendHits.set(0);
        String apiId = createApi("cache-mapped-context",
                ",\"requestParameters\":{\"integration.request.header.x-agent\":\"context.identity.userAgent\","
                        + "\"integration.request.querystring.ts\":\"method.request.multivaluequerystring.tenant\"}"
                        + ",\"cacheKeyParameters\":[\"integration.request.header.x-agent\","
                        + "\"integration.request.querystring.ts\"]",
                ",\"cacheClusterEnabled\":true");
        enableMethodCaching(apiId, 300);

        given().header("User-Agent", "a").when().get("/execute-api/" + apiId + "/test/widget?tenant=x").then().statusCode(200);
        given().header("User-Agent", "a").when().get("/execute-api/" + apiId + "/test/widget?tenant=x").then().statusCode(200);
        given().header("User-Agent", "b").when().get("/execute-api/" + apiId + "/test/widget?tenant=x").then().statusCode(200);
        given().header("User-Agent", "a").when().get("/execute-api/" + apiId + "/test/widget?tenant=x&tenant=y")
                .then().statusCode(200);

        assertEquals(3, backendHits.get(), "a new user agent or a second tenant value should miss");
    }

    @Test
    void aKeyKeepsValueBoundariesAndAbsenceApart() {
        backendHits.set(0);
        String apiId = createApi("cache-key-boundaries",
                ",\"requestParameters\":{\"integration.request.header.x-agent\":\"context.identity.userAgent\","
                        + "\"integration.request.querystring.ts\":\"method.request.multivaluequerystring.tenant\"}"
                        + ",\"cacheKeyParameters\":[\"integration.request.header.x-agent\","
                        + "\"integration.request.querystring.ts\"]",
                ",\"cacheClusterEnabled\":true");
        enableMethodCaching(apiId, 300);
        String url = "/execute-api/" + apiId + "/test/widget";

        // Two tenant values, then one value holding a comma.
        given().header("User-Agent", "a").when().get(url + "?tenant=x&tenant=y").then().statusCode(200);
        given().header("User-Agent", "a").queryParam("tenant", "x,y").when().get(url).then().statusCode(200);
        // No tenant, then the text "null".
        given().header("User-Agent", "a").when().get(url).then().statusCode(200);
        given().header("User-Agent", "a").queryParam("tenant", "null").when().get(url).then().statusCode(200);
        // A value spelling out the next parameter, then the next parameter carrying the rest.
        given().header("User-Agent", "a|integration.request.querystring.ts=b").when().get(url).then().statusCode(200);
        given().header("User-Agent", "a").queryParam("tenant", "b|integration.request.querystring.ts=null")
                .when().get(url).then().statusCode(200);
        assertEquals(6, backendHits.get(), "each request the backend sees differently should miss");

        given().header("User-Agent", "a").when().get(url + "?tenant=x&tenant=y").then().statusCode(200);
        assertEquals(6, backendHits.get(), "a repeated request should still be served from the cache");
    }

    @Test
    void aGreedyPathParameterSeparatesEntries() {
        backendHits.set(0);
        String apiId = given().contentType(ContentType.JSON)
                .body("{\"name\":\"cache-greedy\"}")
                .when().post("/restapis").then().statusCode(201).extract().path("id");
        createdApis.add(apiId);
        String rootId = given().when().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");
        String resourceId = given().contentType(ContentType.JSON)
                .body("{\"pathPart\":\"{proxy+}\"}")
                .when().post("/restapis/" + apiId + "/resources/" + rootId)
                .then().statusCode(201).extract().path("id");
        given().contentType(ContentType.JSON)
                .body("{\"authorizationType\":\"NONE\","
                        + "\"requestParameters\":{\"method.request.path.proxy\":true}}")
                .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET")
                .then().statusCode(201);
        // The cache key AWS's own proxy-resource examples declare.
        given().contentType(ContentType.JSON)
                .body("{\"type\":\"HTTP_PROXY\",\"httpMethod\":\"GET\","
                        + "\"uri\":\"http://127.0.0.1:" + backendPort + "/{proxy}\","
                        + "\"requestParameters\":{\"integration.request.path.proxy\":\"method.request.path.proxy\"},"
                        + "\"cacheKeyParameters\":[\"method.request.path.proxy\"]}")
                .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET/integration")
                .then().statusCode(201);
        String deploymentId = given().contentType(ContentType.JSON).body("{}")
                .when().post("/restapis/" + apiId + "/deployments")
                .then().statusCode(201).extract().path("id");
        given().contentType(ContentType.JSON)
                .body("{\"stageName\":\"test\",\"deploymentId\":\"" + deploymentId + "\","
                        + "\"cacheClusterEnabled\":true}")
                .when().post("/restapis/" + apiId + "/stages")
                .then().statusCode(201);
        given().contentType(ContentType.JSON)
                .body("{\"patchOperations\":["
                        + "{\"op\":\"replace\",\"path\":\"/~1{proxy+}/GET/caching/enabled\",\"value\":\"true\"}]}")
                .when().patch("/restapis/" + apiId + "/stages/test")
                .then().statusCode(200);

        given().when().get("/execute-api/" + apiId + "/test/orders/1")
                .then().statusCode(200).body("hit", equalTo(1));
        given().when().get("/execute-api/" + apiId + "/test/orders/1")
                .then().statusCode(200).body("hit", equalTo(1));
        // Another greedy path is another value of the cache key, so another entry.
        given().when().get("/execute-api/" + apiId + "/test/orders/2")
                .then().statusCode(200).body("hit", equalTo(2));

        assertEquals(2, backendHits.get(), "orders/1 should be cached, orders/2 should miss");
    }

    @Test
    void aSharedCacheNamespaceLetsTwoResourcesReturnTheSameCachedData() {
        backendHits.set(0);
        String apiId = createTwoResourceApi("cache-shared-ns", "reports");

        given().when().get("/execute-api/" + apiId + "/test/alpha")
                .then().statusCode(200).body("hit", equalTo(1));
        // AWS documents cacheNamespace as shareable across resources so that those resources can
        // return the same cached data. Folding the method and request path into the key would make
        // that impossible, since two resources never share a path.
        given().when().get("/execute-api/" + apiId + "/test/beta")
                .then().statusCode(200).body("hit", equalTo(1));

        assertEquals(1, backendHits.get(),
                "the second resource shares the namespace, so it should read the first one's entry");
    }

    @Test
    void resourcesKeepSeparateEntriesWithoutASharedNamespace() {
        backendHits.set(0);
        // cacheNamespace defaults to the resource id, so resources that did not opt into sharing
        // still get an entry each.
        String apiId = createTwoResourceApi("cache-default-ns", null);

        given().when().get("/execute-api/" + apiId + "/test/alpha").then().statusCode(200);
        given().when().get("/execute-api/" + apiId + "/test/beta").then().statusCode(200);

        assertEquals(2, backendHits.get(), "distinct default namespaces should not share an entry");
    }

    @Test
    void updateVpcLinkRejectsAnUnsupportedOperation() {
        String linkId = createVpcLink("patch-op-link");

        // AWS's patch-operation table supports only replace on a VPC link, and applying an
        // unsupported operation returns an error. Accepting remove here would have set the name to
        // the supplied value instead.
        given().contentType(ContentType.JSON)
                .body("{\"patchOperations\":[{\"op\":\"remove\",\"path\":\"/name\",\"value\":\"gone\"}]}")
                .when().patch("/vpclinks/" + linkId)
                .then().statusCode(400);

        given().when().get("/vpclinks/" + linkId)
                .then().statusCode(200).body("name", equalTo("patch-op-link"));
    }

    @Test
    void updateVpcLinkRejectsAnUnsupportedPath() {
        String linkId = createVpcLink("patch-path-link");

        // Only /name and /description are patchable. Silently ignoring /targetArns would report
        // success for a change that never happened.
        given().contentType(ContentType.JSON)
                .body("{\"patchOperations\":[{\"op\":\"replace\",\"path\":\"/targetArns\",\"value\":\"x\"}]}")
                .when().patch("/vpclinks/" + linkId)
                .then().statusCode(400);
    }

    @Test
    void stageReportsItsCacheClusterState() {
        String apiId = createApi("cache-reported", "", ",\"cacheClusterEnabled\":true");

        given().when().get("/restapis/" + apiId + "/stages/test")
                .then().statusCode(200)
                .body("cacheClusterEnabled", equalTo(true))
                .body("cacheClusterStatus", equalTo("AVAILABLE"));
    }
}
