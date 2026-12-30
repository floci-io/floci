package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::SNS::Topic}, {@code AWS::SNS::Subscription} and {@code AWS::SNS::TopicPolicy}. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SnsCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String TOPIC_ARN = "arn:aws:sns:us-east-1:000000000000:events";

    private SnsService sns;
    private SnsCfnProvisioner provisioner;
    private CloudFormationTemplateEngine engine;
    private ProvisionContext ctx;

    @BeforeEach
    void setUp() {
        sns = mock(SnsService.class);
        provisioner = new SnsCfnProvisioner(sns);
        engine = mock(CloudFormationTemplateEngine.class);
        // The two resolvers are stubbed with the semantics that distinguish them, so a body that
        // reaches for the wrong one is visible: resolve() is scalar (an object node flattens to
        // ""), resolveJsonAttribute() serializes the document.
        when(engine.resolve(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveJsonAttribute(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            return node == null ? null : MAPPER.writeValueAsString(node);
        });
        when(engine.resolveStringList(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            List<String> values = new ArrayList<>();
            if (node != null && node.isArray()) {
                node.forEach(element -> values.add(element.asString()));
            }
            return values;
        });
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(i -> i.getArgument(0));
        when(sns.listTopics(REGION)).thenReturn(List.of());
        when(sns.createTopicWithStatus(anyString(), anyMap(), anyMap(), eq(REGION)))
                .thenAnswer(i -> new SnsService.TopicCreation(
                        sns.createTopic(i.getArgument(0), i.getArgument(1), i.getArgument(2), i.getArgument(3)),
                        false));
        when(sns.listSubscriptionsByTopic(TOPIC_ARN, REGION)).thenReturn(List.of());
        when(sns.subscribeWithStatus(anyString(), anyString(), anyString(), eq(REGION), anyMap()))
                .thenAnswer(i -> new SnsService.SubscriptionCreation(
                        sns.subscribe(i.getArgument(0), i.getArgument(1), i.getArgument(2), i.getArgument(3),
                                i.getArgument(4)), true));
        when(sns.subscribe(anyString(), anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(subscription("arn:prior"));
        ctx = new ProvisionContext(engine, REGION, "000000000000", "my-stack");
    }

    private static JsonNode props(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private StackResource provision(String type, String json) {
        StackResource r = new StackResource();
        r.setLogicalId(type.endsWith("Topic") ? "Topic" : "Sub");
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        provisioner.provision(r, props(json), ctx);
        return r;
    }

    private static Topic topic(String arn) {
        Topic t = new Topic();
        t.setTopicArn(arn);
        return t;
    }

    private static Subscription subscription(String arn) {
        Subscription s = new Subscription();
        s.setSubscriptionArn(arn);
        return s;
    }

    @Test
    void topicRefIsTheArnNotTheName() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        StackResource r = provision("AWS::SNS::Topic", """
                {"TopicName": "events"}
                """);

        // Ref on an SNS topic returns the ARN, unlike most types where it is the name.
        assertEquals(TOPIC_ARN, r.getPhysicalId());
        // TopicArn is the attribute aws-sns-topic.json declares; Arn is kept for templates written
        // against earlier releases.
        assertEquals(Map.of("TopicArn", TOPIC_ARN, "Arn", TOPIC_ARN, "TopicName", "events",
                SnsCfnProvisioner.TAG_KEYS_ATTR, "[]"), r.getAttributes());
    }

    @Test
    void anUpdateWritesOnlyTheTagKeysTheStackOwns() {
        when(engine.resolveNode(any())).thenAnswer(i -> i.getArgument(0));
        Topic live = topic(TOPIC_ARN);
        live.setTags(Map.of("team", "core", "env", "dev", "owner", "ops"));
        when(sns.createTopicWithStatus(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(new SnsService.TopicCreation(live, false));
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        r.setPhysicalId(TOPIC_ARN);
        r.setAttributes(new HashMap<>(Map.of("TopicName", "events",
                SnsCfnProvisioner.TAG_KEYS_ATTR, "[\"team\",\"env\"]")));

        provisioner.provision(r, props("""
                {"TopicName": "events", "Tags": [{"Key": "team", "Value": "platform"}]}
                """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", TOPIC_ARN));

        verify(sns).untagResource(TOPIC_ARN, List.of("env"), REGION);
        verify(sns).tagResource(TOPIC_ARN, Map.of("team", "platform"), REGION);
        assertEquals("[\"team\"]", r.getAttributes().get(SnsCfnProvisioner.TAG_KEYS_ATTR));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(sns).tagResource(TOPIC_ARN, Map.of("team", "core", "env", "dev"), REGION);
        assertEquals("[\"team\",\"env\"]", r.getAttributes().get(SnsCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void topicCreatesInlineSubscriptions() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        when(sns.subscribe(eq(TOPIC_ARN), eq("lambda"), eq("arn:lambda"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:sub"));

        provision("AWS::SNS::Topic", """
                {"TopicName": "events", "Subscription": [
                  {"Protocol": "lambda", "Endpoint": "arn:lambda"}
                ]}
                """);

        verify(sns).subscribe(TOPIC_ARN, "lambda", "arn:lambda", REGION, Map.of());
    }

    @Test
    void topicWithoutPropertiesStillCreates() {
        when(sns.createTopic(anyString(), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(topic(TOPIC_ARN));
        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        r.setAttributes(new HashMap<>());

        provisioner.provision(r, null, ctx);

        assertEquals(TOPIC_ARN, r.getPhysicalId());
        verify(sns, never()).subscribe(anyString(), anyString(), anyString(), anyString(), anyMap());
    }

    @Test
    void topicUpdateRemovesOnlyItsDroppedInlineSubscription() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(topic(TOPIC_ARN));
        Subscription old = subscription("arn:old");
        old.setProtocol("sqs");
        old.setEndpoint("arn:old-queue");
        Subscription manual = subscription("arn:manual");
        manual.setProtocol("sqs");
        manual.setEndpoint("arn:manual-queue");
        when(sns.listSubscriptionsByTopic(TOPIC_ARN, REGION))
                .thenReturn(List.of(), List.of(old, manual));
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:old-queue"), eq(REGION), anyMap()))
                .thenReturn(old);
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:new-queue"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:new"));

        StackResource r = provision("AWS::SNS::Topic", """
                {"TopicName":"events","Subscription":[{"Protocol":"sqs","Endpoint":"arn:old-queue"}]}
                """);
        provisioner.provision(r, props("""
                {"TopicName":"events","Subscription":[{"Protocol":"sqs","Endpoint":"arn:new-queue"}]}
                """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", TOPIC_ARN));

        verify(sns).unsubscribe("arn:old", REGION);
        verify(sns, never()).unsubscribe("arn:manual", REGION);
        verify(sns).subscribe(TOPIC_ARN, "sqs", "arn:new-queue", REGION, Map.of());
    }

    @Test
    void topicUpdateRemovesInlineSubscriptionWhenPropertyIsDropped() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(topic(TOPIC_ARN));
        Subscription old = subscription("arn:old");
        old.setProtocol("sqs");
        old.setEndpoint("arn:old-queue");
        when(sns.listSubscriptionsByTopic(TOPIC_ARN, REGION))
                .thenReturn(List.of(), List.of(old));
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:old-queue"), eq(REGION), anyMap()))
                .thenReturn(old);

        StackResource r = provision("AWS::SNS::Topic", """
                {"TopicName":"events","Subscription":[{"Protocol":"sqs","Endpoint":"arn:old-queue"}]}
                """);
        provisioner.provision(r, props("""
                {"TopicName":"events"}
                """),
                new ProvisionContext(engine, REGION, "000000000000", "my-stack", TOPIC_ARN));

        verify(sns).unsubscribe("arn:old", REGION);
    }

    @Test
    void failedInlineSubscriptionRemovesNewTopic() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(topic(TOPIC_ARN));
        when(sns.createTopicWithStatus(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(new SnsService.TopicCreation(topic(TOPIC_ARN), true));
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:queue"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:first"));
        when(sns.subscribe(eq(TOPIC_ARN), eq("https"), eq("http://wrong"), eq(REGION), anyMap()))
                .thenThrow(new AwsException("InvalidParameter", "Endpoint scheme mismatch", 400));

        assertThrows(AwsException.class, () -> provision("AWS::SNS::Topic", """
                {"TopicName":"events","Subscription":[
                  {"Protocol":"sqs","Endpoint":"arn:queue"},
                  {"Protocol":"https","Endpoint":"http://wrong"}]}
                """));

        verify(sns).deleteTopic(TOPIC_ARN, REGION);
    }

    @Test
    void failedInlineSubscriptionKeepsPreexistingTopic() {
        Topic preexisting = topic(TOPIC_ARN);
        preexisting.setName("events");
        when(sns.listTopics(REGION)).thenReturn(List.of(preexisting));
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(preexisting);
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:queue"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:first"));
        when(sns.subscribe(eq(TOPIC_ARN), eq("https"), eq("http://wrong"), eq(REGION), anyMap()))
                .thenThrow(new AwsException("InvalidParameter", "Endpoint scheme mismatch", 400));

        assertThrows(AwsException.class, () -> provision("AWS::SNS::Topic", """
                {"TopicName":"events","Subscription":[
                  {"Protocol":"sqs","Endpoint":"arn:queue"},
                  {"Protocol":"https","Endpoint":"http://wrong"}]}
                """));

        verify(sns).unsubscribe("arn:first", REGION);
        verify(sns, never()).deleteTopic(TOPIC_ARN, REGION);
    }

    @Test
    void topicCreationStatusAvoidsListThenCreateRace() {
        Topic createdByAnotherCaller = topic(TOPIC_ARN);
        createdByAnotherCaller.setName("events");
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(createdByAnotherCaller);
        when(sns.createTopicWithStatus(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(new SnsService.TopicCreation(createdByAnotherCaller, false));
        when(sns.subscribe(eq(TOPIC_ARN), eq("https"), eq("http://wrong"), eq(REGION), anyMap()))
                .thenThrow(new AwsException("InvalidParameter", "Endpoint scheme mismatch", 400));
        when(sns.subscribeWithStatus(eq(TOPIC_ARN), eq("https"), eq("http://wrong"), eq(REGION), anyMap()))
                .thenThrow(new AwsException("InvalidParameter", "Endpoint scheme mismatch", 400));

        assertThrows(AwsException.class, () -> provision("AWS::SNS::Topic", """
                {"TopicName":"events","Subscription":[
                  {"Protocol":"https","Endpoint":"http://wrong"}]}
                """));

        verify(sns, never()).deleteTopic(TOPIC_ARN, REGION);
        verify(sns, never()).listTopics(REGION);
    }

    @Test
    void inlineSubscriptionCreationStatusProtectsAnotherCaller() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(topic(TOPIC_ARN));
        when(sns.createTopicWithStatus(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(new SnsService.TopicCreation(topic(TOPIC_ARN), false));
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:queue"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:other"));
        when(sns.subscribeWithStatus(eq(TOPIC_ARN), eq("sqs"), eq("arn:queue"), eq(REGION), anyMap()))
                .thenReturn(new SnsService.SubscriptionCreation(subscription("arn:other"), false));
        when(sns.subscribe(eq(TOPIC_ARN), eq("https"), eq("http://wrong"), eq(REGION), anyMap()))
                .thenThrow(new AwsException("InvalidParameter", "Endpoint scheme mismatch", 400));
        when(sns.subscribeWithStatus(eq(TOPIC_ARN), eq("https"), eq("http://wrong"), eq(REGION), anyMap()))
                .thenThrow(new AwsException("InvalidParameter", "Endpoint scheme mismatch", 400));

        assertThrows(AwsException.class, () -> provision("AWS::SNS::Topic", """
                {"TopicName":"events","Subscription":[
                  {"Protocol":"sqs","Endpoint":"arn:queue"},
                  {"Protocol":"https","Endpoint":"http://wrong"}]}
                """));

        verify(sns, never()).unsubscribe("arn:other", REGION);
        verify(sns, never()).deleteTopic(TOPIC_ARN, REGION);
    }

    @Test
    void topicResolvesConditionalSubscriptionList() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(topic(TOPIC_ARN));
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:selected"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:selected-sub"));
        when(engine.resolveNodeOmittingNoValue(any())).thenReturn(props("""
                [{"Protocol":"sqs","Endpoint":"arn:selected"}]
                """));

        provision("AWS::SNS::Topic", """
                {"TopicName":"events","Subscription":{"Fn::If":["Include",
                  [{"Protocol":"sqs","Endpoint":"arn:selected"}],{"Ref":"AWS::NoValue"}]}}
                """);

        verify(sns).subscribe(TOPIC_ARN, "sqs", "arn:selected", REGION, Map.of());
    }

    @Test
    void anUnnamedTopicGetsAGeneratedStackScopedName() {
        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        when(sns.createTopic(name.capture(), anyMap(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", "{}");

        assertTrue(name.getValue().startsWith("my-stack-Topic-"), name.getValue());
    }

    /**
     * The topic's physical id is its ARN, so the prior name is read back from the TopicName
     * attribute. Without that an unnamed topic would be recreated under a new name on every update,
     * orphaning the old topic and every subscription attached to it.
     */
    @Test
    void anUnnamedTopicKeepsItsNameAcrossUpdates() {
        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        when(sns.createTopic(name.capture(), anyMap(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        r.setAttributes(new HashMap<>(Map.of("TopicName", "my-stack-Topic-abc123def456")));
        r.setPhysicalId(TOPIC_ARN);
        provisioner.provision(r, props("{}"),
                new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", TOPIC_ARN));

        assertEquals("my-stack-Topic-abc123def456", name.getValue(),
                "the prior name must come from the attribute, not from the ARN physical id");
    }

    @Test
    void contentBasedDeduplicationIsForwardedOnlyWhenSet() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), attrs.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"TopicName": "t", "ContentBasedDeduplication": "true"}
                """);
        assertEquals("true", attrs.getValue().get("ContentBasedDeduplication"));

        setUp();
        ArgumentCaptor<Map<String, String>> plain = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), plain.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));
        provision("AWS::SNS::Topic", """
                {"TopicName": "t"}
                """);
        assertFalse(plain.getValue().containsKey("ContentBasedDeduplication"),
                "an absent flag must not be sent as an empty attribute");
    }

    @Test
    void fifoThroughputScopeIsForwardedOnlyWhenSet() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), attrs.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"TopicName": "events.fifo", "FifoTopic": true, "FifoThroughputScope": "MessageGroup"}
                """);
        assertEquals("MessageGroup", attrs.getValue().get("FifoThroughputScope"));
        verify(sns, never()).setTopicAttributes(anyString(), anyString(), anyString(), anyString());

        setUp();
        ArgumentCaptor<Map<String, String>> plain = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), plain.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));
        provision("AWS::SNS::Topic", """
                {"TopicName": "events.fifo", "FifoTopic": true}
                """);
        assertFalse(plain.getValue().containsKey("FifoThroughputScope"),
                "an absent scope must not be sent as an empty attribute");
    }

    @Test
    void anUnnamedFifoTopicGetsAGeneratedNameEndingInFifo() {
        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        when(sns.createTopic(name.capture(), anyMap(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"FifoTopic": true, "FifoThroughputScope": "MessageGroup"}
                """);
        assertTrue(name.getValue().startsWith("my-stack-Topic-"));
        assertTrue(name.getValue().endsWith(".fifo"),
                "SnsService refuses FifoTopic=true for a name without the suffix");

        setUp();
        ArgumentCaptor<String> standard = ArgumentCaptor.forClass(String.class);
        when(sns.createTopic(standard.capture(), anyMap(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));
        provision("AWS::SNS::Topic", "{}");
        assertFalse(standard.getValue().endsWith(".fifo"),
                "a standard topic must not be renamed into a FIFO one");
    }

    /** A custom-named topic cannot be replaced under the same name, so turning it FIFO is refused. */
    @Test
    void aNamedTopicTurningFifoIsRefusedAsACustomNamedReplacement() {
        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        r.setAttributes(new HashMap<>(Map.of("TopicName", "events")));
        r.setPhysicalId(TOPIC_ARN);
        ProvisionContext update = new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack",
                TOPIC_ARN, e -> { }, props("""
                {"TopicName": "events"}
                """));
        JsonNode turningFifo = props("""
                {"TopicName": "events", "FifoTopic": true}
                """);

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(r, turningFifo, update));

        assertEquals("ValidationError", e.getErrorCode());
        assertTrue(e.getMessage().contains("custom-named"), e.getMessage());
        verify(sns, never()).createTopic(anyString(), anyMap(), anyMap(), anyString());
    }

    /** What the template declares goes to CreateTopic, which refuses it when the name does not match. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"FifoTopic": true}                             | true
            {"TopicName": "events.fifo", "FifoTopic": true} | true
            {"TopicName": "events", "FifoTopic": true}      | true
            {"TopicName": "events.fifo"}                    |
            {"TopicName": "events", "FifoTopic": false}     |
            """)
    void aCreateSendsFifoTopicOnlyWhenTheTemplateTurnsItOn(String properties, String sent) {
        ArgumentCaptor<Map<String, String>> attributes = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), attributes.capture(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", properties);

        assertEquals(sent, attributes.getValue().get("FifoTopic"));
    }

    /** Earlier versions created a stack's FIFO topic from its name alone; such a stack still updates in place. */
    @Test
    void anExplicitlyNamedFifoTopicUpdatesWithoutTheFlag() {
        when(sns.createTopic(eq("events.fifo"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate("""
                {"TopicName": "events.fifo"}
                """);

        verify(sns).createTopic("events.fifo", Map.of("FifoTopic", "true"), Map.of(), REGION);
        verify(sns, never()).setTopicAttributes(anyString(), eq("FifoTopic"), any(), anyString());
    }

    @Test
    void anUpdateThatDropsAPropertyResetsItToItsDefault() {
        when(sns.createTopic(eq("events.fifo"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        // The template dropped both properties, so both go back to their create-time values.
        provisionUpdate("""
                {"TopicName": "events.fifo", "FifoTopic": true}
                """);

        verify(sns).setTopicAttributes(TOPIC_ARN, "FifoThroughputScope", "Topic", REGION);
        verify(sns).setTopicAttributes(TOPIC_ARN, "ContentBasedDeduplication", "false", REGION);
    }

    @Test
    void maximumMessageSizeIsForwardedOnlyWhenSet() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), attrs.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"TopicName": "events", "MaximumMessageSize": 1048576}
                """);
        assertEquals("1048576", attrs.getValue().get("MaximumMessageSize"));

        setUp();
        ArgumentCaptor<Map<String, String>> plain = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), plain.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));
        provision("AWS::SNS::Topic", """
                {"TopicName": "events"}
                """);
        assertFalse(plain.getValue().containsKey("MaximumMessageSize"),
                "an absent size must not be sent as an empty attribute");
    }

    /**
     * Dropping the property returns the topic to the AWS default -- but only where the topic
     * actually carries one, since real SNS omits the attribute until it is set.
     */
    @Test
    void anUpdateThatDropsMaximumMessageSizeResetsItOnlyWhenSet() {
        Topic raised = topic(TOPIC_ARN);
        raised.getAttributes().put("MaximumMessageSize", "1048576");
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(raised);

        provisionUpdate("""
                {"TopicName": "events"}
                """);
        verify(sns).setTopicAttributes(TOPIC_ARN, "MaximumMessageSize", "262144", REGION);

        setUp();
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        provisionUpdate("""
                {"TopicName": "events"}
                """);
        verify(sns, never()).setTopicAttributes(anyString(), eq("MaximumMessageSize"),
                anyString(), anyString());
    }

    @Test
    void displayNameIsForwardedOnlyWhenSet() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), attrs.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"TopicName": "events", "DisplayName": "Expected Name"}
                """);
        assertEquals("Expected Name", attrs.getValue().get("DisplayName"));

        setUp();
        ArgumentCaptor<Map<String, String>> plain = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), plain.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));
        provision("AWS::SNS::Topic", """
                {"TopicName": "events"}
                """);
        assertFalse(plain.getValue().containsKey("DisplayName"));
    }

    @Test
    void anUpdateThatDropsDisplayNameClearsItButContinuedOmissionDoesNot() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate("""
                {"TopicName": "events", "DisplayName": "Expected Name"}
                """, """
                {"TopicName": "events"}
                """);
        verify(sns).setTopicAttributes(TOPIC_ARN, "DisplayName", "", REGION);

        setUp();
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        provisionUpdate("""
                {"TopicName": "events"}
                """, """
                {"TopicName": "events"}
                """);
        verify(sns, never()).setTopicAttributes(anyString(), eq("DisplayName"), anyString(), anyString());
    }

    @Test
    void signatureVersionAndTracingConfigAreForwardedOnlyWhenSet() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), attrs.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"TopicName": "events", "SignatureVersion": "2", "TracingConfig": "Active"}
                """);
        assertEquals(Map.of("SignatureVersion", "2", "TracingConfig", "Active"), attrs.getValue());

        provision("AWS::SNS::Topic", """
                {"TopicName": "events", "SignatureVersion": {"Ref": "AWS::NoValue"}}
                """);
        assertEquals(Map.of(), attrs.getValue());
    }

    @Test
    void anUpdateThatDropsSignatureVersionAndTracingConfigWritesTheirDefaults() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate("""
                {"TopicName": "events", "SignatureVersion": "2", "TracingConfig": "Active"}
                """, """
                {"TopicName": "events"}
                """);

        verify(sns).setTopicAttributes(TOPIC_ARN, "SignatureVersion", "1", REGION);
        verify(sns).setTopicAttributes(TOPIC_ARN, "TracingConfig", "PassThrough", REGION);
    }

    @Test
    void displayNameOverOneHundredCharactersIsRejectedBeforeAnythingIsCreated() {
        String atLimit = "x".repeat(100);
        when(sns.createTopic(anyString(), anyMap(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));
        provision("AWS::SNS::Topic", "{\"TopicName\": \"events\", \"DisplayName\": \"" + atLimit + "\"}");

        setUp();
        assertThrows(AwsException.class, () -> provision("AWS::SNS::Topic",
                "{\"TopicName\": \"events\", \"DisplayName\": \"" + atLimit + "x\"}"));
        verify(sns, never()).createTopic(anyString(), anyMap(), anyMap(), anyString());
    }

    /** Real SNS rejects both attributes on a standard topic, so an update must not invent them. */
    @Test
    void aStandardTopicUpdateWritesNoFifoDefaults() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate("""
                {"TopicName": "events"}
                """);

        verify(sns, never()).setTopicAttributes(anyString(), anyString(), anyString(), anyString());
    }

    /** Provisions an existing topic again, the way UpdateStack re-invokes the provisioner. */
    private void provisionUpdate(String json) {
        provisionUpdate(null, json);
    }

    private StackResource provisionUpdate(String priorJson, String json) {
        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        JsonNode resolved = props(json);
        String priorName = resolved.path("TopicName").asString(null);
        r.setAttributes(new HashMap<>(Map.of("TopicName", priorName)));
        r.setPhysicalId(TOPIC_ARN);
        JsonNode prior = priorJson == null ? null : props(priorJson);
        provisioner.provision(r, resolved,
                new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", TOPIC_ARN, null, prior));
        return r;
    }

    /** An update of a topic that is there, which sets {@code property} and adds an inline subscription. */
    private StackResource updateThatSubscribes(String property, String value) {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        return provisionUpdate(null, """
                {"TopicName":"events","%s":"%s",
                 "Subscription":[{"Protocol":"sqs","Endpoint":"arn:orders"}]}
                """.formatted(property, value));
    }

    @Test
    void keyRollbackFailsWhenTheStackTopicIsGone() {
        Topic original = topic(TOPIC_ARN);
        original.getAttributes().put("KmsMasterKeyId", "alias/original");
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(original);
        StackResource resource = provisionUpdate(null, """
                {"TopicName":"events","KmsMasterKeyId":"alias/orders"}
                """);
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(false);

        assertFalse(provisioner.rollbackUpdate(resource));

        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(sns).setTopicAttributes(TOPIC_ARN, "KmsMasterKeyId", "alias/original", REGION);
    }

    @Test
    void rollingBackAnAddedSubscriptionDoesNotBlockTheNextKeyRollback() {
        StackResource resource = updateThatSubscribes("KmsMasterKeyId", "alias/orders");
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(sns).unsubscribe("arn:prior", REGION);

        provisioner.provision(resource, props("""
                {"TopicName":"events","KmsMasterKeyId":"alias/alerts"}
                """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", TOPIC_ARN));
        assertTrue(provisioner.rollbackUpdate(resource));
    }

    // Catches: an update that only changed the message size was reported as not rolled back and left the new
    // size, as no snapshot was taken unless a key, a tag, the signature version or the tracing changed with it.
    @Test
    void rollingBackAnUpdateThatOnlyChangedTheMessageSizeGivesTheSizeBack() {
        Topic live = topic(TOPIC_ARN);
        live.getAttributes().put("MaximumMessageSize", "1024");
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(live);
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        StackResource resource = provisionUpdate(null, """
                {"TopicName":"events","MaximumMessageSize":"2048"}
                """);
        verify(sns).setTopicAttributes(TOPIC_ARN, "MaximumMessageSize", "2048", REGION);

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(sns).setTopicAttributes(TOPIC_ARN, "MaximumMessageSize", "1024", REGION);
    }

    // Catches: a subscriber the update added stayed after the rollback, as an update that changed no key,
    // tag, signature version or tracing took no record of what it subscribed.
    @Test
    void rollingBackAnUpdateWithoutAKeyUnsubscribesTheInlineSubscriptionItAdded() {
        StackResource resource = updateThatSubscribes("MaximumMessageSize", "2048");

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(sns).unsubscribe("arn:prior", REGION);
    }

    // Catches: a subscriber the update removed stayed away after the rollback, as the snapshot only said that
    // there had been one.
    @Test
    void rollingBackAnUpdateThatRemovedAnInlineSubscriptionSubscribesItsEndpointAgain() {
        Topic live = topic(TOPIC_ARN);
        live.getAttributes().put("MaximumMessageSize", "1024");
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(live);
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        Subscription inline = subscription("arn:old");
        inline.setProtocol("sqs");
        inline.setEndpoint("arn:queue");
        when(sns.listSubscriptionsByTopic(TOPIC_ARN, REGION)).thenReturn(List.of(inline));
        StackResource resource = new StackResource();
        resource.setLogicalId("Topic");
        resource.setResourceType("AWS::SNS::Topic");
        resource.setPhysicalId(TOPIC_ARN);
        resource.setAttributes(new HashMap<>(Map.of("TopicName", "events",
                "__FlociInlineSubscription:arn:old", "true")));
        provisioner.provision(resource, props("""
                {"TopicName":"events","MaximumMessageSize":"2048"}
                """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", TOPIC_ARN));
        verify(sns).unsubscribe("arn:old", REGION);

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(sns).setTopicAttributes(TOPIC_ARN, "MaximumMessageSize", "1024", REGION);
        verify(sns).subscribe(TOPIC_ARN, "sqs", "arn:queue", REGION, Map.of());
        assertEquals("true", resource.getAttributes().get("__FlociInlineSubscription:arn:prior"));
    }

    // A stack that an earlier version paused holds a snapshot without the endpoint, so the rollback has to
    // report the topic as not rolled back.
    @Test
    void aStoredSnapshotThatNamesNoRemovedSubscriptionDoesNotCountAsRolledBack() {
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        StackResource resource = new StackResource();
        resource.setLogicalId("Topic");
        resource.setResourceType("AWS::SNS::Topic");
        resource.setPhysicalId(TOPIC_ARN);
        resource.setAttributes(new HashMap<>(Map.of(CfnRollback.SNS_ADOPTED_TOPIC_UPDATE_SNAPSHOT_ATTR, """
                {"removedSubscription":true,"topicArn":"%s","region":"%s","attributes":{"DisplayName":"before"}}
                """.formatted(TOPIC_ARN, REGION))));

        assertFalse(provisioner.rollbackUpdate(resource));

        verify(sns).setTopicAttributes(TOPIC_ARN, "DisplayName", "before", REGION);
    }

    @Test
    void mutableTopicAttributesAreWrittenOnUpdate() {
        when(sns.createTopic(eq("events.fifo"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        r.setAttributes(new HashMap<>(Map.of("TopicName", "events.fifo")));
        r.setPhysicalId(TOPIC_ARN);
        provisioner.provision(r, props("""
                {"TopicName": "events.fifo", "FifoTopic": true, "FifoThroughputScope": "MessageGroup",
                 "ContentBasedDeduplication": "true"}
                """), new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", TOPIC_ARN));

        // createTopic returns the existing topic, so without this a changed scope would be lost.
        verify(sns).setTopicAttributes(TOPIC_ARN, "FifoThroughputScope", "MessageGroup", REGION);
        verify(sns).setTopicAttributes(TOPIC_ARN, "ContentBasedDeduplication", "true", REGION);
    }

    @Test
    void firehoseSubscriptionForwardsTheResolvedRoleArn() {
        String roleArn = "arn:aws:iam::000000000000:role/sns-firehose";
        JsonNode properties = props("""
                {"TopicArn":"t","Protocol":"firehose","Endpoint":"e",
                 "SubscriptionRoleArn":{"Fn::GetAtt":["Role","Arn"]}}
                """);
        when(engine.resolve(properties.path("SubscriptionRoleArn"))).thenReturn(roleArn);
        when(sns.subscribe(eq("t"), eq("firehose"), eq("e"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:sub"));
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::SNS::Subscription");
        resource.setAttributes(new HashMap<>());

        provisioner.provision(resource, properties, ctx);

        verify(sns).subscribe("t", "firehose", "e", REGION, Map.of("SubscriptionRoleArn", roleArn));
        assertEquals("arn:sub", resource.getPhysicalId());
        assertEquals("arn:sub", resource.getAttributes().get("Arn"));
    }

    @Test
    void nullSubscriptionRoleArnIsNotForwarded() {
        when(sns.subscribe(eq("t"), eq("sqs"), eq("e"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:sub"));

        provision("AWS::SNS::Subscription", """
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e","SubscriptionRoleArn":null}
                """);

        verify(sns).subscribe("t", "sqs", "e", REGION, Map.of());
    }

    @Test
    void subscriptionRefIsTheSubscriptionArn() {
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:queue"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:sub"));

        StackResource r = provision("AWS::SNS::Subscription", """
                {"TopicArn": "%s", "Protocol": "sqs", "Endpoint": "arn:queue"}
                """.formatted(TOPIC_ARN));

        assertEquals("arn:sub", r.getPhysicalId());
        assertEquals(Map.of("Arn", "arn:sub"), r.getAttributes());
    }

    /**
     * FilterPolicy is a JSON document, and SNS expects it as a JSON string. It must be serialized
     * once: handing over an already-encoded string would give SNS a quoted blob and silently break
     * message filtering.
     */
    @Test
    void filterPolicyIsSerializedAsJsonNotAsAQuotedString() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.subscribe(anyString(), anyString(), anyString(), anyString(), attrs.capture()))
                .thenReturn(subscription("arn:sub"));

        provision("AWS::SNS::Subscription", """
                {"TopicArn": "t", "Protocol": "sqs", "Endpoint": "e",
                 "FilterPolicy": {"eventType": ["created", "updated"]}}
                """);

        String filterPolicy = attrs.getValue().get("FilterPolicy");
        assertEquals("{\"eventType\":[\"created\",\"updated\"]}", filterPolicy);
        assertFalse(filterPolicy.startsWith("\"\\{") || filterPolicy.startsWith("\"{"),
                "double-encoded FilterPolicy: " + filterPolicy);
    }

    @Test
    void redrivePolicyIsSerializedTheSameWay() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.subscribe(anyString(), anyString(), anyString(), anyString(), attrs.capture()))
                .thenReturn(subscription("arn:sub"));

        provision("AWS::SNS::Subscription", """
                {"TopicArn": "t", "Protocol": "sqs", "Endpoint": "e",
                 "RedrivePolicy": {"deadLetterTargetArn": "arn:dlq"}}
                """);

        assertEquals("{\"deadLetterTargetArn\":\"arn:dlq\"}", attrs.getValue().get("RedrivePolicy"));
    }

    @Test
    void scalarSubscriptionAttributesStayScalar() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.subscribe(anyString(), anyString(), anyString(), anyString(), attrs.capture()))
                .thenReturn(subscription("arn:sub"));

        provision("AWS::SNS::Subscription", """
                {"TopicArn": "t", "Protocol": "sqs", "Endpoint": "e",
                 "RawMessageDelivery": "true", "FilterPolicyScope": "MessageBody"}
                """);

        assertEquals("true", attrs.getValue().get("RawMessageDelivery"));
        assertEquals("MessageBody", attrs.getValue().get("FilterPolicyScope"));
    }

    @Test
    void absentPolicyAttributesAreOmittedEntirely() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.subscribe(anyString(), anyString(), anyString(), anyString(), attrs.capture()))
                .thenReturn(subscription("arn:sub"));

        provision("AWS::SNS::Subscription", """
                {"TopicArn": "t", "Protocol": "sqs", "Endpoint": "e"}
                """);

        assertEquals(Map.of(), attrs.getValue(),
                "unset optional attributes must not be sent as empty strings");
    }

    @Test
    void subscriptionUpdateSetsMutableAttributesOnThePriorIdentity() {
        StackResource resource = existingSubscription();
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenReturn(Map.of("TopicArn", "t", "Protocol", "sqs", "Endpoint", "e"));

        provisioner.provision(resource, props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e","FilterPolicy":{"kind":["updated"]},
                 "RawMessageDelivery":true,"FilterPolicyScope":"MessageBody",
                 "RedrivePolicy":{"deadLetterTargetArn":"arn:dlq"}}
                """), subscriptionUpdate(null));

        verify(sns, never()).subscribe(anyString(), anyString(), anyString(), anyString(), anyMap());
        verify(sns).setSubscriptionAttribute("arn:prior", "FilterPolicy", "{\"kind\":[\"updated\"]}", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "RawMessageDelivery", "true", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "FilterPolicyScope", "MessageBody", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "RedrivePolicy", "{\"deadLetterTargetArn\":\"arn:dlq\"}", REGION);
        assertEquals("arn:prior", resource.getPhysicalId());
        assertEquals("arn:prior", resource.getAttributes().get("Arn"));
    }

    @Test
    void subscriptionUpdateResetsDroppedDeclaredProperties() {
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenReturn(Map.of("TopicArn", "t", "Protocol", "sqs", "Endpoint", "e"));

        provisioner.provision(existingSubscription(), props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """), subscriptionUpdate(props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e",
                 "FilterPolicy":{"kind":["created"]},"RawMessageDelivery":true,
                 "FilterPolicyScope":"MessageBody","RedrivePolicy":{"deadLetterTargetArn":"arn:dlq"}}
                """)));

        verify(sns).setSubscriptionAttribute("arn:prior", "FilterPolicy", "", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "RawMessageDelivery", "false", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "FilterPolicyScope", "MessageAttributes", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "RedrivePolicy", "", REGION);
        verify(sns, never()).setSubscriptionAttribute(anyString(), eq("SubscriptionRoleArn"), anyString(), anyString());
    }

    @Test
    void subscriptionUpdatePreservesUndeclaredExternalAttributes() {
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenReturn(Map.of("TopicArn", "t", "Protocol", "sqs", "Endpoint", "e",
                        "FilterPolicy", "{\"kind\":[\"external\"]}"));

        provisioner.provision(existingSubscription(), props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """), subscriptionUpdate(props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """)));

        verify(sns, never()).setSubscriptionAttribute(anyString(), anyString(), anyString(), anyString());
        verify(sns, never()).subscribe(anyString(), anyString(), anyString(), anyString(), anyMap());
    }

    @Test
    void subscriptionReplacementStillUsesSubscribeValidation() {
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenReturn(Map.of("TopicArn", "t", "Protocol", "sqs", "Endpoint", "e"));
        when(sns.subscribe("t", "sqs", "replacement", REGION, Map.of("RawMessageDelivery", "true")))
                .thenReturn(subscription("arn:replacement"));
        StackResource resource = existingSubscription();

        provisioner.provision(resource, props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"replacement","RawMessageDelivery":true}
                """), subscriptionUpdate(props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """)));

        assertEquals("arn:replacement", resource.getPhysicalId());
        verify(sns).subscribe("t", "sqs", "replacement", REGION, Map.of("RawMessageDelivery", "true"));
        verify(sns, never()).setSubscriptionAttribute(anyString(), anyString(), anyString(), anyString());

        // A replacement that only adopted a subscription somebody else made is not unsubscribed on rollback.
        doReturn(new SnsService.SubscriptionCreation(subscription("arn:adopted"), false))
                .when(sns).subscribeWithStatus("t", "sqs", "adopted", REGION, Map.of());
        StackResource adopting = existingSubscription();
        provisioner.provision(adopting, props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"adopted"}
                """), subscriptionUpdate(props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """)));
        assertEquals("arn:adopted", adopting.getPhysicalId());
        assertTrue(provisioner.rollbackUpdate(adopting));

        assertEquals("arn:prior", adopting.getPhysicalId());
        verify(sns, never()).unsubscribe(anyString(), anyString());
    }

    @Test
    void missingPriorSubscriptionDoesNotAdoptAnotherCallersSubscription() {
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenThrow(new AwsException("NotFound", "Subscription does not exist.", 404));
        StackResource resource = existingSubscription();

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(resource, props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e","RawMessageDelivery":true}
                """), subscriptionUpdate(null)));

        assertEquals("NotFound", error.getErrorCode());
        assertEquals("arn:prior", resource.getPhysicalId());
        verify(sns, never()).subscribe(anyString(), anyString(), anyString(), anyString(), anyMap());
        verify(sns, never()).setSubscriptionAttribute(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void removedFirehoseRoleFailsBeforeOtherAttributesChange() {
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenReturn(Map.of("TopicArn", "t", "Protocol", "firehose", "Endpoint", "e"));
        doThrow(new AwsException("InvalidParameter", "A role is required.", 400)).when(sns)
                .setSubscriptionAttribute("arn:prior", "SubscriptionRoleArn", "", REGION);
        StackResource resource = existingSubscription();

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(resource, props("""
                {"TopicArn":"t","Protocol":"firehose","Endpoint":"e","RawMessageDelivery":true}
                """), subscriptionUpdate(props("""
                {"TopicArn":"t","Protocol":"firehose","Endpoint":"e",
                 "SubscriptionRoleArn":"arn:aws:iam::000000000000:role/previous"}
                """))));

        assertEquals("InvalidParameter", error.getErrorCode());
        assertEquals("arn:prior", resource.getPhysicalId());
        verify(sns, never()).setSubscriptionAttribute(anyString(), eq("RawMessageDelivery"), anyString(), anyString());
    }

    // Catches: settings that only the failed update declared stayed when the rollback did not know that
    // update's properties, as after RollbackStack.
    @Test
    void rollingBackASubscriptionUpdateGivesBackEachAttributeItWrote() {
        when(sns.getSubscriptionAttributes("arn:prior", REGION)).thenReturn(Map.of("RawMessageDelivery", "true"));
        // As SetSubscriptionAttributes without an AttributeValue stores it.
        Subscription stored = subscription("arn:prior");
        stored.getAttributes().put("FilterPolicy", null);
        when(sns.listSubscriptionsByTopic("t", REGION)).thenReturn(List.of(stored));
        StackResource resource = existingSubscription();
        provisioner.provision(resource, props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e","RawMessageDelivery":false,
                 "FilterPolicy":{"kind":["updated"]},"FilterPolicyScope":"MessageBody"}
                """), subscriptionUpdate(null));

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(sns).setSubscriptionAttribute("arn:prior", "RawMessageDelivery", "true", REGION);
        verify(sns).restoreSubscriptionFilterPolicy("arn:prior", "", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "FilterPolicyScope", "MessageAttributes", REGION);
        verify(sns, never()).setSubscriptionAttribute(anyString(), eq("RedrivePolicy"), anyString(), anyString());
        assertEquals(Map.of("Arn", "arn:prior"), resource.getAttributes());
    }

    // Catches: an update refused at its dead-letter queue left the filter policy and the scope it had written
    // before, and the rollback took the subscription for unchanged. SNS does not report the stored scope.
    @Test
    void aSubscriptionUpdateRefusedHalfwayTakesBackWhatItWrote() {
        when(sns.getSubscriptionAttributes("arn:prior", REGION)).thenReturn(Map.of("RawMessageDelivery", "false"));
        Subscription stored = subscription("arn:prior");
        stored.getAttributes().put("FilterPolicyScope", "MessageBody");
        when(sns.listSubscriptionsByTopic("t", REGION)).thenReturn(List.of(stored));
        doThrow(new AwsException("InvalidParameter", "Invalid parameter: RedrivePolicy", 400)).when(sns)
                .setSubscriptionAttribute(eq("arn:prior"), eq("RedrivePolicy"), anyString(), eq(REGION));
        StackResource resource = existingSubscription();

        JsonNode refused = props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e","FilterPolicy":{"kind":["updated"]},
                 "FilterPolicyScope":"MessageAttributes","RedrivePolicy":{"deadLetterTargetArn":"arn:dlq"}}
                """);
        assertRefused("InvalidParameter", "Invalid parameter: RedrivePolicy",
                () -> provisioner.provision(resource, refused, subscriptionUpdate(null)));

        verify(sns).restoreSubscriptionFilterPolicy("arn:prior", "", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "FilterPolicyScope", "MessageBody", REGION);
        assertEquals(Map.of("Arn", "arn:prior"), resource.getAttributes());
    }

    @Test
    void subscriptionRollbackRestoresLegacyFilterFromBeforeValidation() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        SnsService liveService = new SnsService(new InMemoryStorageFactory("000000000000"), config,
                new RegionResolver(REGION, "000000000000"), null, null, null, MAPPER, null, null);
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
        ProvisionContext update = new ProvisionContext(engine, REGION, "000000000000", "my-stack", arn,
                event -> { }, null);
        liveProvisioner.provision(resource, props("""
                {"TopicArn":"%s","Protocol":"sqs","Endpoint":"%s","FilterPolicy":{"color":["red"]}}
                """.formatted(topic, endpoint)), update);
        assertEquals("{\"color\":[\"red\"]}", liveService.getSubscriptionAttributes(arn, REGION).get("FilterPolicy"));
        assertTrue(liveProvisioner.rollbackUpdate(resource));
        assertEquals(legacy, liveService.getSubscriptionAttributes(arn, REGION).get("FilterPolicy"));
        assertThrows(AwsException.class, () -> liveService.setSubscriptionAttribute(arn, "FilterPolicy", legacy, REGION));
    }

    private static StackResource existingSubscription() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Sub");
        resource.setResourceType("AWS::SNS::Subscription");
        resource.setPhysicalId("arn:prior");
        resource.setAttributes(new HashMap<>(Map.of("Arn", "arn:prior")));
        return resource;
    }

    private ProvisionContext subscriptionUpdate(JsonNode priorProperties) {
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", "arn:prior",
                event -> { }, priorProperties);
    }

    @Test
    void topicPolicyWritesTheDocumentToEveryListedTopic() {
        StackResource r = provision("AWS::SNS::TopicPolicy", """
                {"Topics": ["arn:aws:sns:us-east-1:000000000000:a", "arn:aws:sns:us-east-1:000000000000:b"],
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                   {"Sid": "AllowPublish", "Effect": "Allow", "Principal": "*", "Action": "sns:Publish", "Resource": "*"}]}}
                """);

        // The document reaches SNS as serialized JSON, one SetTopicAttributes per topic.
        verify(sns).setTopicAttributes(eq("arn:aws:sns:us-east-1:000000000000:a"), eq("Policy"),
                contains("\"Sid\":\"AllowPublish\""), eq(REGION));
        verify(sns).setTopicAttributes(eq("arn:aws:sns:us-east-1:000000000000:b"), eq("Policy"),
                contains("\"Sid\":\"AllowPublish\""), eq(REGION));
        assertTrue(r.getPhysicalId().startsWith("topic-policy-"), r.getPhysicalId());
        assertEquals(Map.of("Id", r.getPhysicalId()), r.getAttributes());
    }

    @Test
    void topicPolicyKeepsItsPhysicalIdAcrossUpdates() {
        StackResource r = new StackResource();
        r.setLogicalId("Policy");
        r.setResourceType("AWS::SNS::TopicPolicy");
        r.setPhysicalId("topic-policy-abc12345");
        r.setAttributes(new HashMap<>(Map.of("Id", "topic-policy-abc12345")));
        ProvisionContext update = new ProvisionContext(engine, REGION, "000000000000", "my-stack", "topic-policy-abc12345");

        provisioner.provision(r, props("""
                {"Topics": ["arn:aws:sns:us-east-1:000000000000:a"], "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """), update);

        verify(sns).setTopicAttributes(eq("arn:aws:sns:us-east-1:000000000000:a"), eq("Policy"), anyString(), eq(REGION));
        assertEquals("topic-policy-abc12345", r.getPhysicalId());
        assertEquals("topic-policy-abc12345", r.getAttributes().get("Id"));
    }

    @Test
    void topicPolicyWithoutTopicsIsRejected() {
        AwsException e = assertThrows(AwsException.class, () -> provision("AWS::SNS::TopicPolicy", """
                {"Topics": [], "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """));

        assertEquals("ValidationError", e.getErrorCode());
        verify(sns, never()).setTopicAttributes(any(), any(), any(), any());
    }

    @Test
    void topicPolicyWithoutADocumentIsRejected() {
        AwsException e = assertThrows(AwsException.class, () -> provision("AWS::SNS::TopicPolicy", """
                {"Topics": ["arn:aws:sns:us-east-1:000000000000:a"]}
                """));

        assertEquals("ValidationError", e.getErrorCode());
        verify(sns, never()).setTopicAttributes(any(), any(), any(), any());
    }

    @Test
    void deleteRoutesEachTypeToItsOwnCall() {
        provisioner.delete("AWS::SNS::Topic", TOPIC_ARN, REGION);
        verify(sns).deleteTopic(TOPIC_ARN, REGION);

        provisioner.delete("AWS::SNS::Subscription", "arn:sub", REGION);
        verify(sns).unsubscribe("arn:sub", REGION);

        // A topic policy has no entity of its own, so its delete touches nothing.
        provisioner.delete("AWS::SNS::TopicPolicy", "topic-policy-abc12345", REGION);
        verifyNoMoreInteractions(sns);
    }

    /**
     * A replacing update that a later resource fails points the topic back to the old ARN with the old
     * inline-subscription marker, and deletes the new topic only when this update created it.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            unnamed topic turning FIFO | my-stack-Topic-abc123 | {"FifoTopic": false, "Subscription": [SUB]} | {"FifoTopic": true, "Subscription": [SUB]} | true | 1
            rename onto a topic outside the stack | old | {"TopicName": "old", "Subscription": [SUB]} | {"TopicName": "taken", "Subscription": [SUB]} | false | 0
            """)
    void aRolledBackTopicReplacementRestoresTheOldTopicAndDeletesOnlyWhatItCreated(
            String label, String priorName, String priorJson, String newJson, boolean created, int deletes) {
        String oldArn = "arn:aws:sns:us-east-1:000000000000:" + priorName;
        String newArn = "arn:aws:sns:us-east-1:000000000000:replacement";
        String marker = "__FlociInlineSubscription:arn:old-sub";
        String sub = "{\"Protocol\": \"lambda\", \"Endpoint\": \"arn:lambda\"}";
        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        r.setPhysicalId(oldArn);
        r.setAttributes(new HashMap<>(Map.of("TopicName", priorName, "TopicArn", oldArn, "Arn", oldArn,
                marker, "true")));
        doReturn(new SnsService.TopicCreation(topic(newArn), created))
                .when(sns).createTopicWithStatus(anyString(), anyMap(), anyMap(), eq(REGION));
        doReturn(subscription("arn:new-sub")).when(sns).subscribe(eq(newArn), anyString(), anyString(),
                eq(REGION), anyMap());
        ProvisionContext update = new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack",
                oldArn, e -> { }, props(priorJson.replace("SUB", sub)));

        provisioner.provision(r, props(newJson.replace("SUB", sub)), update);
        assertEquals(newArn, r.getPhysicalId(), label);
        assertTrue(provisioner.rollbackUpdate(r), label);

        assertEquals(oldArn, r.getPhysicalId(), label);
        assertEquals(priorName, r.getAttributes().get("TopicName"), label);
        assertEquals("true", r.getAttributes().get(marker), label);
        verify(sns, times(deletes)).deleteTopic(newArn, REGION);
        verify(sns, times(deletes)).deleteTopic(anyString(), eq(REGION));
    }
}
