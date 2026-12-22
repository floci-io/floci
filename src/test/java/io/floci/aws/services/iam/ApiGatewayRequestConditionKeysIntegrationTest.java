package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.ApiGatewayException;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.ApiGatewayV2Exception;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * API Gateway's own keys on what a management request carries ({@code apigateway:Request/...}), which the Service
 * Reference lists on the resource types the HTTP-method actions act on, read from the member named as the key in the
 * operations the Service Authorization Reference says each is available during: v1's CreateRestApi and v2's CreateApi
 * {@code disableExecuteApiEndpoint}, v1's PutMethod and v2's CreateRoute {@code apiKeyRequired}, and both APIs'
 * CreateDeployment {@code stageName}. On an operation both APIs serve, a member only one API's request carries is read
 * in a request of that API alone (v2's CreateAuthorizer {@code authorizerType}, CreateDomainName
 * {@code domainNameConfigurations}), as the request's route tells the API. The request condition key table gives each
 * from the vendored tables and botocore.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ApiGatewayRequestConditionKeysIntegrationTest {

    private static final String ADMIN = "test";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** Each user's access key, by user name. */
    private final Map<String, UserCredentials> keys = new HashMap<>();

    @Test
    void aRestApiCreatedWithoutItsDefaultEndpointIsCheckedWithDisableExecuteApiEndpoint() {
        String user = user("apigw-keys-disable");
        policy(user, allow("apigateway:POST") + "," + denyWhen("apigateway:POST", "Bool",
                "apigateway:Request/DisableExecuteApiEndpoint", "true"));

        refused(send(user, "POST", "/restapis", "{\"name\":\"" + name() + "\",\"disableExecuteApiEndpoint\":true}"));
        created(send(user, "POST", "/restapis", "{\"name\":\"" + name() + "\",\"disableExecuteApiEndpoint\":false}"),
                "/restapis/");
        // A request leaving the member out gives the key no value, which the Bool condition does not match.
        created(send(user, "POST", "/restapis", "{\"name\":\"" + name() + "\"}"), "/restapis/");

        refused(send(user, "POST", "/v2/apis", "{\"name\":\"" + name() + "\",\"protocolType\":\"HTTP\","
                + "\"disableExecuteApiEndpoint\":true}"));
        created(send(user, "POST", "/v2/apis", "{\"name\":\"" + name() + "\",\"protocolType\":\"HTTP\","
                + "\"disableExecuteApiEndpoint\":false}"), "/v2/apis/", "apiId");
    }

    @Test
    void aMethodOrRouteIsCheckedWithWhetherItRequiresAnApiKey() {
        String restApiId = createRestApi();
        String rootId = given().header("Authorization", auth(ADMIN, "apigateway"))
                .get("/restapis/" + restApiId + "/resources").then().statusCode(200)
                .extract().path("item[0].id");
        String apiId = createHttpApi();
        String user = user("apigw-keys-apikey");
        policy(user, allowWhen("apigateway:PUT", "ForAllValues:Bool", "apigateway:Request/ApiKeyRequired", "true")
                + "," + allowWhen("apigateway:POST", "ForAllValues:Bool", "apigateway:Request/ApiKeyRequired",
                "true"));

        String method = "/restapis/" + restApiId + "/resources/" + rootId + "/methods/";
        refused(send(user, "PUT", method + "GET", "{\"authorizationType\":\"NONE\",\"apiKeyRequired\":false}"));
        send(user, "PUT", method + "POST", "{\"authorizationType\":\"NONE\",\"apiKeyRequired\":true}")
                .statusCode(201);

        refused(send(user, "POST", "/v2/apis/" + apiId + "/routes",
                "{\"routeKey\":\"GET /open\",\"apiKeyRequired\":false}"));
        send(user, "POST", "/v2/apis/" + apiId + "/routes", "{\"routeKey\":\"GET /keyed\",\"apiKeyRequired\":true}")
                .statusCode(201);
    }

    /**
     * The calls each API's SDK client sends carry the members as its model names them on the wire, v2's
     * {@code ApiKeyRequired} and {@code DisableExecuteApiEndpoint} as {@code apiKeyRequired} and
     * {@code disableExecuteApiEndpoint}, and are checked with the keys they give.
     */
    @Test
    void anSdkClientsCallsAreCheckedWithTheKeysTheyCarry() {
        String restApiId = createRestApi();
        String rootId = given().header("Authorization", auth(ADMIN, "apigateway"))
                .get("/restapis/" + restApiId + "/resources").then().statusCode(200)
                .extract().path("item[0].id");
        String apiId = createHttpApi();
        String user = user("apigw-keys-sdk");
        policy(user, allowWhen("apigateway:PUT", "ForAllValues:Bool", "apigateway:Request/ApiKeyRequired", "true")
                + "," + allowWhen("apigateway:POST", "ForAllValues:Bool", "apigateway:Request/ApiKeyRequired",
                "true") + "," + denyWhen("apigateway:POST", "Bool", "apigateway:Request/DisableExecuteApiEndpoint",
                "true"));
        UserCredentials credentials = keys.get(user);

        try (ApiGatewayClient v1 = AwsTestClients.create(ApiGatewayClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1)) {
            assertEquals(403, assertThrows(ApiGatewayException.class, () -> v1.putMethod(request -> request
                    .restApiId(restApiId).resourceId(rootId).httpMethod("GET").authorizationType("NONE")
                    .apiKeyRequired(false))).statusCode());
            v1.putMethod(request -> request.restApiId(restApiId).resourceId(rootId).httpMethod("POST")
                    .authorizationType("NONE").apiKeyRequired(true));
        }
        try (ApiGatewayV2Client v2 = AwsTestClients.create(ApiGatewayV2Client.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1)) {
            assertEquals(403, assertThrows(ApiGatewayV2Exception.class, () -> v2.createRoute(request -> request
                    .apiId(apiId).routeKey("GET /open").apiKeyRequired(false))).statusCode());
            v2.createRoute(request -> request.apiId(apiId).routeKey("GET /keyed").apiKeyRequired(true));

            assertEquals(403, assertThrows(ApiGatewayV2Exception.class, () -> v2.createApi(request -> request
                    .name(name()).protocolType("HTTP").disableExecuteApiEndpoint(true))).statusCode());
            String created = v2.createApi(request -> request.name(name()).protocolType("HTTP")
                    .disableExecuteApiEndpoint(false)).apiId();
            cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                    .delete("/v2/apis/" + created));
        }
    }

    @Test
    void aDeploymentIsCheckedWithTheStageItCreatesInEitherApi() {
        String restApiId = createRestApi();
        String apiId = createHttpApi();
        String user = user("apigw-keys-stage");
        policy(user, allowWhen("apigateway:POST", "StringEquals", "apigateway:Request/StageName", "dev"));

        refused(send(user, "POST", "/restapis/" + restApiId + "/deployments", "{\"stageName\":\"prod\"}"));
        send(user, "POST", "/restapis/" + restApiId + "/deployments", "{\"stageName\":\"dev\"}")
                .statusCode(not(403));

        refused(send(user, "POST", "/v2/apis/" + apiId + "/deployments", "{\"stageName\":\"prod\"}"));
        send(user, "POST", "/v2/apis/" + apiId + "/deployments", "{\"stageName\":\"dev\"}").statusCode(not(403));
    }

    /**
     * v2's CreateAuthorizer carries the authorizer's type as {@code authorizerType}; v1's carries it as {@code type},
     * no member of the key's name, so a v1 request gives the key no value, even one adding an {@code authorizerType}
     * of its own.
     */
    @Test
    void anAuthorizerIsCheckedWithItsTypeInARequestOfTheApiCarryingIt() {
        String restApiId = createRestApi();
        String apiId = createHttpApi();
        String user = user("apigw-keys-authorizer");
        policy(user, allow("apigateway:POST") + "," + denyWhen("apigateway:POST", "ForAnyValue:StringEquals",
                "apigateway:Request/AuthorizerType", "REQUEST"));
        String uri = "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/"
                + "arn:aws:lambda:us-east-1:000000000000:function:authorizer/invocations";

        refused(send(user, "POST", "/v2/apis/" + apiId + "/authorizers", "{\"name\":\"" + name() + "\","
                + "\"authorizerType\":\"REQUEST\",\"authorizerUri\":\"" + uri + "\","
                + "\"authorizerPayloadFormatVersion\":\"2.0\","
                + "\"identitySource\":[\"$request.header.Authorization\"]}"));
        send(user, "POST", "/v2/apis/" + apiId + "/authorizers", "{\"name\":\"" + name() + "\","
                + "\"authorizerType\":\"JWT\",\"identitySource\":[\"$request.header.Authorization\"],"
                + "\"jwtConfiguration\":{\"audience\":[\"app\"],\"issuer\":\"https://issuer.example.com\"}}")
                .statusCode(not(403));

        send(user, "POST", "/restapis/" + restApiId + "/authorizers", "{\"name\":\"" + name() + "\","
                + "\"type\":\"REQUEST\",\"authorizerUri\":\"" + uri + "\","
                + "\"identitySource\":\"method.request.header.Authorization\",\"authorizerType\":\"REQUEST\"}")
                .statusCode(not(403));
    }

    /**
     * v2's CreateDomainName carries each endpoint's type in {@code domainNameConfigurations}; v1's carries its types
     * in {@code endpointConfiguration}, so a v1 request adding a {@code domainNameConfigurations} of its own gives the
     * key no value.
     */
    @Test
    void aDomainNameIsCheckedWithItsEndpointTypeInARequestOfTheApiCarryingIt() {
        String user = user("apigw-keys-endpoint");
        policy(user, allow("apigateway:POST") + "," + denyWhen("apigateway:POST", "ForAnyValue:StringEquals",
                "apigateway:Request/EndpointType", "REGIONAL"));
        String certificate = "arn:aws:acm:us-east-1:000000000000:certificate/apigw-keys";

        refused(send(user, "POST", "/v2/domainnames", "{\"domainName\":\"" + name() + ".example.com\","
                + "\"domainNameConfigurations\":[{\"certificateArn\":\"" + certificate + "\","
                + "\"endpointType\":\"REGIONAL\"}]}"));

        String domain = name() + ".example.com";
        send(user, "POST", "/domainnames", "{\"domainName\":\"" + domain + "\","
                + "\"endpointConfiguration\":{\"types\":[\"REGIONAL\"]},\"regionalCertificateArn\":\""
                + certificate + "\",\"domainNameConfigurations\":[{\"endpointType\":\"REGIONAL\"}]}")
                .statusCode(201);
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                .delete("/domainnames/" + domain));
    }

    private String createHttpApi() {
        return created(given().header("Authorization", auth(ADMIN, "apigateway"))
                .contentType("application/json")
                .body("{\"name\":\"" + name() + "\",\"protocolType\":\"HTTP\"}")
                .when().post("/v2/apis").then(), "/v2/apis/", "apiId");
    }

    private String createRestApi() {
        return created(given()
                .header("Authorization", auth(ADMIN, "apigateway"))
                .contentType("application/json")
                .body("{\"name\":\"" + name() + "\"}")
                .when().post("/restapis")
                .then(), "/restapis/");
    }

    private String created(ValidatableResponse response, String path) {
        return created(response, path, "id");
    }

    /** The id of what a request created, deleted by the admin once the test ends. */
    private String created(ValidatableResponse response, String path, String idField) {
        String id = response.statusCode(201).extract().path(idField);
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway")).delete(path + id));
        return id;
    }

    private ValidatableResponse send(String user, String method, String path, String body) {
        return given().urlEncodingEnabled(false)
                .header("Authorization", auth(keys.get(user).accessKeyId(), "apigateway"))
                .contentType("application/json").body(body)
                .request(method, path).then();
    }

    private static void refused(ValidatableResponse response) {
        response.statusCode(403).body(containsString("AccessDeniedException"));
    }

    private static String allow(String action) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"*\"}";
    }

    private static String allowWhen(String action, String operator, String key, String value) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":{\"" + operator
                + "\":{\"" + key + "\":\"" + value + "\"}}}";
    }

    private static String denyWhen(String action, String operator, String key, String value) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":{\"" + operator
                + "\":{\"" + key + "\":\"" + value + "\"}}}";
    }

    /** Replaces the user's one inline policy. */
    private void policy(String user, String statements) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), user, "p",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
    }

    private String user(String prefix) {
        String userName = prefix + "-" + suffix();
        keys.put(userName, EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"), userName));
        return userName;
    }

    private static String name() {
        return "apigw-keys-" + suffix();
    }

    private static String suffix() {
        return Long.toString(System.nanoTime(), 36);
    }
}
