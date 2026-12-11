package io.floci.aws.services.apigateway;

import io.restassured.specification.RequestSpecification;

import java.util.function.Supplier;

/**
 * A REST API method whose MOCK integration answers 200 with {@code {"reached":"integration"}}, so a 200 says the call
 * got past whatever authorizes the method.
 */
final class ApiGatewayMockMethodFixtures {

    private ApiGatewayMockMethodFixtures() {
    }

    /**
     * Creates the resource {@code pathPart} under {@code parentId} with a mock {@code httpMethod} method authorized
     * by {@code authorizationType}, each request built from a fresh {@code apiGateway} specification, and returns the
     * resource's id.
     */
    static String createMockMethod(Supplier<RequestSpecification> apiGateway, String apiId, String parentId,
                                   String pathPart, String httpMethod, String authorizationType) {
        String resourceId = apiGateway.get()
                .body("{\"pathPart\":\"" + pathPart + "\"}")
                .when().post("/restapis/" + apiId + "/resources/" + parentId)
                .then().statusCode(201)
                .extract().path("id");
        String methodPath = "/restapis/" + apiId + "/resources/" + resourceId + "/methods/" + httpMethod;
        apiGateway.get()
                .body("{\"authorizationType\":\"" + authorizationType + "\"}")
                .when().put(methodPath)
                .then().statusCode(201);
        apiGateway.get()
                .body("{\"responseParameters\":{}}")
                .when().put(methodPath + "/responses/200")
                .then().statusCode(201);
        apiGateway.get()
                .body("{\"type\":\"MOCK\",\"requestTemplates\":{\"application/json\":\"{\\\"statusCode\\\": 200}\"}}")
                .when().put(methodPath + "/integration")
                .then().statusCode(201);
        apiGateway.get()
                .body("{\"selectionPattern\":\"\",\"responseTemplates\":"
                        + "{\"application/json\":\"{\\\"reached\\\":\\\"integration\\\"}\"}}")
                .when().put(methodPath + "/integration/responses/200")
                .then().statusCode(201);
        return resourceId;
    }
}
