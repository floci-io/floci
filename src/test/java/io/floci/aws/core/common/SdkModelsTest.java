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
    void aQueryServiceGivesTheNamesOfItsFormFields() {
        JsonNode sns = SdkModels.service("sns").orElseThrow();
        JsonNode ec2 = SdkModels.service("ec2").orElseThrow();

        assertEquals("query", sns.path("metadata").path("protocol").stringValue());
        assertEquals("2010-03-31", sns.path("metadata").path("apiVersion").stringValue());
        assertEquals("Name", sns.path("shapes").path("MessageAttributeMap").path("keyName").stringValue());
        assertEquals("ec2", ec2.path("metadata").path("protocol").stringValue());
        assertEquals("InstanceId", ec2.path("shapes").path("StartInstancesRequest").path("members")
                .path("InstanceIds").path("locationName").stringValue());
    }

    @Test
    void aRestXmlServiceGivesTheElementsOfItsBodies() {
        JsonNode control = SdkModels.service("s3control").orElseThrow();
        JsonNode s3 = SdkModels.service("s3").orElseThrow();

        assertEquals("rest-xml", s3.path("metadata").path("protocol").stringValue());
        assertEquals("CreateAccessPointRequest",
                control.path("operations").path("createAccessPoint").path("locationName").stringValue());
        assertTrue(s3.path("shapes").path("Delete").path("members").path("Objects").path("flattened").asBoolean());
    }

    @Test
    void aServiceIsSignedForByItsEndpointPrefixUnlessTheModelNamesAnother() {
        assertEquals("sqs", SdkModels.signingName(SdkModels.service("sqs").orElseThrow()));
        assertEquals("s3", SdkModels.signingName(SdkModels.service("s3control").orElseThrow()));
    }

    @Test
    void aCborServiceGivesTheTargetPrefixOfItsPaths() {
        JsonNode metadata = SdkModels.service("eventbridgev2").orElseThrow().path("metadata");

        assertEquals("smithy-rpc-v2-cbor", metadata.path("protocol").stringValue());
        assertEquals("AWSEventsV2", metadata.path("targetPrefix").stringValue());
    }

    @Test
    void aServiceWithNoModelIsEmpty() {
        assertTrue(SdkModels.service("nosuchservice").isEmpty());
        assertTrue(SdkModels.service("braket").isEmpty());
        assertTrue(SdkModels.service("elbproxy").isEmpty());
    }
}
