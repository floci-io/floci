package io.floci.aws.services.sns;

import com.sun.management.ThreadMXBean;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.sns.model.SentSms;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class SnsServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String BASE_URL = "http://localhost:4566";
    private static final String FIREHOSE_ROLE_ARN = "arn:aws:iam::000000000000:role/firehose-role";

    private SnsService snsService;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        // SqsService and LambdaService are null — delivery failures are caught and logged; fanout is covered by IT
        snsService = new SnsService(
            new InMemoryStorage<>(),
            new InMemoryStorage<>(),
            regionResolver,
            null,
            null
        );
    }

    @Test
    void getSentMessages_listsOldestFirstWhateverTheStoreOrder() {
        InMemoryStorage<String, SentSms> smsStore = new InMemoryStorage<>();
        SnsService service = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), smsStore,
                new RegionResolver(REGION, ACCOUNT), null, null, BASE_URL, new ObjectMapper());
        Instant base = Instant.parse("2026-12-19T20:31:27Z");
        int[] sentAtSeconds = {0, 5, 3, 1, 4, 2};
        for (int i = 0; i < sentAtSeconds.length; i++) {
            String id = "message-" + sentAtSeconds[i];
            smsStore.put("sms::" + REGION + "::" + id, new SentSms(id, REGION, "+61400000001",
                    "message " + sentAtSeconds[i], null, base.plusSeconds(sentAtSeconds[i])));
        }

        List<String> order = service.getSentMessages().stream().map(SentSms::getMessage).toList();

        assertEquals(List.of("message 0", "message 1", "message 2", "message 3", "message 4", "message 5"), order);
    }

    @Test
    void createTopic_returnsTopicWithArn() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        assertNotNull(topic);
        assertEquals("my-topic", topic.getName());
        assertEquals("arn:aws:sns:us-east-1:000000000000:my-topic", topic.getTopicArn());
    }

    @Test
    void createTopicWithStatusReportsWhetherTheTopicWasCreated() {
        SnsService.TopicCreation first = snsService.createTopicWithStatus(
                "status-topic", null, null, REGION);
        SnsService.TopicCreation second = snsService.createTopicWithStatus(
                "status-topic", null, null, REGION);

        assertTrue(first.created());
        assertFalse(second.created());
        assertSame(first.topic(), second.topic());
    }

    @Test
    void smsAttributesAreScopedToAccountAndRegion() {
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("111122223333", "444455556666", "111122223333");
        SnsService service = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), regionResolver, null, null, null, BASE_URL, JacksonConfig.jsonMapper());

        service.setSmsAttributes(Map.of("DefaultSMSType", "Transactional", "MonthlySpendLimit", "10"), REGION);

        assertTrue(service.getSmsAttributes(List.of(), REGION).isEmpty());
        assertEquals(Map.of("DefaultSMSType", "Transactional", "MonthlySpendLimit", "10"),
                service.getSmsAttributes(List.of(), REGION));
        assertTrue(service.getSmsAttributes(List.of(), "us-west-2").isEmpty());
        assertEquals(Map.of("DefaultSMSType", "Transactional"),
                service.getSmsAttributes(List.of("DefaultSMSType"), REGION));
    }

    @Test
    void smsAttributesRejectInvalidValuesWithoutChangingStoredSettings() {
        snsService.setSmsAttributes(Map.of("DefaultSMSType", "Promotional"), REGION);

        assertThrows(AwsException.class, () -> snsService.setSmsAttributes(
                Map.of("DefaultSMSType", "Bulk"), REGION));
        assertThrows(AwsException.class, () -> snsService.setSmsAttributes(
                Map.of("DeliveryStatusSuccessSamplingRate", "101"), REGION));
        assertThrows(AwsException.class, () -> snsService.setSmsAttributes(
                Map.of("DefaultSenderID", "12345678901"), REGION));
        assertThrows(AwsException.class, () -> snsService.setSmsAttributes(
                Map.of("DefaultSenderID", "TooLongSender"), REGION));
        assertThrows(AwsException.class, () -> snsService.setSmsAttributes(
                Map.of("DefaultSenderID", "Brand-Name"), REGION));
        assertEquals(Map.of("DefaultSMSType", "Promotional"),
                snsService.getSmsAttributes(List.of(), REGION));

        snsService.setSmsAttributes(Map.of("DefaultSenderID", "Brand123"), REGION);
        assertEquals(Map.of("DefaultSMSType", "Promotional", "DefaultSenderID", "Brand123"),
                snsService.getSmsAttributes(List.of(), REGION));
    }

    @Test
    void emptySmsAttributeResetsOnlyThatPreference() {
        snsService.setSmsAttributes(Map.of("DefaultSMSType", "Transactional",
                "MonthlySpendLimit", "10"), REGION);

        snsService.setSmsAttributes(Map.of("DefaultSMSType", ""), REGION);

        assertEquals(Map.of("MonthlySpendLimit", "10"),
                snsService.getSmsAttributes(List.of(), REGION));
    }

    @Test
    void createTopic_fifoWithContentBasedDeduplication() {
        Topic topic = snsService.createTopic("my-topic.fifo",
                Map.of("FifoTopic", "true", "ContentBasedDeduplication", "true"), null, REGION);
        assertEquals("true", topic.getAttributes().get("ContentBasedDeduplication"));
        assertEquals("true", topic.getAttributes().get("FifoTopic"));
    }

    @Test
    void createTopic_idempotent() {
        Topic first = snsService.createTopic("my-topic", null, null, REGION);
        Topic second = snsService.createTopic("my-topic", null, null, REGION);
        assertEquals(first.getTopicArn(), second.getTopicArn());
    }

    @Test
    void createTopic_requiresName() {
        assertThrows(AwsException.class, () -> snsService.createTopic(null, null, null, REGION));
        assertThrows(AwsException.class, () -> snsService.createTopic("", null, null, REGION));
    }

    @Test
    void publish_retriesTransientSqsSubscriptionDeliveryFailure() {
        SqsService sqs = mock(SqsService.class);
        SnsService service = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT), sqs, null);
        Topic topic = service.createTopic("retry-topic", null, null, REGION);
        String queueArn = "arn:aws:sqs:us-east-1:000000000000:retry-queue";
        String queueUrl = BASE_URL + "/" + ACCOUNT + "/retry-queue";
        service.subscribe(topic.getTopicArn(), "sqs", queueArn, REGION, Map.of());
        doThrow(new AwsException("ServiceUnavailable", "temporarily unavailable", 503))
                .doReturn(new Message("delivered"))
                .when(sqs).sendMessage(eq(queueUrl), anyString(), isNull(), isNull(), isNull(), anyMap(),
                        isNull(), eq(ServicePrincipals.of("sns")), eq(REGION));

        String messageId = service.publish(topic.getTopicArn(), null, "payload", null, REGION);

        assertNotNull(messageId);
        verify(sqs, times(2)).sendMessage(eq(queueUrl), anyString(), isNull(), isNull(), isNull(), anyMap(),
                isNull(), eq(ServicePrincipals.of("sns")), eq(REGION));
    }

    @Test
    void publish_sendsExhaustedSqsSubscriptionDeliveryToConfiguredDlq() throws Exception {
        SqsService sqs = mock(SqsService.class);
        SnsService service = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT), sqs, null);
        Topic topic = service.createTopic("dlq-topic", null, null, REGION);
        String queueArn = "arn:aws:sqs:us-east-1:000000000000:unavailable-queue";
        String queueUrl = BASE_URL + "/" + ACCOUNT + "/unavailable-queue";
        String dlqArn = "arn:aws:sqs:us-east-1:000000000000:subscription-dlq";
        String dlqUrl = BASE_URL + "/" + ACCOUNT + "/subscription-dlq";
        service.subscribe(topic.getTopicArn(), "sqs", queueArn, REGION,
                Map.of("RedrivePolicy", "{\"deadLetterTargetArn\":\"" + dlqArn + "\"}"));
        doThrow(new AwsException("AWS.SimpleQueueService.NonExistentQueue", "unavailable", 400))
                .when(sqs).sendMessage(eq(queueUrl), anyString(), isNull(), isNull(), isNull(), anyMap(),
                        isNull(), eq(ServicePrincipals.of("sns")), eq(REGION));

        String messageId = service.publish(topic.getTopicArn(), null,
                "payload", "subject", REGION);

        assertNotNull(messageId, "SNS Publish acceptance is independent of downstream SQS delivery");
        verify(sqs, times(3)).sendMessage(eq(queueUrl), anyString(), isNull(), isNull(), isNull(), anyMap(),
                isNull(), eq(ServicePrincipals.of("sns")), eq(REGION));
        ArgumentCaptor<String> deadLetterBody = ArgumentCaptor.forClass(String.class);
        verify(sqs).sendMessage(eq(dlqUrl), deadLetterBody.capture(), isNull(), isNull(), isNull(), anyMap(),
                isNull(), eq(ServicePrincipals.of("sns")), eq(REGION));
        JsonNode envelope = JacksonConfig.jsonMapper().readTree(deadLetterBody.getValue());
        assertEquals("Notification", envelope.path("Type").asString());
        assertEquals(topic.getTopicArn(), envelope.path("TopicArn").asString());
        assertEquals("payload", envelope.path("Message").asString());
        assertEquals("subject", envelope.path("Subject").asString());
        assertTrue(envelope.hasNonNull("MessageId"));
    }

    @Test
    void purgingAnAccountForgetsOnlyTheDeduplicationIdsOfItsTopics() {
        SqsService sqs = mock(SqsService.class);
        SnsService service = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT), sqs, null);
        String topicArn = service.createTopic("purged.fifo", Map.of("FifoTopic", "true"), null, REGION).getTopicArn();
        service.subscribe(topicArn, "sqs", "arn:aws:sqs:us-east-1:000000000000:purged-queue.fifo", REGION, Map.of());
        Runnable publish = () -> service.publish(topicArn, null, null, "payload", null, null, "group", "same-id",
                REGION);
        publish.run();

        service.purgeAccount("111111111111");
        publish.run();
        verifyDeliveries(sqs, 1);
        service.purgeAccount(ACCOUNT);
        publish.run();

        verifyDeliveries(sqs, 2);
    }

    private static void verifyDeliveries(SqsService sqs, int deliveries) {
        verify(sqs, times(deliveries)).sendMessage(eq(BASE_URL + "/" + ACCOUNT + "/purged-queue.fifo"), anyString(),
                isNull(), eq("group"), eq("same-id"), anyMap(), isNull(), eq(ServicePrincipals.of("sns")), eq(REGION));
    }

    @Test
    void listTopics_returnsCreatedTopics() {
        snsService.createTopic("topic-a", null, null, REGION);
        snsService.createTopic("topic-b", null, null, REGION);
        List<Topic> topics = snsService.listTopics(REGION);
        assertEquals(2, topics.size());
    }

    @Test
    void listTopics_isolatedByRegion() {
        snsService.createTopic("topic-east", null, null, "us-east-1");
        snsService.createTopic("topic-west", null, null, "us-west-2");
        assertEquals(1, snsService.listTopics("us-east-1").size());
        assertEquals(1, snsService.listTopics("us-west-2").size());
    }

    @Test
    void deleteTopic_removesTopicAndSubscriptions() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        snsService.subscribe(topic.getTopicArn(), "sqs", "http://queue-url", REGION, Map.of());
        snsService.deleteTopic(topic.getTopicArn(), REGION);

        assertTrue(snsService.listTopics(REGION).isEmpty());
        assertTrue(snsService.listSubscriptions(REGION).isEmpty());
    }

    @Test
    void deleteTopic_succeedsForMissing() {
        assertDoesNotThrow(
            () -> snsService.deleteTopic("arn:aws:sns:us-east-1:000000000000:nonexistent", REGION));
        assertDoesNotThrow(
            () -> snsService.deleteTopic("arn:aws:sns:us-east-1:000000000000:nonexistent.fifo", REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "nonexistent",
        "arn:::::topic",
        "arn:bogus:sns:us-east-1:000000000000:topic",
        "arn:aws:sqs:us-east-1:000000000000:queue"
    })
    void deleteTopic_rejectsValueThatIsNotAnSnsArn(String topicArn) {
        AwsException error = assertThrows(AwsException.class,
            () -> snsService.deleteTopic(topicArn, REGION));
        assertEquals("InvalidParameter", error.getErrorCode());
    }

    @Test
    void getTopicAttributes_returnsAttributes() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        Map<String, String> attrs = snsService.getTopicAttributes(topic.getTopicArn(), REGION);
        assertTrue(attrs.containsKey("TopicArn"));
        assertEquals(topic.getTopicArn(), attrs.get("TopicArn"));
        assertTrue(attrs.containsKey("SubscriptionsConfirmed"));
        assertEquals("0", attrs.get("SubscriptionsConfirmed"));
    }

    @Test
    void subscribe_returnsSubscription() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        Subscription sub = snsService.subscribe(topic.getTopicArn(), "sqs",
                "http://localhost:4566/000000000000/my-queue", REGION,
                Map.of("attr1", "value1", "attr2", "value2"));
        assertNotNull(sub.getSubscriptionArn());
        assertEquals(topic.getTopicArn(), sub.getTopicArn());
        assertEquals("sqs", sub.getProtocol());
        assertEquals(ACCOUNT, sub.getOwner());
        assertEquals(Map.of("attr1", "value1", "attr2", "value2"), sub.getAttributes());
    }

    @Test
    void subscribeWithStatusReportsWhetherTheSubscriptionWasCreated() {
        Topic topic = snsService.createTopic("status-topic", null, null, REGION);
        SnsService.SubscriptionCreation first = snsService.subscribeWithStatus(
                topic.getTopicArn(), "sqs", "http://localhost:4566/queue", REGION, Map.of());
        SnsService.SubscriptionCreation second = snsService.subscribeWithStatus(
                topic.getTopicArn(), "sqs", "http://localhost:4566/queue", REGION, Map.of());

        assertTrue(first.created());
        assertFalse(second.created());
        assertSame(first.subscription(), second.subscription());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{}", "{ }", "{\"color\":[\"blue\"]}", "{ \"color\": [\"red\"] }"})
    void subscribeRejectsDifferentFilterPolicyWithoutMutatingExistingSubscription(String requestedPolicy) {
        Topic topic = snsService.createTopic("filter-reuse", null, null, REGION);
        String originalPolicy = "{\"color\":[\"red\"]}";
        Subscription original = snsService.subscribe(topic.getTopicArn(), "sqs", "queue", REGION,
                Map.of("FilterPolicy", originalPolicy));

        AwsException error = assertThrows(AwsException.class, () -> snsService.subscribe(
                topic.getTopicArn(), "sqs", "queue", REGION, Map.of("FilterPolicy", requestedPolicy)));

        assertEquals("InvalidParameter", error.getErrorCode());
        assertEquals(originalPolicy, original.getAttributes().get("FilterPolicy"));
        assertSame(original, snsService.subscribe(topic.getTopicArn(), "sqs", "queue", REGION,
                Map.of("FilterPolicy", originalPolicy)));
    }

    @Test
    void subscribeRejectsChangedRawDeliveryAndKeepsExistingAttributes() {
        Topic topic = snsService.createTopic("raw-reuse", null, null, REGION);
        Subscription original = snsService.subscribe(topic.getTopicArn(), "sqs", "queue", REGION,
                Map.of("RawMessageDelivery", "true", "FilterPolicy", "{\"color\":[\"red\"]}"));

        AwsException error = assertThrows(AwsException.class, () -> snsService.subscribe(
                topic.getTopicArn(), "sqs", "queue", REGION, Map.of("RawMessageDelivery", "false")));

        assertEquals("InvalidParameter", error.getErrorCode());
        assertEquals("true", original.getAttributes().get("RawMessageDelivery"));
        assertSame(original, snsService.subscribe(topic.getTopicArn(), "sqs", "queue", REGION, Map.of()));
        assertSame(original, snsService.subscribe(topic.getTopicArn(), "sqs", "queue", REGION,
                Map.of("FilterPolicyScope", "MessageBody")));
        assertNull(original.getAttributes().get("FilterPolicyScope"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{}"})
    void subscribeAcceptsExplicitDefaultsWithoutChangingSubscription(String policy) {
        Topic topic = snsService.createTopic("default-reuse", null, null, REGION);
        Subscription original = snsService.subscribe(topic.getTopicArn(), "sqs", "queue", REGION, Map.of());

        assertSame(original, snsService.subscribe(topic.getTopicArn(), "sqs", "queue", REGION,
                Map.of("RawMessageDelivery", "false", "FilterPolicy", policy)));
        assertTrue(original.getAttributes().isEmpty());
        assertThrows(AwsException.class, () -> snsService.subscribe(topic.getTopicArn(), "sqs", "queue", REGION,
                Map.of("RawMessageDelivery", "true")));
        assertThrows(AwsException.class, () -> snsService.subscribe(topic.getTopicArn(), "sqs", "queue", REGION,
                Map.of("FilterPolicy", "{\"color\":[\"red\"]}")));
    }

    @Test
    void subscribe_firehoseRequiresValidRoleArn() {
        Topic topic = snsService.createTopic("firehose-topic", null, null, REGION);
        String streamArn = "arn:aws:firehose:us-east-1:000000000000:deliverystream/test-stream";
        for (Map<String, String> attributes : List.of(
                Map.<String, String>of(),
                Map.of("SubscriptionRoleArn", ""),
                Map.of("SubscriptionRoleArn", "arn:aws:iam::000000000000:user/not-a-role"))) {
            AwsException ex = assertThrows(AwsException.class, () -> snsService.subscribe(
                    topic.getTopicArn(), "firehose", streamArn, REGION, attributes));
            assertEquals("InvalidParameter", ex.getErrorCode());
            assertTrue(ex.getMessage().contains("SubscriptionRoleArn"));
        }
        assertTrue(snsService.listSubscriptions(REGION).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://169.254.169.254/latest/meta-data/",
            "http://169.254.170.2/v2/credentials",
            "https://[fe80::1]/",
            "http://[fd00:ec2::254]/latest/meta-data/"
    })
    void subscribe_rejectsAnEndpointOnALinkLocalOrMetadataAddress(String endpoint) {
        Topic topic = snsService.createTopic("ssrf-topic", null, null, REGION);
        String protocol = endpoint.startsWith("https://") ? "https" : "http";

        AwsException ex = assertThrows(AwsException.class, () -> snsService.subscribe(
                topic.getTopicArn(), protocol, endpoint, REGION, Map.of()), endpoint);

        assertEquals("InvalidParameter", ex.getErrorCode());
        assertTrue(snsService.listSubscriptions(REGION).isEmpty(), endpoint);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://127.0.0.1:8080/hook",
            "http://172.17.0.2:9000/hook",
            "http://10.0.0.5/hook",
            "https://example.test/hook"
    })
    void subscribe_stillAcceptsLoopbackPrivateAndOrdinaryEndpoints(String endpoint) {
        Topic topic = snsService.createTopic("ok-topic", null, null, REGION);
        String protocol = endpoint.startsWith("https://") ? "https" : "http";

        Subscription sub = snsService.subscribe(topic.getTopicArn(), protocol, endpoint, REGION, Map.of());

        assertEquals(endpoint, sub.getEndpoint());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://169.254.169.254/latest/meta-data/",
            "http://[fd00:ec2::254]/",
            "http://169.254.170.2/v2/credentials"
    })
    void delivery_refusesAnEndpointThatNamesTheAddressOutright(String endpoint) {
        // Reaches a subscription stored before Subscribe began refusing these, and costs no lookup.
        assertFalse(SnsService.deliverable(endpoint), endpoint);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1:8080/hook", "http://10.0.0.5/hook", "https://example.test/x"})
    void delivery_stillAllowsLoopbackPrivateAndOrdinaryEndpoints(String endpoint) {
        assertTrue(SnsService.deliverable(endpoint), endpoint);
    }

    @Test
    void delivery_doesNotResolveANameAndSoAllowsOne() {
        // Names are screened at Subscribe. Resolving again here could not decide anything, because
        // HttpClient resolves once more when it connects, so this deliberately does not try.
        assertTrue(SnsService.deliverable("http://sns-endpoint-that-does-not-resolve.invalid/hook"));
    }

    @Test
    void subscribe_rejectsAnEndpointWithNoHost() {
        Topic topic = snsService.createTopic("nohost-topic", null, null, REGION);

        AwsException ex = assertThrows(AwsException.class, () -> snsService.subscribe(
                topic.getTopicArn(), "http", "http:///no-host", REGION, Map.of()));

        assertEquals("InvalidParameter", ex.getErrorCode());
    }

    @Test
    void subscribe_firehoseRoleArnIsReturnedAndCanBeUpdated() {
        Topic topic = snsService.createTopic("firehose-topic", null, null, REGION);
        Subscription sub = snsService.subscribe(topic.getTopicArn(), "firehose",
                "arn:aws:firehose:us-east-1:000000000000:deliverystream/test-stream", REGION,
                Map.of("SubscriptionRoleArn", FIREHOSE_ROLE_ARN));
        assertEquals(FIREHOSE_ROLE_ARN,
                snsService.getSubscriptionAttributes(sub.getSubscriptionArn(), REGION).get("SubscriptionRoleArn"));

        AwsException ex = assertThrows(AwsException.class, () -> snsService.setSubscriptionAttribute(
                sub.getSubscriptionArn(), "SubscriptionRoleArn", "not-an-arn", REGION));
        assertEquals("InvalidParameter", ex.getErrorCode());
        assertEquals(FIREHOSE_ROLE_ARN,
                snsService.getSubscriptionAttributes(sub.getSubscriptionArn(), REGION).get("SubscriptionRoleArn"));

        String updated = "arn:aws:iam::000000000000:role/updated-role";
        snsService.setSubscriptionAttribute(sub.getSubscriptionArn(), "SubscriptionRoleArn", updated, REGION);
        assertEquals(updated,
                snsService.getSubscriptionAttributes(sub.getSubscriptionArn(), REGION).get("SubscriptionRoleArn"));
    }

    @Test
    void getSubscriptionAttributes_reportsFilterPolicyScopeOnlyWithAFilterPolicy() {
        Topic topic = snsService.createTopic("scope-topic", null, null, REGION);
        Subscription sub = snsService.subscribe(topic.getTopicArn(), "sqs",
                "arn:aws:sqs:us-east-1:000000000000:my-queue", REGION, Map.of());
        assertFalse(snsService.getSubscriptionAttributes(sub.getSubscriptionArn(), REGION)
                .containsKey("FilterPolicyScope"));

        snsService.setSubscriptionAttribute(sub.getSubscriptionArn(), "FilterPolicy",
                "{\"event\":[\"order\"]}", REGION);
        assertEquals("MessageAttributes", snsService.getSubscriptionAttributes(sub.getSubscriptionArn(), REGION)
                .get("FilterPolicyScope"));

        snsService.setSubscriptionAttribute(sub.getSubscriptionArn(), "FilterPolicyScope", "MessageBody", REGION);
        assertEquals("MessageBody", snsService.getSubscriptionAttributes(sub.getSubscriptionArn(), REGION)
                .get("FilterPolicyScope"));

        snsService.setSubscriptionAttribute(sub.getSubscriptionArn(), "FilterPolicy", "", REGION);
        assertFalse(snsService.getSubscriptionAttributes(sub.getSubscriptionArn(), REGION)
                .containsKey("FilterPolicyScope"), "A cleared filter policy hides the stored scope");
    }

    @Test
    void getSubscriptionAttributes_reportsAScopeSetBeforeThePolicyOnceThePolicyIsSet() {
        Topic topic = snsService.createTopic("scope-first-topic", null, null, REGION);
        Subscription sub = snsService.subscribe(topic.getTopicArn(), "sqs",
                "arn:aws:sqs:us-east-1:000000000000:my-queue", REGION, Map.of());

        snsService.setSubscriptionAttribute(sub.getSubscriptionArn(), "FilterPolicyScope", "MessageBody", REGION);
        Map<String, String> withoutPolicy = snsService.getSubscriptionAttributes(sub.getSubscriptionArn(), REGION);
        assertFalse(withoutPolicy.containsKey("FilterPolicyScope"));
        assertFalse(withoutPolicy.containsKey("FilterPolicy"));

        snsService.setSubscriptionAttribute(sub.getSubscriptionArn(), "FilterPolicy",
                "{\"event\":[\"order\"]}", REGION);
        assertEquals("MessageBody", snsService.getSubscriptionAttributes(sub.getSubscriptionArn(), REGION)
                .get("FilterPolicyScope"));
    }

    @Test
    void subscribe_idempotent() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        Subscription sub1 = snsService.subscribe(topic.getTopicArn(), "sqs",
                "arn:aws:sqs:us-east-1:000000000000:my-queue", REGION, Map.of());
        Subscription sub2 = snsService.subscribe(topic.getTopicArn(), "sqs",
                "arn:aws:sqs:us-east-1:000000000000:my-queue", REGION, Map.of());
        assertEquals(sub1.getSubscriptionArn(), sub2.getSubscriptionArn());
        assertEquals(1, snsService.listSubscriptions(REGION).size());
    }

    @Test
    void subscribe_differentEndpoints_createsSeparateSubscriptions() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        snsService.subscribe(topic.getTopicArn(), "sqs",
                "arn:aws:sqs:us-east-1:000000000000:queue-1", REGION, Map.of());
        snsService.subscribe(topic.getTopicArn(), "sqs",
                "arn:aws:sqs:us-east-1:000000000000:queue-2", REGION, Map.of());
        assertEquals(2, snsService.listSubscriptions(REGION).size());
    }

    @Test
    void subscribe_throwsForMissingTopic() {
        assertThrows(AwsException.class,
            () -> snsService.subscribe("arn:aws:sns:us-east-1:000000000000:nonexistent",
                    "sqs", "http://queue", REGION, Map.of()));
    }

    @Test
    void subscribe_lazilySeedsControlTowerAggregateSecurityTopic() {
        String topicArn = "arn:aws:sns:us-east-1:000000000000:"
                + "aws-controltower-AggregateSecurityNotifications";

        Subscription subscription = snsService.subscribe(
                topicArn, "lambda", "arn:aws:lambda:us-east-1:000000000000:function:forwarder",
                REGION, Map.of());

        assertEquals(topicArn, subscription.getTopicArn());
        assertEquals(topicArn, snsService.listTopics(REGION).getFirst().getTopicArn());
    }

    @Test
    void subscribe_requiresProtocol() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        assertThrows(AwsException.class,
            () -> snsService.subscribe(topic.getTopicArn(), null, "http://queue", REGION, Map.of()));
    }

    @Test
    void unsubscribe_removesSubscription() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        Subscription sub = snsService.subscribe(topic.getTopicArn(), "sqs",
                "http://queue", REGION, Map.of());
        snsService.unsubscribe(sub.getSubscriptionArn(), REGION);
        assertTrue(snsService.listSubscriptions(REGION).isEmpty());
    }

    @Test
    void listSubscriptionsByTopic_filtersCorrectly() {
        Topic topicA = snsService.createTopic("topic-a", null, null, REGION);
        Topic topicB = snsService.createTopic("topic-b", null, null, REGION);
        snsService.subscribe(topicA.getTopicArn(), "sqs", "http://queue1", REGION, Map.of());
        snsService.subscribe(topicA.getTopicArn(), "sqs", "http://queue2", REGION, Map.of());
        snsService.subscribe(topicB.getTopicArn(), "sqs", "http://queue3", REGION, Map.of());

        assertEquals(2, snsService.listSubscriptionsByTopic(topicA.getTopicArn(), REGION).size());
        assertEquals(1, snsService.listSubscriptionsByTopic(topicB.getTopicArn(), REGION).size());
    }

    @Test
    void listSubscriptionsByTopic_unknownTopic_throwsNotFound() {
        String missing = "arn:aws:sns:" + REGION + ":000000000000:missing-topic";

        AwsException error = assertThrows(AwsException.class,
                () -> snsService.listSubscriptionsByTopic(missing, null, REGION));

        assertEquals("NotFound", error.getErrorCode());
        assertEquals(404, error.getHttpStatus());
        assertEquals("Topic does not exist.", error.getMessage());
    }

    @Test
    void publish_withSqsSubscriber_returnsMessageId() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        snsService.subscribe(topic.getTopicArn(), "sqs",
                BASE_URL + "/" + ACCOUNT + "/fanout-queue", REGION, Map.of());
        // Fanout delivery is exercised — message ID returned confirms success
        String messageId = snsService.publish(topic.getTopicArn(), null, "Hello SNS!", null, REGION);
        assertNotNull(messageId);
    }

    @Test
    void publish_withPhoneNumber_returnsMessageId() {
        String messageId = snsService.publish(null, null, "+819012345678", "Hello phone!", null, null, REGION);
        assertNotNull(messageId);
    }

    @ParameterizedTest
    @ValueSource(strings = {"+1a234", "NAA+15551234567", "+44 7700900123", "+447777785494394394", "not-a-number",
            "+0447700900123", "+", ""})
    void publish_toPhoneNumberNotInE164Format_throwsInvalidParameter(String phoneNumber) {
        AwsException e = assertThrows(AwsException.class, () ->
                snsService.publish(null, null, phoneNumber, "Hello phone!", null, null, REGION));
        assertEquals("InvalidParameter", e.getErrorCode());
        assertEquals("Invalid parameter: PhoneNumber Reason: " + phoneNumber + " is not valid to publish to",
                e.getMessage());
        assertEquals(400, e.getHttpStatus());
        assertFalse(SnsService.isPublishablePhoneNumber(phoneNumber));
    }

    @ParameterizedTest
    @ValueSource(strings = {"+447700900123", "+123456789012345"})
    void publish_toE164PhoneNumber_returnsMessageId(String phoneNumber) {
        assertNotNull(snsService.publish(null, null, phoneNumber, "Hello phone!", null, null, REGION));
        assertTrue(SnsService.isPublishablePhoneNumber(phoneNumber));
    }

    @Test
    void isPublishablePhoneNumber_refusesNoNumber() {
        assertFalse(SnsService.isPublishablePhoneNumber(null));
    }

    @Test
    void publish_smsWithInvalidSubject_throwsInvalidParameter() {
        assertThrows(AwsException.class, () ->
                snsService.publish(null, null, "+819012345678", "Hello phone!", "x".repeat(150), null, REGION));
    }

    @Test
    void publish_requiresTopicArn() {
        assertThrows(AwsException.class,
            () -> snsService.publish(null, null, "msg", null, REGION));
    }

    @Test
    void publish_requiresMessage() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        assertThrows(AwsException.class,
            () -> snsService.publish(topic.getTopicArn(), null, null, null, REGION));
    }

    @Test
    void publish_noSubscribers_succeeds() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        String messageId = snsService.publish(topic.getTopicArn(), null, "Hello!", null, REGION);
        assertNotNull(messageId);
    }

    @Test
    void publish_subjectWithinLimits_succeeds() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        String messageId = snsService.publish(topic.getTopicArn(), null, "Hello!", "a".repeat(100), REGION);
        assertNotNull(messageId);
    }

    @Test
    void publish_subjectTooLong_throwsInvalidParameter() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        AwsException ex = assertThrows(AwsException.class, () ->
                snsService.publish(topic.getTopicArn(), null, "Hello!", "a".repeat(101), REGION));
        assertEquals("InvalidParameter", ex.getErrorCode());
    }

    @Test
    void publish_subjectWithLineBreak_throwsInvalidParameter() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        AwsException ex = assertThrows(AwsException.class, () ->
                snsService.publish(topic.getTopicArn(), null, "Hello!", "line one\nline two", REGION));
        assertEquals("InvalidParameter", ex.getErrorCode());
    }

    @Test
    void publish_subjectStartingWithSpace_succeeds() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        String messageId = snsService.publish(topic.getTopicArn(), null, "Hello!", " leading space", REGION);
        assertNotNull(messageId);
    }

    @Test
    void publishBatch_subjectTooLong_marksEntryFailed() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        List<Map<String, Object>> entries = List.of(
                Map.of("Id", "1", "Message", "Hello!", "Subject", "b".repeat(150)));
        SnsService.BatchPublishResult result =
                snsService.publishBatch(topic.getTopicArn(), entries, REGION);
        assertTrue(result.successful().isEmpty());
        assertEquals(1, result.failed().size());
        assertEquals("InvalidParameter", result.failed().get(0)[1]);
    }

    @Test
    void tagResource_and_listTags() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        snsService.tagResource(topic.getTopicArn(), Map.of("env", "test"), REGION);
        Map<String, String> tags = snsService.listTagsForResource(topic.getTopicArn(), REGION);
        assertEquals("test", tags.get("env"));
    }

    @Test
    void aTopicHoldsAtMostFiftyTags() {
        Map<String, String> fifty = IntStream.range(0, 50).boxed()
                .collect(Collectors.toMap(i -> "key" + i, i -> "value"));
        Map<String, String> tooMany = new HashMap<>(fifty);
        tooMany.put("one-more", "value");
        AwsException refusedCreate = assertThrows(AwsException.class,
                () -> snsService.createTopic("too-many-tags", null, tooMany, REGION));
        assertEquals("TagLimitExceeded", refusedCreate.getErrorCode());
        assertTrue(snsService.listTopics(REGION).isEmpty());

        String arn = snsService.createTopic("fifty-tags", null, fifty, REGION).getTopicArn();
        snsService.tagResource(arn, Map.of("key0", "changed"), REGION);
        AwsException refusedTag = assertThrows(AwsException.class,
                () -> snsService.tagResource(arn, Map.of("one-more", "value"), REGION));
        assertEquals("TagLimitExceeded", refusedTag.getErrorCode());
        assertEquals(50, snsService.listTagsForResource(arn, REGION).size());
        assertEquals("changed", snsService.listTagsForResource(arn, REGION).get("key0"));
    }

    @Test
    void untagResource_removesTags() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        snsService.tagResource(topic.getTopicArn(), Map.of("env", "test", "team", "ops"), REGION);
        snsService.untagResource(topic.getTopicArn(), List.of("env"), REGION);
        Map<String, String> tags = snsService.listTagsForResource(topic.getTopicArn(), REGION);
        assertFalse(tags.containsKey("env"));
        assertEquals("ops", tags.get("team"));
    }

    @Test
    void publish_messageExceedsSizeLimit_throwsInvalidParameter() {
        Topic topic = snsService.createTopic("size-topic", null, null, REGION);
        String tooBig = "x".repeat(262_145);
        AwsException ex = assertThrows(AwsException.class, () ->
                snsService.publish(topic.getTopicArn(), null, tooBig, null, REGION));
        assertEquals("InvalidParameter", ex.getErrorCode());
        assertTrue(ex.getMessage().toLowerCase().contains("too long"));
    }

    @Test
    void publish_messagePlusAttributesExceedsLimit_throwsInvalidParameter() {
        Topic topic = snsService.createTopic("size-topic", null, null, REGION);
        String body = "x".repeat(262_100);
        Map<String, MessageAttributeValue> attrs = Map.of(
                "longAttribute", new MessageAttributeValue(
                        "y".repeat(200), "String"));
        AwsException ex = assertThrows(AwsException.class, () ->
                snsService.publish(topic.getTopicArn(), null, null, body, null, attrs, REGION));
        assertEquals("InvalidParameter", ex.getErrorCode());
        assertTrue(ex.getMessage().toLowerCase().contains("too long"));
    }

    @Test
    void publishBatch_totalSizeExceedsLimit_throwsBatchRequestTooLong() {
        Topic topic = snsService.createTopic("size-topic", null, null, REGION);
        String halfMeg = "x".repeat(130_000);
        List<Map<String, Object>> entries = List.of(
                Map.of("Id", "1", "Message", halfMeg),
                Map.of("Id", "2", "Message", halfMeg),
                Map.of("Id", "3", "Message", halfMeg));
        AwsException ex = assertThrows(AwsException.class, () ->
                snsService.publishBatch(topic.getTopicArn(), entries, REGION));
        assertEquals("BatchRequestTooLong", ex.getErrorCode());
    }

    @Test
    void subscriptionsConfirmed_countsCorrectly() {
        Topic topic = snsService.createTopic("my-topic", null, null, REGION);
        snsService.subscribe(topic.getTopicArn(), "sqs", "http://queue1", REGION, Map.of());
        snsService.subscribe(topic.getTopicArn(), "sqs", "http://queue2", REGION, Map.of());
        Map<String, String> attrs = snsService.getTopicAttributes(topic.getTopicArn(), REGION);
        assertEquals("2", attrs.get("SubscriptionsConfirmed"));
    }

    @Test
    void publish_withHttpSubscriber_pendingConfirmation_skipsDelivery() {
        Topic topic = snsService.createTopic("http-topic", null, null, REGION);
        Subscription sub = snsService.subscribe(topic.getTopicArn(), "http",
                "http://localhost:9999/webhook", REGION, Map.of());
        // HTTP subscription should be pending confirmation
        assertEquals("true", sub.getAttributes().get("PendingConfirmation"));
        assertNotNull(sub.getAttributes().get("ConfirmationToken"));
        // Publish should succeed but skip delivery to pending subscription
        String messageId = snsService.publish(topic.getTopicArn(), null, "Hello HTTP!", null, REGION);
        assertNotNull(messageId);
    }

    @Test
    void subscribe_httpPendingConfirmation_canBeConfirmed() {
        Topic topic = snsService.createTopic("http-topic2", null, null, REGION);
        Subscription sub = snsService.subscribe(topic.getTopicArn(), "http",
                "http://localhost:9999/webhook", REGION, Map.of());
        assertEquals("true", sub.getAttributes().get("PendingConfirmation"));
        String token = sub.getAttributes().get("ConfirmationToken");
        assertNotNull(token);

        // Confirm the subscription
        String confirmedArn = snsService.confirmSubscription(topic.getTopicArn(), token, REGION);
        assertEquals(sub.getSubscriptionArn(), confirmedArn);
    }

    @Test
    void subscribe_httpProtocol_rejectsHttpsEndpoint() {
        Topic topic = snsService.createTopic("scheme-topic", null, null, REGION);
        assertThrows(AwsException.class,
            () -> snsService.subscribe(topic.getTopicArn(), "http",
                    "https://example.com/hook", REGION, Map.of()));
    }

    @Test
    void subscribe_httpsProtocol_rejectsHttpEndpoint() {
        Topic topic = snsService.createTopic("scheme-topic2", null, null, REGION);
        assertThrows(AwsException.class,
            () -> snsService.subscribe(topic.getTopicArn(), "https",
                    "http://example.com/hook", REGION, Map.of()));
    }

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private Subscription subscriptionWithPolicy(String filterPolicy, String scope) {
        Subscription sub = new Subscription(
                "arn:aws:sns:us-east-1:000000000000:t:sub", "arn:aws:sns:us-east-1:000000000000:t",
                "sqs", "arn:aws:sqs:us-east-1:000000000000:q", ACCOUNT);
        if (filterPolicy != null) {
            sub.getAttributes().put("FilterPolicy", filterPolicy);
        }
        if (scope != null) {
            sub.getAttributes().put("FilterPolicyScope", scope);
        }
        return sub;
    }

    private static JsonNode body(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The bytes {@code action} allocates on this thread, which unlike a timing does not depend on the
     * machine. The test is skipped where the JVM does not count them.
     */
    private static long allocatedBy(Runnable action) {
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        assumeTrue(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled(),
                "thread allocation tracking is unavailable");
        long before = threads.getCurrentThreadAllocatedBytes();
        action.run();
        return threads.getCurrentThreadAllocatedBytes() - before;
    }

    @Test
    void filterPolicy_messageBody_topLevelStringMatch() {
        Subscription sub = subscriptionWithPolicy("{\"store\":[\"shoes\"]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"store\":\"shoes\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"store\":\"books\"}"), null));
    }

    @Test
    void filterPolicy_messageBody_nestedKeyDescent() {
        Subscription sub = subscriptionWithPolicy(
                "{\"store\":{\"city\":[\"seattle\",\"portland\"]}}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub,
                body("{\"store\":{\"city\":\"seattle\"}}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub,
                body("{\"store\":{\"city\":\"boston\"}}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub,
                body("{\"store\":{\"region\":\"west\"}}"), null));
    }

    @Test
    void filterPolicy_messageBody_nestedObjectsInsideArray() {
        Subscription sub = subscriptionWithPolicy(
                "{\"Records\":{\"s3\":{\"bucket\":{\"name\":[\"mybucket\"]}}}}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub, body("""
                {"Records":[{"s3":{"bucket":{"name":"other"}}},
                            {"s3":{"bucket":{"name":"mybucket"}}}]}
                """), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("""
                {"Records":[{"s3":{"bucket":{"name":"other"}}}]}
                """), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"Records\":[]}"), null));
    }

    @Test
    void filterPolicy_messageBody_nestedArrayRequiresOneElementToMatchWholePolicy() {
        Subscription sub = subscriptionWithPolicy(
                "{\"Records\":{\"name\":[\"mybucket\"],\"region\":[\"us-east-1\"]}}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(sub, body("""
                {"Records":[{"name":"mybucket","region":"us-west-2"},
                            {"name":"other","region":"us-east-1"}]}
                """), null));
        assertTrue(snsService.matchesFilterPolicy(sub, body("""
                {"Records":[{"name":"mybucket","region":"us-east-1"}]}
                """), null));
    }

    @Test
    void filterPolicy_messageBody_dottedKeyNamesANestedPath() {
        Subscription sub = subscriptionWithPolicy("{\"store.city\":[\"seattle\"]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"store\":{\"city\":\"seattle\"}}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"store\":{\"city\":\"boston\"}}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"store\":\"seattle\"}"), null));
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"store.city\":\"seattle\"}"), null));
    }

    @Test
    void filterPolicy_messageBody_anEmptyKeySegmentIsALevelNamedEmpty() {
        // Measured against AWS: a leading or inner empty segment names a level "", read nested or flat.
        Subscription inner = subscriptionWithPolicy("{\"a..b\":[\"x\"]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(inner, body("{\"a\":{\"\":{\"b\":\"x\"}}}"), null));
        assertTrue(snsService.matchesFilterPolicy(inner, body("{\"a..b\":\"x\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(inner, body("{\"a\":{\"b\":\"x\"}}"), null));

        Subscription leading = subscriptionWithPolicy("{\".a\":[\"x\"]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(leading, body("{\"\":{\"a\":\"x\"}}"), null));
        assertTrue(snsService.matchesFilterPolicy(leading, body("{\".a\":\"x\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(leading, body("{\"a\":\"x\"}"), null));

        Subscription twoEmpty = subscriptionWithPolicy("{\"a...b\":[\"x\"]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(twoEmpty, body("{\"a\":{\"\":{\"\":{\"b\":\"x\"}}}}"), null));
        assertTrue(snsService.matchesFilterPolicy(twoEmpty, body("{\"a...b\":\"x\"}"), null));
    }

    @Test
    void filterPolicy_messageBody_aLongDottedBodyKeyIsCutOncePerLevel() {
        // 49,999 characters, under Jackson's 50,000-character name limit, with 24,999 dots. Indexing it
        // by every dot would copy over a billion characters; cutting it once per level the policy
        // descends copies about two keys' worth.
        String key = "a.".repeat(24_999) + "z";
        Subscription sub = subscriptionWithPolicy("{\"a\":{\"a\":[\"x\"]},\"b\":{\"c\":[\"y\"]}}", "MessageBody");
        JsonNode message = body("{\"" + key + "\":\"x\"}");

        long allocated = allocatedBy(() -> assertFalse(snsService.matchesFilterPolicy(sub, message, null)));

        assertTrue(allocated < 20_000_000, "the match allocated " + allocated + " bytes");
    }

    @Test
    void filterPolicy_messageBody_dottedKeysUnderASegmentNoPolicyReadsAreNotCopied() {
        // 100 dotted keys of 40,000 characters under segments the policy never reads: copying what
        // follows their dots would allocate about 4 MB per subscription.
        StringBuilder json = new StringBuilder("{\"a\":{\"b\":\"x\"}");
        for (int i = 0; i < 100; i++) {
            json.append(",\"k").append(i).append('.').append("x".repeat(40_000)).append("\":1");
        }
        Subscription sub = subscriptionWithPolicy("{\"a\":{\"b\":[\"x\"]}}", "MessageBody");
        JsonNode message = body(json.append('}').toString());

        long allocated = allocatedBy(() -> assertTrue(snsService.matchesFilterPolicy(sub, message, null)));

        assertTrue(allocated < 1_000_000, "the match allocated " + allocated + " bytes");
    }

    @Test
    void filterPolicy_messageBody_aKeyEndingWithADotReadsTheDottedKeysUnderIt() {
        Subscription sub = subscriptionWithPolicy("{\"a.\":{\"b\":[\"x\"]}}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"a..b\":\"x\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"a.\":{\"c\":\"x\"}}"), null));
    }

    @Test
    void filterPolicy_messageBody_aKeyEndingWithADotIsKeptWhole() {
        // Measured against AWS: "a." matches only a body key spelled "a.".
        Subscription sub = subscriptionWithPolicy("{\"a.\":[\"x\"]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"a.\":\"x\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"a\":{\"\":\"x\"}}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"a\":\"x\"}"), null));
    }

    @Test
    void filterPolicy_messageBody_dottedKeyDescendsThroughAnArray() {
        Subscription sub = subscriptionWithPolicy(
                "{\"order\":{\"items\":{\"items.status\":[\"SHIPPED\",\"RETURNED\"]}}}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub, body("""
                {"customerId":"c-1","order":{"items":{"items":[
                    {"sku":"s-1","status":"PENDING"},
                    {"sku":"s-2","status":"SHIPPED","quantity":2}]}}}
                """), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("""
                {"customerId":"c-1","order":{"items":{"items":[{"sku":"s-1","status":"PENDING"}]}}}
                """), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("""
                {"customerId":"c-1","order":{"items":{"items":[]}}}
                """), null));
    }

    @Test
    void filterPolicy_messageBody_dottedSiblingsUnderAnArrayMatchOneElement() {
        String split = """
                {"Records":[{"name":"mybucket","region":"us-west-2"},
                            {"name":"other","region":"us-east-1"}]}
                """;
        String together = """
                {"Records":[{"name":"other","region":"us-west-2"},
                            {"name":"mybucket","region":"us-east-1"}]}
                """;
        for (String policy : new String[] {
                "{\"Records.name\":[\"mybucket\"],\"Records.region\":[\"us-east-1\"]}",
                "{\"Records\":{\"name\":[\"mybucket\"]},\"Records.region\":[\"us-east-1\"]}"}) {
            Subscription sub = subscriptionWithPolicy(policy, "MessageBody");
            assertFalse(snsService.matchesFilterPolicy(sub, body(split), null), policy);
            assertTrue(snsService.matchesFilterPolicy(sub, body(together), null), policy);
        }
    }

    @Test
    void filterPolicy_messageBody_everyDotOfAKeyNamesALevel() {
        Subscription sub = subscriptionWithPolicy("{\"a.b.c\":[\"x\"]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"a\":{\"b\":{\"c\":\"x\"}}}"), null));
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"a.b\":{\"c\":\"x\"}}"), null));
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"a\":{\"b.c\":\"x\"}}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"a\":{\"b\":{\"c\":\"y\"}}}"), null));
    }

    @Test
    void filterPolicy_messageBody_dottedBodyKeysFillTheNestedPath() {
        Subscription sub = subscriptionWithPolicy("{\"a.b\":[\"x\"]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"a.b\":\"x\"}"), null));
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"a\":\"scalar\",\"a.b\":\"x\"}"), null));
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"a.b\":\"y\",\"a\":{\"b\":\"x\"}}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"a.b\":\"y\",\"a\":{\"b\":\"z\"}}"), null));

        Subscription both = subscriptionWithPolicy("{\"a\":{\"b\":[\"x\"],\"c\":[\"y\"]}}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(both, body("{\"a.b\":\"x\",\"a\":{\"c\":\"y\"}}"), null));
    }

    @Test
    void filterPolicy_messageBody_dottedBodyKeysBesideAnArray() {
        JsonNode body = body("{\"a\":[1],\"a.b\":\"x\"}");
        assertTrue(snsService.matchesFilterPolicy(
                subscriptionWithPolicy("{\"a.b\":[\"x\"]}", "MessageBody"), body, null));
        assertTrue(snsService.matchesFilterPolicy(
                subscriptionWithPolicy("{\"a.b\":[{\"exists\":true}]}", "MessageBody"), body, null));
        assertTrue(snsService.matchesFilterPolicy(
                subscriptionWithPolicy("{\"a\":[1]}", "MessageBody"), body, null));
    }

    /** A dotted key can name a path no JSON body nests to; past that it fails closed instead of recursing. */
    @Test
    void filterPolicy_messageBody_aDottedKeyDeeperThanAnyBodyFailsClosed() {
        String deepest = String.join(".", Collections.nCopies(20_000, "a"));
        Subscription tooDeep = subscriptionWithPolicy("{\"" + deepest + "\":[\"x\"]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(tooDeep, body("{\"b\":1}"), null));

        String deep = String.join(".", Collections.nCopies(400, "a"));
        String nested = "{\"a\":".repeat(400) + "\"x\"" + "}".repeat(400);
        Subscription reachable = subscriptionWithPolicy("{\"" + deep + "\":[\"x\"]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(reachable, body(nested), null));
    }

    /** A dotted body key names a deeper path; it never adds a value to the field it starts with. */
    @Test
    void filterPolicy_messageBody_dottedBodyKeyLeavesItsPrefixValueAlone() {
        Subscription notCancelled = subscriptionWithPolicy(
                "{\"status\":[{\"anything-but\":[\"CANCELLED\"]}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(notCancelled,
                body("{\"status\":\"CANCELLED\",\"status.reason\":\"fraud\"}"), null));

        Subscription notFive = subscriptionWithPolicy(
                "{\"n\":[{\"anything-but\":5}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(notFive, body("{\"n\":5,\"n.unit\":\"kg\"}"), null));

        Subscription absent = subscriptionWithPolicy("{\"status\":[{\"exists\":false}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(absent, body("{\"status.reason\":\"fraud\"}"), null));
        Subscription present = subscriptionWithPolicy("{\"status\":[{\"exists\":true}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(present, body("{\"status.reason\":\"fraud\"}"), null));
    }

    @Test
    void filterPolicy_messageBody_aDottedKeyAndItsNestedFormBothApply() {
        Subscription sub = subscriptionWithPolicy(
                "{\"a.b\":[{\"prefix\":\"x\"}],\"a\":{\"b\":[{\"suffix\":\"z\"}]}}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"a\":{\"b\":\"xyz\"}}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"a\":{\"b\":\"xy\"}}"), null));
    }

    /** Sibling $or groups are evaluated where they stand, not multiplied out into every combination. */
    @Test
    void filterPolicy_messageBody_manySiblingOrGroupsStayCheap() {
        StringBuilder policy = new StringBuilder("{");
        StringBuilder matching = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            String comma = i == 0 ? "" : ",";
            policy.append(comma).append("\"k").append(i)
                    .append("\":{\"$or\":[{\"x\":[\"1\"]},{\"y\":[\"1\"]}]}");
            matching.append(comma).append("\"k").append(i).append("\":{\"y\":\"1\"}");
        }
        Subscription sub = subscriptionWithPolicy(policy.append("}").toString(), "MessageBody");
        JsonNode miss = body("{\"k0\":{\"z\":\"1\"}}");
        JsonNode hit = body(matching.append("}").toString());
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertFalse(snsService.matchesFilterPolicy(sub, miss, null));
            assertTrue(snsService.matchesFilterPolicy(sub, hit, null));
        });
    }

    @Test
    void filterPolicy_messageBody_dottedKeysInsideOr() {
        Subscription sub = subscriptionWithPolicy(
                "{\"$or\":[{\"store.city\":[\"seattle\"]},{\"store.zip\":[{\"prefix\":\"981\"}]}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"store\":{\"city\":\"seattle\"}}"), null));
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"store\":{\"city\":\"tacoma\",\"zip\":\"98101\"}}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"store\":{\"city\":\"boston\",\"zip\":\"02101\"}}"), null));
    }

    @Test
    void filterPolicy_messageBody_operatorsUnderADottedKey() {
        Subscription numeric = subscriptionWithPolicy(
                "{\"order.total\":[{\"numeric\":[\">\",100]}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(numeric, body("{\"order\":{\"total\":150}}"), null));
        assertFalse(snsService.matchesFilterPolicy(numeric, body("{\"order\":{\"total\":50}}"), null));

        Subscription anythingBut = subscriptionWithPolicy(
                "{\"order.state\":[{\"anything-but\":[\"CANCELLED\"]}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(anythingBut, body("{\"order\":{\"state\":\"OPEN\"}}"), null));
        assertFalse(snsService.matchesFilterPolicy(anythingBut, body("{\"order\":{\"state\":\"CANCELLED\"}}"), null));
    }

    @Test
    void filterPolicy_messageAttributes_dottedNameStaysLiteral() {
        Subscription sub = subscriptionWithPolicy("{\"store.city\":[\"seattle\"]}", null);
        assertTrue(snsService.matchesFilterPolicy(sub, null, Map.of(
                "store.city", new MessageAttributeValue("seattle", "String"))));
        assertFalse(snsService.matchesFilterPolicy(sub, null, Map.of(
                "store", new MessageAttributeValue("{\"city\":\"seattle\"}", "String"))));
    }

    @Test
    void filterPolicy_messageBody_dottedKeyExistsFalse() {
        Subscription sub = subscriptionWithPolicy("{\"store.city\":[{\"exists\":false}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"store\":{\"region\":\"west\"}}"), null));
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"other\":1}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"store\":{\"city\":\"seattle\"}}"), null));
    }

    @Test
    void filterPolicy_messageBody_numericRule() {
        Subscription sub = subscriptionWithPolicy(
                "{\"price\":[{\"numeric\":[\">=\",100,\"<\",200]}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"price\":150}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"price\":50}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"price\":\"150\"}"), null));
    }

    @Test
    void filterPolicy_messageBody_arrayValueOr() {
        Subscription sub = subscriptionWithPolicy("{\"tag\":[\"a\",\"b\"]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub, body("{\"tag\":[\"x\",\"b\",\"y\"]}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"tag\":[\"x\",\"y\"]}"), null));
    }

    @Test
    void filterPolicy_messageBody_existsTrueAndFalse() {
        Subscription present = subscriptionWithPolicy("{\"k\":[{\"exists\":true}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(present, body("{\"k\":\"v\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(present, body("{\"other\":\"v\"}"), null));

        Subscription absent = subscriptionWithPolicy("{\"k\":[{\"exists\":false}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(absent, body("{\"other\":\"v\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(absent, body("{\"k\":\"v\"}"), null));
    }

    @Test
    void filterPolicy_messageBody_prefixAndAnythingBut() {
        Subscription prefix = subscriptionWithPolicy(
                "{\"name\":[{\"prefix\":\"foo\"}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(prefix, body("{\"name\":\"foobar\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(prefix, body("{\"name\":\"bar\"}"), null));

        Subscription anythingBut = subscriptionWithPolicy(
                "{\"name\":[{\"anything-but\":[\"foo\",\"bar\"]}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(anythingBut, body("{\"name\":\"baz\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(anythingBut, body("{\"name\":\"foo\"}"), null));
    }

    @Test
    void filterPolicy_messageBody_prefixIsTextOnly() {
        Subscription sub = subscriptionWithPolicy(
                "{\"price\":[{\"prefix\":\"1\"}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"price\":100}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"price\":true}"), null));
    }

    /**
     * suffix, equals-ignore-case, wildcard, and cidr are string operators in the same way prefix
     * is. A missing value or a non-textual body value does not match.
     */
    @Test
    void filterPolicy_messageBody_suffixEqualsIgnoreCaseWildcardAndCidr() {
        Subscription prefix = subscriptionWithPolicy(
                "{\"key\":[{\"prefix\":\"images/\"}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(prefix, body("{\"key\":\"images/cat.png\"}"), null));

        Subscription suffix = subscriptionWithPolicy(
                "{\"key\":[{\"suffix\":\".png\"}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(suffix, body("{\"key\":\"images/cat.png\"}"), null));

        Subscription suffixOnly = subscriptionWithPolicy(
                "{\"f\":[{\"suffix\":\".png\"}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(suffixOnly, body("{\"f\":\"img.png\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(suffixOnly, body("{\"f\":\"img.jpg\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(suffixOnly, body("{\"f\":\"img.PNG\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(suffixOnly, body("{}"), null));
        // A numeric property stays a number: suffix "0" does not match 100.
        Subscription suffixOnNumber = subscriptionWithPolicy(
                "{\"f\":[{\"suffix\":\"0\"}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(suffixOnNumber, body("{\"f\":100}"), null));

        Subscription ignoreCase = subscriptionWithPolicy(
                "{\"f\":[{\"equals-ignore-case\":\"ALERT\"}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(ignoreCase, body("{\"f\":\"alert\"}"), null));
        assertTrue(snsService.matchesFilterPolicy(ignoreCase, body("{\"f\":\"Alert\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(ignoreCase, body("{\"f\":\"ALERT!\"}"), null));

        Subscription wildcard = subscriptionWithPolicy(
                "{\"f\":[{\"wildcard\":\"img*.png\"}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(wildcard, body("{\"f\":\"img01.png\"}"), null));
        assertTrue(snsService.matchesFilterPolicy(wildcard, body("{\"f\":\"img.png\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(wildcard, body("{\"f\":\"IMG01.PNG\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(wildcard, body("{\"f\":\"img01.png.bak\"}"), null));

        Subscription cidr = subscriptionWithPolicy(
                "{\"ip\":[{\"cidr\":\"10.0.0.0/24\"}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(cidr, body("{\"ip\":\"10.0.0.5\"}"), null));
        assertTrue(snsService.matchesFilterPolicy(cidr, body("{\"ip\":\"10.0.0.0\"}"), null));
        assertTrue(snsService.matchesFilterPolicy(cidr, body("{\"ip\":\"10.0.0.255\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(cidr, body("{\"ip\":\"10.0.1.5\"}"), null));
    }

    /**
     * anything-but of one nested operator matches a present value only when that operator does not.
     * A number still matches anything-but of a string operator, and a string still matches
     * anything-but of a numeric operator it fails.
     */
    @Test
    void filterPolicy_messageBody_nestedAnythingBut() {
        Subscription prefix = subscriptionWithPolicy(
                "{\"f\":[{\"anything-but\":{\"prefix\":\"tmp\"}}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(prefix, body("{\"f\":\"img.png\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(prefix, body("{\"f\":\"tmp/a\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(prefix, body("{}"), null));

        Subscription suffix = subscriptionWithPolicy(
                "{\"f\":[{\"anything-but\":{\"suffix\":\".png\"}}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(suffix, body("{\"f\":\"img.jpg\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(suffix, body("{\"f\":\"img.png\"}"), null));

        Subscription ignoreCase = subscriptionWithPolicy(
                "{\"f\":[{\"anything-but\":{\"equals-ignore-case\":\"ALERT\"}}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(ignoreCase, body("{\"f\":\"note\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(ignoreCase, body("{\"f\":\"alert\"}"), null));

        Subscription wildcard = subscriptionWithPolicy(
                "{\"f\":[{\"anything-but\":{\"wildcard\":\"img*.png\"}}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(wildcard, body("{\"f\":\"readme\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(wildcard, body("{\"f\":\"img01.png\"}"), null));

        Subscription cidr = subscriptionWithPolicy(
                "{\"ip\":[{\"anything-but\":{\"cidr\":\"10.0.0.0/24\"}}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(cidr, body("{\"ip\":\"10.0.1.5\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(cidr, body("{\"ip\":\"10.0.0.5\"}"), null));

        Subscription numeric = subscriptionWithPolicy(
                "{\"n\":[{\"anything-but\":{\"numeric\":[\"=\",100]}}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(numeric, body("{\"n\":50}"), null));
        assertFalse(snsService.matchesFilterPolicy(numeric, body("{\"n\":100}"), null));
        assertTrue(snsService.matchesFilterPolicy(numeric, body("{\"n\":\"100\"}"), null));

        Subscription numberVsPrefix = subscriptionWithPolicy(
                "{\"n\":[{\"anything-but\":{\"prefix\":\"1\"}}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(numberVsPrefix, body("{\"n\":100}"), null));
    }

    /** Non-textual and malformed numeric nested operands fail closed in both filter scopes. */
    @Test
    void filterPolicy_nestedAnythingBut_malformedOperandDoesNotMatch() {
        assertMalformedNestedClosed("{\"f\":[{\"anything-but\":{\"suffix\":1}}]}",
                "f", "x1", "{\"f\":\"x1\"}");
        assertMalformedNestedClosed("{\"n\":[{\"anything-but\":{\"numeric\":[\"=\",100,\"<\"]}}]}",
                "n", "50", "{\"n\":50}");
        assertMalformedNestedClosed("{\"n\":[{\"anything-but\":{\"numeric\":1}}]}",
                "n", "1", "{\"n\":1}");
        assertMalformedNestedClosed("{\"n\":[{\"anything-but\":{\"numeric\":[\"=\",\"100\"]}}]}",
                "n", "50", "{\"n\":50}");
    }

    private void assertMalformedNestedClosed(String policy, String key, String attribute, String json) {
        assertFalse(snsService.matchesFilterPolicy(
                subscriptionWithPolicy(policy, "MessageBody"), body(json), null));
        assertFalse(snsService.matchesFilterPolicy(
                subscriptionWithPolicy(policy, null), null, attr(key, attribute, "String")));
    }

    /** A glob is anchored and literal; a CIDR compares addresses under the prefix and ignores names. */
    @Test
    void filterPolicy_messageBody_wildcardAndCidrEdges() {
        Subscription empty = subscriptionWithPolicy("{\"f\":[{}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(empty, body("{\"f\":\"img.png\"}"), null));
        Subscription unknown = subscriptionWithPolicy(
                "{\"f\":[{\"nope\":\"img.png\"}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(unknown, body("{\"f\":\"img.png\"}"), null));
        Subscription badSuffix = subscriptionWithPolicy("{\"f\":[{\"suffix\":1}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(badSuffix, body("{\"f\":\"x1\"}"), null));
        Subscription anythingButEmpty = subscriptionWithPolicy(
                "{\"f\":[{\"anything-but\":{}}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(anythingButEmpty, body("{\"f\":\"img.png\"}"), null));
        Subscription anythingButUnknown = subscriptionWithPolicy(
                "{\"f\":[{\"anything-but\":{\"nope\":\"z\"}}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(anythingButUnknown, body("{\"f\":\"img.png\"}"), null));

        Subscription literalDot = subscriptionWithPolicy(
                "{\"f\":[{\"wildcard\":\"a.b\"}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(literalDot, body("{\"f\":\"axb\"}"), null));
        Subscription starred = subscriptionWithPolicy(
                "{\"f\":[{\"wildcard\":\"a*b\"}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(starred, body("{\"f\":\"axb\"}"), null));
        Subscription any = subscriptionWithPolicy("{\"f\":[{\"wildcard\":\"*\"}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(any, body("{\"f\":\"\"}"), null));
        Subscription multiStar = subscriptionWithPolicy(
                "{\"f\":[{\"wildcard\":\"a*b*c\"}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(multiStar, body("{\"f\":\"aXbYc\"}"), null));

        Subscription hostBits = subscriptionWithPolicy(
                "{\"ip\":[{\"cidr\":\"10.0.0.5/24\"}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(hostBits, body("{\"ip\":\"10.0.0.9\"}"), null));
        Subscription tooWide = subscriptionWithPolicy(
                "{\"ip\":[{\"cidr\":\"10.0.0.0/33\"}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(tooWide, body("{\"ip\":\"10.0.0.1\"}"), null));

        Subscription v6 = subscriptionWithPolicy(
                "{\"ip\":[{\"cidr\":\"2001:db8::/32\"}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(v6, body("{\"ip\":\"2001:db8::1\"}"), null));
        Subscription v4 = subscriptionWithPolicy(
                "{\"ip\":[{\"cidr\":\"10.0.0.0/24\"}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(v4, body("{\"ip\":\"2001:db8::1\"}"), null));

        Subscription allV4 = subscriptionWithPolicy(
                "{\"ip\":[{\"cidr\":\"0.0.0.0/0\"}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(allV4, body("{\"ip\":\"192.0.2.10\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(allV4, body("{\"ip\":\"2001:db8::1\"}"), null));

        Subscription covering = subscriptionWithPolicy(
                "{\"ip\":[{\"cidr\":\"10.0.0.0/8\"}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(covering, body("{\"ip\":\"10.0.0.5/32\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(covering, body("{\"ip\":\"example.com\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(covering, body("{\"ip\":\"010.0.0.1\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(covering, body("{\"ip\":\"10.0.0.5%eth0\"}"), null));
    }

    @Test
    void filterPolicy_messageBody_anythingButIsTypeAware() {
        Subscription strRule = subscriptionWithPolicy(
                "{\"x\":[{\"anything-but\":[\"foo\"]}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(strRule, body("{\"x\":100}"), null));

        Subscription numRule = subscriptionWithPolicy(
                "{\"x\":[{\"anything-but\":[100]}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(numRule, body("{\"x\":100}"), null));
        assertTrue(snsService.matchesFilterPolicy(numRule, body("{\"x\":200}"), null));
        assertTrue(snsService.matchesFilterPolicy(numRule, body("{\"x\":\"100\"}"), null));
    }

    @Test
    void filterPolicy_messageBody_existsRequiresNonEmptyValue() {
        Subscription existsTrue = subscriptionWithPolicy("{\"k\":[{\"exists\":true}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(existsTrue, body("{\"k\":\"\"}"), null));
        assertFalse(snsService.matchesFilterPolicy(existsTrue, body("{\"k\":[]}"), null));
        assertFalse(snsService.matchesFilterPolicy(existsTrue, body("{\"k\":{}}"), null));
        assertTrue(snsService.matchesFilterPolicy(existsTrue, body("{\"k\":0}"), null));
        assertTrue(snsService.matchesFilterPolicy(existsTrue, body("{\"k\":false}"), null));

        Subscription existsFalse = subscriptionWithPolicy("{\"k\":[{\"exists\":false}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(existsFalse, body("{\"k\":\"\"}"), null));
        assertTrue(snsService.matchesFilterPolicy(existsFalse, body("{\"k\":[]}"), null));
        assertTrue(snsService.matchesFilterPolicy(existsFalse, body("{\"k\":{}}"), null));
        assertFalse(snsService.matchesFilterPolicy(existsFalse, body("{\"k\":0}"), null));
    }

    @Test
    void filterPolicy_messageBody_anythingButRequiresKeyPresent() {
        Subscription sub = subscriptionWithPolicy(
                "{\"x\":[{\"anything-but\":[\"foo\"]}]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(sub, body("{}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body("{\"other\":\"v\"}"), null));
    }

    @Test
    void filterPolicy_messageBody_invalidJson_doesNotDeliver() {
        Subscription sub = subscriptionWithPolicy("{\"k\":[\"v\"]}", "MessageBody");
        assertFalse(snsService.matchesFilterPolicy(sub, body("not json"), null));
        assertFalse(snsService.matchesFilterPolicy(sub, body(""), null));
    }

    @Test
    void filterPolicy_messageBody_noFilterPolicy_alwaysDelivers() {
        Subscription sub = subscriptionWithPolicy(null, "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub, body("not json"), null));
    }

    @Test
    void filterPolicy_messageAttributes_unchanged() {
        Subscription sub = subscriptionWithPolicy("{\"event\":[\"order\"]}", null);
        Map<String, MessageAttributeValue> matching = Map.of(
                "event", new MessageAttributeValue("order", "String"));
        Map<String, MessageAttributeValue> nonMatching = Map.of(
                "event", new MessageAttributeValue("refund", "String"));
        assertTrue(snsService.matchesFilterPolicy(sub, null, matching));
        assertFalse(snsService.matchesFilterPolicy(sub, null, nonMatching));
    }

    @Test
    void topicExists_reportsPresenceWithoutThrowing() {
        Topic topic = snsService.createTopic("exists-topic", null, null, REGION);
        assertTrue(snsService.topicExists(topic.getTopicArn(), REGION));
        assertFalse(snsService.topicExists(topic.getTopicArn(), "eu-west-1"));
        assertFalse(snsService.topicExists(
                "arn:aws:sns:us-east-1:000000000000:ghost-topic", REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {ACCOUNT, "000000000002"})
    void topicExists_migratesLegacyTopicToArnAccount(String accountId) {
        String arn = "arn:aws:sns:us-east-1:" + accountId + ":legacy-topic";
        String key = "topic::" + REGION + "::" + arn;
        Topic topic = new Topic("legacy-topic", arn);
        InMemoryStorage<String, Topic> raw = new InMemoryStorage<>();
        raw.put(key, topic);
        AccountAwareStorageBackend<Topic> store = new AccountAwareStorageBackend<>(raw, null, ACCOUNT);
        SnsService service = new SnsService(store, new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT), null, null);

        assertTrue(service.topicExists(arn, REGION));
        assertEquals(topic, raw.get(accountId + "/" + key).orElseThrow());
        assertTrue(raw.get(key).isEmpty());
        if (!ACCOUNT.equals(accountId)) {
            assertTrue(raw.get(ACCOUNT + "/" + key).isEmpty());
        }
    }

    @Test
    void topicExists_doesNotClaimLegacyTopicWithDifferentArn() {
        String arn = "arn:aws:sns:us-east-1:000000000002:legacy-topic";
        String key = "topic::" + REGION + "::" + arn;
        Topic otherTopic = new Topic("legacy-topic", "arn:aws:sns:us-east-1:000000000003:legacy-topic");
        InMemoryStorage<String, Topic> raw = new InMemoryStorage<>();
        raw.put(key, otherTopic);
        AccountAwareStorageBackend<Topic> store = new AccountAwareStorageBackend<>(raw, null, ACCOUNT);
        SnsService service = new SnsService(store, new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT), null, null);

        assertFalse(service.topicExists(arn, REGION));
        assertEquals(otherTopic, raw.get(key).orElseThrow());
        assertTrue(raw.get("000000000002/" + key).isEmpty());
    }

    @Test
    void findTopicPolicy_readsTheTopicInTheAccountItsArnNames() {
        String arn = "arn:aws:sns:us-east-1:000000000002:owned-elsewhere";
        Topic topic = new Topic("owned-elsewhere", arn);
        topic.getAttributes().put("Policy", "{\"Version\":\"2012-10-17\",\"Statement\":[]}");
        AccountAwareStorageBackend<Topic> store = AccountAwareStorageBackend.inMemory(ACCOUNT);
        store.putForAccount("000000000002", "topic::" + REGION + "::" + arn, topic);
        SnsService service = new SnsService(store, new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT), null, null);

        assertEquals(Optional.of("{\"Version\":\"2012-10-17\",\"Statement\":[]}"), service.findTopicPolicy(arn));
    }

    @Test
    void findTopicPolicy_givesATopicWithoutOneTheDefaultForItsOwnAccount() {
        String arn = "arn:aws:sns:us-east-1:000000000002:no-policy";
        AccountAwareStorageBackend<Topic> store = AccountAwareStorageBackend.inMemory(ACCOUNT);
        store.putForAccount("000000000002", "topic::" + REGION + "::" + arn, new Topic("no-policy", arn));
        SnsService service = new SnsService(store, new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT), null, null);

        String policy = service.findTopicPolicy(arn).orElseThrow();

        assertTrue(policy.contains("\"AWS:SourceOwner\":\"000000000002\""), policy);
        assertTrue(policy.contains("\"Resource\":\"" + arn + "\""), policy);
    }

    @Test
    void findTopicPolicy_isEmptyForATopicThatDoesNotExist() {
        assertEquals(Optional.empty(), snsService.findTopicPolicy("arn:aws:sns:us-east-1:000000000000:ghost-topic"));
    }

    private static Map<String, MessageAttributeValue> attr(String name, String value, String dataType) {
        return Map.of(name, new MessageAttributeValue(value, dataType));
    }

    private static Map<String, MessageAttributeValue> stringArray(String name, String json) {
        return attr(name, json, "String.Array");
    }

    /**
     * A String.Array attribute carries a JSON array in its StringValue, and AWS matches a rule
     * against each element separately. Comparing the rule against the serialized array as one
     * opaque string makes every such subscription match nothing at all.
     */
    @Test
    void filterPolicy_stringArrayAttribute_matchesAnyElement() {
        Subscription sub = subscriptionWithPolicy("{\"updatedFields\":[\"Name\"]}", null);
        assertTrue(snsService.matchesFilterPolicy(sub, null,
                stringArray("updatedFields", "[\"Name\",\"stringName\"]")));
        assertTrue(snsService.matchesFilterPolicy(sub, null,
                stringArray("updatedFields", "[\"Name\"]")));
        assertFalse(snsService.matchesFilterPolicy(sub, null,
                stringArray("updatedFields", "[\"Description\",\"stringName\"]")));
        assertFalse(snsService.matchesFilterPolicy(sub, null,
                stringArray("updatedFields", "[]")));
    }

    /** Operator rules apply per element too. */
    @Test
    void filterPolicy_stringArrayAttribute_appliesOperatorsPerElement() {
        Subscription prefix = subscriptionWithPolicy(
                "{\"updatedFields\":[{\"prefix\":\"string\"}]}", null);
        assertTrue(snsService.matchesFilterPolicy(prefix, null,
                stringArray("updatedFields", "[\"Name\",\"stringName\"]")));
        assertFalse(snsService.matchesFilterPolicy(prefix, null,
                stringArray("updatedFields", "[\"Name\",\"Description\"]")));

        Subscription numeric = subscriptionWithPolicy(
                "{\"codes\":[{\"numeric\":[\">=\",100]}]}", null);
        assertTrue(snsService.matchesFilterPolicy(numeric, null,
                stringArray("codes", "[\"12\",\"150\"]")));
        assertFalse(snsService.matchesFilterPolicy(numeric, null,
                stringArray("codes", "[\"12\",\"99\"]")));
    }

    /** The same string operators match a String attribute, and fail when the string does not. */
    @Test
    void filterPolicy_messageAttributes_suffixEqualsIgnoreCaseWildcardAndCidr() {
        Subscription prefix = subscriptionWithPolicy("{\"name\":[{\"prefix\":\"foo\"}]}", null);
        assertTrue(snsService.matchesFilterPolicy(prefix, null, attr("name", "foobar", "String")));
        assertFalse(snsService.matchesFilterPolicy(prefix, null, attr("name", "bar", "String")));

        Subscription suffix = subscriptionWithPolicy("{\"name\":[{\"suffix\":\".png\"}]}", null);
        assertTrue(snsService.matchesFilterPolicy(suffix, null, attr("name", "img.png", "String")));
        assertFalse(snsService.matchesFilterPolicy(suffix, null, attr("name", "img.jpg", "String")));
        assertFalse(snsService.matchesFilterPolicy(suffix, null, Map.of()));

        Subscription ignoreCase = subscriptionWithPolicy(
                "{\"name\":[{\"equals-ignore-case\":\"ALERT\"}]}", null);
        assertTrue(snsService.matchesFilterPolicy(ignoreCase, null, attr("name", "alert", "String")));
        assertTrue(snsService.matchesFilterPolicy(ignoreCase, null, attr("name", "Alert", "String")));
        assertFalse(snsService.matchesFilterPolicy(ignoreCase, null, attr("name", "ALERT!", "String")));

        Subscription wildcard = subscriptionWithPolicy(
                "{\"name\":[{\"wildcard\":\"img*.png\"}]}", null);
        assertTrue(snsService.matchesFilterPolicy(wildcard, null, attr("name", "img01.png", "String")));
        assertTrue(snsService.matchesFilterPolicy(wildcard, null, attr("name", "img.png", "String")));
        assertFalse(snsService.matchesFilterPolicy(wildcard, null, attr("name", "IMG01.PNG", "String")));
        assertFalse(snsService.matchesFilterPolicy(wildcard, null, attr("name", "img01.png.bak", "String")));

        Subscription cidr = subscriptionWithPolicy("{\"ip\":[{\"cidr\":\"10.0.0.0/24\"}]}", null);
        assertTrue(snsService.matchesFilterPolicy(cidr, null, attr("ip", "10.0.0.5", "String")));
        assertFalse(snsService.matchesFilterPolicy(cidr, null, attr("ip", "10.0.1.5", "String")));
    }

    /** A String.Array matches these operators when any element does. */
    @Test
    void filterPolicy_stringArrayAttribute_stringOperatorsMatchAnyElement() {
        Subscription suffix = subscriptionWithPolicy("{\"f\":[{\"suffix\":\".png\"}]}", null);
        assertTrue(snsService.matchesFilterPolicy(suffix, null,
                stringArray("f", "[\"img.jpg\",\"img.png\"]")));
        assertFalse(snsService.matchesFilterPolicy(suffix, null,
                stringArray("f", "[\"img.jpg\",\"img.gif\"]")));

        Subscription ignoreCase = subscriptionWithPolicy(
                "{\"f\":[{\"equals-ignore-case\":\"ALERT\"}]}", null);
        assertTrue(snsService.matchesFilterPolicy(ignoreCase, null,
                stringArray("f", "[\"note\",\"alert\"]")));
        assertFalse(snsService.matchesFilterPolicy(ignoreCase, null,
                stringArray("f", "[\"note\",\"warn\"]")));

        Subscription wildcard = subscriptionWithPolicy("{\"f\":[{\"wildcard\":\"img*.png\"}]}", null);
        assertTrue(snsService.matchesFilterPolicy(wildcard, null,
                stringArray("f", "[\"readme\",\"img01.png\"]")));
        assertFalse(snsService.matchesFilterPolicy(wildcard, null,
                stringArray("f", "[\"readme\",\"notes\"]")));

        Subscription cidr = subscriptionWithPolicy("{\"ip\":[{\"cidr\":\"10.0.0.0/24\"}]}", null);
        assertTrue(snsService.matchesFilterPolicy(cidr, null,
                stringArray("ip", "[\"10.0.1.5\",\"10.0.0.5\"]")));
        assertFalse(snsService.matchesFilterPolicy(cidr, null,
                stringArray("ip", "[\"10.0.1.5\",\"10.1.0.5\"]")));
    }

    /**
     * anything-but on a String.Array matches only when no element is excluded. One excluded
     * element vetoes the attribute.
     */
    @Test
    void filterPolicy_stringArrayAttribute_nestedAnythingButVetoesOnAnyElement() {
        Subscription sub = subscriptionWithPolicy(
                "{\"f\":[{\"anything-but\":{\"prefix\":\"tmp\"}}]}", null);
        assertTrue(snsService.matchesFilterPolicy(sub, null,
                stringArray("f", "[\"img.png\",\"readme\"]")));
        assertFalse(snsService.matchesFilterPolicy(sub, null,
                stringArray("f", "[\"img.png\",\"tmp/a\"]")));
    }

    /** Nested anything-but on an attribute uses the same operators, and a missing attribute does not match. */
    @Test
    void filterPolicy_messageAttributes_nestedAnythingBut() {
        Subscription prefix = subscriptionWithPolicy(
                "{\"f\":[{\"anything-but\":{\"prefix\":\"tmp\"}}]}", null);
        assertTrue(snsService.matchesFilterPolicy(prefix, null, attr("f", "img.png", "String")));
        assertFalse(snsService.matchesFilterPolicy(prefix, null, attr("f", "tmp/a", "String")));
        assertFalse(snsService.matchesFilterPolicy(prefix, null, Map.of()));

        Subscription suffix = subscriptionWithPolicy(
                "{\"f\":[{\"anything-but\":{\"suffix\":\".png\"}}]}", null);
        assertTrue(snsService.matchesFilterPolicy(suffix, null, attr("f", "img.jpg", "String")));
        assertFalse(snsService.matchesFilterPolicy(suffix, null, attr("f", "img.png", "String")));

        Subscription ignoreCase = subscriptionWithPolicy(
                "{\"f\":[{\"anything-but\":{\"equals-ignore-case\":\"ALERT\"}}]}", null);
        assertTrue(snsService.matchesFilterPolicy(ignoreCase, null, attr("f", "note", "String")));
        assertFalse(snsService.matchesFilterPolicy(ignoreCase, null, attr("f", "alert", "String")));

        Subscription wildcard = subscriptionWithPolicy(
                "{\"f\":[{\"anything-but\":{\"wildcard\":\"img*.png\"}}]}", null);
        assertTrue(snsService.matchesFilterPolicy(wildcard, null, attr("f", "readme", "String")));
        assertFalse(snsService.matchesFilterPolicy(wildcard, null, attr("f", "img01.png", "String")));

        Subscription cidr = subscriptionWithPolicy(
                "{\"ip\":[{\"anything-but\":{\"cidr\":\"10.0.0.0/24\"}}]}", null);
        assertTrue(snsService.matchesFilterPolicy(cidr, null, attr("ip", "10.0.1.5", "String")));
        assertFalse(snsService.matchesFilterPolicy(cidr, null, attr("ip", "10.0.0.5", "String")));

        Subscription numeric = subscriptionWithPolicy(
                "{\"n\":[{\"anything-but\":{\"numeric\":[\"=\",100]}}]}", null);
        assertTrue(snsService.matchesFilterPolicy(numeric, null, attr("n", "50", "String")));
        assertFalse(snsService.matchesFilterPolicy(numeric, null, attr("n", "100", "String")));
    }

    /**
     * anything-but does not follow the any-element rule: AWS matches a String.Array only when
     * NONE of its elements are listed, so a single listed element vetoes the whole attribute.
     */
    @Test
    void filterPolicy_stringArrayAttribute_anythingButRequiresNoElementListed() {
        Subscription sub = subscriptionWithPolicy(
                "{\"updatedFields\":[{\"anything-but\":[\"Name\"]}]}", null);
        assertTrue(snsService.matchesFilterPolicy(sub, null,
                stringArray("updatedFields", "[\"Description\",\"stringName\"]")));
        assertFalse(snsService.matchesFilterPolicy(sub, null,
                stringArray("updatedFields", "[\"Description\",\"Name\"]")));
    }

    /** exists asks about the attribute, not its elements. */
    @Test
    void filterPolicy_stringArrayAttribute_existsIsAboutTheAttribute() {
        Subscription present = subscriptionWithPolicy("{\"updatedFields\":[{\"exists\":true}]}", null);
        assertTrue(snsService.matchesFilterPolicy(present, null,
                stringArray("updatedFields", "[\"Name\"]")));
        assertTrue(snsService.matchesFilterPolicy(present, null, stringArray("updatedFields", "[]")));
        assertFalse(snsService.matchesFilterPolicy(present, null, Map.of()));

        Subscription absent = subscriptionWithPolicy("{\"updatedFields\":[{\"exists\":false}]}", null);
        assertFalse(snsService.matchesFilterPolicy(absent, null,
                stringArray("updatedFields", "[\"Name\"]")));
        assertTrue(snsService.matchesFilterPolicy(absent, null, Map.of()));
    }

    /** A String attribute keeps whole-string semantics even when its value looks like an array. */
    @Test
    void filterPolicy_plainStringAttribute_isNotSplit() {
        Subscription sub = subscriptionWithPolicy("{\"updatedFields\":[\"Name\"]}", null);
        assertFalse(snsService.matchesFilterPolicy(sub, null,
                attr("updatedFields", "[\"Name\",\"stringName\"]", "String")));
        assertTrue(snsService.matchesFilterPolicy(sub, null,
                attr("updatedFields", "Name", "String")));
    }

    /** A String.Array whose value is not a JSON array falls back to whole-string matching. */
    @Test
    void filterPolicy_stringArrayAttribute_malformedValueFallsBackToWholeString() {
        Subscription sub = subscriptionWithPolicy("{\"updatedFields\":[\"Name\"]}", null);
        assertTrue(snsService.matchesFilterPolicy(sub, null, stringArray("updatedFields", "Name")));
        assertFalse(snsService.matchesFilterPolicy(sub, null,
                stringArray("updatedFields", "[\"Name\",")));
        // trailing tokens make the whole value malformed, not a one-element array
        assertFalse(snsService.matchesFilterPolicy(sub, null,
                stringArray("updatedFields", "[\"Name\"] junk")));
    }

    /**
     * AWS ignores Binary message attributes when applying a filter policy, so a Binary attribute
     * counts as absent however the policy asks about it. Binary is also the only data type whose
     * StringValue is null, which is why no rule here ever sees a value.
     */
    @Test
    void filterPolicy_binaryAttribute_countsAsAbsent() {
        Map<String, MessageAttributeValue> binary = Map.of(
                "updatedFields", new MessageAttributeValue(new byte[] {1, 2, 3}, "Binary"));

        Subscription value = subscriptionWithPolicy("{\"updatedFields\":[\"Name\"]}", null);
        assertFalse(snsService.matchesFilterPolicy(value, null, binary));

        Subscription present = subscriptionWithPolicy("{\"updatedFields\":[{\"exists\":true}]}", null);
        assertFalse(snsService.matchesFilterPolicy(present, null, binary));

        Subscription absent = subscriptionWithPolicy("{\"updatedFields\":[{\"exists\":false}]}", null);
        assertTrue(snsService.matchesFilterPolicy(absent, null, binary));

        Subscription suffix = subscriptionWithPolicy(
                "{\"updatedFields\":[{\"suffix\":\".png\"}]}", null);
        assertFalse(snsService.matchesFilterPolicy(suffix, null, binary));
    }

    /**
     * $or lets one subscription watch two unrelated collections. Without it the key is looked up
     * as an attribute literally named "$or", which never exists, so the subscription goes silent.
     */
    @Test
    void filterPolicy_orOperator_messageAttributes() {
        Subscription sub = subscriptionWithPolicy("{\"$or\":["
                + "{\"tableName\":[\"Asset\"],\"updatedFields\":[\"Name\"]},"
                + "{\"tableName\":[\"Location\"],\"updatedFields\":[\"stringName\"]}]}", null);

        assertTrue(snsService.matchesFilterPolicy(sub, null, Map.of(
                "tableName", new MessageAttributeValue("Asset", "String"),
                "updatedFields", new MessageAttributeValue("[\"Name\"]", "String.Array"))));
        assertTrue(snsService.matchesFilterPolicy(sub, null, Map.of(
                "tableName", new MessageAttributeValue("Location", "String"),
                "updatedFields", new MessageAttributeValue("[\"id\",\"stringName\"]", "String.Array"))));
        // right table, wrong field
        assertFalse(snsService.matchesFilterPolicy(sub, null, Map.of(
                "tableName", new MessageAttributeValue("Asset", "String"),
                "updatedFields", new MessageAttributeValue("[\"stringName\"]", "String.Array"))));
        // clauses must not cross-pollinate: Location + Name matches neither branch
        assertFalse(snsService.matchesFilterPolicy(sub, null, Map.of(
                "tableName", new MessageAttributeValue("Location", "String"),
                "updatedFields", new MessageAttributeValue("[\"Name\"]", "String.Array"))));
    }

    /** Keys beside $or still have to match, and they AND with the $or result. */
    @Test
    void filterPolicy_orOperator_andsWithSiblingKeys() {
        Subscription sub = subscriptionWithPolicy("{\"env\":[\"prod\"],\"$or\":["
                + "{\"tableName\":[\"Asset\"]},{\"tableName\":[\"Location\"]}]}", null);

        assertTrue(snsService.matchesFilterPolicy(sub, null, Map.of(
                "env", new MessageAttributeValue("prod", "String"),
                "tableName", new MessageAttributeValue("Asset", "String"))));
        assertFalse(snsService.matchesFilterPolicy(sub, null, Map.of(
                "env", new MessageAttributeValue("dev", "String"),
                "tableName", new MessageAttributeValue("Asset", "String"))));
        assertFalse(snsService.matchesFilterPolicy(sub, null, Map.of(
                "env", new MessageAttributeValue("prod", "String"),
                "tableName", new MessageAttributeValue("WorkOrder", "String"))));
    }

    /**
     * AWS only reads $or as an operator when it holds at least two objects and none of them use a
     * reserved operator name as a field; otherwise it is an ordinary attribute name.
     */
    @Test
    void filterPolicy_orOperator_invalidShapesAreOrdinaryAttributeNames() {
        Subscription single = subscriptionWithPolicy(
                "{\"$or\":[{\"tableName\":[\"Asset\"]}]}", null);
        assertFalse(snsService.matchesFilterPolicy(single, null,
                Map.of("tableName", new MessageAttributeValue("Asset", "String"))));

        Subscription reserved = subscriptionWithPolicy(
                "{\"$or\":[{\"prefix\":\"a\"},{\"tableName\":[\"Asset\"]}]}", null);
        assertFalse(snsService.matchesFilterPolicy(reserved, null,
                Map.of("tableName", new MessageAttributeValue("Asset", "String"))));

        Subscription suffixField = subscriptionWithPolicy(
                "{\"$or\":[{\"suffix\":\".png\"},{\"tableName\":[\"Asset\"]}]}", null);
        assertFalse(snsService.matchesFilterPolicy(suffixField, null,
                Map.of("tableName", new MessageAttributeValue("Asset", "String"))));

        // a literal attribute named "$or" is matched as one
        Subscription literal = subscriptionWithPolicy("{\"$or\":[\"yes\"]}", null);
        assertTrue(snsService.matchesFilterPolicy(literal, null,
                Map.of("$or", new MessageAttributeValue("yes", "String"))));
    }

    /** $or works the same way against a JSON body, including nested inside a key. */
    @Test
    void filterPolicy_orOperator_messageBody() {
        Subscription sub = subscriptionWithPolicy("{\"$or\":["
                + "{\"tableName\":[\"Asset\"],\"updatedFields\":[\"Name\"]},"
                + "{\"tableName\":[\"Location\"],\"updatedFields\":[\"stringName\"]}]}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(sub,
                body("{\"tableName\":\"Asset\",\"updatedFields\":[\"id\",\"Name\"]}"), null));
        assertTrue(snsService.matchesFilterPolicy(sub,
                body("{\"tableName\":\"Location\",\"updatedFields\":[\"stringName\"]}"), null));
        assertFalse(snsService.matchesFilterPolicy(sub,
                body("{\"tableName\":\"Location\",\"updatedFields\":[\"Name\"]}"), null));

        Subscription nested = subscriptionWithPolicy(
                "{\"detail\":{\"$or\":[{\"a\":[\"1\"]},{\"b\":[\"2\"]}]}}", "MessageBody");
        assertTrue(snsService.matchesFilterPolicy(nested, body("{\"detail\":{\"b\":\"2\"}}"), null));
        assertFalse(snsService.matchesFilterPolicy(nested, body("{\"detail\":{\"b\":\"3\"}}"), null));
    }

    @Test
    void publish_invokesTheQualifiedLambdaSubscriptionEndpoint() {
        LambdaService lambdaService = mock(LambdaService.class);
        SnsService service = new SnsService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT),
                null,
                lambdaService
        );
        Topic topic = service.createTopic("lambda-topic", null, null, REGION);
        String aliasArn = "arn:aws:lambda:us-east-1:000000000000:function:order-processor:PROD";
        service.subscribe(topic.getTopicArn(), "lambda", aliasArn, REGION, Map.of());

        service.publish(topic.getTopicArn(), null, "hello", null, REGION);

        verify(lambdaService).invoke(eq(REGION), eq(aliasArn), any(byte[].class), eq(InvocationType.Event));
    }

    @Test
    void publish_deliversToFirehoseSubscription_withJsonEnvelope() throws Exception {
        FirehoseService firehoseService = mock(FirehoseService.class);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        SnsService service = new SnsService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                regionResolver,
                null,
                null,
                firehoseService
        );

        Topic topic = service.createTopic("firehose-topic", null, null, REGION);
        String streamArn = "arn:aws:firehose:us-east-1:000000000000:deliverystream/test-stream";
        service.subscribe(topic.getTopicArn(), "firehose", streamArn, REGION,
                Map.of("SubscriptionRoleArn", FIREHOSE_ROLE_ARN));

        String messageId = service.publish(topic.getTopicArn(), null, "Hello Firehose", "Test Subject", REGION);
        assertNotNull(messageId);

        ArgumentCaptor<Record> recordCaptor = ArgumentCaptor.forClass(Record.class);
        verify(firehoseService).putRecord(eq(ACCOUNT), eq(REGION), eq("test-stream"), recordCaptor.capture());

        Record captured = recordCaptor.getValue();
        assertNotNull(captured);
        assertNotNull(captured.getData());
        String payload = new String(captured.getData(), StandardCharsets.UTF_8);

        JsonNode json = JacksonConfig.jsonMapper().readTree(payload);
        assertEquals("Notification", json.get("Type").asString());
        assertEquals(messageId, json.get("MessageId").asString());
        assertEquals(topic.getTopicArn(), json.get("TopicArn").asString());
        assertEquals("Test Subject", json.get("Subject").asString());
        assertEquals("Hello Firehose", json.get("Message").asString());
    }

    @Test
    void publish_deliversToFirehoseSubscription_rawMessageDelivery() {
        FirehoseService firehoseService = mock(FirehoseService.class);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        SnsService service = new SnsService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                regionResolver,
                null,
                null,
                firehoseService
        );

        Topic topic = service.createTopic("firehose-topic-raw", null, null, REGION);
        String streamArn = "arn:aws:firehose:us-east-1:000000000000:deliverystream/test-stream-raw";
        service.subscribe(topic.getTopicArn(), "firehose", streamArn, REGION,
                Map.of("RawMessageDelivery", "true", "SubscriptionRoleArn", FIREHOSE_ROLE_ARN));

        String message = "{\"raw\":\"payload\"}";
        String messageId = service.publish(topic.getTopicArn(), null, message, null, REGION);
        assertNotNull(messageId);

        ArgumentCaptor<Record> recordCaptor = ArgumentCaptor.forClass(Record.class);
        verify(firehoseService).putRecord(eq(ACCOUNT), eq(REGION), eq("test-stream-raw"), recordCaptor.capture());

        Record captured = recordCaptor.getValue();
        assertEquals(message, new String(captured.getData(), StandardCharsets.UTF_8));
    }

    @Test
    void publish_deliversToFirehoseSubscription_bareStreamNameEndpoint() {
        FirehoseService firehoseService = mock(FirehoseService.class);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        SnsService service = new SnsService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                regionResolver,
                null,
                null,
                firehoseService
        );

        Topic topic = service.createTopic("firehose-bare-topic", null, null, REGION);
        service.subscribe(topic.getTopicArn(), "firehose", "bare-stream", REGION,
                Map.of("RawMessageDelivery", "true", "SubscriptionRoleArn", FIREHOSE_ROLE_ARN));

        service.publish(topic.getTopicArn(), null, "bare-msg", null, REGION);

        ArgumentCaptor<Record> recordCaptor = ArgumentCaptor.forClass(Record.class);
        verify(firehoseService).putRecord(eq(ACCOUNT), eq(REGION), eq("bare-stream"), recordCaptor.capture());
        assertEquals("bare-msg", new String(recordCaptor.getValue().getData(), StandardCharsets.UTF_8));
    }

    @Test
    void publish_firehoseDeliveryFailure_doesNotFailPublisher() {
        FirehoseService firehoseService = mock(FirehoseService.class);
        doThrow(new RuntimeException("stream not found"))
                .when(firehoseService).putRecord(any(), any(), any(), any());

        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        SnsService service = new SnsService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                regionResolver,
                null,
                null,
                firehoseService
        );

        Topic topic = service.createTopic("firehose-fail-topic", null, null, REGION);
        service.subscribe(topic.getTopicArn(), "firehose",
                "arn:aws:firehose:us-east-1:000000000000:deliverystream/failing-stream", REGION,
                Map.of("SubscriptionRoleArn", FIREHOSE_ROLE_ARN));

        // Delivery error is logged and tolerated; publisher receives message ID
        String messageId = service.publish(topic.getTopicArn(), null, "msg", null, REGION);
        assertNotNull(messageId);
    }

    @Test
    void listTopics_pagesAtOneHundredAndResumesFromNextToken() {
        for (int i = 0; i < 101; i++) {
            snsService.createTopic(String.format("page-topic-%03d", i), null, null, REGION);
        }

        PaginatedResult<Topic> first = snsService.listTopics(null, REGION);
        assertEquals(100, first.items().size());
        assertNotNull(first.nextToken());

        PaginatedResult<Topic> second = snsService.listTopics(first.nextToken(), REGION);
        assertEquals(1, second.items().size());
        assertNull(second.nextToken());
        assertEquals("page-topic-100", second.items().get(0).getName());
    }

    @Test
    void listTopics_rejectsAMalformedNextToken() {
        snsService.createTopic("page-topic", null, null, REGION);
        AwsException e = assertThrows(AwsException.class, () -> snsService.listTopics("***", REGION));
        assertEquals("InvalidParameter", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }

    @Test
    void listSubscriptions_rejectsATokenIssuedByAnotherListing() {
        for (int i = 0; i < 101; i++) {
            snsService.createTopic(String.format("page-topic-%03d", i), null, null, REGION);
        }
        String topicsToken = snsService.listTopics(null, REGION).nextToken();
        AwsException e = assertThrows(AwsException.class, () -> snsService.listSubscriptions(topicsToken, REGION));
        assertEquals("InvalidParameter", e.getErrorCode());
    }

    @Test
    void listSubscriptions_pagesAtOneHundredAndResumesFromNextToken() {
        Topic topic = snsService.createTopic("sub-page-topic", null, null, REGION);
        for (int i = 0; i < 101; i++) {
            snsService.subscribe(topic.getTopicArn(), "sqs", "http://queue-url/" + i, REGION, Map.of());
        }

        PaginatedResult<Subscription> first = snsService.listSubscriptions(null, REGION);
        assertEquals(100, first.items().size());
        assertNotNull(first.nextToken());

        PaginatedResult<Subscription> second = snsService.listSubscriptions(first.nextToken(), REGION);
        assertEquals(1, second.items().size());
        assertNull(second.nextToken());
    }

    @Test
    void listSubscriptionsByTopic_pagesAtOneHundredAndResumesFromNextToken() {
        Topic topic = snsService.createTopic("sub-page-topic", null, null, REGION);
        Topic other = snsService.createTopic("other-topic", null, null, REGION);
        snsService.subscribe(other.getTopicArn(), "sqs", "http://queue-url/other", REGION, Map.of());
        for (int i = 0; i < 101; i++) {
            snsService.subscribe(topic.getTopicArn(), "sqs", "http://queue-url/" + i, REGION, Map.of());
        }

        PaginatedResult<Subscription> first = snsService.listSubscriptionsByTopic(topic.getTopicArn(), null, REGION);
        assertEquals(100, first.items().size());
        assertNotNull(first.nextToken());

        PaginatedResult<Subscription> second =
                snsService.listSubscriptionsByTopic(topic.getTopicArn(), first.nextToken(), REGION);
        assertEquals(1, second.items().size());
        assertNull(second.nextToken());
        assertEquals(topic.getTopicArn(), second.items().get(0).getTopicArn());
    }
}
