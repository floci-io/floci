package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SdkJsonRequestTest {

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }

    private static SdkJsonRequest request(String service, String action, String input) {
        return SdkJsonRequest.of(SdkModels.service(service).orElseThrow(), action, json(input));
    }

    @Test
    void theHeadersNameTheProtocolVersionAndTheOperation() {
        SdkJsonRequest request = request("dynamodb", "putItem", "{}");

        assertEquals(List.of("application/x-amz-json-1.0"), request.headers().get("content-type"));
        assertEquals(List.of("DynamoDB_20120810.PutItem"), request.headers().get("x-amz-target"));
        assertEquals("dynamodb", request.signingName());
    }

    @Test
    void theSigningNameIsTheModelsWhenItHasOne() {
        assertEquals("states", request("sfn", "startExecution", "{}").signingName());
    }

    @Test
    void membersTakeTheNamesOfTheModelAtEveryDepthAndMapKeysStay() {
        JsonNode body = request("dynamodb", "createTable", """
                {"TableName":"t","SseSpecification":{"SseType":"KMS","KmsMasterKeyId":"k"},
                 "Tags":[{"Key":"a","Value":"b"}]}""").body();

        assertEquals(json("""
                {"TableName":"t","SSESpecification":{"SSEType":"KMS","KMSMasterKeyId":"k"},
                 "Tags":[{"Key":"a","Value":"b"}]}"""), body);
    }

    @Test
    void dynamoDbAttributeValuesTakeTheirWireNames() {
        JsonNode body = request("dynamodb", "putItem", """
                {"TableName":"t","Item":{"Bool":{"Bool":true},"n":{"Nul":true},"m":{"Null":true},
                 "s":{"Ss":["a"]},"l":{"L":[{"M":{"Ns":{"Ns":["1"]}}}]}}}""").body();

        assertEquals(json("""
                {"TableName":"t","Item":{"Bool":{"BOOL":true},"n":{"NULL":true},"m":{"NULL":true},
                 "s":{"SS":["a"]},"l":{"L":[{"M":{"Ns":{"NS":["1"]}}}]}}}"""), body);
    }

    @Test
    void lowerCamelModelsTakeLowerCamelNames() {
        JsonNode body = request("ecs", "runTask", """
                {"TaskDefinition":"t","EnableECSManagedTags":true,
                 "Overrides":{"ContainerOverrides":[{"Name":"a"}],"EphemeralStorage":{"SizeInGiB":21}}}""").body();

        assertEquals(json("""
                {"taskDefinition":"t","enableECSManagedTags":true,
                 "overrides":{"containerOverrides":[{"name":"a"}],"ephemeralStorage":{"sizeInGiB":21}}}"""), body);
    }

    @Test
    void aTimestampIsWrittenAsSecondsSinceTheEpoch() {
        JsonNode body = request("eventbridge", "putEvents", """
                {"Entries":[{"Time":"2026-01-01T09:00:00+09:00"},{"Time":"2026-01-01T00:00:00.250Z"},
                 {"Time":"2026-01-01T00:00:00.1239Z"}]}""").body();

        assertEquals("{\"Entries\":[{\"Time\":1767225600},{\"Time\":1767225600.25},{\"Time\":1767225600.1239}]}",
                body.toString());
    }

    @Test
    void theTextOfABlobIsSentAsItsBytes() {
        JsonNode body = request("sqs", "sendMessageBatch", """
                {"QueueUrl":"q","Entries":[{"Id":"1","MessageBody":"m","MessageAttributes":
                 {"a":{"DataType":"Binary","BinaryValue":"eA==","BinaryListValues":["x"]}}}]}""").body();

        assertEquals(json("""
                {"QueueUrl":"q","Entries":[{"Id":"1","MessageBody":"m","MessageAttributes":
                 {"a":{"DataType":"Binary","BinaryValue":"ZUE9PQ==","BinaryListValues":["eA=="]}}}]}"""), body);
        assertEquals("aGVsbG8=", request("kinesis", "putRecord", "{\"Data\":\"hello\"}").body().path("Data")
                .stringValue());
    }

    @Test
    void aServiceThatAlsoSpeaksJsonIsWritten() {
        SdkJsonRequest request = request("codebuild", "startBuild", "{\"ProjectName\":\"p\"}");

        assertEquals(List.of("CodeBuild_20161006.StartBuild"), request.headers().get("x-amz-target"));
        assertEquals(json("{\"projectName\":\"p\"}"), request.body());
    }

    @Test
    void whatTheModelDoesNotNameAndNullsPassAsWritten() {
        JsonNode body = request("sqs", "sendMessage", "{\"QueueUrl\":null,\"Foo\":{\"Bar\":1},\"DelaySeconds\":\"x\"}")
                .body();

        assertEquals(json("{\"QueueUrl\":null,\"Foo\":{\"Bar\":1},\"DelaySeconds\":\"x\"}"), body);
    }

    @Test
    void onlyAnActionOfTheModelIsWritten() {
        assertTrue(SdkJsonRequest.writes(SdkModels.service("sqs").orElseThrow(), "sendMessage"));
        assertFalse(SdkJsonRequest.writes(SdkModels.service("sqs").orElseThrow(), "noSuchAction"));
        assertFalse(SdkJsonRequest.writes(SdkModels.service("lambda").orElseThrow(), "invoke"));
    }
}
