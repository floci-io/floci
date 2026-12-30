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

class SdkRestRequestTest {

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }

    private static SdkRestRequest request(String service, String action, String input) {
        return SdkRestRequest.of(SdkModels.service(service).orElseThrow(), action, json(input));
    }

    private static String text(SdkRestRequest request) {
        return new String(request.body(), StandardCharsets.UTF_8);
    }

    @Test
    void aBlobPayloadIsSentAsItsTextWithTheLabelsHeadersAndQueryOfTheOtherMembers() {
        SdkRestRequest request = request("lambda", "invoke", """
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
    void aNullMemberIsLeftOutOfAJsonBody() {
        assertEquals("{\"name\":\"a\"}",
                text(request("apigateway", "createRestApi", "{\"Name\":\"a\",\"Description\":null}")));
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
        SdkRestRequest tagged = request("scheduler", "createScheduleGroup",
                "{\"Name\":\"g\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}],\"Extra\":1}");
        SdkRestRequest named = request("apigateway", "createRestApi",
                "{\"Name\":\"api\",\"BinaryMediaTypes\":[\"a/b\"],\"Tags\":{\"Key\":\"v\"}}");

        assertEquals("/schedule-groups/g", tagged.target());
        assertEquals(json("{\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}],\"Extra\":1}"), json(text(tagged)));
        assertEquals(List.of("application/json"), tagged.headers().get("content-type"));
        assertEquals(json("{\"name\":\"api\",\"binaryMediaTypes\":[\"a/b\"],\"tags\":{\"Key\":\"v\"}}"),
                json(text(named)));
    }

    @Test
    void aRequestWhoseShapeHasBodyMembersSendsAnObjectAndAnotherSendsNothing() {
        SdkRestRequest empty = request("scheduler", "createScheduleGroup", "{\"Name\":\"g\"}");
        SdkRestRequest none = request("scheduler", "getSchedule", "{\"Name\":\"s\",\"GroupName\":\"g\"}");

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
        SdkRestRequest rule = request("iot", "createTopicRule", """
                {"RuleName":"r","Tags":"a=b","TopicRulePayload":{"Sql":"SELECT 1","RuleDisabled":true}}""");
        SdkRestRequest published = request("iotdataplane", "publish",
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

        SdkRestRequest request = SdkRestRequest.of(model, "put", json("{\"Meta\":{\"A\":\"1\",\"b\":\"2\"}}"));

        assertEquals(Map.of("x-amz-meta-a", List.of("1"), "x-amz-meta-b", List.of("2")), request.headers());
        assertEquals(0, request.body().length);
    }

    @Test
    void onlyAnActionOfARestJsonModelIsWritten() {
        assertTrue(SdkRestRequest.writes(SdkModels.service("lambda").orElseThrow(), "invoke"));
        assertFalse(SdkRestRequest.writes(SdkModels.service("lambda").orElseThrow(), "noSuchAction"));
        assertFalse(SdkRestRequest.writes(SdkModels.service("sqs").orElseThrow(), "sendMessage"));
    }

    private static void assertXml(String expected, String service, String action, String input) {
        SdkRestRequest request = request(service, action, input);
        assertEquals(expected, new String(request.body(), StandardCharsets.UTF_8));
        assertEquals(expected.isEmpty() ? null : List.of("application/xml"), request.headers().get("content-type"));
    }

    @Test
    void aRestXmlPayloadIsTheElementOfItsMember() {
        assertXml("<OriginAccessControlConfig xmlns=\"http://cloudfront.amazonaws.com/doc/2020-05-31/\"><Name>a &amp; b"
                        + "</Name></OriginAccessControlConfig>",
                "cloudfront", "createOriginAccessControl",
                "{\"OriginAccessControlConfig\":{\"Name\":\"a & b\",\"Description\":null,\"Nope\":1}}");
    }

    @Test
    void theBodyMembersOfARestXmlRequestGoInTheElementOfTheOperation() {
        assertXml("<CreateAccessPointRequest xmlns=\"http://awss3control.amazonaws.com/doc/2018-08-20/\"><Bucket>b"
                        + "</Bucket></CreateAccessPointRequest>",
                "s3control", "createAccessPoint", "{\"AccountId\":\"1\",\"Name\":\"n\",\"Bucket\":\"b\",\"Nope\":1}");
        assertXml("", "s3control", "deleteAccessPoint", "{\"AccountId\":\"1\",\"Name\":\"n\"}");
    }

    @Test
    void anXmlListHoldsItsItemsUnlessItIsFlattened() {
        assertXml("<ChangeTagsForResourceRequest xmlns=\"https://route53.amazonaws.com/doc/2013-04-01/\"><AddTags><Tag>"
                        + "<Key>k</Key></Tag></AddTags><RemoveTagKeys><Key>a</Key><Key>b</Key></RemoveTagKeys>"
                        + "</ChangeTagsForResourceRequest>",
                "route53", "changeTagsForResource", """
                        {"ResourceType":"hostedzone","ResourceId":"z","AddTags":[{"Key":"k"}],
                         "RemoveTagKeys":["a","b"]}""");
        assertXml("<Delete xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Object><Key>a</Key></Object><Object><Key>b"
                        + "</Key></Object><Quiet>true</Quiet></Delete>",
                "s3", "deleteObjects",
                "{\"Bucket\":\"b\",\"Delete\":{\"Objects\":[{\"Key\":\"a\"},{\"Key\":\"b\"}],\"Quiet\":true}}");
    }

    @Test
    void anXmlMapHoldsAnEntryOfEachKeyUnderTheNamesOfTheModel() {
        JsonNode shapes = JacksonConfig.jsonMapper().readTree("""
                {"Plain":{"type":"map","value":"string"},
                 "Named":{"type":"map","value":"string","keyName":"Name","valueName":"Content"}}""");
        JsonNode value = JacksonConfig.jsonMapper().readTree("{\"a\":\"1\",\"b\":\"2\"}");

        assertEquals("<M><entry><key>a</key><value>1</value></entry><entry><key>b</key><value>2</value></entry></M>",
                SdkXmlBody.of(shapes, "M", shapes.path("none"), "Plain", value));
        assertEquals("<M><entry><Name>a</Name><Content>1</Content></entry>"
                        + "<entry><Name>b</Name><Content>2</Content></entry></M>",
                SdkXmlBody.of(shapes, "M", shapes.path("none"), "Named", value));
    }

    @Test
    void anXmlAttributeGoesInTheTagOfItsStructure() {
        assertXml("<AccessControlPolicy xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><AccessControlList><Grant>"
                        + "<Grantee xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:type=\"Group\">"
                        + "<URI>u</URI></Grantee></Grant></AccessControlList></AccessControlPolicy>",
                "s3", "putBucketAcl", """
                        {"Bucket":"b","AccessControlPolicy":{"Grants":[{"Grantee":{"Type":"Group","Uri":"u"}}]}}""");
    }

    @Test
    void anS3RequestGivesTheHashOfItsBody() {
        SdkRestRequest request = request("s3", "deleteObject", "{\"Bucket\":\"b\",\"Key\":\"a b/c\"}");

        assertEquals("/b/a%20b/c", request.target());
        assertEquals(List.of("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                request.headers().get("x-amz-content-sha256"));
    }
}
