package io.floci.aws.services.ssm;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class SsmDeleteParametersCardinalityIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void elevenNamesAreRejectedWithoutDeletingParameters() {
        List<String> names = names(11);
        String first = names.getFirst();
        String last = names.getLast();
        putParameter(first);
        putParameter(last);
        try {
            Response rejected = ssm("DeleteParameters", namesBody(names));
            Response firstRead = ssm("GetParameter", "{\"Name\":\"" + first + "\"}");
            Response lastRead = ssm("GetParameter", "{\"Name\":\"" + last + "\"}");
            String expected = "1 validation error detected: Value '" + names
                    + "' at 'names' failed to satisfy constraint: Member must have length less than or equal to 10";
            assertAll(
                    () -> assertEquals(400, rejected.statusCode()),
                    () -> assertEquals("ValidationException", rejected.jsonPath().getString("__type")),
                    () -> assertEquals(expected, rejected.jsonPath().getString("message")),
                    () -> assertEquals(200, firstRead.statusCode()),
                    () -> assertEquals(200, lastRead.statusCode()));
        } finally {
            assertEquals(200, ssm("DeleteParameters", namesBody(List.of(first, last))).statusCode());
        }
    }

    @Test
    void tenNamesAreAccepted() {
        Response response = ssm("DeleteParameters", namesBody(names(10)));
        assertAll(
                () -> assertEquals(200, response.statusCode()),
                () -> assertEquals(0, response.jsonPath().getList("DeletedParameters").size()),
                () -> assertEquals(10, response.jsonPath().getList("InvalidParameters").size()));
    }

    @Test
    void emptyNamesAreRejected() {
        assertValidationError("{\"Names\":[]}");
    }

    @Test
    void missingNamesAreRejected() {
        assertValidationError("{}");
    }

    @Test
    void nonArrayNamesAreRejected() {
        Response response = ssm("DeleteParameters", "{\"Names\":\"/deleteparameters-bounds\"}");
        assertAll(
                () -> assertEquals(400, response.statusCode()),
                () -> assertEquals("SerializationException", response.jsonPath().getString("__type")));
    }

    private static void assertValidationError(String body) {
        Response response = ssm("DeleteParameters", body);
        assertAll(
                () -> assertEquals(400, response.statusCode()),
                () -> assertEquals("ValidationException", response.jsonPath().getString("__type")));
    }

    private static void putParameter(String name) {
        assertEquals(200, ssm("PutParameter", "{\"Name\":\"" + name
                + "\",\"Value\":\"v\",\"Type\":\"String\"}").statusCode());
    }

    private static Response ssm(String action, String body) {
        return given()
                .header("X-Amz-Target", "AmazonSSM." + action)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/");
    }

    private static List<String> names(int count) {
        String prefix = "/deleteparameters-bounds-" + UUID.randomUUID() + "/";
        return IntStream.range(0, count).mapToObj(index -> prefix + index).toList();
    }

    private static String namesBody(List<String> names) {
        return "{\"Names\":" + names.stream()
                .map(name -> "\"" + name + "\"")
                .collect(Collectors.joining(",", "[", "]")) + "}";
    }
}
