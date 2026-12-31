package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Tagging;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CfnHandlerPermissionsTest {

    @Test
    void eachHandlerHasThePermissionsItsSchemaLists() {
        assertEquals(Optional.of(List.of("sqs:CreateQueue", "sqs:GetQueueUrl", "sqs:GetQueueAttributes",
                "sqs:ListQueueTags", "sqs:TagQueue")), CfnHandlerPermissions.of("AWS::SQS::Queue", Handler.CREATE));
        assertEquals(Optional.of(List.of("sqs:GetQueueAttributes", "sqs:ListQueueTags")),
                CfnHandlerPermissions.of("AWS::SQS::Queue", Handler.READ));
        assertEquals(Optional.of(List.of("sqs:DeleteQueue", "sqs:GetQueueAttributes")),
                CfnHandlerPermissions.of("AWS::SQS::Queue", Handler.DELETE));
        assertEquals(Optional.of(List.of("sqs:ListQueues")),
                CfnHandlerPermissions.of("AWS::SQS::Queue", Handler.LIST));
    }

    @Test
    void taggingNamesThePropertyHoldingTheTagsAndItsPermissions() {
        assertEquals(Optional.of(new Tagging("/properties/Tags",
                        List.of("sqs:TagQueue", "sqs:UntagQueue", "sqs:ListQueueTags"))),
                CfnHandlerPermissions.tagging("AWS::SQS::Queue"));
    }

    @Test
    void aPublishedTypeWithoutHandlersHasNoPermissions() {
        assertTrue(CfnHandlerPermissions.isPublished("AWS::AppMesh::Mesh"));
        for (Handler handler : Handler.values()) {
            assertEquals(Optional.empty(), CfnHandlerPermissions.of("AWS::AppMesh::Mesh", handler));
        }
    }

    @Test
    void aTypeWithNoPublishedSchemaHasNone() {
        assertFalse(CfnHandlerPermissions.isPublished("AWS::CDK::Metadata"));
        assertEquals(Optional.empty(), CfnHandlerPermissions.of("AWS::CDK::Metadata", Handler.CREATE));
        assertEquals(Optional.empty(), CfnHandlerPermissions.tagging("AWS::CDK::Metadata"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"types\": []}",
            "{\"types\": {\"AWS::Test::Thing\": null}}",
            "{\"types\": {\"AWS::Test::Thing\": {}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"handlers\": null}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"handlers\": \"create\"}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"handlers\": []}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"handlers\": {\"invoke\": []}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"handlers\": {\"create\": \"test:CreateThing\"}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"handlers\": {\"create\": [1]}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"handlers\": {}, "
                    + "\"tagging\": {\"property\": 1, \"permissions\": []}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"handlers\": {}, "
                    + "\"tagging\": {\"property\": \"/properties/Tags\"}}}}"})
    void aMalformedTableFailsToLoad(String table) {
        assertThrows(IllegalStateException.class, () -> CfnHandlerPermissions.vendored(
                new ByteArrayInputStream(table.getBytes(StandardCharsets.UTF_8))));
    }
}
