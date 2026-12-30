package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.xml.sax.InputSource;
import tools.jackson.databind.ObjectMapper;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.util.Map;

import static io.floci.aws.services.sns.SnsFilterPolicyFixtures.DOTTED_OR;
import static io.floci.aws.services.sns.SnsFilterPolicyFixtures.ENDPOINT;
import static io.floci.aws.services.sns.SnsFilterPolicyFixtures.NESTED_OR;
import static org.junit.jupiter.api.Assertions.*;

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

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"a\":[{\"bad\\u0001&name\":\"x\"}]}",
            "{\"a\":[{\"anything-but\":{\"bad\\u0001&name\":\"x\"}}]}"
    })
    void unknownMatchTypeProducesParseableQueryError(String policy) throws Exception {
        SnsQueryHandler handler = new SnsQueryHandler(service);
        MultivaluedHashMap<String, String> create = new MultivaluedHashMap<>();
        create.putSingle("TopicArn", topicArn);
        create.putSingle("Protocol", "sqs");
        create.putSingle("Endpoint", ENDPOINT);
        create.putSingle("Attributes.entry.1.key", "FilterPolicy");
        create.putSingle("Attributes.entry.1.value", policy);
        assertParseableFilterError(handler.handle("Subscribe", create, REGION));
        assertTrue(service.listSubscriptionsByTopic(topicArn, REGION).isEmpty());

        String original = "{\"event\":[\"order\"]}";
        String arn = subscribe(original).getSubscriptionArn();
        MultivaluedHashMap<String, String> update = new MultivaluedHashMap<>();
        update.putSingle("SubscriptionArn", arn);
        update.putSingle("AttributeName", "FilterPolicy");
        update.putSingle("AttributeValue", policy);
        assertParseableFilterError(handler.handle("SetSubscriptionAttributes", update, REGION));
        assertEquals(original, service.getSubscriptionAttributes(arn, REGION).get("FilterPolicy"));
    }

    private static void assertParseableFilterError(Response response) throws Exception {
        assertEquals(400, response.getStatus());
        Document document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(
                new InputSource(new StringReader((String) response.getEntity())));
        assertEquals("InvalidParameter", document.getElementsByTagName("Code").item(0).getTextContent());
        assertTrue(document.getElementsByTagName("Message").item(0).getTextContent()
                .endsWith("Unrecognized match type bad\uFFFD&name"));
    }

    private Subscription subscribe(String policy) {
        return service.subscribe(topicArn, "sqs", ENDPOINT, REGION,
                Map.of("FilterPolicyScope", "MessageBody", "FilterPolicy", policy));
    }
}
