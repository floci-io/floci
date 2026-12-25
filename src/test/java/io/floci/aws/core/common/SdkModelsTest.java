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
    void aServiceWithNoModelIsEmpty() {
        assertTrue(SdkModels.service("nosuchservice").isEmpty());
        assertTrue(SdkModels.service("braket").isEmpty());
        assertTrue(SdkModels.service("lambda").isEmpty());
    }
}
