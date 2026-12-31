package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * API Gateway authorizes a management call as its HTTP method on the path it names,
 * {@code arn:<partition>:apigateway:<region>::<path>}, with no account and without the {@code /v2} of an HTTP
 * API path, so a grant or a deny of {@code apigateway:GET} on a path covers that path's reads and no others. The
 * generated table of request resources reads it from the developer guide's ARN reference, and for a path the guide
 * gives no row, from its ARN format with the path as the resource path.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ApiGatewayPathArnEnforcementIntegrationTest {

    private static final String ADMIN = "test";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** Each user's access key ID, by user name. */
    private final Map<String, String> keys = new HashMap<>();

    @Test
    void getRestApisIsCheckedOnTheRestApisPath() {
        String user = user("apigw-restapis");

        policy(user, allow("apigateway:GET", "arn:aws:apigateway:*::/restapis"));
        get(user, "/restapis").statusCode(200);

        policy(user, allow("apigateway:GET", "arn:aws:apigateway:*::/restapis/*/stages"));
        refused(get(user, "/restapis"));

        policy(user, allow("apigateway:GET", "arn:aws:apigateway:eu-west-1::/restapis"));
        refused(get(user, "/restapis"));

        policy(user, allow("apigateway:*", "*") + ","
                + deny("apigateway:GET", "arn:aws:apigateway:us-east-1::/restapis"));
        refused(get(user, "/restapis"));
    }

    @Test
    void getStagesIsCheckedOnTheStagesPathOfItsApi() throws Exception {
        String apiId = createRestApi();
        String user = user("apigw-stages");

        policy(user, allow("apigateway:GET", "arn:aws:apigateway:*::/restapis/*/stages"));
        get(user, "/restapis/" + apiId + "/stages").statusCode(200);
        get(user, "/restapis/" + encodedFirstCharacter(apiId) + "/stages").statusCode(200);
        get(user, "/restapis/x/%2E%2E/" + apiId + "/stages").statusCode(200);
        assertReached(getAsWritten(user, "/restapis//" + apiId + "/stages"));
        assertReached(getAsWritten(user, "/restapis/x/%2E%2E//" + apiId + "/stages"));
        assertReached(getAsWritten(user, "/restapis/" + apiId + "//%2E%2E/stages"));

        policy(user, allow("apigateway:GET", "arn:aws:apigateway:*::/restapis"));
        refused(get(user, "/restapis/" + apiId + "/stages"));

        policy(user, allow("apigateway:*", "*") + ","
                + deny("apigateway:GET", "arn:aws:apigateway:*::/restapis/" + apiId + "/stages"));
        refused(get(user, "/restapis/" + apiId + "/stages"));
        refused(get(user, "/restapis/" + encodedFirstCharacter(apiId) + "/stages"));
        refused(get(user, "/restapis/x/%2E%2E/" + apiId + "/stages"));
        assertRefused(getAsWritten(user, "/restapis//" + apiId + "/stages"));
        assertRefused(getAsWritten(user, "/restapis/x/%2E%2E//" + apiId + "/stages"));
        assertRefused(getAsWritten(user, "/restapis/" + apiId + "//%2E%2E/stages"));
        get(user, "/restapis").statusCode(200);
    }

    @Test
    void getApisIsCheckedOnTheApisPathWithoutItsV2Prefix() {
        String user = user("apigw-apis");

        policy(user, allow("apigateway:GET", "arn:aws:apigateway:*::/apis"));
        get(user, "/v2/apis").statusCode(200);

        policy(user, allow("apigateway:GET", "arn:aws:apigateway:*::/v2/apis"));
        refused(get(user, "/v2/apis"));

        policy(user, allow("apigateway:*", "*") + ","
                + deny("apigateway:GET", "arn:aws:apigateway:*::/apis"));
        refused(get(user, "/v2/apis"));
    }

    @Test
    void getStageIsCheckedOnTheStageNameAsWritten() {
        String apiId = createHttpApiWithDefaultStage();
        String user = user("apigw-default-stage");

        policy(user, allow("apigateway:GET", "arn:aws:apigateway:*::/apis/" + apiId + "/stages/$default"));
        get(user, "/v2/apis/" + apiId + "/stages/$default").statusCode(200);
        get(user, "/v2/apis/" + apiId + "/stages/%24default").statusCode(200);

        policy(user, allow("apigateway:*", "*") + ","
                + deny("apigateway:GET", "arn:aws:apigateway:*::/apis/" + apiId + "/stages/$default"));
        refused(get(user, "/v2/apis/" + apiId + "/stages/%24default"));
    }

    @Test
    void getTagsIsCheckedOnTheEncodedArnItTagsHoweverItIsSent() {
        String apiId = createHttpApiWithDefaultStage();
        String apiArn = "arn:aws:apigateway:us-east-1::/apis/" + apiId;
        String encoded = "arn%3Aaws%3Aapigateway%3Aus-east-1%3A%3A%2Fapis%2F" + apiId;
        String user = user("apigw-tags");

        policy(user, allow("apigateway:GET", "arn:aws:apigateway:us-east-1::/tags/" + encoded));
        get(user, "/v2/tags/" + apiArn).statusCode(200);
        get(user, "/v2/tags/" + encoded).statusCode(200);

        policy(user, allow("apigateway:*", "*") + ","
                + deny("apigateway:GET", "arn:aws:apigateway:us-east-1::/tags/" + encoded));
        refused(get(user, "/v2/tags/" + apiArn));
        refused(get(user, "/v2/tags/" + encoded));
    }

    /**
     * A tagging route is checked as the action its HTTP method names: v1 tags a REST API with a PUT on
     * {@code /tags/<arn>}, the ARN sent encoded or not, the shared tags controller's bare {@code /tags} with a POST
     * naming the ARN in its body, and v2 an HTTP API with a POST on {@code /v2/tags/<arn>}. Each policy also grants
     * {@code apigateway:PATCH}, which tags need on the resource they go on beside the method's action.
     */
    @Test
    void eachTaggingRouteIsCheckedAsTheActionItsMethodNames() {
        String restApiId = createRestApi();
        String restArn = "arn:aws:apigateway:us-east-1::/restapis/" + restApiId;
        String encodedRestArn = "arn%3Aaws%3Aapigateway%3Aus-east-1%3A%3A%2Frestapis%2F" + restApiId;
        String httpArn = "arn:aws:apigateway:us-east-1::/apis/" + createHttpApiWithDefaultStage();
        String tags = "{\"tags\":{\"team\":\"a\"}}";
        String bare = "{\"resourceArn\":\"" + restArn + "\",\"tags\":{\"team\":\"b\"}}";
        String user = user("apigw-tagging");

        policy(user, allow("apigateway:POST", "*") + "," + allow("apigateway:PATCH", "*"));
        refused("apigateway:PUT", send(user, "PUT", "/tags/" + encodedRestArn, tags));
        refused("apigateway:PUT", send(user, "PUT", "/tags/" + restArn, tags));
        send(user, "POST", "/tags", bare).statusCode(200);
        send(user, "POST", "/v2/tags/" + httpArn, tags).statusCode(201);

        policy(user, allow("apigateway:PUT", "*") + "," + allow("apigateway:PATCH", "*"));
        send(user, "PUT", "/tags/" + encodedRestArn, tags).statusCode(204);
        send(user, "PUT", "/tags/" + restArn, tags).statusCode(204);
        refused("apigateway:POST", send(user, "POST", "/tags", bare));
        refused("apigateway:POST", send(user, "POST", "/v2/tags/" + httpArn, tags));
    }

    /**
     * A path the developer guide gives no row is checked on its ARN format with that path as the resource path: a
     * usage plan's usage is {@code /usageplans/<id>/usage}, which a grant on the plan does not cover.
     */
    @Test
    void getUsageIsCheckedOnItsOwnPath() {
        String planId = createUsagePlan();
        String usage = "/usageplans/" + planId + "/usage?startDate=2026-01-01&endDate=2026-01-02";
        String user = user("apigw-usage");

        policy(user, allow("apigateway:GET", "arn:aws:apigateway:*::/usageplans/" + planId + "/usage"));
        get(user, usage).statusCode(200);

        policy(user, allow("apigateway:GET", "arn:aws:apigateway:*::/usageplans/" + planId));
        refused(get(user, usage));

        policy(user, allow("apigateway:*", "*") + ","
                + deny("apigateway:GET", "arn:aws:apigateway:*::/usageplans/" + planId + "/usage"));
        refused(get(user, usage));
    }

    /**
     * An operation several actions authorize, CreateRestApi by POST and PUT and by UpdateRestApiPolicy for a policy,
     * is checked as its route's method on that route's path.
     */
    @Test
    void createRestApiIsCheckedAsItsMethodOnTheRestApisPath() {
        String user = user("apigw-create");
        String body = "{\"name\":\"apigw-path-" + suffix() + "\"}";

        policy(user, allow("apigateway:POST", "arn:aws:apigateway:*::/restapis/*"));
        refused("apigateway:POST", send(user, "POST", "/restapis", body));

        policy(user, allow("apigateway:POST", "arn:aws:apigateway:*::/restapis"));
        String apiId = send(user, "POST", "/restapis", body).statusCode(201).extract().path("id");
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                .delete("/restapis/" + apiId));
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags API Gateway keeps on a REST API, and a V1 resource under it,
     * which holds none of its own, has its REST API's, as the Developer Guide says child resources inherit them; an
     * HTTP API's resources inherit none, as the V2 API's do not. A caller allowed {@code apigateway:GET} only on
     * resources tagged {@code team=blue} reads the blue REST API, its resources and the blue HTTP API, and is refused
     * the red REST API, its resources and the HTTP API's routes.
     */
    @Test
    void aResourceTagConditionReadsTheTagsAV1ResourceHasFromItsRestApi() {
        String blue = createRestApi("{\"team\":\"blue\"}");
        String red = createRestApi("{\"team\":\"red\"}");
        String http = createHttpApi("{\"team\":\"blue\"}");
        String user = user("apigw-tags");
        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"apigateway:GET\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"blue\"}}}");

        get(user, "/restapis/" + blue).statusCode(200);
        get(user, "/restapis/" + blue + "/resources").statusCode(200);
        get(user, "/v2/apis/" + http).statusCode(200);
        refused(get(user, "/restapis/" + red));
        refused(get(user, "/restapis/" + red + "/resources"));
        refused(get(user, "/v2/apis/" + http + "/routes"));
    }

    private String createUsagePlan() {
        String planId = given()
                .header("Authorization", auth(ADMIN, "apigateway"))
                .contentType("application/json")
                .body("{\"name\":\"apigw-path-" + suffix() + "\"}")
        .when().post("/usageplans")
        .then().statusCode(201)
                .extract().path("id");
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                .delete("/usageplans/" + planId));
        return planId;
    }

    private String createHttpApi(String tags) {
        String apiId = given()
                .header("Authorization", auth(ADMIN, "apigateway"))
                .contentType("application/json")
                .body("{\"name\":\"apigw-path-" + suffix() + "\",\"protocolType\":\"HTTP\",\"tags\":" + tags + "}")
        .when().post("/v2/apis")
        .then().statusCode(201)
                .extract().path("apiId");
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                .delete("/v2/apis/" + apiId));
        return apiId;
    }

    private String createHttpApiWithDefaultStage() {
        String apiId = given()
                .header("Authorization", auth(ADMIN, "apigateway"))
                .contentType("application/json")
                .body("{\"name\":\"apigw-path-" + suffix() + "\",\"protocolType\":\"HTTP\"}")
        .when().post("/v2/apis")
        .then().statusCode(201)
                .extract().path("apiId");
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                .delete("/v2/apis/" + apiId));
        given()
                .header("Authorization", auth(ADMIN, "apigateway"))
                .contentType("application/json")
                .body("{\"stageName\":\"$default\"}")
        .when().post("/v2/apis/" + apiId + "/stages")
        .then().statusCode(201);
        return apiId;
    }

    private String createRestApi() {
        return createRestApi("{}");
    }

    private String createRestApi(String tags) {
        String apiId = given()
                .header("Authorization", auth(ADMIN, "apigateway"))
                .contentType("application/json")
                .body("{\"name\":\"apigw-path-" + suffix() + "\",\"tags\":" + tags + "}")
        .when().post("/restapis")
        .then().statusCode(201)
                .extract().path("id");
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                .delete("/restapis/" + apiId));
        return apiId;
    }

    private ValidatableResponse get(String user, String path) {
        return given().urlEncodingEnabled(false)
                .header("Authorization", auth(keys.get(user), "apigateway")).get(path).then();
    }

    private ValidatableResponse send(String user, String method, String path, String body) {
        return given().urlEncodingEnabled(false)
                .header("Authorization", auth(keys.get(user), "apigateway"))
                .contentType("application/json").body(body)
                .request(method, path).then();
    }

    /** Sends {@code path} with its empty segments, which RestAssured collapses before sending. */
    private HttpResponse<String> getAsWritten(String user, String path) throws Exception {
        URI uri = URI.create(baseUri.getScheme() + "://" + baseUri.getRawAuthority() + path);
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(uri)
                            .header("Authorization", auth(keys.get(user), "apigateway")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    private static void assertReached(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        assertThat(response.body(), containsString("\"item\""));
    }

    private static void assertRefused(HttpResponse<String> response) {
        assertEquals(403, response.statusCode(), response.body());
        assertThat(response.body(), containsString("AccessDeniedException"));
        assertThat(response.body(), containsString("apigateway:GET"));
    }

    /** {@code id} with its first character percent-encoded, a path that routes to the same API. */
    private static String encodedFirstCharacter(String id) {
        return "%%%02X".formatted((int) id.charAt(0)) + id.substring(1);
    }

    private static void refused(ValidatableResponse response) {
        refused("apigateway:GET", response);
    }

    private static void refused(String action, ValidatableResponse response) {
        response.statusCode(403)
                .body(containsString("AccessDeniedException"))
                .body(containsString(action));
    }

    private static String allow(String action, String resource) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    private static String deny(String action, String resource) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    /** Replaces the user's one inline policy. */
    private void policy(String user, String statements) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), user, "p",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
    }

    private String user(String name) {
        String userName = name + "-" + suffix();
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"), userName)
                .accessKeyId();
        keys.put(userName, accessKeyId);
        return userName;
    }

    private static String suffix() {
        return Long.toString(System.nanoTime(), 36);
    }
}
