package io.floci.aws.testing;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.NativeDynamoDbJsonHandler;
import io.restassured.response.ValidatableResponse;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Duration;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class DynamoDbRequests {

    public static final String CONTENT_TYPE = "application/x-amz-json-1.0";
    // JsonPath reads numbers as float, which drops whole seconds at epoch magnitude.
    private static final ObjectMapper EXACT = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private DynamoDbRequests() {}

    public static ValidatableResponse ddb(String action, String body) {
        return post("DynamoDB_20120810." + action, body);
    }

    public static ValidatableResponse ddbStreams(String action, String body) {
        return post("DynamoDBStreams_20120810." + action, body);
    }

    private static ValidatableResponse post(String target, String body) {
        return given()
                .header("X-Amz-Target", target)
                .contentType(CONTENT_TYPE)
                .body(body)
                .when().post("/")
                .then();
    }

    /** Gives a request to a handler that runs without a server, and reads the answer as a client would. */
    public static JsonNode handle(NativeDynamoDbJsonHandler handler, String action, JsonNode request, String region) {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        try {
            return mapper.readTree(mapper.writeValueAsString(handler.handle(action, request, region).getEntity()));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static void awaitCompletedExport(String exportArn) {
        String status = await().alias("DescribeExport for " + exportArn)
                .pollDelay(Duration.ZERO).atMost(Duration.ofSeconds(10))
                .until(() -> ddb("DescribeExport", "{\"ExportArn\":\"" + exportArn + "\"}")
                                .statusCode(200).extract().<String>path("ExportDescription.ExportStatus"),
                        current -> !"IN_PROGRESS".equals(current));
        assertEquals("COMPLETED", status, "Unexpected status for " + exportArn);
    }

    public static String nestedMap(int depth, String member, String leaf) {
        String value = leaf;
        for (int level = 0; level < depth; level++) {
            value = "{\"M\":{" + EXACT.getNodeFactory().textNode(member) + ":" + value + "}}";
        }
        return value;
    }

    public static BigDecimal decimalAt(ValidatableResponse response, String pointer) throws Exception {
        return EXACT.readTree(response.extract().asString()).at(pointer).decimalValue();
    }

    public static void assertEpochMillisBetween(long before, BigDecimal epochSeconds, long after) {
        long millis = epochSeconds.movePointRight(3).longValueExact();
        assertTrue(before <= millis && millis <= after, epochSeconds + " is not between " + before + " and " + after);
    }
}
