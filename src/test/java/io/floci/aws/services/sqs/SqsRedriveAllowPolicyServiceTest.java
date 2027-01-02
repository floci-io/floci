package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SqsMoveTasks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static io.floci.aws.testing.SqsRedrivePolicies.ALLOW_POLICY_FORMAT;
import static io.floci.aws.testing.SqsRedrivePolicies.NOT_A_JSON_MAP;
import static io.floci.aws.testing.SqsRedrivePolicies.redriveAllowPolicyRefusal;
import static io.floci.aws.testing.SqsRedrivePolicies.redriveNotAllowed;
import static io.floci.aws.testing.SqsRedrivePolicies.redrivePolicy;
import static io.floci.aws.testing.SqsRedrivePolicies.storedRedrivePolicy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Which queues a dead-letter queue's RedriveAllowPolicy lets redrive to it, and the policies AWS refuses. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SqsRedriveAllowPolicyServiceTest {

    private static final String REGION = "us-east-1";
    private static final String DENY_ALL = "{\"redrivePermission\":\"denyAll\"}";
    private static final String ALLOW_ALL = "{\"redrivePermission\":\"allowAll\"}";

    private final InMemoryStorage<String, Queue> queues = new InMemoryStorage<>();
    private SqsService sqs;
    private String dlq;

    @BeforeEach
    void setUp() {
        sqs = new SqsService(queues, new InMemoryStorage<>(), new InMemoryStorage<>(), 30, 1048576,
                "http://localhost:4566", new RegionResolver(REGION, "000000000000"));
        dlq = createQueue("dlq", Map.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "not-json", "[]", "5", "null", "   ", "{}",
            "{\"redrivePermission\":\"allowAll\"",
            "{\"redrivePermission\":\"ALLOWALL\"}",
            "{\"redrivePermission\":5}",
            "{\"sourceQueueArns\":[\"arn:aws:sqs:us-east-1:000000000000:source\"]}",
            "{\"redrivePermission\":\"byQueue\",\"sourceQueueArns\":\"arn:aws:sqs:us-east-1:000000000000:source\"}",
            "{\"redrivePermission\":\"byQueue\",\"sourceQueueArns\":[5]}"})
    void aPolicyInAnUnsupportedFormatIsRefused(String policy) {
        assertAllowPolicyRefused(policy, "InvalidAttributeValue", ALLOW_POLICY_FORMAT);
    }

    static Stream<Arguments> permissionsThatDoNotFitTheirSources() {
        String needsSources = "When you specify the byQueue permission type, "
                + "you must also specify one or more sourceQueueArns values.";
        String needsByQueue = "To specify one or more source queue ARNs, you must set redrivePermission to byQueue.";
        return Stream.of(
                Arguments.of("{\"redrivePermission\": \"byQueue\"}", needsSources),
                Arguments.of("{\"redrivePermission\":\"byQueue\",\"sourceQueueArns\":[]}", needsSources),
                Arguments.of(byQueue(sources(11)), "The maximum number of source queue ARNs you can specify is 10."),
                Arguments.of(byQueue(sources(1)).replace("byQueue", "allowAll"), needsByQueue),
                Arguments.of(byQueue(sources(1)).replace("byQueue", "denyAll"), needsByQueue));
    }

    @ParameterizedTest
    @MethodSource("permissionsThatDoNotFitTheirSources")
    void aPermissionThatDoesNotFitItsSourcesIsRefusedWithThePolicyAsSent(String policy, String reason) {
        assertAllowPolicyRefused(policy, "InvalidParameterValue", redriveAllowPolicyRefusal(policy, reason));
    }

    @Test
    void theAllowPolicyIsRefusedBeforeTheRedrivePolicy() {
        assertRefused("InvalidAttributeValue", ALLOW_POLICY_FORMAT, () -> sqs.setQueueAttributes(dlq,
                Map.of("RedrivePolicy", "not-json", "RedriveAllowPolicy", "not-json"), REGION));
        assertRefused("InvalidAttributeValue", NOT_A_JSON_MAP, () -> sqs.setQueueAttributes(dlq,
                Map.of("RedrivePolicy", "not-json", "RedriveAllowPolicy", DENY_ALL), REGION));
    }

    @Test
    void tenSourcesAreStoredAndAnEmptyPolicyRemovesThem() {
        allow(byQueue(sources(10)));
        assertEquals(byQueue(sources(10)), attributes(dlq).get("RedriveAllowPolicy"));

        allow("");
        assertFalse(attributes(dlq).containsKey("RedriveAllowPolicy"));
        createQueue("source", redriveToDlq());
    }

    @Test
    void aQueueTheDeadLetterQueueDoesNotAllowCannotNameIt() {
        String source = createQueue("source", Map.of());
        String listed = createQueue("listed", Map.of());

        allow(DENY_ALL);
        assertSourceRefused(source);
        assertSourceRefused(listed);

        allow(byQueue(List.of(arn("listed"))));
        assertSourceRefused(source);
        sqs.setQueueAttributes(listed, redriveToDlq(), REGION);

        allow(ALLOW_ALL);
        sqs.setQueueAttributes(source, redriveToDlq(), REGION);
        assertEquals(storedRedrivePolicy(arn("dlq"), 1), attributes(source).get("RedrivePolicy"));
    }

    @Test
    void aListedQueueThatDoesNotExistYetCanBeCreatedWithTheRedrivePolicy() {
        allow(byQueue(List.of(arn("later"))));

        createQueue("later", redriveToDlq());

        assertEquals(storedRedrivePolicy(arn("dlq"), 1),
                attributes(sqs.getQueueUrl("later", REGION)).get("RedrivePolicy"));
    }

    @Test
    void aQueueIsHeldToItsOwnPolicyWhenItNamesItself() {
        allow(byQueue(List.of(arn("peer"))));
        assertSourceRefused(dlq);

        allow(byQueue(List.of(arn("peer"), arn("dlq"))));
        sqs.setQueueAttributes(dlq, redriveToDlq(), REGION);
        assertEquals(storedRedrivePolicy(arn("dlq"), 1), attributes(dlq).get("RedrivePolicy"));
    }

    @Test
    void aQueueNamingItselfIsHeldToThePolicyOfTheSameRequest() {
        Map<String, String> both = new HashMap<>(redriveToDlq());
        both.put("RedriveAllowPolicy", DENY_ALL);
        assertRefused("InvalidParameterValue", redriveNotAllowed(arn("dlq"), 1),
                () -> sqs.setQueueAttributes(dlq, both, REGION));
        assertFalse(attributes(dlq).containsKey("RedriveAllowPolicy"));

        allow(DENY_ALL);
        both.put("RedriveAllowPolicy", byQueue(List.of(arn("dlq"))));
        sqs.setQueueAttributes(dlq, both, REGION);
        assertEquals(storedRedrivePolicy(arn("dlq"), 1), attributes(dlq).get("RedrivePolicy"));

        sqs.setQueueAttributes(dlq, Map.of("RedrivePolicy", "", "RedriveAllowPolicy", DENY_ALL), REGION);
        both.put("RedriveAllowPolicy", "");
        sqs.setQueueAttributes(dlq, both, REGION);
        assertEquals(storedRedrivePolicy(arn("dlq"), 1), attributes(dlq).get("RedrivePolicy"));
    }

    @Test
    void aDeadLetterQueueOfAnotherAccountTakesNoMessagesEvenFromAQueueItLists() {
        SqsService others = new SqsService(queues, new InMemoryStorage<>(), new InMemoryStorage<>(), 30, 1048576,
                "http://localhost:4566", new RegionResolver(REGION, "111122223333"));
        String theirs = "arn:aws:sqs:us-east-1:111122223333:theirs";
        String url = others.createQueue("theirs", Map.of(), REGION).getQueueUrl();
        String source = createQueue("source", Map.of());
        Map<String, String> redrive = Map.of("RedrivePolicy", redrivePolicy(theirs));

        assertRefused("InvalidParameterValue", redriveNotAllowed(theirs, 1),
                () -> sqs.setQueueAttributes(source, redrive, REGION));
        others.setQueueAttributes(url, Map.of("RedriveAllowPolicy", byQueue(List.of(arn("source")))), REGION);
        assertRefused("InvalidParameterValue", redriveNotAllowed(theirs, 1),
                () -> sqs.setQueueAttributes(source, redrive, REGION));
    }

    @Test
    void anExistingQueueWithoutAPolicyIsNotTheOneARestrictivePolicyAsksFor() {
        for (String policy : List.of(DENY_ALL, byQueue(sources(1)))) {
            assertRefused("QueueAlreadyExists",
                    "A queue already exists with the same name and a different value for attribute RedriveAllowPolicy",
                    () -> createQueue("dlq", Map.of("RedriveAllowPolicy", policy)));
        }
        assertEquals(dlq, createQueue("dlq", Map.of("RedriveAllowPolicy", ALLOW_ALL)));
        assertEquals(dlq, createQueue("dlq", Map.of("RedriveAllowPolicy", "")));
        assertFalse(attributes(dlq).containsKey("RedriveAllowPolicy"));

        allow(DENY_ALL);
        assertEquals(dlq, createQueue("dlq", Map.of("RedriveAllowPolicy", DENY_ALL)));
    }

    @ParameterizedTest
    @CsvSource({"aws-cn, cn-north-1", "aws-us-gov, us-gov-west-1"})
    void aListedQueueIsAllowedInItsOwnPartition(String partition, String region) {
        String prefix = "arn:" + partition + ":sqs:" + region + ":000000000000:";
        sqs.createQueue("orders-dlq", Map.of("RedriveAllowPolicy", byQueue(List.of(prefix + "orders"))), region);
        Map<String, String> redrive = Map.of("RedrivePolicy", redrivePolicy(prefix + "orders-dlq"));

        sqs.createQueue("orders", redrive, region);

        assertRefused("InvalidParameterValue", redriveNotAllowed(prefix + "orders-dlq", 1),
                () -> sqs.createQueue("other", redrive, region));
    }

    @Test
    void aMessageStaysInASourceTheDeadLetterQueueStoppedAllowing() {
        String dropped = createQueue("dropped", redriveToDlq());
        String kept = createQueue("kept", redriveToDlq());
        allow(byQueue(List.of(arn("kept"))));
        send(dropped);
        send(kept);

        for (int receive = 1; receive <= 4; receive++) {
            assertEquals(List.of("dropped"), receive(dropped), "receive " + receive);
        }
        assertEquals(List.of("kept"), receive(kept));
        assertEquals(List.of(), receive(kept));
        assertEquals(List.of("kept"), bodiesIn(dlq));

        allow(byQueue(List.of(arn("kept"), arn("dropped"))));
        assertEquals(List.of(), receive(dropped));
        assertEquals(List.of("kept", "dropped"), bodiesIn(dlq));
    }

    @Test
    void denyAllKeepsMessagesInAnExistingSourceQueue() {
        String source = createQueue("source", redriveToDlq());
        allow(DENY_ALL);
        send(source);

        for (int attempt = 1; attempt <= 3; attempt++) {
            assertEquals(List.of("source"), receive(source), "receive " + attempt);
        }
        assertEquals(List.of(), bodiesIn(dlq));

        allow(ALLOW_ALL);
        assertEquals(List.of(), receive(source));
        assertEquals(List.of("source"), bodiesIn(dlq));
    }

    @Test
    void denyAllDoesNotStopAMessageMoveTask() {
        String source = createQueue("source", redriveToDlq());
        send(source);
        receive(source);
        receive(source);
        allow(DENY_ALL);

        String task = sqs.startMessageMoveTask(arn("dlq"), null, REGION);

        SqsMoveTasks.awaitStatus(sqs, arn("dlq"), task, "COMPLETED", REGION);
        assertEquals(List.of("source"), bodiesIn(source));
        assertEquals(List.of(), bodiesIn(dlq));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "not-json", "{\"redrivePermission\":\"byQueue\"}"})
    void aPolicyAnEarlierVersionSavedAndAwsRefusesKeepsAllowingEveryQueue(String saved) {
        queues.scan(key -> key.endsWith("/dlq")).getFirst().getAttributes().put("RedriveAllowPolicy", saved);
        String source = createQueue("source", redriveToDlq());
        send(source);

        receive(source);
        receive(source);

        assertEquals(List.of("source"), bodiesIn(dlq));
    }

    @Test
    void attributesAreRestoredAlsoWhenTheDeadLetterQueueStoppedAllowingTheSource() {
        String source = createQueue("source", Map.of());
        allow(DENY_ALL);

        sqs.restoreQueueAttributes(source, redriveToDlq(), REGION);

        assertEquals(storedRedrivePolicy(arn("dlq"), 1), attributes(source).get("RedrivePolicy"));
    }

    @Test
    void anAllowPolicyAnEarlierVersionSavedAndAwsRefusesIsRestored() {
        sqs.restoreQueueAttributes(dlq, Map.of("RedriveAllowPolicy", "{}", "VisibilityTimeout", "7"), REGION);

        assertEquals("{}", attributes(dlq).get("RedriveAllowPolicy"));
        assertEquals("7", attributes(dlq).get("VisibilityTimeout"));
    }

    /** SetQueueAttributes keeps the policy the queue had, and CreateQueue makes no queue. */
    private void assertAllowPolicyRefused(String policy, String code, String message) {
        allow(DENY_ALL);
        Map<String, String> refused = Map.of("RedriveAllowPolicy", policy);

        assertRefused(code, message, () -> sqs.setQueueAttributes(dlq, refused, REGION));
        assertRefused(code, message, () -> sqs.createQueue("refused", refused, REGION));

        assertEquals(DENY_ALL, attributes(dlq).get("RedriveAllowPolicy"));
        assertThrows(AwsException.class, () -> sqs.getQueueUrl("refused", REGION));
    }

    private void assertSourceRefused(String source) {
        String message = redriveNotAllowed(arn("dlq"), 1);

        assertRefused("InvalidParameterValue", message, () -> sqs.setQueueAttributes(source, redriveToDlq(), REGION));
        assertRefused("InvalidParameterValue", message, () -> sqs.createQueue("refused", redriveToDlq(), REGION));

        assertFalse(attributes(source).containsKey("RedrivePolicy"));
        assertThrows(AwsException.class, () -> sqs.getQueueUrl("refused", REGION));
    }

    private void allow(String policy) {
        sqs.setQueueAttributes(dlq, Map.of("RedriveAllowPolicy", policy), REGION);
    }

    private static Map<String, String> redriveToDlq() {
        return Map.of("RedrivePolicy", redrivePolicy(arn("dlq")));
    }

    private static String byQueue(List<String> arns) {
        return "{\"redrivePermission\":\"byQueue\",\"sourceQueueArns\":"
                + arns.stream().collect(Collectors.joining("\",\"", "[\"", "\"]")) + "}";
    }

    private static List<String> sources(int count) {
        return IntStream.range(0, count).mapToObj(index -> arn("source-" + index)).toList();
    }

    private static String arn(String name) {
        return "arn:aws:sqs:us-east-1:000000000000:" + name;
    }

    private String createQueue(String name, Map<String, String> attributes) {
        return sqs.createQueue(name, attributes, REGION).getQueueUrl();
    }

    private Map<String, String> attributes(String queueUrl) {
        return sqs.getQueueAttributes(queueUrl, List.of("All"), REGION);
    }

    /** Sends a message whose body is the queue's name. */
    private void send(String queueUrl) {
        sqs.sendMessage(queueUrl, queueUrl.substring(queueUrl.lastIndexOf('/') + 1), 0, REGION);
    }

    private List<String> receive(String queueUrl) {
        return bodies(sqs.receiveMessage(queueUrl, 1, 0, 0, REGION));
    }

    private List<String> bodiesIn(String queueUrl) {
        return bodies(sqs.peekMessages(queueUrl, REGION));
    }

    private static List<String> bodies(List<Message> messages) {
        return messages.stream().map(Message::getBody).toList();
    }
}
