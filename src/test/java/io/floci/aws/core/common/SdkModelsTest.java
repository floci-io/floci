package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SdkModelsTest {

    @Test
    void aServiceIsReadFromTheArchiveByItsUniversalTargetName() {
        JsonNode sqs = SdkModels.service("sqs").orElseThrow();

        assertEquals("AmazonSQS", sqs.path("metadata").path("targetPrefix").stringValue());
        assertEquals("SendMessageRequest", sqs.path("operations").path("sendMessage").path("input").stringValue());
        assertEquals("map", sqs.path("shapes").path("MessageBodyAttributeMap").path("type").stringValue());
    }

    @Test
    void aRestJsonServiceGivesWhereEachPartOfARequestGoes() {
        JsonNode lambda = SdkModels.service("lambda").orElseThrow();

        assertEquals("rest-json", lambda.path("metadata").path("protocol").stringValue());
        JsonNode invoke = lambda.path("operations").path("invoke");
        assertEquals("POST", invoke.path("method").stringValue());
        assertEquals("/2015-03-31/functions/{FunctionName}/invocations", invoke.path("uri").stringValue());
        JsonNode request = lambda.path("shapes").path(invoke.path("input").stringValue());
        assertEquals("Payload", request.path("payload").stringValue());
        assertEquals("uri", request.path("members").path("FunctionName").path("location").stringValue());
        assertEquals("X-Amz-Invocation-Type",
                request.path("members").path("InvocationType").path("locationName").stringValue());
    }

    @Test
    void aServiceWithNoModelIsEmpty() {
        assertTrue(SdkModels.service("nosuchservice").isEmpty());
        assertTrue(SdkModels.service("braket").isEmpty());
        assertTrue(SdkModels.service("sns").isEmpty());
    }
}
