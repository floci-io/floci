package io.floci.aws.testing;

import io.restassured.specification.RequestSpecification;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;

public final class QueryRequests {
    private QueryRequests() {}

    /** The parameters a query handler is given, from their names and values in turn. */
    public static MultivaluedMap<String, String> params(String... namesAndValues) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            params.add(namesAndValues[i], namesAndValues[i + 1]);
        }
        return params;
    }

    /** A query of {@code count} parameters no operation knows, short enough for a request line of 4,096 bytes. */
    public static String unknownNames(int count) {
        return IntStream.range(0, count).mapToObj(i -> Integer.toString(i + 36, 36)).collect(Collectors.joining("&"));
    }

    static RequestSpecification formRequest() {
        return given().contentType("application/x-www-form-urlencoded");
    }

    /** Posts an unsigned Query request and returns its XML after checking for HTTP 200. */
    public static String postUnsignedQuery(Map<String, String> params) {
        return formRequest().formParams(params)
                .when().post("/").then().statusCode(200).extract().asString();
    }

    public static RequestSpecification request(String account, String service, String action, String... params) {
        return request(account, "us-east-1", service, action, params);
    }

    /** A Query request signed for {@code region}. */
    public static RequestSpecification request(String account, String region, String service, String action,
                                               String... params) {
        RequestSpecification request = given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account
                        + "/20261022/" + region + "/" + service + "/aws4_request, SignedHeaders=host, Signature=abc")
                .formParam("Action", action);
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        return request;
    }
}
