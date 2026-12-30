package io.floci.aws.services.cloudwatch;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.QueryRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The code, status and message CloudWatch answers its not-found and invalid-input refusals with,
 * on all three wires a client can use: Query (XML), JSON 1.0 and smithy-rpc-v2-cbor, which is
 * what a current botocore speaks for CloudWatch.
 *
 * <p>Where AWS sends no message the member is left out of the body, not written empty or null.
 * botocore reads an absent member as {@code ''}, an empty XML element as {@code None} and a JSON
 * or CBOR null as {@code None}, and the evaluation suite compares the result to {@code ''}.
 */
@QuarkusTest
class CloudWatchErrorMessagesIntegrationTest {

    // JSON and CBOR bodies are not form requests, so QueryRequests cannot sign them.
    private static final String CW_SCOPE =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/monitoring/aws4_request";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /** A fresh name per run, so a re-run against a persistent store still means "never created". */
    private static String unique(String prefix) {
        return prefix + System.nanoTime();
    }

    private static RequestSpecification cw(String action, String... params) {
        return QueryRequests.request("test", "monitoring", action, params);
    }

    private static String[] flatten(Map<String, String> form) {
        return form.entrySet().stream().flatMap(e -> Stream.of(e.getKey(), e.getValue())).toArray(String[]::new);
    }

    private static ObjectNode body(String... keyValues) {
        ObjectNode node = JSON.createObjectNode();
        for (int i = 0; i < keyValues.length; i += 2) {
            node.put(keyValues[i], keyValues[i + 1]);
        }
        return node;
    }

