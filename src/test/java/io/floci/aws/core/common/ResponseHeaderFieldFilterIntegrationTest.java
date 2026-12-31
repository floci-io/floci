package io.floci.aws.core.common;

import io.floci.aws.testing.RawHttpResponse;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Every JAX-RS response leaves out a header that would not stay one header line, here through
 * S3's {@code response-*} overrides, which copy the caller's query string into a header with no
 * check of their own. Before, Vert.x never answered such a request, and sent a line break followed
 * by a space as a folded header line.
 *
 * <p>The requests go over a plain socket and the response is read as bytes, since an HTTP client
 * would unfold or refuse exactly what this checks.
 */
@QuarkusTest
class ResponseHeaderFieldFilterIntegrationTest {

    private static final String BUCKET = "response-header-field-filter";
    private static final String KEY = "object.txt";
    private static final String AUTHORIZATION = "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/s3/aws4_request";

    @BeforeEach
    void putObject() {
        given().put("/" + BUCKET).then().statusCode(200);
        given().header("Authorization", AUTHORIZATION)
                .contentType("text/plain")
                .body("hello")
                .put("/" + BUCKET + "/" + KEY)
                .then().statusCode(200);
    }

    @AfterEach
    void deleteObject() {
        given().header("Authorization", AUTHORIZATION).delete("/" + BUCKET + "/" + KEY).then().statusCode(204);
        given().delete("/" + BUCKET).then().statusCode(204);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a%0D%0AX-Injected:%20yes", "a%0D%0A%20folded", "a%0Db", "a%0Ab", "a%01b", "a%7Fb"})
    void leavesOutAnOverrideWhoseValueHoldsAControlCharacter(String value) throws IOException {
        RawHttpResponse response = get("?response-content-disposition=" + value + "&response-cache-control=no-cache");

        assertEquals(200, response.status());
        assertNull(response.header("Content-Disposition"));
        assertEquals("no-cache", response.header("Cache-Control"));
        assertEquals("hello", response.body());
    }

    @ParameterizedTest
    @ValueSource(strings = {"attachment%3B%20filename%3D%22r.csv%22", "a%09tab"})
    void keepsAnOverrideThatCanBeSent(String value) throws IOException {
        RawHttpResponse response = get("?response-content-disposition=" + value);

        assertEquals(URLDecoder.decode(value, StandardCharsets.UTF_8), response.header("Content-Disposition"));
    }

    /** GETs the object with {@code query} and checks every header line of the answer stands alone, none injected. */
    private static RawHttpResponse get(String query) throws IOException {
        RawHttpResponse response = RawHttpResponse.get(RestAssured.port, "/" + BUCKET + "/" + KEY + query,
                "Authorization: " + AUTHORIZATION);
        response.assertEveryHeaderLineStandsAlone();
        assertNull(response.header("X-Injected"));
        return response;
    }
}
