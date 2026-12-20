package io.floci.aws.services.ssm;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class SsmParametersCardinalityIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @ValueSource(strings = {"GetParameters", "DeleteParameters"})
    void elevenNamesAreRejected(String action) {
        List<String> names = names(11);
        boolean deletes = "DeleteParameters".equals(action);
        String first = names.getFirst();
        String last = names.getLast();
        try {
            if (deletes) {
                putParameter(first);
                putParameter(last);
            }
            Response rejected = ssm(action, namesBody(names));
            String expected = "1 validation error detected: Value '" + names
                    + "' at 'names' failed to satisfy constraint: Member must have length less than or equal to 10";
            assertEquals(400, rejected.statusCode());
            assertEquals("ValidationException", rejected.jsonPath().getString("__type"));
            assertEquals(expected, rejected.jsonPath().getString("message"));
            if (deletes) {
                assertEquals(200, ssm("GetParameter", nameBody(first)).statusCode());
                assertEquals(200, ssm("GetParameter", nameBody(last)).statusCode());
            }
        } finally {
            if (deletes) {
                assertEquals(200, ssm("DeleteParameters", namesBody(List.of(first, last))).statusCode());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"GetParameters", "DeleteParameters"})
    void tenNamesAreAccepted(String action) {
        Response response = ssm(action, namesBody(names(10)));
        assertEquals(200, response.statusCode());
        String resultKey = "GetParameters".equals(action) ? "Parameters" : "DeletedParameters";
        assertEquals(0, response.jsonPath().getList(resultKey).size());
        assertEquals(10, response.jsonPath().getList("InvalidParameters").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"GetParameters", "DeleteParameters"})
    void emptyNamesAreRejected(String action) {
        assertError(action, "{\"Names\":[]}", "ValidationException");
    }

    @ParameterizedTest
    @ValueSource(strings = {"GetParameters", "DeleteParameters"})
    void missingNamesAreRejected(String action) {
        assertError(action, "{}", "ValidationException");
    }

    @ParameterizedTest
    @ValueSource(strings = {"GetParameters", "DeleteParameters"})
    void nonArrayNamesAreRejected(String action) {
        assertError(action, "{\"Names\":\"/parameter-list-bounds\"}", "SerializationException");
    }

    private static void assertError(String action, String body, String type) {
        Response response = ssm(action, body);
        assertEquals(400, response.statusCode());
        assertEquals(type, response.jsonPath().getString("__type"));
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

    private static String nameBody(String name) {
        return "{\"Name\":\"" + name + "\"}";
    }

    private static List<String> names(int count) {
        String prefix = "/parameter-list-bounds-" + UUID.randomUUID() + "/";
        return IntStream.range(0, count).mapToObj(index -> prefix + index).toList();
    }

    private static String namesBody(List<String> names) {
        return "{\"Names\":" + names.stream()
                .map(name -> "\"" + name + "\"")
                .collect(Collectors.joining(",", "[", "]")) + "}";
    }
}
