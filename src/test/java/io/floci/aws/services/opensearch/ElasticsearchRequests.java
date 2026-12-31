package io.floci.aws.services.opensearch;

import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;

import static io.restassured.RestAssured.given;

/** Requests to the legacy Elasticsearch API ({@code 2015-01-01}), signed for a Region, for the tests. */
final class ElasticsearchRequests {

    private static final String ROOT = "/2015-01-01/es";

    private ElasticsearchRequests() {
    }

    static RequestSpecification es(String region) {
        return given().contentType("application/json").header("Authorization",
                "AWS4-HMAC-SHA256 Credential=AKID/20260101/" + region + "/es/aws4_request");
    }

    static ValidatableResponse get(String region, String path) {
        return es(region).when().get(ROOT + path).then();
    }

    static ValidatableResponse post(String region, String path, String body) {
        return es(region).body(body).when().post(ROOT + path).then();
    }
}
