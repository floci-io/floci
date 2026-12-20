package io.floci.aws.services.firehose;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class FirehoseListDeliveryStreamsPaginationIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String TARGET_PREFIX = "Firehose_20150804.";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void limitCapsThePageAndReportsMoreDeliveryStreams() {
        String prefix = "page-" + UUID.randomUUID() + "-";
        List<String> created = new ArrayList<>();
        try {
            for (int index = 2; index >= 0; index--) {
                String name = prefix + index;
                given()
                        .header("X-Amz-Target", TARGET_PREFIX + "CreateDeliveryStream")
                        .contentType(CONTENT_TYPE)
                        .body(Map.of("DeliveryStreamName", name))
                        .post("/")
                        .then().statusCode(200);
                created.add(name);
            }

            Response page = given()
                    .header("X-Amz-Target", TARGET_PREFIX + "ListDeliveryStreams")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("Limit", 1))
                    .post("/")
                    .then().statusCode(200).extract().response();
            assertEquals(1, page.jsonPath().getList("DeliveryStreamNames").size());
            assertTrue(page.jsonPath().getBoolean("HasMoreDeliveryStreams"));

            Response firstPageFromCursor = given()
                    .header("X-Amz-Target", TARGET_PREFIX + "ListDeliveryStreams")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("Limit", 1, "ExclusiveStartDeliveryStreamName", prefix))
                    .post("/")
                    .then().statusCode(200).extract().response();
            assertEquals(List.of(prefix + "0"), firstPageFromCursor.jsonPath().getList("DeliveryStreamNames"));
            assertTrue(firstPageFromCursor.jsonPath().getBoolean("HasMoreDeliveryStreams"));

            Response secondPage = given()
                    .header("X-Amz-Target", TARGET_PREFIX + "ListDeliveryStreams")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("Limit", 1, "ExclusiveStartDeliveryStreamName", prefix + "0"))
                    .post("/")
                    .then().statusCode(200).extract().response();
            assertEquals(List.of(prefix + "1"), secondPage.jsonPath().getList("DeliveryStreamNames"));

            Response rest = given()
                    .header("X-Amz-Target", TARGET_PREFIX + "ListDeliveryStreams")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("Limit", 10000, "ExclusiveStartDeliveryStreamName", prefix + "1"))
                    .post("/")
                    .then().statusCode(200).extract().response();
            assertTrue(rest.jsonPath().getList("DeliveryStreamNames", String.class).contains(prefix + "2"));

            Response terminal = given()
                    .header("X-Amz-Target", TARGET_PREFIX + "ListDeliveryStreams")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("Limit", 1, "ExclusiveStartDeliveryStreamName", "z".repeat(64)))
                    .post("/")
                    .then().statusCode(200).extract().response();
            assertEquals(List.of(), terminal.jsonPath().getList("DeliveryStreamNames"));
            assertFalse(terminal.jsonPath().getBoolean("HasMoreDeliveryStreams"));
        } finally {
            for (String name : created) {
                given()
                        .header("X-Amz-Target", TARGET_PREFIX + "DeleteDeliveryStream")
                        .contentType(CONTENT_TYPE)
                        .body(Map.of("DeliveryStreamName", name))
                        .post("/")
                        .then().statusCode(200);
            }
        }
    }

    @Test
    void rejectsLimitsOutsideAwsModelRange() {
        for (long limit : List.of(0L, 10001L, 4294967297L)) {
            given()
                    .header("X-Amz-Target", TARGET_PREFIX + "ListDeliveryStreams")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("Limit", limit))
                    .post("/")
                    .then().statusCode(400).body("__type", equalTo("ValidationException"))
                    .body("message", equalTo("1 validation error detected: Value at 'limit' failed to satisfy "
                            + "constraint: Member must have value " + (limit < 1
                            ? "greater than or equal to 1" : "less than or equal to 10000")));
        }
    }

    @Test
    void rejectsInvalidStartDeliveryStreamNames() {
        for (String name : List.of("", "bad/name", "x".repeat(65))) {
            given()
                    .header("X-Amz-Target", TARGET_PREFIX + "ListDeliveryStreams")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("ExclusiveStartDeliveryStreamName", name))
                    .post("/")
                    .then().statusCode(400).body("__type", equalTo("ValidationException"));
        }
    }

    @Test
    void deliveryStreamTypeFiltersTheListing() {
        String prefix = "type-" + UUID.randomUUID() + "-";
        String directPut = prefix + "direct";
        String msk = prefix + "msk";
        try {
            given()
                    .header("X-Amz-Target", TARGET_PREFIX + "CreateDeliveryStream")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("DeliveryStreamName", directPut))
                    .post("/")
                    .then().statusCode(200);
            given()
                    .header("X-Amz-Target", TARGET_PREFIX + "CreateDeliveryStream")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("DeliveryStreamName", msk, "DeliveryStreamType", "MSKAsSource"))
                    .post("/")
                    .then().statusCode(200);

            List<String> mskNames = given()
                    .header("X-Amz-Target", TARGET_PREFIX + "ListDeliveryStreams")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("DeliveryStreamType", "MSKAsSource", "ExclusiveStartDeliveryStreamName", prefix))
                    .post("/")
                    .then().statusCode(200).extract().jsonPath().getList("DeliveryStreamNames");
            assertEquals(List.of(msk), mskNames.stream().filter(n -> n.startsWith(prefix)).toList());

            List<String> directNames = given()
                    .header("X-Amz-Target", TARGET_PREFIX + "ListDeliveryStreams")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("DeliveryStreamType", "DirectPut", "ExclusiveStartDeliveryStreamName", prefix))
                    .post("/")
                    .then().statusCode(200).extract().jsonPath().getList("DeliveryStreamNames");
            assertEquals(List.of(directPut), directNames.stream().filter(n -> n.startsWith(prefix)).toList());
        } finally {
            for (String name : List.of(directPut, msk)) {
                given()
                        .header("X-Amz-Target", TARGET_PREFIX + "DeleteDeliveryStream")
                        .contentType(CONTENT_TYPE)
                        .body(Map.of("DeliveryStreamName", name))
                        .post("/")
                        .then().statusCode(200);
            }
        }
    }

    @Test
    void rejectsAnUnknownDeliveryStreamTypeFilter() {
        given()
                .header("X-Amz-Target", TARGET_PREFIX + "ListDeliveryStreams")
                .contentType(CONTENT_TYPE)
                .body(Map.of("DeliveryStreamType", "Bogus"))
                .post("/")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", containsString("Member must satisfy enum value set: "
                        + "[DirectPut, KinesisStreamAsSource, MSKAsSource, DatabaseAsSource]"));
    }

    @Test
    void deliveryStreamTypeFilterAppliesBeforeThePageLimit() {
        String prefix = "typepage-" + UUID.randomUUID() + "-";
        List<String> names = List.of(prefix + "a-msk", prefix + "b-direct", prefix + "c-msk");
        try {
            for (String name : names) {
                Map<String, Object> body = name.endsWith("-msk")
                        ? Map.of("DeliveryStreamName", name, "DeliveryStreamType", "MSKAsSource")
                        : Map.of("DeliveryStreamName", name);
                given()
                        .header("X-Amz-Target", TARGET_PREFIX + "CreateDeliveryStream")
                        .contentType(CONTENT_TYPE)
                        .body(body)
                        .post("/")
                        .then().statusCode(200);
            }

            Response first = given()
                    .header("X-Amz-Target", TARGET_PREFIX + "ListDeliveryStreams")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("DeliveryStreamType", "MSKAsSource", "Limit", 1,
                            "ExclusiveStartDeliveryStreamName", prefix))
                    .post("/")
                    .then().statusCode(200).extract().response();
            assertEquals(List.of(prefix + "a-msk"), first.jsonPath().getList("DeliveryStreamNames"));
            assertTrue(first.jsonPath().getBoolean("HasMoreDeliveryStreams"));

            Response second = given()
                    .header("X-Amz-Target", TARGET_PREFIX + "ListDeliveryStreams")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("DeliveryStreamType", "MSKAsSource", "Limit", 1,
                            "ExclusiveStartDeliveryStreamName", prefix + "a-msk"))
                    .post("/")
                    .then().statusCode(200).extract().response();
            assertEquals(List.of(prefix + "c-msk"), second.jsonPath().getList("DeliveryStreamNames"));
            assertFalse(second.jsonPath().getBoolean("HasMoreDeliveryStreams"));
        } finally {
            for (String name : names) {
                given()
                        .header("X-Amz-Target", TARGET_PREFIX + "DeleteDeliveryStream")
                        .contentType(CONTENT_TYPE)
                        .body(Map.of("DeliveryStreamName", name))
                        .post("/")
                        .then().statusCode(200);
            }
        }
    }
}