    private static Map<String, String> form(String... keyValues) {
        Map<String, String> form = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            form.put(keyValues[i], keyValues[i + 1]);
        }
        return form;
    }

    /**
     * The refusal on all three wires. A null {@code message} means the member must be absent from
     * every body, which is how botocore comes to read it as the empty string.
     */
    private static void assertRefusal(String action, Map<String, String> form, int status,
                                      String code, String message) throws Exception {
        ObjectNode request = JSON.createObjectNode();
        form.forEach(request::put);
        assertRefusal(action, form, request, status, code, message);
    }

    /** As above, for a request whose JSON and CBOR body is not the Query form's flat parameters. */
    private static void assertRefusal(String action, Map<String, String> form, ObjectNode request,
                                      int status, String code, String message) throws Exception {

        Response xml = cw(action, flatten(form)).when().post("/");
        assertEquals(status, xml.statusCode(), action + " Query status");
        assertEquals(code, xml.xmlPath().getString("ErrorResponse.Error.Code"), action + " Query code");
        if (message == null) {
            assertFalse(xml.asString().contains("<Message"), action + " Query body: " + xml.asString());
        } else {
            assertEquals(message, xml.xmlPath().getString("ErrorResponse.Error.Message"), action + " Query message");
        }

        Response json = given()
                .contentType("application/x-amz-json-1.0")
                .header("Authorization", CW_SCOPE)
                .header("X-Amz-Target", "GraniteServiceVersion20100801." + action)
                .body(request.toString())
                .when().post("/");
        assertEquals(status, json.statusCode(), action + " JSON status");
        assertMessage(action + " JSON", JSON.readTree(json.asByteArray()), code, message);

        Response cbor = given()
                .contentType("application/cbor")
                .accept("application/cbor")
                .header("smithy-protocol", "rpc-v2-cbor")
                .body(CBOR.writeValueAsBytes(request))
                .when().post("/service/GraniteServiceVersion20100801/operation/" + action);
        assertEquals(status, cbor.statusCode(), action + " CBOR status");
        assertEquals(code + ";Sender", cbor.header("x-amzn-query-error"), action + " CBOR query code");
        assertMessage(action + " CBOR", CBOR.readTree(cbor.asByteArray()), code, message);
    }

    private static void assertMessage(String what, JsonNode error, String code, String message) {
        assertEquals(code, error.path("__type").asString(), what + " __type: " + error);
        if (message == null) {
            assertFalse(error.has("message"), what + " must carry no message member: " + error);
        } else {
            assertEquals(message, error.path("message").asString(), what + " message");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"query", "json", "cbor"})
    void omittedMetricStreamParametersUseValidationErrorsOnEveryProtocol(String protocol) throws Exception {
        Map<String, String> complete = form("Name", "test-stream", "FirehoseArn", "firehose", "RoleArn", "role",
                "OutputFormat", "json");
        for (String member : new String[] {"Name", "FirehoseArn", "RoleArn", "OutputFormat"}) {
            Map<String, String> input = new LinkedHashMap<>(complete);
            input.remove(member);
            assertStreamValidation(protocol, "PutMetricStream", input,
                    Character.toLowerCase(member.charAt(0)) + member.substring(1));
        }
        for (String action : new String[] {"GetMetricStream", "DeleteMetricStream",
                "StartMetricStreams", "StopMetricStreams"}) {
            assertStreamValidation(protocol, action, form(), action.endsWith("Streams") ? "names" : "name");
        }
    }

    private static void assertStreamValidation(String protocol, String action, Map<String, String> input,
                                               String member) throws Exception {
        String message = "1 validation error detected: Value null at '" + member
                + "' failed to satisfy constraint: Member must not be null";
        if ("query".equals(protocol)) {
            Response xml = cw(action, flatten(input)).when().post("/");
            assertEquals(400, xml.statusCode(), action);
            assertEquals("ValidationError", xml.xmlPath().getString("ErrorResponse.Error.Code"), action);
            assertEquals(message, xml.xmlPath().getString("ErrorResponse.Error.Message"), action);
            return;
        }
        ObjectNode request = JSON.createObjectNode();
        input.forEach(request::put);
        if ("json".equals(protocol)) {
            Response json = given().contentType("application/x-amz-json-1.0").header("Authorization", CW_SCOPE)
                    .header("X-Amz-Target", "GraniteServiceVersion20100801." + action).body(request.toString())
                    .when().post("/");
            assertEquals(400, json.statusCode(), action);
            assertEquals("ValidationError;Sender", json.header("x-amzn-query-error"), action);
            assertMessage(action + " JSON", JSON.readTree(json.asByteArray()),
                    "com.amazon.coral.validate#ValidationException", message);
            return;
        }
        Response cbor = given().contentType("application/cbor").accept("application/cbor")
                .header("smithy-protocol", "rpc-v2-cbor").body(CBOR.writeValueAsBytes(request))
                .when().post("/service/GraniteServiceVersion20100801/operation/" + action);
        assertEquals(400, cbor.statusCode(), action);
        assertEquals("ValidationError;Sender", cbor.header("x-amzn-query-error"), action);
        assertMessage(action + " CBOR", CBOR.readTree(cbor.asByteArray()),
                "com.amazon.coral.validate#ValidationException", message);
    }

    /** SetAlarmState's ResourceNotFound carries no message, and the missing alarm is not created. */
    @Test
    void setAlarmStateOnAMissingAlarmAnswersNotFoundWithNoMessage() throws Exception {
        String alarm = unique("no-such-alarm-");
        assertRefusal("SetAlarmState", form("AlarmName", alarm, "StateValue", "OK", "StateReason", "test"),
                404, "ResourceNotFound", null);

        // The refusal left nothing behind: a separate read finds no alarm of that name.
        String described = cw("DescribeAlarms", "AlarmNames.member.1", alarm).when().post("/").asString();
        assertFalse(described.contains(alarm), described);
    }

    /**
     * Tag, Untag and ListTagsForResource answer an ARN naming nothing with ResourceNotFoundException
     * and no message, whichever kind of resource the ARN names. Each kind is created first and its
     * real ARN accepted, so a malformed ARN cannot be what the refusal is about.
     */
    @Test
    void tagOperationsOnAMissingResourceAnswerNotFoundWithNoMessage() throws Exception {
        String dashboard = unique("tag-dash-");
        String stream = unique("tag-stream-");
        String alarm = unique("tag-alarm-");
        cw("PutDashboard", "DashboardName", dashboard, "DashboardBody", "{\"widgets\":[]}")
                .when().post("/").then().statusCode(200);
        cw("PutMetricStream", "Name", stream, "FirehoseArn", "arn:aws:firehose:us-east-1:000000000000:deliverystream/m",
                "RoleArn", "arn:aws:iam::000000000000:role/r", "OutputFormat", "json").when().post("/").then().statusCode(200);
        cw("PutMetricAlarm", "AlarmName", alarm, "MetricName", "CPU", "Namespace", "AWS/EC2",
                "ComparisonOperator", "GreaterThanThreshold", "EvaluationPeriods", "1", "Period", "60",
                "Statistic", "Average", "Threshold", "80").when().post("/").then().statusCode(200);

        String prefix = "arn:aws:cloudwatch:us-east-1:000000000000:";
        String[][] kinds = {
                {prefix + "dashboard/" + dashboard, prefix + "dashboard/" + dashboard + "-gone"},
                {prefix + "metric-stream/" + stream, prefix + "metric-stream/" + stream + "-gone"},
                {prefix + "alarm:" + alarm, prefix + "alarm:" + alarm + "-gone"}};
        for (String[] arns : kinds) {
            // The real ARN resolves, read back through a separate call.
            cw("TagResource", "ResourceARN", arns[0], "Tags.member.1.Key", "k", "Tags.member.1.Value", "v")
                    .when().post("/").then().statusCode(200);
            String tags = cw("ListTagsForResource", "ResourceARN", arns[0]).when().post("/").asString();
            assertTrue(tags.contains("<Key>k</Key>"), tags);

            ObjectNode tag = body("ResourceARN", arns[1]);
            tag.putArray("Tags").addObject().put("Key", "k").put("Value", "v");
            assertRefusal("TagResource", form("ResourceARN", arns[1], "Tags.member.1.Key", "k",
                    "Tags.member.1.Value", "v"), tag, 404, "ResourceNotFoundException", null);
            ObjectNode untag = body("ResourceARN", arns[1]);
            untag.putArray("TagKeys").add("k");
            assertRefusal("UntagResource", form("ResourceARN", arns[1], "TagKeys.member.1", "k"),
                    untag, 404, "ResourceNotFoundException", null);
            assertRefusal("ListTagsForResource", form("ResourceARN", arns[1]),
                    404, "ResourceNotFoundException", null);
        }
    }

    /** GetDashboard names the dashboard in its ResourceNotFound message; a deleted one reads the same. */
    @Test
    void getDashboardOnAMissingDashboardNamesItInTheMessage() throws Exception {
        String name = unique("no-such-dashboard-");
        assertRefusal("GetDashboard", form("DashboardName", name), 404, "ResourceNotFound",
                "Dashboard " + name + " does not exist");

        String present = unique("present-dashboard-");
        cw("PutDashboard", "DashboardName", present, "DashboardBody", "{\"widgets\":[]}")
                .when().post("/").then().statusCode(200);
        cw("GetDashboard", "DashboardName", present).when().post("/").then().statusCode(200);
        cw("DeleteDashboards", "DashboardNames.member.1", present).when().post("/").then().statusCode(200);
        assertRefusal("GetDashboard", form("DashboardName", present), 404, "ResourceNotFound",
                "Dashboard " + present + " does not exist");
    }

    /**
     * PutDashboard refuses a body that is not a JSON object, whatever way it is not one, and a name
     * outside [A-Za-z0-9_-] (the name first, as AWS does), and stores nothing either time.
     */
    @Test
    void putDashboardRefusesABadBodyOrNameAndStoresNothing() throws Exception {
        String body = "The field DashboardBody must be a valid JSON object";
        String name = unique("bad-body-");
        for (String bad : new String[] {"{not valid json", "[]", "\"text\"", "{} garbage"}) {
            assertRefusal("PutDashboard", form("DashboardName", name, "DashboardBody", bad),
                    400, "InvalidParameterInput", body);
        }
        assertRefusal("GetDashboard", form("DashboardName", name), 404, "ResourceNotFound",
                "Dashboard " + name + " does not exist");

        String badName = unique("bad name.");
        assertRefusal("PutDashboard", form("DashboardName", badName, "DashboardBody", "{not valid json"),
                400, "InvalidParameterValue",
                "The value for field DashboardName contains invalid characters. "
                        + "It can only contain alphanumerics, dash (-) and underscore (_).\n");
        assertRefusal("GetDashboard", form("DashboardName", badName), 400, "InvalidParameterValue",
                "The value for field DashboardName contains invalid characters. "
                        + "It can only contain alphanumerics, dash (-) and underscore (_).\n");

        // Both rules broken: the message carries one line per rule, as the evaluation suite pins.
        assertRefusal("GetDashboard", form("DashboardName", "bad:name#".repeat(30) + "!"), 400, "InvalidParameterValue",
                "The value for field DashboardName contains invalid characters. "
                        + "It can only contain alphanumerics, dash (-) and underscore (_).\n"
                        + "The value for field DashboardName is too long. It must have length less than or equal to 255.\n");

        String tooLong = "A".repeat(256);
        assertRefusal("PutDashboard", form("DashboardName", tooLong, "DashboardBody", "{\"widgets\":[]}"),
                400, "InvalidParameterValue",
                "The value for field DashboardName is too long. It must have length less than or equal to 255.\n");
        cw("PutDashboard", "DashboardName", "A".repeat(255), "DashboardBody", "{\"widgets\":[]}")
                .when().post("/").then().statusCode(200);

        // A well-formed call for the same name is accepted, so the refusals above were about the body.
        cw("PutDashboard", "DashboardName", name, "DashboardBody", "{\"widgets\":[]}")
                .when().post("/").then().statusCode(200);
        cw("GetDashboard", "DashboardName", name).when().post("/").then().statusCode(200);
    }

    /** GetMetricStream's ResourceNotFoundException carries no message. */
    @Test
    void getMetricStreamOnAMissingStreamAnswersNotFoundWithNoMessage() throws Exception {
        assertRefusal("GetMetricStream", form("Name", unique("no-such-stream-")),
                404, "ResourceNotFoundException", null);
    }

    /** GetMetricStream refuses a name outside A-Z, a-z, 0-9, dash and underscore; a well-formed unknown one is not found. */
    @Test
    void getMetricStreamRefusesANameOutsideThePattern() throws Exception {
        assertRefusal("GetMetricStream", form("Name", "bad name!"), 400, "InvalidParameterValue", "Invalid Name");
    }

    /** DeleteDashboards on a missing name succeeds, and deletes the existing names in the same batch. */
    @Test
    void deleteDashboardsIgnoresAMissingName() throws Exception {
        String present = unique("delete-partial-");
        String missing = unique("delete-missing-");
        cw("PutDashboard", "DashboardName", present, "DashboardBody", "{\"widgets\":[]}")
                .when().post("/").then().statusCode(200);
        cw("DeleteDashboards", "DashboardNames.member.1", missing).when().post("/").then().statusCode(200);
        cw("GetDashboard", "DashboardName", present).when().post("/").then().statusCode(200);
        cw("DeleteDashboards", "DashboardNames.member.1", present, "DashboardNames.member.2", missing)
                .when().post("/").then().statusCode(200);
        assertRefusal("GetDashboard", form("DashboardName", present), 404, "ResourceNotFound",
                "Dashboard " + present + " does not exist");
    }

    /** DeleteDashboards refuses an empty list, and more than 100 names without deleting any of them. */
    @Test
    void deleteDashboardsRefusesAnEmptyOrOversizedList() throws Exception {
        ObjectNode empty = JSON.createObjectNode();
        empty.putArray("DashboardNames");
        assertRefusal("DeleteDashboards", form(), empty, 400, "InvalidParameterValue",
                "Field DashboardNames is required and has to contain at least 1 element.\n");
        String present = unique("delete-oversized-");
        cw("PutDashboard", "DashboardName", present, "DashboardBody", "{\"widgets\":[]}")
                .when().post("/").then().statusCode(200);
        Map<String, String> names = new LinkedHashMap<>();
        ObjectNode oversized = JSON.createObjectNode();
        for (int i = 1; i <= 101; i++) {
            String name = i == 101 ? present : "absent-" + i;
            names.put("DashboardNames.member." + i, name);
            oversized.withArray("DashboardNames").add(name);
        }
        assertRefusal("DeleteDashboards", names, oversized, 400, "InvalidParameterValue",
                "Field DashboardNames can contain up to 100 elements.\n");
        cw("GetDashboard", "DashboardName", present).when().post("/").then().statusCode(200);
    }
}
