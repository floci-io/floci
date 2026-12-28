package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SdkRestJsonRequestTest {

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }

    private static SdkRestJsonRequest request(String service, String action, String input) {
        return SdkRestJsonRequest.of(SdkModels.service(service).orElseThrow(), action, json(input));
    }

    private static String text(SdkRestJsonRequest request) {
        return new String(request.body(), StandardCharsets.UTF_8);
    }

    @Test
    void aBlobPayloadIsSentAsItsTextWithTheLabelsHeadersAndQueryOfTheOtherMembers() {
        SdkRestJsonRequest request = request("lambda", "invoke", """
                {"FunctionName":"my fn","InvocationType":"Event","Qualifier":"1","Payload":"{\\"a\\":1}"}""");

        assertEquals("POST", request.method());
        assertEquals("/2015-03-31/functions/my%20fn/invocations?Qualifier=1", request.target());
        assertEquals(Map.of("x-amz-invocation-type", List.of("Event"),
                "content-type", List.of("application/octet-stream")), request.headers());
        assertEquals("{\"a\":1}", text(request));
        assertEquals("lambda", request.signingName());
    }

    @Test
    void aLabelIsEncodedWholeAndAGreedyOneKeepsItsSlashes() {
        String arn = "arn:aws:scheduler:us-east-1:000000000000:schedule-group/g";

        assertEquals("/tags/arn%3Aaws%3Ascheduler%3Aus-east-1%3A000000000000%3Aschedule-group%2Fg",
                request("scheduler", "tagResource", "{\"ResourceArn\":\"" + arn + "\"}").target());
        assertEquals("/destinations/arn%3Aaws%3Aiot/a%20b",
                request("iot", "deleteTopicRuleDestination", "{\"Arn\":\"arn:aws:iot/a b\"}").target());
        assertEquals("/things/t/jobs/j/executionNumber/7", request("iot", "deleteJobExecution",
                "{\"JobId\":\"j\",\"ThingName\":\"t\",\"ExecutionNumber\":7}").target());
    }

    @Test
    void aRequestWithoutALabelIsRefused() {
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> request("scheduler", "getSchedule", "{}"));
        IllegalArgumentException empty = assertThrows(IllegalArgumentException.class,
                () -> request("scheduler", "getSchedule", "{\"Name\":\"\"}"));

        assertEquals("Name cannot be empty.", missing.getMessage());
        assertEquals("Name cannot be empty.", empty.getMessage());
    }

    @Test
    void theBodyHoldsTheMembersWithNoPlaceOfTheirOwnUnderTheirWireNames() {
        SdkRestJsonRequest tagged = request("scheduler", "createScheduleGroup",
                "{\"Name\":\"g\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}],\"Extra\":1}");
        SdkRestJsonRequest named = request("apigateway", "createRestApi",
                "{\"Name\":\"api\",\"BinaryMediaTypes\":[\"a/b\"],\"Tags\":{\"Key\":\"v\"}}");

        assertEquals("/schedule-groups/g", tagged.target());
        assertEquals(json("{\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}],\"Extra\":1}"), json(text(tagged)));
        assertEquals(List.of("application/json"), tagged.headers().get("content-type"));
        assertEquals(json("{\"name\":\"api\",\"binaryMediaTypes\":[\"a/b\"],\"tags\":{\"Key\":\"v\"}}"),
                json(text(named)));
    }

    @Test
    void aRequestWhoseShapeHasBodyMembersSendsAnObjectAndAnotherSendsNothing() {
        SdkRestJsonRequest empty = request("scheduler", "createScheduleGroup", "{\"Name\":\"g\"}");
        SdkRestJsonRequest none = request("scheduler", "getSchedule", "{\"Name\":\"s\",\"GroupName\":\"g\"}");

        assertEquals("{}", text(empty));
        assertEquals("GET", none.method());
        assertEquals("/schedules/s?groupName=g", none.target());
        assertEquals(0, none.body().length);
        assertTrue(none.headers().isEmpty());
    }

    @Test
    void aQueryTakesEachItemOfAListEachEntryOfAMapAndTheParametersOfTheUri() {
        assertEquals("/tags/a?TagKeys=k%201&TagKeys=k2", request("scheduler", "untagResource",
                "{\"ResourceArn\":\"a\",\"TagKeys\":[\"k 1\",\"k2\"]}").target());
        assertEquals("/restapis?mode=import&failonwarnings=true&a=1&b%2F=x%26y", request("apigateway", "importRestApi",
                "{\"FailOnWarnings\":true,\"Parameters\":{\"a\":\"1\",\"b/\":\"x&y\"},\"Body\":\"{}\"}").target());
        assertEquals("/2018-10-31/layers?find=LayerVersion&Arn=arn%3Aaws%3Alambda",
                request("lambda", "getLayerVersionByArn", "{\"Arn\":\"arn:aws:lambda\"}").target());
    }

    @Test
    void aTimestampIsIsoTextInAQueryAndAnHttpDateInAHeader() {
        assertEquals("/backup-jobs/?createdBefore=2026-01-02T03%3A04%3A05Z", request("backup", "listBackupJobs",
                "{\"ByCreatedBefore\":\"2026-01-02T12:04:05+09:00\"}").target());
        assertEquals(List.of("Fri, 02 Jan 2026 03:04:05 GMT"), request("connect", "updateUserNotificationStatus", """
                {"InstanceId":"i","UserId":"u","NotificationId":"n","LastModifiedTime":"2026-01-02T03:04:05Z"}""")
                .headers().get("x-amz-last-modified-time"));
    }

    @Test
    void aStructurePayloadIsTheBodyAndAJsonValueHeaderIsBase64() {
        SdkRestJsonRequest rule = request("iot", "createTopicRule", """
                {"RuleName":"r","Tags":"a=b","TopicRulePayload":{"Sql":"SELECT 1","RuleDisabled":true}}""");
        SdkRestJsonRequest published = request("iotdataplane", "publish",
                "{\"Topic\":\"a/b\",\"Qos\":1,\"UserProperties\":\"[{\\\"k\\\":\\\"v\\\"}]\",\"Payload\":\"hi\"}");

        assertEquals("/rules/r", rule.target());
        assertEquals(json("{\"sql\":\"SELECT 1\",\"ruleDisabled\":true}"), json(text(rule)));
        assertEquals(List.of("a=b"), rule.headers().get("x-amz-tagging"));
        assertEquals("{}", text(request("iot", "createTopicRule", "{\"RuleName\":\"r\"}")));
        assertEquals("/topics/a%2Fb?qos=1", published.target());
        assertEquals(List.of("W3siayI6InYifV0="), published.headers().get("x-amz-mqtt5-user-properties"));
        assertEquals("hi", text(published));
    }

    @Test
    void aMapOfHeadersTakesThePrefixOfItsMember() {
        JsonNode model = json("""
                {"metadata":{"protocol":"rest-json","endpointPrefix":"svc"},
                 "operations":{"put":{"method":"PUT","uri":"/things","input":"In"}},
                 "shapes":{"In":{"type":"structure","members":{
                   "Meta":{"shape":"Map","location":"headers","locationName":"x-amz-meta-"}}},
                   "Map":{"type":"map","value":"string"}}}""");

        SdkRestJsonRequest request = SdkRestJsonRequest.of(model, "put", json("{\"Meta\":{\"A\":\"1\",\"b\":\"2\"}}"));

        assertEquals(Map.of("x-amz-meta-a", List.of("1"), "x-amz-meta-b", List.of("2")), request.headers());
        assertEquals(0, request.body().length);
    }

    @Test
    void onlyAnActionOfARestJsonModelIsWritten() {
        assertTrue(SdkRestJsonRequest.writes(SdkModels.service("lambda").orElseThrow(), "invoke"));
        assertFalse(SdkRestJsonRequest.writes(SdkModels.service("lambda").orElseThrow(), "noSuchAction"));
        assertFalse(SdkRestJsonRequest.writes(SdkModels.service("sqs").orElseThrow(), "sendMessage"));
    }
}
