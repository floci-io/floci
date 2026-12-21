package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.GetResourcePolicyResponse;
import software.amazon.awssdk.services.eventbridgev2.model.PutResourcePolicyRequest;
import software.amazon.awssdk.services.eventbridgev2.model.ResourceNotFoundException;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An {@code AWS::EventsV2::ResourcePolicy} puts the default resource policy on a bus. {@code Ref} is the bus ARN,
 * {@code RevisionId} is the revision {@code GetResourcePolicy} answers, and the document is stored as
 * {@code PutResourcePolicy} stores it.
 */
@QuarkusTest
class CloudFormationEventsV2ResourcePolicyIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String NO_POLICY = "No 'default' resource policy is attached to this event bus";

    @Test
    void aPolicyFromATemplateIsStoredAndAnUpdateReplacesItInPlace() throws Exception {
        String suffix = suffix();
        try (CloudFormationClient cfn = cfn(); EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("policy-" + suffix)).eventBusArn();
            String stack = "cfn-eventsv2-policy-" + suffix;
            String stackId = stack;
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack, template(bus, "s1"), "CREATE_COMPLETE");
                stackId = created.stackId();

                assertEquals(bus, CfnStackWaits.output(created, "Ref"));
                GetResourcePolicyResponse policy = events.getResourcePolicy(request -> request.resourceArn(bus));
                assertEquals(policy.revisionId(), CfnStackWaits.output(created, "RevisionId"));
                assertEquals(document(bus, "s1"), policy.policyDocument());

                Stack updated = CfnStackWaits.updateStack(cfn, stack, template(bus, "s2"), "UPDATE_COMPLETE");

                assertEquals(bus, CfnStackWaits.output(updated, "Ref"));
                GetResourcePolicyResponse replaced = events.getResourcePolicy(request -> request.resourceArn(bus));
                assertEquals(document(bus, "s2"), replaced.policyDocument());
                assertNotEquals(policy.revisionId(), replaced.revisionId());
                assertEquals(replaced.revisionId(), CfnStackWaits.output(updated, "RevisionId"));

                CfnStackWaits.deleteStack(cfn, stackId);
                ResourceNotFoundException gone = assertThrows(ResourceNotFoundException.class,
                        () -> events.getResourcePolicy(request -> request.resourceArn(bus)));
                assertEquals(NO_POLICY, gone.awsErrorDetails().errorMessage());
            } finally {
                CfnStackWaits.deleteStack(cfn, stackId);
                events.deleteEventBus(request -> request.eventBusArn(bus));
            }
        }
    }

    @Test
    void aDocumentIsStoredInItsKeptFormAndAnUpdateToTheSameFormWritesANewRevision() throws Exception {
        String suffix = suffix();
        try (CloudFormationClient cfn = cfn(); EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("kept-" + suffix)).eventBusArn();
            String stack = "cfn-eventsv2-kept-" + suffix;
            try {
                CfnStackWaits.createStack(cfn, stack, template(bus, accountIdPolicy(bus, false)), "CREATE_COMPLETE");

                GetResourcePolicyResponse policy = events.getResourcePolicy(request -> request.resourceArn(bus));
                assertEquals(document(bus, "s1"), policy.policyDocument());

                String reordered = template(bus, accountIdPolicy(bus, true));
                CloudFormationException unchanged = assertThrows(CloudFormationException.class,
                        () -> cfn.updateStack(request -> request.stackName(stack).templateBody(reordered)));
                assertEquals("No updates are to be performed.", unchanged.awsErrorDetails().errorMessage());

                Stack updated = CfnStackWaits.updateStack(cfn, stack, template(bus, "s1"), "UPDATE_COMPLETE");

                GetResourcePolicyResponse rewritten = events.getResourcePolicy(request -> request.resourceArn(bus));
                assertEquals(document(bus, "s1"), rewritten.policyDocument());
                assertNotEquals(policy.revisionId(), rewritten.revisionId());
                assertEquals(rewritten.revisionId(), CfnStackWaits.output(updated, "RevisionId"));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
                events.deleteEventBus(request -> request.eventBusArn(bus));
            }
        }
    }

    @Test
    void anUpdateReplacesAPolicyChangedOutsideCloudFormation() throws Exception {
        String suffix = suffix();
        try (CloudFormationClient cfn = cfn(); EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("drift-" + suffix)).eventBusArn();
            String stack = "cfn-eventsv2-drift-" + suffix;
            try {
                CfnStackWaits.createStack(cfn, stack, template(bus, "s1"), "CREATE_COMPLETE");
                events.putResourcePolicy(PutResourcePolicyRequest.builder().resourceArn(bus)
                        .policyDocument(document(bus, "outside")).build());

                CfnStackWaits.updateStack(cfn, stack, template(bus, "s2"), "UPDATE_COMPLETE");

                assertEquals(document(bus, "s2"),
                        events.getResourcePolicy(request -> request.resourceArn(bus)).policyDocument());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
                events.deleteEventBus(request -> request.eventBusArn(bus));
            }
        }
    }

    @Test
    void aSecondStackOnABusWithAPolicyFailsAndLeavesThePolicy() throws Exception {
        String suffix = suffix();
        try (CloudFormationClient cfn = cfn(); EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("taken-" + suffix)).eventBusArn();
            String first = "cfn-eventsv2-first-" + suffix;
            String second = "cfn-eventsv2-second-" + suffix;
            try {
                CfnStackWaits.createStack(cfn, first, template(bus, "s1"), "CREATE_COMPLETE");
                CfnStackWaits.createStack(cfn, second, template(bus, "s2"), "ROLLBACK_COMPLETE");

                assertEquals("Resource of type 'AWS::EventsV2::ResourcePolicy' with identifier '" + bus
                        + "' already exists.", CfnStackWaits.failedResourceReason(second));
                assertEquals(document(bus, "s1"),
                        events.getResourcePolicy(request -> request.resourceArn(bus)).policyDocument());
            } finally {
                CfnStackWaits.deleteStack(cfn, second);
                CfnStackWaits.deleteStack(cfn, first);
                events.deleteEventBus(request -> request.eventBusArn(bus));
            }
        }
    }

    @Test
    void aMissingBusFailsAsAResourceThatDoesNotExist() throws Exception {
        String suffix = suffix();
        String missing = "arn:aws:events:us-east-1:" + ACCOUNT + ":event-busv2/missing-" + suffix
                + "/abcdefghijklmnopqrstuvwxy";
        String stack = "cfn-eventsv2-missing-" + suffix;
        try (CloudFormationClient cfn = cfn()) {
            try {
                CfnStackWaits.createStack(cfn, stack, template(missing, "s1"), "ROLLBACK_COMPLETE");

                assertEquals("Resource does not exist", CfnStackWaits.failedResourceReason(stack));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void changingTheBusMovesThePolicy() throws Exception {
        String suffix = suffix();
        try (CloudFormationClient cfn = cfn(); EventBridgeV2Client events = events()) {
            String old = events.createEventBus(request -> request.name("old-" + suffix)).eventBusArn();
            String moved = events.createEventBus(request -> request.name("new-" + suffix)).eventBusArn();
            String stack = "cfn-eventsv2-move-" + suffix;
            try {
                CfnStackWaits.createStack(cfn, stack, template(old, "s1"), "CREATE_COMPLETE");

                Stack updated = CfnStackWaits.updateStack(cfn, stack, template(moved, "s1"), "UPDATE_COMPLETE");

                assertEquals(moved, CfnStackWaits.output(updated, "Ref"));
                assertEquals(document(moved, "s1"),
                        events.getResourcePolicy(request -> request.resourceArn(moved)).policyDocument());
                ResourceNotFoundException gone = assertThrows(ResourceNotFoundException.class,
                        () -> events.getResourcePolicy(request -> request.resourceArn(old)));
                assertEquals(NO_POLICY, gone.awsErrorDetails().errorMessage());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
                events.deleteEventBus(request -> request.eventBusArn(old));
                events.deleteEventBus(request -> request.eventBusArn(moved));
            }
        }
    }

    private static String document(String bus, String sid) throws Exception {
        return MAPPER.writeValueAsString(policy(bus, sid));
    }

    private static Map<String, Object> policy(String bus, String sid) {
        Map<String, Object> statement = new LinkedHashMap<>();
        statement.put("Sid", sid);
        statement.put("Effect", "Allow");
        statement.put("Principal", Map.of("AWS", "arn:aws:iam::" + ACCOUNT + ":root"));
        statement.put("Action", "events:PutEvents");
        statement.put("Resource", bus);
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("Version", "2012-10-17");
        document.put("Statement", List.of(statement));
        return document;
    }

    /** Policy {@code s1} with the account id as its principal and a one-element Action list, keys out of order or not. */
    private static Map<String, Object> accountIdPolicy(String bus, boolean keptOrder) {
        Map<String, Object> statement = new LinkedHashMap<>();
        Map<String, Object> document = new LinkedHashMap<>();
        if (keptOrder) {
            statement.put("Sid", "s1");
            statement.put("Effect", "Allow");
            statement.put("Principal", Map.of("AWS", ACCOUNT));
            statement.put("Action", List.of("events:PutEvents"));
            statement.put("Resource", bus);
            document.put("Version", "2012-10-17");
            document.put("Statement", List.of(statement));
        } else {
            statement.put("Resource", bus);
            statement.put("Action", List.of("events:PutEvents"));
            statement.put("Principal", Map.of("AWS", ACCOUNT));
            statement.put("Effect", "Allow");
            statement.put("Sid", "s1");
            document.put("Statement", List.of(statement));
            document.put("Version", "2012-10-17");
        }
        return document;
    }

    private static String template(String bus, String sid) throws Exception {
        return template(bus, policy(bus, sid));
    }

    private static String template(String bus, Map<String, Object> document) throws Exception {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("EventBusArn", bus);
        properties.put("PolicyDocument", document);
        Map<String, Object> outputs = new LinkedHashMap<>();
        outputs.put("Ref", Map.of("Value", Map.of("Ref", "Pol")));
        outputs.put("RevisionId", Map.of("Value", Map.of("Fn::GetAtt", List.of("Pol", "RevisionId"))));
        return MAPPER.writeValueAsString(Map.of("Resources",
                Map.of("Pol", Map.of("Type", "AWS::EventsV2::ResourcePolicy", "Properties", properties)),
                "Outputs", outputs));
    }

    private static CloudFormationClient cfn() {
        return AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
    }

    private static EventBridgeV2Client events() {
        return AwsTestClients.create(EventBridgeV2Client.builder(), "test", Region.US_EAST_1);
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
