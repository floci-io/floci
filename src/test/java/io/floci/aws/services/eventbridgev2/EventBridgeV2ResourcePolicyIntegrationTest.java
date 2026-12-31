package io.floci.aws.services.eventbridgev2;

import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.ConflictException;
import software.amazon.awssdk.services.eventbridgev2.model.GetResourcePolicyResponse;
import software.amazon.awssdk.services.eventbridgev2.model.InvalidInputException;
import software.amazon.awssdk.services.eventbridgev2.model.PutResourcePolicyResponse;
import software.amazon.awssdk.services.eventbridgev2.model.ResourceNotFoundException;

import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.createBus;
import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.rootClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The resource policy operations of EventBridge V2, through the SDK. */
@QuarkusTest
class EventBridgeV2ResourcePolicyIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aPolicyIsPutReadListedAndDeleted() {
        try (EventBridgeV2Client events = rootClient()) {
            String bus = createBus(cleanup, events, "v2-policy-" + suffix());
            String document = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":"
                    + "{\"AWS\":\"arn:aws:iam::000000000000:root\"},\"Action\":\"events:PutEvents\","
                    + "\"Resource\":\"" + bus + "\"}]}";

            PutResourcePolicyResponse put = events.putResourcePolicy(
                    request -> request.resourceArn(bus).policyDocument(document));

            assertEquals(bus, put.resourceArn());
            assertEquals("default", put.policyName());
            GetResourcePolicyResponse got = events.getResourcePolicy(request -> request.resourceArn(bus));
            assertEquals(document, got.policyDocument());
            assertEquals(put.revisionId(), got.revisionId());
            assertEquals("default", got.policyName());
            assertEquals(1, events.listResourcePolicies(request -> request.resourceArn(bus)).policySummaries().size());
            assertEquals(put.revisionId(), events.listResourcePolicies(request -> request.resourceArn(bus))
                    .policySummaries().get(0).revisionId());

            assertEquals(put.revisionId(), events.deleteResourcePolicy(request -> request.resourceArn(bus))
                    .revisionId());

            ResourceNotFoundException gone = assertThrows(ResourceNotFoundException.class,
                    () -> events.getResourcePolicy(request -> request.resourceArn(bus)));
            assertEquals("No 'default' resource policy is attached to this event bus",
                    gone.awsErrorDetails().errorMessage());
            assertTrue(events.listResourcePolicies(request -> request.resourceArn(bus)).policySummaries().isEmpty());
            assertNull(events.deleteResourcePolicy(request -> request.resourceArn(bus)).revisionId());
        }
    }

    @Test
    void aStaleExpectedRevisionIsAConflict() {
        try (EventBridgeV2Client events = rootClient()) {
            String bus = createBus(cleanup, events, "v2-policy-rev-" + suffix());
            String document = "{\"Statement\":{\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"events:*\","
                    + "\"Resource\":\"" + bus + "\"}}";
            events.putResourcePolicy(request -> request.resourceArn(bus).policyDocument(document));

            ConflictException conflict = assertThrows(ConflictException.class, () -> events.putResourcePolicy(
                    request -> request.resourceArn(bus).policyDocument(document).expectedRevisionId("stale")));

            assertEquals("ConflictException", conflict.awsErrorDetails().errorCode());
        }
    }

    @Test
    void anInvalidNameAndAnEmptyPolicyAreRefused() {
        try (EventBridgeV2Client events = rootClient()) {
            String bus = createBus(cleanup, events, "v2-policy-bad-" + suffix());

            InvalidInputException name = assertThrows(InvalidInputException.class,
                    () -> events.getResourcePolicy(request -> request.resourceArn(bus).policyName("extra")));
            assertEquals("PolicyName 'extra' is not a valid resource policy name. "
                    + "Valid values are 'default' and 'AWS_RAM'.", name.awsErrorDetails().errorMessage());

            InvalidInputException empty = assertThrows(InvalidInputException.class,
                    () -> events.putResourcePolicy(request -> request.resourceArn(bus).policyDocument("{}")));
            assertEquals("PolicyDocument must not be the empty policy \"{}\". "
                    + "Use DeleteResourcePolicy to remove the resource policy.",
                    empty.awsErrorDetails().errorMessage());
        }
    }

    private static String suffix() {
        return Long.toString(System.nanoTime(), 36);
    }
}
