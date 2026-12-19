package io.floci.aws.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.function.Supplier;

import static io.floci.aws.services.apigateway.ApiGatewayMockMethodFixtures.putMockMethod;
import static io.floci.aws.testing.ApiGatewayRequests.createRestApi;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * A request validator's parameter check, as AWS runs it (measured, us-east-1): every required parameter the
 * request lacks is named in one {@code Missing required request parameters: [...]} message, and an empty query
 * value, a blank header and an empty path variable count as missing.
 */
@QuarkusTest
class ApiGatewayRequestParameterValidationIntegrationTest {

    private static final Supplier<RequestSpecification> JSON = () -> given().contentType("application/json");

    private static String apiId;

    /** Deploys the validated method once, on first use: a static setup would run before Quarkus serves requests. */
    private static synchronized void deployValidatedMethod() {
        if (apiId != null) {
            return;
        }
        apiId = createRestApi("parameter-validation");
        String rootId = given().when().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");
        String catalogId = createResource(rootId, "catalog");
        String kindId = createResource(catalogId, "{kind}");
        String proxyId = createResource(kindId, "{proxy+}");
        String validatorId = given().contentType("application/json")
                .body("{\"name\":\"params\",\"validateRequestParameters\":true}")
                .when().post("/restapis/" + apiId + "/requestvalidators")
                .then().statusCode(201).extract().path("id");
        putValidatedMockMethod(proxyId, validatorId, "\"method.request.path.kind\":true,"
                + "\"method.request.path.proxy\":true,\"method.request.querystring.zeta\":true,"
                + "\"method.request.querystring.alpha\":true,\"method.request.header.X-Beta\":true,"
                + "\"method.request.header.A-Head\":true");
        putValidatedMockMethod(createResource(rootId, "items"), validatorId,
                "\"method.request.querystring.q\":true,\"method.request.path.nope\":true");
        given().contentType("application/json").body("{\"stageName\":\"probe\"}")
                .when().post("/restapis/" + apiId + "/deployments").then().statusCode(201);
    }

    @Test
    void everyMissingParameterIsNamedInOneMessage() {
        call("/catalog/k/a/b", null, null).statusCode(400)
                .body("message", equalTo("Missing required request parameters: [zeta, alpha, X-Beta, A-Head]"));
        call("/catalog/k/a/b?zeta=1", null, null).statusCode(400)
                .body("message", equalTo("Missing required request parameters: [alpha, X-Beta, A-Head]"));
        call("/catalog/k/a/b?zeta=1&alpha=2", "b", "a").statusCode(200);
    }

    @Test
    void anEmptyQueryValueIsMissingButASpaceIsNot() {
        call("/catalog/k/a/b?zeta=&alpha", "b", "a").statusCode(400)
                .body("message", equalTo("Missing required request parameters: [zeta, alpha]"));
        call("/catalog/k/a/b?zeta=%20&alpha=2", "b", "a").statusCode(200);
    }

    @Test
    void aBlankHeaderIsMissing() {
        call("/catalog/k/a/b?zeta=1&alpha=2", "", " ").statusCode(400)
                .body("message", equalTo("Missing required request parameters: [X-Beta, A-Head]"));
    }

    @Test
    void aRequiredPathVariableTheResourceDoesNotHaveIsMissing() {
        // PutMethod takes such a declaration, and AWS then answers every call as missing it (measured).
        call("/items?q=1", null, null).statusCode(400)
                .body("message", equalTo("Missing required request parameters: [nope]"));
        call("/items", null, null).statusCode(400)
                .body("message", equalTo("Missing required request parameters: [q, nope]"));
    }

    /** A GET on the resource whose MOCK integration answers 200, validated against the required parameters. */
    private static void putValidatedMockMethod(String resourceId, String validatorId, String requestParameters) {
        putMockMethod(JSON, apiId, resourceId, "GET", "{\"authorizationType\":\"NONE\",\"requestValidatorId\":\""
                + validatorId + "\",\"requestParameters\":{" + requestParameters + "}}");
    }

    private static String createResource(String parentId, String pathPart) {
        return ApiGatewayMockMethodFixtures.createResource(JSON, apiId, parentId, pathPart);
    }

    /** Calls the deployed method; a null header is left out. */
    private static ValidatableResponse call(String pathAndQuery, String beta, String aHead) {
        deployValidatedMethod();
        RequestSpecification request = given().urlEncodingEnabled(false);
        if (beta != null) {
            request = request.header("X-Beta", beta);
        }
        if (aHead != null) {
            request = request.header("A-Head", aHead);
        }
        return request.when().get("/execute-api/" + apiId + "/probe" + pathAndQuery).then();
    }
}
