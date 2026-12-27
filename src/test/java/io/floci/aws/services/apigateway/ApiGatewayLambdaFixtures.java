package io.floci.aws.services.apigateway;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.PartitionCleanup;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;

/**
 * A deployed REST API whose resource at a given path has one method integrated with a Lambda
 * function, served on the {@code test} stage, and the signed requests that build it.
 */
final class ApiGatewayLambdaFixtures {

    static final String REGION = "us-east-1";
    static final String ACCOUNT = "000000000000";

    private ApiGatewayLambdaFixtures() {
    }

    static String createLambdaRestApi(String resourcePath, String httpMethod, String type, String functionArn,
                                      String credentials) {
        return createLambdaRestApi(resourcePath, httpMethod, "NONE", type, functionArn, credentials);
    }

    static String createLambdaRestApi(String resourcePath, String httpMethod, String authorizationType, String type,
                                      String functionArn, String credentials) {
        String apiId = apiGateway()
                .body("{\"name\":\"lambda-integration-" + UUID.randomUUID().toString().substring(0, 8) + "\"}")
                .post("/restapis").then().statusCode(201).extract().path("id");
        String resourceId = apiGateway().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");
        for (String pathPart : resourcePath.substring(1).split("/")) {
            resourceId = apiGateway().body(Map.of("pathPart", pathPart))
                    .post("/restapis/" + apiId + "/resources/" + resourceId)
                    .then().statusCode(201).extract().path("id");
        }
        String methodPath = "/restapis/" + apiId + "/resources/" + resourceId + "/methods/" + httpMethod;
        apiGateway().body(Map.of("authorizationType", authorizationType)).put(methodPath).then().statusCode(201);

        Map<String, Object> integration = new LinkedHashMap<>();
        integration.put("type", type);
        integration.put("httpMethod", "POST");
        integration.put("uri", "arn:aws:apigateway:" + REGION + ":lambda:path/2015-03-31/functions/"
                + functionArn + "/invocations");
        if (credentials != null) {
            integration.put("credentials", credentials);
        }
        apiGateway().body(integration).put(methodPath + "/integration").then().statusCode(201);
        if ("AWS".equals(type)) {
            apiGateway().body("{\"selectionPattern\":\"\"}")
                    .put(methodPath + "/integration/responses/200").then().statusCode(201);
        }

        String deploymentId = apiGateway().body("{}").post("/restapis/" + apiId + "/deployments")
                .then().statusCode(201).extract().path("id");
        apiGateway().body("{\"stageName\":\"test\",\"deploymentId\":\"" + deploymentId + "\"}")
                .post("/restapis/" + apiId + "/stages").then().statusCode(201);
        return apiId;
    }

    /**
     * A session of a role of the API's account that may invoke every API and is allowed {@code statements}, the role
     * deleted by {@code cleanup}.
     */
    static SignedSession caller(PartitionCleanup cleanup, String... statements) {
        List<String> allowed = new ArrayList<>(List.of(statements));
        allowed.add(allow("execute-api:Invoke", "*"));
        String roleArn = EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/",
                EnforcementFixtures.uniqueName("caller"), EnforcementFixtures.policyOf(String.join(",", allowed)));
        return EnforcementFixtures.assumeRoleForSigning(RestAssured.port, roleArn, "session");
    }

    /** A policy statement that allows {@code action} on {@code resource}. */
    static String allow(String action, String resource) {
        return EnforcementFixtures.statement("Allow", action, resource);
    }

    /** A POST to {@code path} of the API's stage {@code test}, signed by {@code caller}. */
    static ValidatableResponse executeAs(String apiId, String path, SignedSession caller) throws Exception {
        return EnforcementFixtures.executeApiPost(RestAssured.port,
                "/restapis/" + apiId + "/test/_user_request_" + path, "{}".getBytes(StandardCharsets.UTF_8), caller,
                REGION);
    }

    static RequestSpecification apiGateway() {
        return signed("apigateway").contentType(ContentType.JSON);
    }

    static RequestSpecification signed(String service) {
        return signed(service, REGION);
    }

    static RequestSpecification signed(String service, String region) {
        return signed(ACCOUNT, service, region);
    }

    static RequestSpecification signed(String account, String service, String region) {
        return given().header("Authorization", auth(account, region, service));
    }
}
