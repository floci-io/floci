package io.floci.aws.services.ssm;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class SsmGetParametersCardinalityIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void emptyNamesAreRejected() {
        getParameters("[]").statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void missingNamesAreRejected() {
        getParametersBody("{}").statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void nonArrayNamesAreRejected() {
        getParameters("\"/getparameters-bounds\"").statusCode(400)
                .body("__type", equalTo("SerializationException"));
    }

    @Test
    void tenNamesAreAccepted() {
        getParameters(names(10)).statusCode(200)
                .body("Parameters.size()", equalTo(0))
                .body("InvalidParameters.size()", equalTo(10));
    }

    @Test
    void elevenNamesAreRejected() {
        getParameters(names(11)).statusCode(400).body("__type", equalTo("ValidationException"));
    }

    private static ValidatableResponse getParameters(String names) {
        return getParametersBody("{\"Names\":" + names + "}");
    }

    private static ValidatableResponse getParametersBody(String body) {
        return given()
                .header("X-Amz-Target", "AmazonSSM.GetParameters")
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/")
                .then();
    }

    private static String names(int count) {
        String prefix = "/getparameters-bounds-" + UUID.randomUUID() + "-";
        return IntStream.range(0, count)
                .mapToObj(index -> "\"" + prefix + index + "\"")
                .collect(Collectors.joining(",", "[", "]"));
    }
}
