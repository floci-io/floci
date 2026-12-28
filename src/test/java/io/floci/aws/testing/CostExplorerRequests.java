package io.floci.aws.testing;

import io.restassured.response.ValidatableResponse;

import static io.restassured.RestAssured.given;

/** Requests to the Cost Explorer API as a client sends them. */
public final class CostExplorerRequests {

    private CostExplorerRequests() {
    }

    public static ValidatableResponse costExplorer(String authorization, String operation, Object body) {
        return given().header("Authorization", authorization)
                .header("X-Amz-Target", "AWSInsightsIndexService." + operation)
                .contentType("application/x-amz-json-1.1").body(body).post("/").then();
    }
}
