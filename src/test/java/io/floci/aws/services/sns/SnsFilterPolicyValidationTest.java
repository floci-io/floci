package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.cloudformation.provisioners.SnsCfnProvisioner;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.Map;

import static io.floci.aws.services.sns.SnsFilterPolicyFixtures.DOTTED_OR;
import static io.floci.aws.services.sns.SnsFilterPolicyFixtures.ENDPOINT;
import static io.floci.aws.services.sns.SnsFilterPolicyFixtures.NESTED_OR;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SnsFilterPolicyValidationTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private SnsService service;
    private String topicArn;

    @BeforeEach
    void setUp() {
        service = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT), null, null);
        topicArn = service.createTopic("filter-policy-validation", null, null, REGION).getTopicArn();
    }

    @Test
    void subscribeRejectsDottedOrWithoutCreatingSubscription() {
        AwsException error = assertThrows(AwsException.class, () -> subscribe(DOTTED_OR));
        assertEquals("InvalidParameter", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("Invalid parameter: Attributes Reason: FilterPolicy: Unrecognized match type b", error.getMessage());
        assertTrue(service.listSubscriptionsByTopic(topicArn, REGION).isEmpty());
    }

    @Test
    void invalidPolicyUpdateLeavesPreviousPolicyInPlace() {
        String original = "{\"event\":[\"order\"]}";
        Subscription subscription = subscribe(original);
        String arn = subscription.getSubscriptionArn();
        AwsException error = assertThrows(AwsException.class,
                () -> service.setSubscriptionAttribute(arn, "FilterPolicy", DOTTED_OR, REGION));
        assertEquals("InvalidParameter", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertTrue(error.getMessage().contains("Unrecognized match type b"));
        assertEquals(original, service.getSubscriptionAttributes(arn, REGION).get("FilterPolicy"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"a\":[{\"unknown\":\"x\"}]}",
            "{\"nested\":{\"a\":[{\"unknown\":\"x\"}]}}",
            "{\"$or\":[{\"a\":[{\"unknown\":\"x\"}]},{\"b\":[\"y\"]}]}"
    })
    void subscribeRejectsUnknownRuleAtEachPolicyLevel(String policy) {
        AwsException error = assertThrows(AwsException.class, () -> subscribe(policy));
        assertTrue(error.getMessage().contains("Unrecognized match type unknown"));
        assertTrue(service.listSubscriptionsByTopic(topicArn, REGION).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"a\":{\"$or\":[{\"b\":[\"x\"]},{\"c\":[\"y\"]}]}}",
            "{\"$or\":[\"literal\"]}",
            "{\"prefix\":[\"literal\"],\"nested\":{\"anything-but\":[\"literal\"]}}",
            "{\"a\":[{\"prefix\":\"x\"},{\"suffix\":\"y\"},{\"exists\":true},{\"numeric\":[\">\",1]},"
                    + "{\"cidr\":\"10.0.0.0/8\"},{\"equals-ignore-case\":\"yes\"},{\"wildcard\":\"*x\"},"
                    + "{\"anything-but\":{\"prefix\":\"x\"}}]}",
            "{}",
            ""
    })
    void validPoliciesAreStillStored(String policy) {
        Subscription subscription = subscribe(policy);
        assertEquals(policy, service.getSubscriptionAttributes(subscription.getSubscriptionArn(), REGION).get("FilterPolicy"));
    }

    @Test
    void nestedOrIsAcceptedAndHonorsAllAlternatives() {
        String policy = NESTED_OR;
        Subscription subscription = subscribe(policy);
        String arn = subscription.getSubscriptionArn();
        service.setSubscriptionAttribute(arn, "FilterPolicy", policy, REGION);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        assertTrue(service.matchesFilterPolicy(subscription, mapper.readTree(
                "{\"source\":\"cloud\",\"metric\":\"cpu\"}"), null));
        assertTrue(service.matchesFilterPolicy(subscription, mapper.readTree(
                "{\"source\":\"cloud\",\"kind\":\"metric\",\"id\":\"one\"}"), null));
        assertTrue(service.matchesFilterPolicy(subscription, mapper.readTree(
                "{\"source\":\"cloud\",\"kind\":\"metric\",\"space\":\"two\"}"), null));
        assertFalse(service.matchesFilterPolicy(subscription, mapper.readTree(
                "{\"source\":\"cloud\",\"id\":\"one\"}"), null));
        assertFalse(service.matchesFilterPolicy(subscription, mapper.readTree(
                "{\"source\":\"other\",\"metric\":\"cpu\"}"), null));

        service.setSubscriptionAttribute(arn, "FilterPolicyScope", "MessageAttributes", REGION);
        assertTrue(service.matchesFilterPolicy(subscription, null, Map.of(
                "source", new MessageAttributeValue("cloud", "String"),
                "kind", new MessageAttributeValue("metric", "String"),
                "space", new MessageAttributeValue("two", "String"))));
        assertFalse(service.matchesFilterPolicy(subscription, null, Map.of(
                "source", new MessageAttributeValue("cloud", "String"),
                "space", new MessageAttributeValue("two", "String"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{invalid", "[]", "null", "123",
            "{\"a\":[{\"anything-but\":{\"exists\":true}}]}",
            "{\"a\":[{\"anything-but\":{\"anything-but\":\"x\"}}]}"})
    void malformedPoliciesAndUnsupportedExclusionsDoNotMutate(String policy) {
        AwsException create = assertThrows(AwsException.class, () -> subscribe(policy));
        assertEquals("InvalidParameter", create.getErrorCode());
        assertTrue(service.listSubscriptionsByTopic(topicArn, REGION).isEmpty());
        Subscription subscription = subscribe("{\"event\":[\"order\"]}");
        String original = subscription.getAttributes().get("FilterPolicy");
        String arn = subscription.getSubscriptionArn();
        AwsException update = assertThrows(AwsException.class,
                () -> service.setSubscriptionAttribute(arn, "FilterPolicy", policy, REGION));
        assertEquals("InvalidParameter", update.getErrorCode());
        assertEquals(original, service.getSubscriptionAttributes(arn, REGION).get("FilterPolicy"));
    }

    @Test
    void subscriptionRollbackRestoresLegacyFilterFromBeforeValidation() {
        SnsService liveService = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), null, null);
        SnsCfnProvisioner liveProvisioner = new SnsCfnProvisioner(liveService);
        String topic = liveService.createTopic("legacy-filter", null, null, REGION).getTopicArn();
        String endpoint = "arn:aws:sqs:us-east-1:000000000000:legacy-filter";
        Subscription stored = liveService.subscribe(topic, "sqs", endpoint, REGION, Map.of());
        String arn = stored.getSubscriptionArn();
        // Simulate a persisted policy from a release before match-type validation was introduced.
        String legacy = "{\"color\":[{\"unknown\":\"blue\"}]}";
        stored.getAttributes().put("FilterPolicy", legacy);
        assertEquals(legacy, liveService.getSubscriptionAttributes(arn, REGION).get("FilterPolicy"));
        StackResource resource = new StackResource();
        resource.setLogicalId("Sub");
        resource.setResourceType("AWS::SNS::Subscription");
        resource.setPhysicalId(arn);
        resource.setAttributes(new HashMap<>(Map.of("Arn", arn)));
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveJsonAttribute(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            return node == null ? null : mapper.writeValueAsString(node);
        });
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(i -> i.getArgument(0));
        ProvisionContext update = new ProvisionContext(engine, REGION, "000000000000", "my-stack", arn,
                event -> { }, null);
        liveProvisioner.provision(resource, mapper.readTree("""
                {"TopicArn":"%s","Protocol":"sqs","Endpoint":"%s","FilterPolicy":{"color":["red"]}}
                """.formatted(topic, endpoint)), update);
        assertEquals("{\"color\":[\"red\"]}", liveService.getSubscriptionAttributes(arn, REGION).get("FilterPolicy"));
        assertTrue(liveProvisioner.rollbackUpdate(resource));
        assertEquals(legacy, liveService.getSubscriptionAttributes(arn, REGION).get("FilterPolicy"));
        assertThrows(AwsException.class, () -> liveService.setSubscriptionAttribute(arn, "FilterPolicy", legacy, REGION));
    }

    private Subscription subscribe(String policy) {
        return service.subscribe(topicArn, "sqs", ENDPOINT, REGION,
                Map.of("FilterPolicyScope", "MessageBody", "FilterPolicy", policy));
    }
}
