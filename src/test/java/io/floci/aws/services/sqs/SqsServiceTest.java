package io.floci.aws.services.sqs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.SqsServiceConfig.EndpointStrategy;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SqsFifoQueues;
import io.floci.aws.testing.SqsMoveTasks;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static io.floci.aws.testing.SqsRedrivePolicies.MISSING_TARGET;
import static io.floci.aws.testing.SqsRedrivePolicies.NOT_AN_ARN;
import static io.floci.aws.testing.SqsRedrivePolicies.NOT_A_JSON_MAP;
import static io.floci.aws.testing.SqsRedrivePolicies.NOT_A_QUEUE;
import static io.floci.aws.testing.SqsRedrivePolicies.OTHER_QUEUE_TYPE;
import static io.floci.aws.testing.SqsRedrivePolicies.countOutOfRange;
import static io.floci.aws.testing.SqsRedrivePolicies.redrivePolicy;
import static io.floci.aws.testing.SqsRedrivePolicies.redrivePolicyRefusal;
import static io.floci.aws.testing.SqsRedrivePolicies.storedRedrivePolicy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SqsServiceTest {

    private SqsService sqsService;
    private MutableClock clock;
    private static final String BASE_URL = "http://localhost:4566";

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        sqsService = new SqsService(new InMemoryStorage<>(), 30, 1048576, BASE_URL, clock);
    }

    @Test
    void createQueue() {
        Queue queue = sqsService.createQueue("test-queue", null, "eu-west-1");
        assertEquals("test-queue", queue.getQueueName());
        assertEquals(BASE_URL + "/000000000000/test-queue", queue.getQueueUrl());
        assertNotNull(queue.getCreatedTimestamp());
    }

    @Test
    void aMissingLookupNameCannotFindAQueueNamedNull() {
        Queue queue = sqsService.createQueue("null", null, "us-east-1");
        AwsException error = assertThrows(AwsException.class,
                () -> sqsService.getQueueUrl(null, "us-east-1"));
        assertEquals("AWS.SimpleQueueService.NonExistentQueue", error.getErrorCode());
        assertEquals(queue.getQueueUrl(), sqsService.getQueueUrl("null", "us-east-1"));
    }

    @Test
    void queueLookupKeepsTheStandardAndFifoNameLengthBoundary() {
        for (Queue queue : List.of(sqsService.createQueue("q".repeat(80), null, "us-east-1"),
                SqsFifoQueues.create(sqsService, "q".repeat(75) + ".fifo", "us-east-1"))) {
            assertEquals(queue.getQueueUrl(), sqsService.getQueueUrl(queue.getQueueName(), "us-east-1"));
        }
        AwsException missing = assertThrows(AwsException.class,
                () -> sqsService.getQueueUrl("q".repeat(81), "us-east-1"));
        assertEquals("AWS.SimpleQueueService.NonExistentQueue", missing.getErrorCode());
    }

    @Test
    void createQueueIsIdempotent() {
        String region = "eu-west-1";
        Queue q1 = sqsService.createQueue("test-queue", null, region);
        Queue q2 = sqsService.createQueue("test-queue", null, region);
        assertEquals(q1.getQueueUrl(), q2.getQueueUrl());
    }

    @Test
    void createQueueWithAttributes() {
        Queue queue = sqsService.createQueue("test-queue",
                Map.of("VisibilityTimeout", "60"), "eu-west-1");
        assertEquals("60", queue.getAttributes().get("VisibilityTimeout"));
    }

    @Test
    void getQueueAttributes_defaultsMatchAws() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("defaults-queue", null, region);

        Map<String, String> attrs = sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("All"), region);
        assertEquals("1048576", attrs.get("MaximumMessageSize"),
                "MaximumMessageSize must default to the AWS value of 1048576 bytes");
        assertEquals("true", attrs.get("SqsManagedSseEnabled"),
                "A queue without a KMS key reports SSE-SQS enabled");
        assertEquals("30", attrs.get("VisibilityTimeout"));
        assertEquals("345600", attrs.get("MessageRetentionPeriod"));
        assertEquals("0", attrs.get("DelaySeconds"));
        assertEquals("0", attrs.get("ReceiveMessageWaitTimeSeconds"));
        assertNotNull(attrs.get("QueueArn"));
        assertNotNull(attrs.get("CreatedTimestamp"));
        assertNotNull(attrs.get("LastModifiedTimestamp"));
        assertNotNull(attrs.get("ApproximateNumberOfMessages"));
        assertNotNull(attrs.get("ApproximateNumberOfMessagesNotVisible"));
        assertNotNull(attrs.get("ApproximateNumberOfMessagesDelayed"));
        assertFalse(attrs.containsKey("Policy"), "Policy is only returned once set");
        assertFalse(attrs.containsKey("RedrivePolicy"), "RedrivePolicy is only returned once set");
    }

    @Test
    void getQueueAttributes_sqsManagedSseDisabledWhenKmsKeyIsSet() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("kms-queue", null, region);
        sqsService.setQueueAttributes(queue.getQueueUrl(),
                Map.of("KmsMasterKeyId", "alias/aws/sqs"), region);

        Map<String, String> attrs = sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("All"), region);
        assertEquals("false", attrs.get("SqsManagedSseEnabled"),
                "A KMS master key takes over from SSE-SQS");
    }

    @Test
    void getQueueAttributes_sqsManagedSseDisabledWhenQueueIsCreatedWithAKmsKey() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("kms-at-create-queue",
                Map.of("KmsMasterKeyId", "alias/aws/sqs"), region);

        assertEquals("false",
                sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("All"), region)
                        .get("SqsManagedSseEnabled"));
    }

    @Test
    void getQueueAttributes_sqsManagedSseReturnsToTheDefaultWhenTheKmsKeyIsCleared() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("kms-cleared-queue",
                Map.of("KmsMasterKeyId", "alias/aws/sqs"), region);
        assertEquals("false",
                sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("All"), region)
                        .get("SqsManagedSseEnabled"));

        sqsService.setQueueAttributes(queue.getQueueUrl(), Map.of("KmsMasterKeyId", ""), region);

        Map<String, String> attrs = sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("All"), region);
        assertFalse(attrs.containsKey("KmsMasterKeyId"), "An empty value clears the attribute");
        assertEquals("true", attrs.get("SqsManagedSseEnabled"),
                "Nothing derived from the KMS key may outlive it");
    }

    @Test
    void getQueueAttributes_explicitSqsManagedSseFalseSurvivesAnUnrelatedUpdate() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("sse-off-queue",
                Map.of("SqsManagedSseEnabled", "false"), region);
        sqsService.setQueueAttributes(queue.getQueueUrl(), Map.of("DelaySeconds", "5"), region);

        Map<String, String> attrs = sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("All"), region);
        assertEquals("false", attrs.get("SqsManagedSseEnabled"),
                "A value the user set is intent, not derived state, and has to survive");
        assertEquals("5", attrs.get("DelaySeconds"));
    }

    @Test
    void getQueueAttributes_selectsSqsManagedSseEnabledByName() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("sse-named-queue", null, region);

        Map<String, String> attrs = sqsService.getQueueAttributes(queue.getQueueUrl(),
                List.of("SqsManagedSseEnabled"), region);
        assertEquals(Map.of("SqsManagedSseEnabled", "true"), attrs);
    }

    @Test
    void createQueue_conflictsOnADerivedAttributeThatIsNeverStored() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("derived-conflict-queue", null, region);

        // SqsManagedSseEnabled reads back as "true" but is not in the stored map, so a
        // re-create asking for "false" must still see the difference.
        AwsException ex = assertThrows(AwsException.class,
                () -> sqsService.createQueue("derived-conflict-queue",
                        Map.of("SqsManagedSseEnabled", "false"), region));
        assertEquals("QueueAlreadyExists", ex.getErrorCode());

        Queue same = sqsService.createQueue("derived-conflict-queue",
                Map.of("SqsManagedSseEnabled", "true", "VisibilityTimeout", "30"), region);
        assertEquals(queue.getQueueUrl(), same.getQueueUrl());
        assertEquals("true", sqsService.getQueueAttributes(queue.getQueueUrl(),
                List.of("SqsManagedSseEnabled"), region).get("SqsManagedSseEnabled"));
    }

    @Test
    void createQueue_recreateWithSameNonCanonicalMaximumMessageSizeIsNotAConflict() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("padded-size-queue", Map.of("MaximumMessageSize", "01024"), region);

        Queue same = sqsService.createQueue("padded-size-queue", Map.of("MaximumMessageSize", "01024"), region);
        assertEquals(queue.getQueueUrl(), same.getQueueUrl());

        AwsException ex = assertThrows(AwsException.class,
                () -> sqsService.createQueue("padded-size-queue", Map.of("MaximumMessageSize", "2048"), region));
        assertEquals("QueueAlreadyExists", ex.getErrorCode());
    }

    @Test
    void createQueue_recreateWithSameEmptyMaximumMessageSizeIsNotAConflict() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("empty-size-queue", Map.of("MaximumMessageSize", ""), region);

        Queue same = sqsService.createQueue("empty-size-queue", Map.of("MaximumMessageSize", ""), region);
        assertEquals(queue.getQueueUrl(), same.getQueueUrl());

        AwsException ex = assertThrows(AwsException.class,
                () -> sqsService.createQueue("empty-size-queue", Map.of("MaximumMessageSize", "2048"), region));
        assertEquals("QueueAlreadyExists", ex.getErrorCode());
    }

    @Test
    void createQueue_rejectsMaximumMessageSizeOutsideAwsRange() {
        for (String invalid : List.of("1048577", "1023", "0", "-1", "abc")) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> sqsService.createQueue("range-queue-" + invalid,
                            Map.of("MaximumMessageSize", invalid), "eu-west-1"),
                    "MaximumMessageSize " + invalid + " must be rejected");
            assertEquals("InvalidAttributeValue", ex.getErrorCode());
            assertTrue(ex.getMessage().contains("MaximumMessageSize"), ex.getMessage());
        }
    }

    @Test
    void createQueue_acceptsMaximumMessageSizeRangeBounds() {
        String region = "eu-west-1";
        for (String valid : List.of("1024", "1048576")) {
            Queue queue = sqsService.createQueue("bounds-queue-" + valid,
                    Map.of("MaximumMessageSize", valid), region);
            assertEquals(valid,
                    sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("MaximumMessageSize"), region)
                            .get("MaximumMessageSize"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"59", "1209601", "abc", "60.5", "", "-1", " 60", "60 ", "99999999999"})
    void messageRetentionPeriodOutsideAwsRangeIsRejected(String invalid) {
        String region = "eu-west-1";
        AwsException onCreate = assertThrows(AwsException.class,
                () -> sqsService.createQueue("retention-range", Map.of("MessageRetentionPeriod", invalid), region));
        assertEquals("InvalidAttributeValue", onCreate.getErrorCode());
        assertEquals("Invalid value for the parameter MessageRetentionPeriod.", onCreate.getMessage());

        Queue queue = sqsService.createQueue("retention-range", null, region);
        AwsException onSet = assertThrows(AwsException.class,
                () -> sqsService.setQueueAttributes(queue.getQueueUrl(),
                        Map.of("MessageRetentionPeriod", invalid), region));
        assertEquals("InvalidAttributeValue", onSet.getErrorCode());
        assertEquals("Invalid value for the parameter MessageRetentionPeriod.", onSet.getMessage());
        assertEquals("345600", sqsService.getQueueAttributes(queue.getQueueUrl(),
                List.of("MessageRetentionPeriod"), region).get("MessageRetentionPeriod"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"901", "-1", "abc", " 5"})
    void delaySecondsAttributeOutsideAwsRangeIsRejected(String invalid) {
        String region = "eu-west-1";
        AwsException onCreate = assertThrows(AwsException.class,
                () -> sqsService.createQueue("delay-range", Map.of("DelaySeconds", invalid), region));
        assertEquals("InvalidAttributeValue", onCreate.getErrorCode());
        assertEquals("Invalid value for the parameter DelaySeconds.", onCreate.getMessage());

        Queue queue = sqsService.createQueue("delay-range", null, region);
        AwsException onSet = assertThrows(AwsException.class,
                () -> sqsService.setQueueAttributes(queue.getQueueUrl(), Map.of("DelaySeconds", invalid), region));
        assertEquals("InvalidAttributeValue", onSet.getErrorCode());
        assertEquals("Invalid value for the parameter DelaySeconds.", onSet.getMessage());
    }

    @ParameterizedTest
    @CsvSource({
        "VisibilityTimeout,43201", "VisibilityTimeout,-1", "VisibilityTimeout,abc", "VisibilityTimeout,' 5'",
        "ReceiveMessageWaitTimeSeconds,21", "ReceiveMessageWaitTimeSeconds,-1",
        "ReceiveMessageWaitTimeSeconds,abc"})
    void timeoutAttributeOutsideAwsRangeIsRejected(String attribute, String invalid) {
        String region = "eu-west-1";
        AwsException onCreate = assertThrows(AwsException.class,
                () -> sqsService.createQueue("timeout-range", Map.of(attribute, invalid), region));
        assertEquals("InvalidAttributeValue", onCreate.getErrorCode());
        assertEquals("Invalid value for the parameter " + attribute + ".", onCreate.getMessage());

        Queue queue = sqsService.createQueue("timeout-range", null, region);
        AwsException onSet = assertThrows(AwsException.class,
                () -> sqsService.setQueueAttributes(queue.getQueueUrl(), Map.of(attribute, invalid), region));
        assertEquals("InvalidAttributeValue", onSet.getErrorCode());
        assertEquals("Invalid value for the parameter " + attribute + ".", onSet.getMessage());
    }

    @ParameterizedTest
    @CsvSource({"VisibilityTimeout,0", "VisibilityTimeout,43200", "ReceiveMessageWaitTimeSeconds,0",
        "ReceiveMessageWaitTimeSeconds,20"})
    void timeoutAttributeAtAwsBoundIsAccepted(String attribute, String bound) {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("timeout-bound", Map.of(attribute, bound), region);
        sqsService.setQueueAttributes(queue.getQueueUrl(), Map.of(attribute, bound), region);
        assertEquals(bound, sqsService.getQueueAttributes(queue.getQueueUrl(), List.of(attribute), region)
                .get(attribute));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"Statement\":[", "{\"Statement\":[]} {}", " ", "[]", "5", "true"})
    void policyAttributeThatIsNotOneJsonObjectIsRejected(String invalid) {
        String region = "eu-west-1";
        AwsException onCreate = assertThrows(AwsException.class,
                () -> sqsService.createQueue("policy-json", Map.of("Policy", invalid), region));
        assertEquals("InvalidAttributeValue", onCreate.getErrorCode());
        assertEquals("Invalid value for the parameter Policy.", onCreate.getMessage());
        assertThrows(AwsException.class, () -> sqsService.getQueueUrl("policy-json", region));

        String policy = "{ \"Statement\": [] }\n";
        Queue queue = sqsService.createQueue("policy-json", Map.of("Policy", policy), region);
        AwsException onSet = assertThrows(AwsException.class,
                () -> sqsService.setQueueAttributes(queue.getQueueUrl(), Map.of("Policy", invalid), region));
        assertEquals("InvalidAttributeValue", onSet.getErrorCode());
        assertEquals("Invalid value for the parameter Policy.", onSet.getMessage());
        assertEquals(policy, sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("Policy"), region)
                .get("Policy"));
    }

    /**
     * A queue policy keeps each role or user it names by unique id, the IAM User Guide naming "queue-based policies in
     * Amazon SQS": a principal deleted is shown and decided as that id, still after one is created again under its
     * name and after AddPermission rewrites the policy, and a user renamed under its new ARN.
     */
    @Test
    void aQueuePolicyKeepsItsPrincipalsByUniqueId(@TempDir Path tempDir) {
        String region = "us-east-1";
        EmulatorConfig config = StorageFactories.config(tempDir.resolve("iam"), "000000000000");
        IamService iam = new IamService(StorageFactories.open(config, "memory"), config,
                new RegionResolver(region, "000000000000"), clock);
        String roleId = iam.createRole("reader", "/", "{\"Version\":\"2012-10-17\",\"Statement\":[]}", null,
                3600, null).getRoleId();
        iam.createUser("writer", "/");
        String reader = "arn:aws:iam::000000000000:role/reader";
        String writer = "arn:aws:iam::000000000000:user/writer";
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":"
                + "[\"" + reader + "\",\"" + writer + "\"]},\"Action\":\"sqs:SendMessage\",\"Resource\":\"*\"}]}";
        @SuppressWarnings("unchecked")
        Instance<RequestContext> requestContextInstance = mock(Instance.class);
        SqsService service = new SqsService(new InMemoryStorage<>(), 30, 1048576, BASE_URL, clock,
                requestContextInstance, iam);
        String url = service.createQueue("kept", Map.of("Policy", policy), region).getQueueUrl();
        String arn = "arn:aws:sqs:us-east-1:000000000000:kept";

        assertEquals(policy, service.getQueueAttributes(url, List.of("Policy"), region).get("Policy"));

        iam.deleteRole("reader");
        iam.createRole("reader", "/", "{\"Version\":\"2012-10-17\",\"Statement\":[]}", null, 3600, null);
        iam.updateUser("writer", "scribe", "/team/");
        String kept = policy.replace(reader, roleId).replace(writer, "arn:aws:iam::000000000000:user/team/scribe");
        assertEquals(kept, service.getQueueAttributes(url, List.of("Policy"), region).get("Policy"));
        assertEquals(Optional.of(kept), service.findQueuePolicy(arn));

        // Setting another attribute keeps the ids; AddPermission rewrites the policy holding the deleted role's id.
        service.setQueueAttributes(url, Map.of("VisibilityTimeout", "60"), region);
        assertEquals(Optional.of(kept), service.findQueuePolicy(arn));
        service.addPermission(url, "more", List.of("000000000000"), List.of("ReceiveMessage"), region);
        assertTrue(service.findQueuePolicy(arn).orElseThrow().contains("\"" + roleId + "\""));
    }

    @Test
    void policyObjectIsPreservedAndEmptyValueRemovesIt() {
        String region = "eu-west-1";
        String policy = "{ \"Statement\": [] }\n";
        Queue queue = sqsService.createQueue("policy-object-control", Map.of("Policy", ""), region);
        String url = queue.getQueueUrl();

        sqsService.setQueueAttributes(url, Map.of("Policy", policy), region);
        assertEquals(policy, sqsService.getQueueAttributes(url, List.of("Policy"), region).get("Policy"));

        sqsService.setQueueAttributes(url, Map.of("Policy", ""), region);
        assertFalse(sqsService.getQueueAttributes(url, List.of("Policy"), region).containsKey("Policy"));
    }

    @ParameterizedTest
    @ValueSource(ints = {901, -1})
    void sendMessageRejectsDelaySecondsOutsideAwsRange(int delay) {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("delay-send", null, region);
        AwsException e = assertThrows(AwsException.class,
                () -> sqsService.sendMessage(queue.getQueueUrl(), "x", delay, region));
        assertEquals("InvalidParameterValue", e.getErrorCode());
        assertEquals("Value " + delay + " for parameter DelaySeconds is invalid. Reason: Must be >= 0 and <= 900.",
                e.getMessage());
    }

    @Test
    void delaySecondsAcceptsAwsRangeBounds() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("delay-bounds", Map.of("DelaySeconds", "900"), region);
        sqsService.setQueueAttributes(queue.getQueueUrl(), Map.of("DelaySeconds", "0"), region);
        sqsService.sendMessage(queue.getQueueUrl(), "x", 0, region);
        sqsService.sendMessage(queue.getQueueUrl(), "x", 900, region);
    }

    static String invalidBodyCharacter(String hex) {
        return "Invalid binary character '#x" + hex + "' was found in the message body, the set of allowed characters "
                + "is #x9 | #xA | #xD | [#x20-#xD7FF] | [#xE000-#xFFFD] | [#x10000-#x10FFFF].";
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "1", "8", "B", "1F", "D800", "DC00", "FFFE", "FFFF"})
    void sendMessageRefusesABodyCharacterOutsideTheAllowedSet(String hex) {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("body-characters", null, region);
        String body = "a" + (char) Integer.parseInt(hex, 16) + "b";
        AwsException e = assertThrows(AwsException.class,
                () -> sqsService.sendMessage(queue.getQueueUrl(), body, null, region));
        assertEquals("InvalidMessageContents", e.getErrorCode());
        assertEquals(invalidBodyCharacter(hex), e.getMessage());
        assertTrue(sqsService.receiveMessage(queue.getQueueUrl(), 1, 0, 0, region).isEmpty());
    }

    @Test
    void sendMessageNamesTheFirstBodyCharacterOutsideTheAllowedSet() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("body-first-character", null, region);
        AwsException e = assertThrows(AwsException.class,
                () -> sqsService.sendMessage(queue.getQueueUrl(), "a\u0002\u0001", null, region));
        assertEquals(invalidBodyCharacter("2"), e.getMessage());
    }

    @Test
    void sendMessageAcceptsEveryAllowedBodyCharacterRange() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("body-allowed-characters", null, region);
        String body = "\t\n\r \u007f\u0085\ud7ff\ue000\ufffd" + Character.toString(0x10000) + Character.toString(0x10FFFF);
        sqsService.sendMessage(queue.getQueueUrl(), body, null, region);
        assertEquals(body, sqsService.receiveMessage(queue.getQueueUrl(), 1, 0, 0, region).getFirst().getBody());
    }

    @Test
    void sendMessageChecksTheSizeBeforeTheBodyCharacters() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("body-characters-size",
                Map.of("MaximumMessageSize", "1024"), region);
        AwsException e = assertThrows(AwsException.class,
                () -> sqsService.sendMessage(queue.getQueueUrl(), "\u0001" + "b".repeat(2000), null, region));
        assertEquals("One or more parameters are invalid. Reason: Message must be shorter than 1024 bytes.",
                e.getMessage());
    }

    @Test
    void sendMessageChecksTheBodyCharactersBeforeDelaySeconds() {
        String region = "eu-west-1";
        Queue standard = sqsService.createQueue("body-characters-delay", null, region);
        AwsException e = assertThrows(AwsException.class,
                () -> sqsService.sendMessage(standard.getQueueUrl(), "a\u0001", 1000, region));
        assertEquals("InvalidMessageContents", e.getErrorCode());

        Queue fifo = SqsFifoQueues.create(sqsService, "body-characters-delay.fifo", region);
        e = assertThrows(AwsException.class,
                () -> sqsService.sendMessage(fifo.getQueueUrl(), "a\u0001", 5, "g", "d", region));
        assertEquals("InvalidMessageContents", e.getErrorCode());
    }

    @ParameterizedTest
    @CsvSource({"60, 60", "1209600, 1209600", "060, 60", "+60, 60"})
    void messageRetentionPeriodIsStoredInCanonicalForm(String value, String stored) {
        String region = "eu-west-1";
        Queue created = sqsService.createQueue("retention-created", Map.of("MessageRetentionPeriod", value), region);
        assertEquals(stored, sqsService.getQueueAttributes(created.getQueueUrl(),
                List.of("MessageRetentionPeriod"), region).get("MessageRetentionPeriod"));

        Queue updated = sqsService.createQueue("retention-updated", null, region);
        sqsService.setQueueAttributes(updated.getQueueUrl(), Map.of("MessageRetentionPeriod", value), region);
        assertEquals(stored, sqsService.getQueueAttributes(updated.getQueueUrl(),
                List.of("MessageRetentionPeriod"), region).get("MessageRetentionPeriod"));
    }

    @Test
    void redrivePolicyIsStoredAsCompactJson() {
        String region = "eu-west-1";
        Queue dlq = sqsService.createQueue("redrive-compact-dlq", null, region);
        String dlqArn = sqsService.getQueueAttributes(dlq.getQueueUrl(), List.of("QueueArn"), region).get("QueueArn");
        String spaced = "{\n  \"deadLetterTargetArn\": \"" + dlqArn + "\",\n  \"maxReceiveCount\": 3\n}\n";

        assertRedrivePolicyReadsBack(spaced, storedRedrivePolicy(dlqArn, 3), region);
    }

    @Test
    void redriveAllowPolicyIsStoredAsCompactJson() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("redrive-allow-compact", null, region);
        sqsService.setQueueAttributes(queue.getQueueUrl(),
                Map.of("RedriveAllowPolicy", "{ \"redrivePermission\": \"allowAll\" }\n"), region);
        assertEquals("{\"redrivePermission\":\"allowAll\"}", sqsService.getQueueAttributes(queue.getQueueUrl(),
                List.of("RedriveAllowPolicy"), region).get("RedriveAllowPolicy"));
    }

    @Test
    void createQueue_recreateWithSameRedrivePolicyInOtherWhitespaceIsNotAConflict() {
        String region = "eu-west-1";
        Queue dlq = sqsService.createQueue("redrive-recreate-dlq", null, region);
        String dlqArn = sqsService.getQueueAttributes(dlq.getQueueUrl(), List.of("QueueArn"), region).get("QueueArn");
        String compact = storedRedrivePolicy(dlqArn, 3);
        Queue queue = sqsService.createQueue("redrive-recreate", Map.of("RedrivePolicy", compact), region);

        Queue same = sqsService.createQueue("redrive-recreate", Map.of("RedrivePolicy", compact + "\n"), region);
        assertEquals(queue.getQueueUrl(), same.getQueueUrl());
    }

    @Test
    void createQueue_recreateMatchesASavedNonCompactRedrivePolicy() {
        String region = "eu-west-1";
        InMemoryStorage<String, Queue> store = new InMemoryStorage<>();
        SqsService original = new SqsService(store, 30, 1048576, BASE_URL, clock);
        Queue dlq = original.createQueue("saved-redrive-dlq", null, region);
        String dlqArn = original.getQueueAttributes(dlq.getQueueUrl(), List.of("QueueArn"), region).get("QueueArn");
        String policy = storedRedrivePolicy(dlqArn, 3) + "\n";
        Queue queue = original.createQueue("saved-redrive", Map.of("RedrivePolicy", policy), region);

        // A queue persisted by a build that stored the policy as sent, whitespace included.
        SqsService service = reopenWithStoredAttributes(store, "saved-redrive",
                attributes -> attributes.put("RedrivePolicy", policy));

        Queue same = service.createQueue("saved-redrive", Map.of("RedrivePolicy", policy), region);
        assertEquals(queue.getQueueUrl(), same.getQueueUrl(),
                "Resending the original CreateQueue request must not conflict with the saved queue");
    }

    @Test
    void createQueue_acceptsTheAwsCeilingWhenTheConfiguredMaximumIsLower() {
        String region = "eu-west-1";
        SqsService service = new SqsService(new InMemoryStorage<>(), 30, 131072, BASE_URL, clock);

        Queue defaulted = service.createQueue("lowered-config-default-queue", null, region);
        assertEquals("131072",
                service.getQueueAttributes(defaulted.getQueueUrl(), List.of("MaximumMessageSize"), region)
                        .get("MaximumMessageSize"),
                "The configured maximum is what a new queue defaults to");

        Queue raised = service.createQueue("lowered-config-raised-queue",
                Map.of("MaximumMessageSize", "1048576"), region);
        assertEquals("1048576",
                service.getQueueAttributes(raised.getQueueUrl(), List.of("MaximumMessageSize"), region)
                        .get("MaximumMessageSize"),
                "Lowering the configured maximum moves the default, not the ceiling AWS accepts");
        assertDoesNotThrow(
                () -> service.sendMessage(raised.getQueueUrl(), "x".repeat(1_000_000), 0, region),
                "The accepted ceiling and the enforced ceiling have to agree");
    }

    @Test
    void getQueueAttributes_clampsAStoredMaximumMessageSizeAboveTheCeiling() {
        String region = "us-east-1";
        InMemoryStorage<String, Queue> store = new InMemoryStorage<>();
        Queue queue = new SqsService(store, 30, 1048576, BASE_URL, clock)
                .createQueue("legacy-size-queue", null, region);

        // A queue persisted by a build that allowed 2 MB, which no validation path can produce.
        SqsService service = reopenWithStoredAttributes(store, "legacy-size-queue",
                attributes -> attributes.put("MaximumMessageSize", "2097152"));

        assertEquals("1048576",
                service.getQueueAttributes(queue.getQueueUrl(), List.of("MaximumMessageSize"), region)
                        .get("MaximumMessageSize"),
                "A stored value above the ceiling must be reported as the size actually enforced");
        AwsException ex = assertThrows(AwsException.class,
                () -> service.sendMessage(queue.getQueueUrl(), "x".repeat(1_200_000), 0, region),
                "The reported size and the enforced size have to agree");
        assertTrue(ex.getMessage().contains("1048576"), ex.getMessage());
    }

    /** Edits the attributes saved for a queue, as another build could have left them, and reopens the service on the store. */
    private SqsService reopenWithStoredAttributes(InMemoryStorage<String, Queue> store, String queueName,
                                                  Consumer<Map<String, String>> edit) {
        String storageKey = store.keys().stream()
                .filter(key -> key.endsWith("/" + queueName))
                .findFirst().orElseThrow();
        Queue stored = store.get(storageKey).orElseThrow();
        edit.accept(stored.getAttributes());
        store.put(storageKey, stored);
        return new SqsService(store, 30, 1048576, BASE_URL, clock);
    }

    @Test
    void setQueueAttributes_rejectsMaximumMessageSizeOutsideAwsRange() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("set-range-queue", null, region);

        AwsException ex = assertThrows(AwsException.class,
                () -> sqsService.setQueueAttributes(queue.getQueueUrl(),
                        Map.of("MaximumMessageSize", "1048577"), region));
        assertEquals("InvalidAttributeValue", ex.getErrorCode());
        assertEquals("1048576",
                sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("MaximumMessageSize"), region)
                        .get("MaximumMessageSize"),
                "A rejected SetQueueAttributes must leave the stored value untouched");
    }

    @Test
    void setQueueAttributes_acceptsMaximumMessageSizeWithinAwsRange() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("set-valid-range-queue", null, region);
        sqsService.setQueueAttributes(queue.getQueueUrl(),
                Map.of("MaximumMessageSize", "2048"), region);

        assertEquals("2048",
                sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("MaximumMessageSize"), region)
                        .get("MaximumMessageSize"));
        AwsException ex = assertThrows(AwsException.class,
                () -> sqsService.sendMessage(queue.getQueueUrl(), "x".repeat(3000), 0, region));
        assertTrue(ex.getMessage().contains("2048"), ex.getMessage());
    }

    @Test
    void createQueueWithTags_tagsReturnedByListQueueTags() {
        // Regression test for https://github.com/floci-io/floci/issues/699
        // Tags supplied at CreateQueue time must be visible via ListQueueTags.
        Map<String, String> tags = Map.of("k1", "v1", "k2", "v2");
        Queue queue = sqsService.createQueue("tagged-queue", null, tags, "us-east-1");
        String queueUrl = queue.getQueueUrl();

        Map<String, String> returned = sqsService.listQueueTags(queueUrl, "us-east-1");
        assertEquals(2, returned.size(), "ListQueueTags must return all tags set during CreateQueue");
        assertEquals("v1", returned.get("k1"));
        assertEquals("v2", returned.get("k2"));
    }

    @Test
    void deleteQueue() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("test-queue", null, region);
        sqsService.deleteQueue(queue.getQueueUrl(), region);
        assertThrows(AwsException.class, () ->
                sqsService.getQueueUrl("test-queue", region));
    }

    @Test
    void deleteQueueNotFound() {
        assertThrows(AwsException.class, () ->
                sqsService.deleteQueue(BASE_URL + "/000000000000/nonexistent", "eu-west-1"));
    }

    @Test
    void listQueues() {
        String region = "eu-west-1";
        sqsService.createQueue("alpha-queue", null, region);
        sqsService.createQueue("beta-queue", null, region);
        sqsService.createQueue("alpha-other", null, region);

        List<Queue> all = sqsService.listQueues(null, region);
        assertEquals(3, all.size());

        List<Queue> alpha = sqsService.listQueues("alpha", region);
        assertEquals(2, alpha.size());
    }

    @Test
    void listQueuesPagesEveryQueueExactlyOnce() {
        String region = "eu-west-1";
        sqsService.createQueue("page-c", null, region);
        sqsService.createQueue("page-a", null, region);
        sqsService.createQueue("page-b", null, region);

        List<String> names = new ArrayList<>();
        String token = null;
        int pages = 0;
        do {
            PaginatedResult<Queue> page = sqsService.listQueues(null, 1, token, region);
            assertEquals(1, page.items().size());
            names.add(page.items().getFirst().getQueueName());
            token = page.nextToken();
            pages++;
        } while (token != null);

        assertEquals(3, pages);
        assertEquals(List.of("page-a", "page-b", "page-c"), names);
    }

    @Test
    void listDeadLetterSourceQueuesPagesInNameOrder() {
        String region = "eu-west-1";
        sqsService.createQueue("dlq-target", null, region);
        String redrive = "{\"deadLetterTargetArn\":\"" + "arn:aws:sqs:eu-west-1:000000000000:dlq-target"
                + "\",\"maxReceiveCount\":\"2\"}";
        sqsService.createQueue("src-b", Map.of("RedrivePolicy", redrive), region);
        sqsService.createQueue("src-a", Map.of("RedrivePolicy", redrive), region);
        String dlqUrl = BASE_URL + "/000000000000/dlq-target";

        PaginatedResult<String> first = sqsService.listDeadLetterSourceQueues(dlqUrl, 1, null, region);
        assertEquals(List.of(BASE_URL + "/000000000000/src-a"), first.items());
        assertNotNull(first.nextToken());
        PaginatedResult<String> second =
                sqsService.listDeadLetterSourceQueues(dlqUrl, 1, first.nextToken(), region);
        assertEquals(List.of(BASE_URL + "/000000000000/src-b"), second.items());
        assertNull(second.nextToken());
        assertNull(sqsService.listDeadLetterSourceQueues(dlqUrl, null, null, region).nextToken());
    }

    @Test
    void listDeadLetterSourceQueuesRefusesATokenIssuedForAnotherQueue() {
        String region = "eu-west-1";
        for (String target : List.of("dlq-one", "dlq-two")) {
            sqsService.createQueue(target, null, region);
            String redrive = "{\"deadLetterTargetArn\":\"arn:aws:sqs:eu-west-1:000000000000:" + target
                    + "\",\"maxReceiveCount\":\"2\"}";
            sqsService.createQueue("src-" + target + "-a", Map.of("RedrivePolicy", redrive), region);
            sqsService.createQueue("src-" + target + "-b", Map.of("RedrivePolicy", redrive), region);
        }
        String token = sqsService.listDeadLetterSourceQueues(BASE_URL + "/000000000000/dlq-one", 1, null, region)
                .nextToken();

        AwsException refused = assertThrows(AwsException.class, () -> sqsService.listDeadLetterSourceQueues(
                BASE_URL + "/000000000000/dlq-two", 1, token, region));
        assertEquals("InvalidParameterValue", refused.getErrorCode());
    }

    @Test
    void listQueuesOmitsNextTokenOnLastPage() {
        String region = "eu-west-1";
        sqsService.createQueue("last-a", null, region);
        sqsService.createQueue("last-b", null, region);

        PaginatedResult<Queue> first = sqsService.listQueues(null, 1, null, region);
        assertNotNull(first.nextToken());
        PaginatedResult<Queue> second = sqsService.listQueues(null, 1, first.nextToken(), region);
        assertEquals("last-b", second.items().getFirst().getQueueName());
        assertNull(second.nextToken());

        assertNull(sqsService.listQueues(null, 2, null, region).nextToken());
    }

    @Test
    void listQueuesWithoutMaxResultsNeverReturnsNextToken() {
        String region = "eu-west-1";
        sqsService.createQueue("nomax-a", null, region);
        sqsService.createQueue("nomax-b", null, region);

        PaginatedResult<Queue> page = sqsService.listQueues(null, null, null, region);
        assertEquals(2, page.items().size());
        assertNull(page.nextToken());
    }

    @Test
    void listQueuesResumesAfterCursorQueueIsDeleted() {
        String region = "eu-west-1";
        sqsService.createQueue("gone-a", null, region);
        Queue cursorQueue = sqsService.createQueue("gone-b", null, region);
        sqsService.createQueue("gone-c", null, region);
        sqsService.createQueue("gone-d", null, region);

        PaginatedResult<Queue> first = sqsService.listQueues(null, 2, null, region);
        assertEquals(List.of("gone-a", "gone-b"), first.items().stream().map(Queue::getQueueName).toList());

        sqsService.deleteQueue(cursorQueue.getQueueUrl(), region);

        PaginatedResult<Queue> second = sqsService.listQueues(null, 2, first.nextToken(), region);
        assertEquals(List.of("gone-c", "gone-d"), second.items().stream().map(Queue::getQueueName).toList());
        assertNull(second.nextToken());
    }

    @Test
    void listQueuesWithoutMaxResultsCapsAtOneThousand() {
        String region = "eu-west-1";
        for (int i = 0; i < 1001; i++) {
            sqsService.createQueue(String.format("cap-%04d", i), null, region);
        }

        PaginatedResult<Queue> page = sqsService.listQueues(null, null, null, region);

        assertEquals(1000, page.items().size());
        assertEquals("cap-0000", page.items().getFirst().getQueueName());
        assertEquals("cap-0999", page.items().getLast().getQueueName());
        assertNull(page.nextToken());
    }

    @Test
    void listQueuesPagesWithinPrefix() {
        String region = "eu-west-1";
        sqsService.createQueue("pfx-one", null, region);
        sqsService.createQueue("other-queue", null, region);
        sqsService.createQueue("pfx-two", null, region);

        PaginatedResult<Queue> first = sqsService.listQueues("pfx-", 1, null, region);
        PaginatedResult<Queue> second = sqsService.listQueues("pfx-", 1, first.nextToken(), region);

        assertEquals("pfx-one", first.items().getFirst().getQueueName());
        assertEquals("pfx-two", second.items().getFirst().getQueueName());
        assertNull(second.nextToken());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 1001})
    void listQueuesRejectsOutOfRangeMaxResults(int maxResults) {
        AwsException e = assertThrows(AwsException.class,
                () -> sqsService.listQueues(null, maxResults, null, "eu-west-1"));
        assertEquals("InvalidParameterValue", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-token!", "Z2FyYmFnZQ"})
    void listQueuesRejectsInvalidNextToken(String token) {
        sqsService.createQueue("token-queue", null, "eu-west-1");
        AwsException e = assertThrows(AwsException.class,
                () -> sqsService.listQueues(null, 1, token, "eu-west-1"));
        assertEquals("InvalidParameterValue", e.getErrorCode());
    }

    @Test
    void getQueueUrl() {
        String region = "eu-west-1";
        sqsService.createQueue("my-queue", null, region);
        String url = sqsService.getQueueUrl("my-queue", region);
        assertEquals(BASE_URL + "/000000000000/my-queue", url);
    }

    private SqsService serviceWithStrategy(StorageBackend<String, Queue> store, RegionResolver resolver,
                                           EndpointStrategy strategy) {
        return new SqsService(store, null, null, null, 30, 1048576, BASE_URL, resolver, false, null, clock,
                ReceiptHandle.DEFAULT_SECRET, null, null, strategy);
    }

    private SqsService awsService() {
        return serviceWithStrategy(new InMemoryStorage<>(), new RegionResolver("us-east-1", "000000000000"),
                EndpointStrategy.AWS);
    }

    @Test
    void defaultFlociStrategyReturnsTheEmulatorUrlForm() {
        String region = "eu-west-1";
        sqsService.createQueue("path-queue", null, region);
        sqsService.createQueue("path-source", Map.of("RedrivePolicy",
                "{\"deadLetterTargetArn\":\"arn:aws:sqs:eu-west-1:000000000000:path-queue\",\"maxReceiveCount\":\"3\"}"),
                region);

        assertEquals(BASE_URL + "/000000000000/path-queue",
                sqsService.createQueue("path-queue", null, region).getQueueUrl());
        assertEquals(BASE_URL + "/000000000000/path-queue", sqsService.getQueueUrl("path-queue", region));
        assertEquals(List.of(BASE_URL + "/000000000000/path-queue", BASE_URL + "/000000000000/path-source"),
                sqsService.listQueues(null, region).stream().map(Queue::getQueueUrl).sorted().toList());
        assertEquals(List.of(BASE_URL + "/000000000000/path-source"),
                sqsService.listDeadLetterSourceQueues(BASE_URL + "/000000000000/path-queue", region));
    }

    @Test
    void awsStrategyReturnsTheAwsUrlForm() {
        SqsService service = awsService();
        String region = "eu-west-1";

        assertEquals("https://sqs.eu-west-1.amazonaws.com/000000000000/std-queue",
                service.createQueue("std-queue", null, region).getQueueUrl());
        assertEquals("https://sqs.eu-west-1.amazonaws.com/000000000000/std-queue",
                service.getQueueUrl("std-queue", region));
    }

    @Test
    void awsStrategyListQueuesReturnsAwsUrls() {
        SqsService service = awsService();
        String region = "us-west-2";
        service.createQueue("listed-queue", null, region);

        List<Queue> queues = service.listQueues(null, region);
        assertEquals(1, queues.size());
        assertEquals("https://sqs.us-west-2.amazonaws.com/000000000000/listed-queue",
                queues.getFirst().getQueueUrl());
    }

    @Test
    void awsStrategyCarriesThePartitionDnsSuffix() {
        SqsService service = awsService();
        assertEquals("https://sqs.cn-north-1.amazonaws.com.cn/000000000000/cn-queue",
                service.createQueue("cn-queue", null, "cn-north-1").getQueueUrl());
        service.createQueue("gov-queue", null, "us-gov-west-1");
        assertEquals("https://sqs.us-gov-west-1.amazonaws.com/000000000000/gov-queue",
                service.getQueueUrl("gov-queue", "us-gov-west-1"));
    }

    @Test
    void awsStrategyCreateQueueForAnExistingQueueReturnsTheAwsUrl() {
        SqsService service = awsService();
        String region = "eu-west-1";
        service.createQueue("again", null, region);
        assertEquals("https://sqs.eu-west-1.amazonaws.com/000000000000/again",
                service.createQueue("again", null, region).getQueueUrl());
    }

    @Test
    void awsStrategyListDeadLetterSourceQueuesReturnsAwsUrls() {
        SqsService service = awsService();
        String region = "eu-west-1";
        service.createQueue("dlq", null, region);
        service.createQueue("source", Map.of("RedrivePolicy",
                "{\"deadLetterTargetArn\":\"arn:aws:sqs:eu-west-1:000000000000:dlq\",\"maxReceiveCount\":\"3\"}"),
                region);

        assertEquals(List.of("https://sqs.eu-west-1.amazonaws.com/000000000000/source"),
                service.listDeadLetterSourceQueues(BASE_URL + "/000000000000/dlq", region));
    }

    @Test
    void awsStrategyUsesTheQueueOwnerAccount() {
        SqsService service = serviceWithStrategy(new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "111122223333"), EndpointStrategy.AWS);

        assertEquals("https://sqs.ap-southeast-2.amazonaws.com/111122223333/owned",
                service.createQueue("owned", null, "ap-southeast-2").getQueueUrl());
    }

    @ParameterizedTest
    @EnumSource(EndpointStrategy.class)
    void everyAcceptedQueueUrlFormResolvesUnderEitherStrategy(EndpointStrategy strategy) {
        SqsService service = serviceWithStrategy(new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"), strategy);
        String region = "eu-west-1";
        String url = service.createQueue("round-trip", null, region).getQueueUrl();

        for (String input : List.of(url, BASE_URL + "/000000000000/round-trip",
                "https://sqs.eu-west-1.amazonaws.com/000000000000/round-trip",
                "http://localhost.localstack.cloud:4566/000000000000/round-trip", "round-trip")) {
            assertEquals("arn:aws:sqs:eu-west-1:000000000000:round-trip",
                    service.getQueueAttributes(input, List.of("QueueArn"), region).get("QueueArn"), input);
        }
        service.sendMessage(url, "hello", 0, region);
        assertEquals(1, service.receiveMessage(
                "https://sqs.eu-west-1.amazonaws.com/000000000000/round-trip", 1, 30, 0, region).size());
    }

    @ParameterizedTest
    @CsvSource({
            "FLOCI, http://localhost:4566/000000000000/legacy-queue",
            "AWS, https://sqs.eu-west-1.amazonaws.com/000000000000/legacy-queue"
    })
    void storedQueuesAreReportedInTheCurrentForm(EndpointStrategy strategy, String expectedUrl) {
        String region = "eu-west-1";
        InMemoryStorage<String, Queue> store = new InMemoryStorage<>();
        Queue legacy = new Queue("legacy-queue", "http://old-host:4566/000000000000/legacy-queue");
        legacy.setAccountId("000000000000");
        store.put(region + "::/000000000000/legacy-queue", legacy);
        SqsService service = serviceWithStrategy(store, new RegionResolver("us-east-1", "000000000000"), strategy);

        assertEquals(expectedUrl, service.listQueues(null, region).getFirst().getQueueUrl());
        assertEquals(expectedUrl, service.getQueueUrl("legacy-queue", region));
    }

    @Test
    void aBaseUrlPathKeepsTheSameQueueAcrossAStrategySwitch() {
        String region = "eu-west-1";
        String prefixedBase = "http://localhost:4566/sqs";
        RegionResolver resolver = new RegionResolver("us-east-1", "000000000000");
        InMemoryStorage<String, Queue> store = new InMemoryStorage<>();
        SqsService floci = new SqsService(store, null, null, null, 30, 1048576, prefixedBase, resolver, false,
                null, clock, ReceiptHandle.DEFAULT_SECRET, null, null, EndpointStrategy.FLOCI);
        assertEquals(prefixedBase + "/000000000000/kept", floci.createQueue("kept", null, region).getQueueUrl());

        SqsService aws = new SqsService(store, null, null, null, 30, 1048576, prefixedBase, resolver, false,
                null, clock, ReceiptHandle.DEFAULT_SECRET, null, null, EndpointStrategy.AWS);
        String awsUrl = "https://sqs.eu-west-1.amazonaws.com/000000000000/kept";
        assertEquals(awsUrl, aws.getQueueUrl("kept", region));
        assertEquals(awsUrl, aws.createQueue("kept", null, region).getQueueUrl());
        assertEquals(1, aws.listQueues(null, region).size());
    }

    @Test
    void aQueueStoredUnderABaseUrlPathIsRekeyedByAccountAndName() {
        String region = "eu-west-1";
        AccountAwareStorageBackend<Queue> store = AccountAwareStorageBackend.inMemory("000000000000");
        store.putForAccount("000000000000", region + "::/sqs/000000000000/prefixed",
                prefixedQueue("000000000000", "prefixed"));

        SqsService service = serviceWithStrategy(store, new RegionResolver("us-east-1", "000000000000"),
                EndpointStrategy.FLOCI);

        assertEquals(List.of("000000000000/" + region + "::/000000000000/prefixed"),
                List.copyOf(store.scanAllAccountsWithRawKeys().keySet()));
        assertEquals(BASE_URL + "/000000000000/prefixed", service.getQueueUrl("prefixed", region));
    }

    @Test
    void anUnprefixedLegacyEntryMovesToTheAccountInItsQueuePath() {
        String region = "eu-west-1";
        InMemoryStorage<String, Queue> raw = new InMemoryStorage<>();
        Queue stored = prefixedQueue("111111111111", "legacy");
        raw.put(region + "::/sqs/111111111111/legacy", stored);
        AccountAwareStorageBackend<Queue> store = new AccountAwareStorageBackend<>(raw, null, "000000000000");

        serviceWithStrategy(store, new RegionResolver("us-east-1", "000000000000"), EndpointStrategy.FLOCI);

        assertEquals(List.of("111111111111/" + region + "::/111111111111/legacy"),
                List.copyOf(store.scanAllAccountsWithRawKeys().keySet()));
        assertEquals(Optional.of(stored), store.getForAccount("111111111111", region + "::/111111111111/legacy"));
    }

    @Test
    void anEntryWhoseDestinationHoldsADifferentValueStaysInPlace() {
        String region = "eu-west-1";
        AccountAwareStorageBackend<Queue> store = AccountAwareStorageBackend.inMemory("000000000000");
        Queue current = prefixedQueue("000000000000", "kept");
        Queue older = prefixedQueue("000000000000", "kept");
        older.setAttributes(Map.of("VisibilityTimeout", "99"));
        store.putForAccount("000000000000", region + "::/000000000000/kept", current);
        store.putForAccount("000000000000", region + "::/sqs/000000000000/kept", older);

        serviceWithStrategy(store, new RegionResolver("us-east-1", "000000000000"), EndpointStrategy.FLOCI);

        assertEquals(Optional.of(current), store.getForAccount("000000000000", region + "::/000000000000/kept"));
        assertEquals(Optional.of(older), store.getForAccount("000000000000", region + "::/sqs/000000000000/kept"));
    }

    @Test
    void anEntryWhoseDestinationHoldsTheSameValueIsRemoved() {
        String region = "eu-west-1";
        AccountAwareStorageBackend<Queue> store = AccountAwareStorageBackend.inMemory("000000000000");
        store.putForAccount("000000000000", region + "::/000000000000/kept", prefixedQueue("000000000000", "kept"));
        store.putForAccount("000000000000", region + "::/sqs/000000000000/kept", prefixedQueue("000000000000", "kept"));

        serviceWithStrategy(store, new RegionResolver("us-east-1", "000000000000"), EndpointStrategy.FLOCI);

        assertEquals(List.of("000000000000/" + region + "::/000000000000/kept"),
                List.copyOf(store.scanAllAccountsWithRawKeys().keySet()));
    }

    @Test
    void getQueueAttributes_queueStoredWithoutAnAccountPrefix_isMovedToItsAccountAndFound() {
        String region = "eu-west-1";
        InMemoryStorage<String, Queue> raw = new InMemoryStorage<>();
        raw.put(region + "::/000000000000/legacy", prefixedQueue("000000000000", "legacy"));
        SqsService service = serviceWithStrategy(new AccountAwareStorageBackend<>(raw, null, "000000000000"),
                new RegionResolver("us-east-1", "000000000000"), EndpointStrategy.FLOCI);

        Map<String, String> attributes = service.getQueueAttributes(
                BASE_URL + "/000000000000/legacy", List.of("QueueArn"), region);

        assertEquals("arn:aws:sqs:eu-west-1:000000000000:legacy", attributes.get("QueueArn"));
        assertEquals(List.of("000000000000/" + region + "::/000000000000/legacy"), List.copyOf(raw.keys()));
    }

    @Test
    void getQueueAttributes_queueStoredWithoutAnAccountPrefixForAnotherAccount_isMovedToThatAccount() {
        String region = "eu-west-1";
        InMemoryStorage<String, Queue> raw = new InMemoryStorage<>();
        raw.put(region + "::/111111111111/legacy", prefixedQueue("111111111111", "legacy"));
        SqsService service = serviceWithStrategy(new AccountAwareStorageBackend<>(raw, null, "000000000000"),
                new RegionResolver("us-east-1", "000000000000"), EndpointStrategy.FLOCI);

        Map<String, String> attributes = service.getQueueAttributes(
                BASE_URL + "/111111111111/legacy", List.of("QueueArn"), region);

        assertEquals("arn:aws:sqs:eu-west-1:111111111111:legacy", attributes.get("QueueArn"));
        assertEquals(List.of("111111111111/" + region + "::/111111111111/legacy"), List.copyOf(raw.keys()));
    }

    @Test
    void receiveMessage_messagesStoredWithoutAnAccountPrefix_areReceived() {
        String region = "eu-west-1";
        InMemoryStorage<String, Queue> rawQueues = new InMemoryStorage<>();
        rawQueues.put(region + "::/000000000000/legacy", prefixedQueue("000000000000", "legacy"));
        InMemoryStorage<String, List<Message>> rawMessages = new InMemoryStorage<>();
        rawMessages.put(region + "::/000000000000/legacy", new ArrayList<>(List.of(new Message("stored before"))));
        SqsService service = new SqsService(new AccountAwareStorageBackend<>(rawQueues, null, "000000000000"),
                new AccountAwareStorageBackend<>(rawMessages, null, "000000000000"), null, null, 30, 1048576,
                BASE_URL, new RegionResolver("us-east-1", "000000000000"), false, null, clock,
                ReceiptHandle.DEFAULT_SECRET, null, null, EndpointStrategy.FLOCI);

        List<Message> received = service.receiveMessage(BASE_URL + "/000000000000/legacy", 10, 30, 0, region);

        assertEquals(List.of("stored before"), received.stream().map(Message::getBody).toList());
    }

    @Test
    void messageOperations_queueStoredWithoutAnAccountPrefix_findTheQueue() {
        String region = "eu-west-1";
        InMemoryStorage<String, Queue> raw = new InMemoryStorage<>();
        raw.put(region + "::/000000000000/legacy", prefixedQueue("000000000000", "legacy"));
        SqsService service = serviceWithStrategy(new AccountAwareStorageBackend<>(raw, null, "000000000000"),
                new RegionResolver("us-east-1", "000000000000"), EndpointStrategy.FLOCI);
        String queueUrl = BASE_URL + "/000000000000/legacy";

        service.sendMessage(queueUrl, "hello", 0, region);
        Message received = service.receiveMessage(queueUrl, 1, 30, 0, region).getFirst();
        service.changeMessageVisibility(queueUrl, received.getReceiptHandle(), 0, region);
        Message receivedAgain = service.receiveMessage(queueUrl, 1, 30, 0, region).getFirst();
        service.deleteMessage(queueUrl, receivedAgain.getReceiptHandle(), region);

        assertEquals("hello", receivedAgain.getBody());
        assertTrue(service.receiveMessage(queueUrl, 1, 0, 0, region).isEmpty());
    }

    private static Queue prefixedQueue(String accountId, String name) {
        Queue queue = new Queue(name, "http://localhost:4566/sqs/" + accountId + "/" + name);
        queue.setAccountId(accountId);
        queue.setCreatedTimestamp(Instant.EPOCH);
        queue.setLastModifiedTimestamp(Instant.EPOCH);
        return queue;
    }

    @Test
    void getQueueUrlNotFound() {
        assertThrows(AwsException.class, () ->
                sqsService.getQueueUrl("nonexistent", "eu-west-1"));
    }

    @Test
    void sendAndReceiveMessage() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("test-queue", null, region);
        Message sent = sqsService.sendMessage(queue.getQueueUrl(), "Hello World", 0, region);
        assertNotNull(sent.getMessageId());
        assertNotNull(sent.getMd5OfBody());

        List<Message> received = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, "eu-west-1");
        assertEquals(1, received.size());
        assertEquals("Hello World", received.getFirst().getBody());
        assertNotNull(received.getFirst().getReceiptHandle());
        assertEquals(1, received.getFirst().getReceiveCount());
    }

    @Test
    void receiveMessageReturnsEmptyWhenNoMessages() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("empty-queue", null, region);
        List<Message> received = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region);
        assertTrue(received.isEmpty());
    }

    @Test
    void messageBecomesInvisibleAfterReceive() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("test-queue", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg1", 0, region);

        // First receive should get the message
        List<Message> first = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region);
        assertEquals(1, first.size());

        // Second receive should get nothing (message is invisible)
        List<Message> second = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region);
        assertTrue(second.isEmpty());
    }

    @Test
    void deleteMessage() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("test-queue", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "to-delete", 0, region);

        List<Message> received = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region);
        sqsService.deleteMessage(queue.getQueueUrl(), received.getFirst().getReceiptHandle(), region);

        // Message should be permanently gone; even after visibility would expire
        // it shouldn't reappear
        List<Message> afterDelete = sqsService.receiveMessage(queue.getQueueUrl(), 1, 0, 0, region);
        assertTrue(afterDelete.isEmpty());
    }

    @Test
    void deleteMessageInvalidHandle() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("test-queue", null, "eu-west-1");
        assertThrows(AwsException.class, () ->
                sqsService.deleteMessage(queue.getQueueUrl(), "invalid-handle", region));
    }

    @Test
    void sendMessageToNonExistentQueue() {
        assertThrows(AwsException.class, () ->
                sqsService.sendMessage(BASE_URL + "/000000000000/nonexistent", "msg", 0, "eu-west-1"));
    }

    @Test
    void receiveMultipleMessages() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("test-queue", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg1", 0, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg2", 0, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg3", 0, region);

        List<Message> received = sqsService.receiveMessage(queue.getQueueUrl(), 3, 30, 0, region);
        assertEquals(3, received.size());
    }

    @Test
    void purgeQueue() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("test-queue", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg1", 0, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg2", 0, region);

        sqsService.purgeQueue(queue.getQueueUrl(), region);

        List<Message> received = sqsService.receiveMessage(queue.getQueueUrl(), 10, 30, 0, region);
        assertTrue(received.isEmpty());
    }

    @Test
    void changeMessageVisibility() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("test-queue", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg1", 0, region);

        List<Message> received = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region);
        String receiptHandle = received.getFirst().getReceiptHandle();

        // Set visibility to 0 — message becomes visible immediately
        sqsService.changeMessageVisibility(queue.getQueueUrl(), receiptHandle, 0, region);

        List<Message> reReceived = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region);
        assertEquals(1, reReceived.size());
    }

    @Test
    void changeMessageVisibilityIfUnchanged_visibilityUnchangedSinceReceive_changesIt() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("if-unchanged", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg1", 0, region);
        Message received = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region).getFirst();

        boolean changed = sqsService.changeMessageVisibilityIfUnchanged(
                queue.getQueueUrl(), received.getReceiptHandle(), received.getVisibleAt(), 0, region);

        assertTrue(changed);
        assertEquals(1, sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region).size());
    }

    @Test
    void changeMessageVisibilityIfUnchanged_consumerChangedVisibility_keepsTheConsumersTimeout() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("if-changed", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg1", 0, region);
        Message received = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region).getFirst();
        Instant setByReceive = received.getVisibleAt();
        sqsService.changeMessageVisibility(queue.getQueueUrl(), received.getReceiptHandle(), 60, region);

        boolean changed = sqsService.changeMessageVisibilityIfUnchanged(
                queue.getQueueUrl(), received.getReceiptHandle(), setByReceive, 0, region);

        assertFalse(changed);
        assertTrue(sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region).isEmpty());
    }

    @Test
    void changeMessageVisibilityIfUnchanged_messageReceivedAgain_keepsTheNewReceiversTimeout() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("if-received-again", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg1", 0, region);
        Message first = sqsService.receiveMessage(queue.getQueueUrl(), 1, 0, 0, region).getFirst();
        String firstHandle = first.getReceiptHandle();
        Instant setByFirstReceive = first.getVisibleAt();
        assertEquals(1, sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region).size());

        boolean changed = sqsService.changeMessageVisibilityIfUnchanged(
                queue.getQueueUrl(), firstHandle, setByFirstReceive, 0, region);

        assertFalse(changed);
        assertTrue(sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region).isEmpty());
    }

    @Test
    void changeMessageVisibilityIfUnchanged_deletedMessage_isRejected() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("if-unchanged-gone", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg1", 0, region);
        Message received = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region).getFirst();
        Instant setByReceive = received.getVisibleAt();
        sqsService.deleteMessage(queue.getQueueUrl(), received.getReceiptHandle(), region);

        assertThrows(AwsException.class, () -> sqsService.changeMessageVisibilityIfUnchanged(
                queue.getQueueUrl(), received.getReceiptHandle(), setByReceive, 0, region));
    }

    @Test
    void changeMessageVisibility_callerInAnotherAccount_changesTheQueueOwnersMessage() {
        RequestContext caller = new RequestContext();
        SqsService service = accountScopedService(caller);
        caller.setAccountId("111111111111");
        Queue queue = service.createQueue("shared", null, "us-east-1");
        service.sendMessage(queue.getQueueUrl(), "msg", 0, null, null, "us-east-1");
        caller.setAccountId("222222222222");
        String handle = service.receiveMessage(queue.getQueueUrl(), 1, 30, 0, "us-east-1").getFirst().getReceiptHandle();

        service.changeMessageVisibility(queue.getQueueUrl(), handle, 0, "us-east-1");

        assertEquals(1, service.receiveMessage(queue.getQueueUrl(), 1, 30, 0, "us-east-1").size());
    }

    @Test
    void changeMessageVisibilityBatch_callerInAnotherAccount_changesTheQueueOwnersMessage() {
        RequestContext caller = new RequestContext();
        SqsService service = accountScopedService(caller);
        caller.setAccountId("111111111111");
        Queue queue = service.createQueue("shared-batch", null, "us-east-1");
        service.sendMessage(queue.getQueueUrl(), "msg", 0, null, null, "us-east-1");
        caller.setAccountId("222222222222");
        String handle = service.receiveMessage(queue.getQueueUrl(), 1, 30, 0, "us-east-1").getFirst().getReceiptHandle();

        List<SqsService.BatchResultEntry> results = service.changeMessageVisibilityBatch(queue.getQueueUrl(),
                List.of(new SqsService.ChangeVisibilityBatchEntry("e", handle, 0)), "us-east-1");

        assertTrue(results.getFirst().success(), results.getFirst().errorCode() + ": " + results.getFirst().errorMessage());
        assertEquals(1, service.receiveMessage(queue.getQueueUrl(), 1, 30, 0, "us-east-1").size());
    }

    @Test
    void changeMessageVisibilityIfUnchanged_callerInAnotherAccount_changesTheQueueOwnersMessage() {
        RequestContext caller = new RequestContext();
        SqsService service = accountScopedService(caller);
        caller.setAccountId("111111111111");
        Queue queue = service.createQueue("shared-conditional", null, "us-east-1");
        service.sendMessage(queue.getQueueUrl(), "msg", 0, null, null, "us-east-1");
        caller.setAccountId("222222222222");
        Message received = service.receiveMessage(queue.getQueueUrl(), 1, 30, 0, "us-east-1").getFirst();

        boolean changed = service.changeMessageVisibilityIfUnchanged(
                queue.getQueueUrl(), received.getReceiptHandle(), received.getVisibleAt(), 0, "us-east-1");

        assertTrue(changed);
        assertEquals(1, service.receiveMessage(queue.getQueueUrl(), 1, 30, 0, "us-east-1").size());
    }

    @Test
    void getQueueAttributes_callerInAnotherAccount_returnsTheQueueOwnersAttributes() {
        RequestContext caller = new RequestContext();
        SqsService service = accountScopedService(caller);
        caller.setAccountId("111111111111");
        Queue queue = service.createQueue("shared-attributes", Map.of("VisibilityTimeout", "45"), "us-east-1");
        caller.setAccountId("222222222222");

        Map<String, String> attributes = service.getQueueAttributes(
                queue.getQueueUrl(), List.of("VisibilityTimeout"), "us-east-1");

        assertEquals("45", attributes.get("VisibilityTimeout"));
    }

    /**
     * A service whose storage is scoped to {@code caller}'s account, which a test can switch between calls. Queue
     * URLs name account 111111111111, which creates the queues.
     */
    private SqsService accountScopedService(RequestContext caller) {
        @SuppressWarnings("unchecked")
        Instance<RequestContext> requestContextInstance = mock(Instance.class);
        when(requestContextInstance.get()).thenReturn(caller);
        return new SqsService(
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), requestContextInstance, "000000000000"),
                null, null, 30, 1048576, BASE_URL, new RegionResolver("us-east-1", "111111111111"), false, null, clock);
    }

    @Test
    void getQueueAttributes() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("test-queue", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, region);

        Map<String, String> attrs = sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("All"), region);
        assertNotNull(attrs.get("QueueArn"));
        assertNotNull(attrs.get("CreatedTimestamp"));
        assertEquals("1", attrs.get("ApproximateNumberOfMessages"));
        assertEquals("0", attrs.get("ApproximateNumberOfMessagesNotVisible"));
        assertEquals("0", attrs.get("ApproximateNumberOfMessagesDelayed"),
                "The Delayed counter must always be present, \"0\" when nothing is delayed");
    }

    @Test
    void getQueueAttributesReportsDelayedMessages() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("delayed-attr-queue", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg", 1, region);

        Map<String, String> whileDelayed =
                sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("All"), region);
        assertEquals("0", whileDelayed.get("ApproximateNumberOfMessages"));
        assertEquals("0", whileDelayed.get("ApproximateNumberOfMessagesNotVisible"),
                "A delayed message is not in flight");
        assertEquals("1", whileDelayed.get("ApproximateNumberOfMessagesDelayed"));

        clock.advance(Duration.ofSeconds(1));

        Map<String, String> afterDelay =
                sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("All"), region);
        assertEquals("1", afterDelay.get("ApproximateNumberOfMessages"));
        assertEquals("0", afterDelay.get("ApproximateNumberOfMessagesDelayed"),
                "The Delayed counter must drop back to 0 once the message becomes visible");
    }

    @Test
    void getQueueAttributesReportsInFlightSeparatelyFromDelayed() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("inflight-attr-queue", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, region);
        assertEquals(1, sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region).size());

        Map<String, String> attrs =
                sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("All"), region);
        assertEquals("0", attrs.get("ApproximateNumberOfMessages"));
        assertEquals("1", attrs.get("ApproximateNumberOfMessagesNotVisible"));
        assertEquals("0", attrs.get("ApproximateNumberOfMessagesDelayed"),
                "An in-flight (received) message must not count as delayed");
    }

    @Test
    void getQueueAttributesReturnsDelayedWhenExplicitlyRequested() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("explicit-delayed-queue", null, region);

        Map<String, String> attrs = sqsService.getQueueAttributes(queue.getQueueUrl(),
                List.of("ApproximateNumberOfMessagesDelayed"), region);
        assertEquals(Map.of("ApproximateNumberOfMessagesDelayed", "0"), attrs);
    }

    // --- FIFO Queue Tests ---

    @Test
    void createFifoQueue() {
        Queue queue = SqsFifoQueues.create(sqsService, "test-queue.fifo", "eu-west-1");
        assertTrue(queue.isFifo());
        assertEquals("true", queue.getAttributes().get("FifoQueue"));
        assertEquals("false", queue.getAttributes().get("ContentBasedDeduplication"));
    }

    @Test
    void createFifoQueueWithExplicitAttribute() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("test-queue.fifo",
                Map.of("FifoQueue", "true", "ContentBasedDeduplication", "true"), "eu-west-1");
        assertTrue(queue.isFifo());
        assertEquals("true", queue.getAttributes().get("ContentBasedDeduplication"));
    }

    @Test
    void createFifoQueueWithContentBasedDeduplicationFalse() {
        Queue queue = SqsFifoQueues.create(sqsService, "test-queue.fifo",
                Map.of("ContentBasedDeduplication", "false"), "eu-west-1");
        assertTrue(queue.isFifo());
        assertEquals("false", queue.getAttributes().get("ContentBasedDeduplication"));
    }

    @Test
    void createFifoQueueWithoutContentBasedDeduplication() {
        Queue queue = SqsFifoQueues.create(sqsService, "test-queue.fifo",
                Map.of("VisibilityTimeout", "60"), "eu-west-1");
        assertTrue(queue.isFifo());
        assertEquals("false", queue.getAttributes().get("ContentBasedDeduplication"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"test-queue", "bad!name.fifo", "dotted.name.fifo", ".fifo"})
    void createFifoQueueRefusesANameWithoutTheSuffixOrWithOtherCharacters(String queueName) {
        assertQueueNameRefused(queueName, Map.of("FifoQueue", "true"), SqsQueueNameRefusals.FIFO);
    }

    @ParameterizedTest
    @ValueSource(strings = {"bad!name", "dotted.name", "with space", "a/b", "bad!name.fifo"})
    void createQueueRefusesANameWithOtherCharacters(String queueName) {
        assertQueueNameRefused(queueName, null, SqsQueueNameRefusals.STANDARD);
    }

    @Test
    void createQueueRefusesAFifoNameWithoutFifoQueueTrue() {
        assertQueueNameRefused("orders.fifo", null, SqsQueueNameRefusals.STANDARD);
        assertQueueNameRefused("orders.fifo", Map.of("FifoQueue", "false"), SqsQueueNameRefusals.STANDARD);
        assertQueueNameRefused("orders.fifo", Map.of("ContentBasedDeduplication", "true"),
                SqsQueueNameRefusals.STANDARD);
        assertQueueNameRefused("orders.fifo", Map.of("VisibilityTimeout", "-1"), SqsQueueNameRefusals.STANDARD);
    }

    @Test
    void createQueueRejectsPerGroupThroughputWithDefaultScope() {
        assertRefused("InvalidAttributeValue", SqsFifoQueueRefusals.THROUGHPUT_PAIR,
                () -> SqsFifoQueues.create(sqsService, "orders.fifo",
                        Map.of("FifoThroughputLimit", "perMessageGroupId"), "us-east-1"));
        assertRefused("AWS.SimpleQueueService.NonExistentQueue", "The specified queue does not exist for this wsdl version.",
                () -> sqsService.getQueueUrl("orders.fifo", "us-east-1"));
    }

    @ParameterizedTest
    @CsvSource({"DeduplicationScope,queue,messageGroup", "FifoThroughputLimit,perQueue,perMessageGroupId"})
    void createQueueComparesSuppliedSettingsWithFifoDefaults(String setting, String defaultValue, String other) {
        Queue queue = SqsFifoQueues.create(sqsService, "orders.fifo", "us-east-1");
        Map<String, String> original = Map.copyOf(queue.getAttributes());

        assertRefused("QueueAlreadyExists", SqsQueueNameRefusals.EXISTS + "attribute " + setting,
                () -> SqsFifoQueues.create(sqsService, "orders.fifo", Map.of(setting, other), "us-east-1"));

        Queue retry = SqsFifoQueues.create(sqsService, "orders.fifo", Map.of(setting, defaultValue), "us-east-1");
        assertEquals(queue.getQueueUrl(), retry.getQueueUrl());
        assertEquals(original, retry.getAttributes());
        assertEquals(queue.getQueueUrl(), SqsFifoQueues.create(sqsService, "orders.fifo",
                Map.of(setting, ""), "us-east-1").getQueueUrl());
    }

    @ParameterizedTest
    @CsvSource({"DeduplicationScope,queue", "FifoThroughputLimit,perQueue"})
    void createQueueTreatsAnEmptyStoredFifoSettingAsTheDefault(String setting, String defaultValue) {
        Queue queue = SqsFifoQueues.create(sqsService, "orders.fifo", Map.of(setting, ""), "us-east-1");
        Queue retry = SqsFifoQueues.create(sqsService, "orders.fifo", Map.of(setting, defaultValue), "us-east-1");
        assertEquals(queue.getQueueUrl(), retry.getQueueUrl());
    }

    @Test
    void createQueueReplaysHighThroughputSettingsAgainstTheExistingQueue() {
        Map<String, String> settings = Map.of("DeduplicationScope", "messageGroup",
                "FifoThroughputLimit", "perMessageGroupId");
        Queue queue = SqsFifoQueues.create(sqsService, "orders.fifo", settings, "us-east-1");
        Queue replay = SqsFifoQueues.create(sqsService, "orders.fifo",
                Map.of("FifoThroughputLimit", "perMessageGroupId"), "us-east-1");
        assertEquals(queue.getQueueUrl(), replay.getQueueUrl());
        assertEquals("messageGroup", replay.getAttributes().get("DeduplicationScope"));
        assertEquals("perMessageGroupId", replay.getAttributes().get("FifoThroughputLimit"));
    }

    @Test
    void createQueueRefusesTheNameOfAnExistingFifoQueueWithoutFifoQueueTrue() {
        Queue queue = SqsFifoQueues.create(sqsService, "orders.fifo", "eu-west-1");

        assertQueueNameRefused("orders.fifo", null, SqsQueueNameRefusals.STANDARD);
        assertEquals(queue.getQueueUrl(),
                SqsFifoQueues.create(sqsService, "orders.fifo", "eu-west-1").getQueueUrl());
    }

    @Test
    void aFifoQueueStoredWithoutTheAttributeKeepsWorking() {
        SqsService service = reopenWithLegacyFifoQueue(attributes -> attributes.remove("FifoQueue"));

        String queueUrl = assertLegacyFifoQueueWorks(service);

        assertEquals(queueUrl, SqsFifoQueues.create(service, "legacy.fifo", "us-east-1").getQueueUrl());
    }

    @Test
    void aFifoQueueStoredWithoutTheAttributeIsReturnedForTheDefaultOfAnEmptySetting() {
        SqsService service = reopenWithLegacyFifoQueue(attributes -> {
            attributes.remove("FifoQueue");
            attributes.put("DeduplicationScope", "");
        });

        String queueUrl = assertLegacyFifoQueueWorks(service);

        assertEquals(queueUrl, SqsFifoQueues.create(service, "legacy.fifo",
                Map.of("DeduplicationScope", "queue"), "us-east-1").getQueueUrl());
    }

    @Test
    void aFifoQueueStoredWithFifoQueueFalseKeepsWorkingAndTakesFifoQueueTrue() {
        SqsService service = reopenWithLegacyFifoQueue(attributes -> attributes.put("FifoQueue", "false"));

        String queueUrl = assertLegacyFifoQueueWorks(service);
        assertEquals("false", fifoQueueAttribute(service, queueUrl));
        assertEquals("QueueAlreadyExists", assertThrows(AwsException.class,
                () -> SqsFifoQueues.create(service, "legacy.fifo", "us-east-1")).getErrorCode());

        service.setQueueAttributes(queueUrl, Map.of("FifoQueue", "true"), "us-east-1");
        assertEquals("true", fifoQueueAttribute(service, queueUrl));
        assertEquals(queueUrl, SqsFifoQueues.create(service, "legacy.fifo", "us-east-1").getQueueUrl());
    }

    private SqsService reopenWithLegacyFifoQueue(Consumer<Map<String, String>> edit) {
        InMemoryStorage<String, Queue> store = new InMemoryStorage<>();
        SqsFifoQueues.create(new SqsService(store, 30, 1048576, BASE_URL, clock), "legacy.fifo", "us-east-1");
        return reopenWithStoredAttributes(store, "legacy.fifo", edit);
    }

    /** The queue is found, reports the FIFO defaults, and sends and receives as a FIFO queue. Returns its URL. */
    private static String assertLegacyFifoQueueWorks(SqsService service) {
        String region = "us-east-1";
        String queueUrl = service.getQueueUrl("legacy.fifo", region);
        assertEquals(Map.of("DeduplicationScope", "queue", "FifoThroughputLimit", "perQueue"),
                service.getQueueAttributes(queueUrl, List.of("DeduplicationScope", "FifoThroughputLimit"), region));
        assertNotNull(service.sendMessage(queueUrl, "body", 0, "group", "dedup", region).getSequenceNumber());
        assertEquals("body", service.receiveMessage(queueUrl, 1, 30, 0, region).getFirst().getBody());
        return queueUrl;
    }

    private static String fifoQueueAttribute(SqsService service, String queueUrl) {
        return service.getQueueAttributes(queueUrl, List.of("FifoQueue"), "us-east-1").get("FifoQueue");
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "maybe", ""})
    void setQueueAttributesRefusesToMakeAFifoQueueStandard(String fifoQueue) {
        assertSetRefusedAndNothingStored("orders.fifo", Map.of("FifoQueue", fifoQueue, "VisibilityTimeout", "7"),
                "InvalidAttributeValue", SqsFifoQueueRefusals.TYPE_CHANGE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "false", ""})
    void setQueueAttributesRefusesFifoQueueOnAStandardQueue(String fifoQueue) {
        assertSetRefusedAndNothingStored("orders", Map.of("FifoQueue", fifoQueue, "VisibilityTimeout", "7"),
                "InvalidAttributeName", SqsFifoQueueRefusals.UNKNOWN_ATTRIBUTE);
    }

    @ParameterizedTest
    @CsvSource({"DeduplicationScope,group", "FifoThroughputLimit,perGroup"})
    void createAndSetQueueAttributesRejectUnsupportedFifoSettings(String attribute, String value) {
        String message = "Invalid value for the parameter " + attribute + ". Reason: not a supported value.";
        assertRefused("InvalidAttributeValue", message,
                () -> SqsFifoQueues.create(sqsService, "new.fifo", Map.of(attribute, value), "us-east-1"));
        assertSetRefusedAndNothingStored("orders.fifo", Map.of(attribute, value, "VisibilityTimeout", "7"),
                "InvalidAttributeValue", message);
    }

    @Test
    void setQueueAttributesRejectsPerGroupThroughputWithDefaultOrExplicitQueueScope() {
        for (Map<String, String> update : List.of(
                Map.of("FifoThroughputLimit", "perMessageGroupId"),
                Map.of("FifoThroughputLimit", "perMessageGroupId", "DeduplicationScope", "queue"))) {
            assertSetRefusedAndNothingStored("orders.fifo", update,
                    "InvalidAttributeValue", SqsFifoQueueRefusals.THROUGHPUT_PAIR);
        }
    }

    @Test
    void setQueueAttributesCanRestoreAbsentFifoSettingsOnStackRollback() {
        String url = SqsFifoQueues.create(sqsService, "orders.fifo", "us-east-1").getQueueUrl();
        List<String> settings = List.of("DeduplicationScope", "FifoThroughputLimit");
        Map<String, String> high = Map.of("DeduplicationScope", "messageGroup", "FifoThroughputLimit", "perMessageGroupId");
        sqsService.setQueueAttributes(url, high, "us-east-1");
        assertEquals(high, sqsService.getQueueAttributes(url, settings, "us-east-1"));

        sqsService.setQueueAttributes(url, Map.of("DeduplicationScope", "", "FifoThroughputLimit", ""), "us-east-1");
        assertEquals(Map.of("DeduplicationScope", "queue", "FifoThroughputLimit", "perQueue"),
                sqsService.getQueueAttributes(url, settings, "us-east-1"));
    }

    @Test
    void setQueueAttributesChecksDelaySecondsBeforeTheQueueType() {
        assertSetRefusedAndNothingStored("orders.fifo", Map.of("FifoQueue", "false", "DelaySeconds", "901"),
                "InvalidAttributeValue", "Invalid value for the parameter DelaySeconds.");
    }

    @Test
    void setQueueAttributesTakesFifoQueueTrueOnAFifoQueue() {
        String queueUrl = SqsFifoQueues.create(sqsService, "orders.fifo", "us-east-1").getQueueUrl();

        sqsService.setQueueAttributes(queueUrl, Map.of("FifoQueue", "true", "VisibilityTimeout", "7"), "us-east-1");

        assertEquals(Map.of("FifoQueue", "true", "VisibilityTimeout", "7"), sqsService.getQueueAttributes(queueUrl,
                List.of("FifoQueue", "VisibilityTimeout"), "us-east-1"));
    }

    private void assertSetRefusedAndNothingStored(String queueName, Map<String, String> attributes, String code,
                                                  String message) {
        String queueUrl = createQueueOfNamedType(queueName, Map.of()).getQueueUrl();
        Map<String, String> before = sqsService.getQueueAttributes(queueUrl, List.of("All"), "us-east-1");

        assertRefused(code, message, () -> sqsService.setQueueAttributes(queueUrl, attributes, "us-east-1"));

        assertEquals(before, sqsService.getQueueAttributes(queueUrl, List.of("All"), "us-east-1"));
    }

    @Test
    void createQueueTakesANameOf80CharactersAndRefuses81() {
        String standard = "s".repeat(80);
        String fifo = "f".repeat(75) + ".fifo";
        Map<String, String> fifoQueue = Map.of("FifoQueue", "true");

        assertEquals(standard, sqsService.createQueue(standard, null, "eu-west-1").getQueueName());
        assertEquals(fifo, sqsService.createQueue(fifo, fifoQueue, "eu-west-1").getQueueName());

        assertQueueNameRefused(standard + "s", null, SqsQueueNameRefusals.STANDARD);
        assertQueueNameRefused("f" + fifo, fifoQueue, SqsQueueNameRefusals.FIFO);
    }

    @Test
    void createQueueRefusesAMissingAndAnEmptyName() {
        assertQueueNameRefused(null, null, SqsQueueNameRefusals.MISSING);
        assertQueueNameRefused("", null, SqsQueueNameRefusals.EMPTY);
    }

    @Test
    void createQueueChecksTheNameBeforeTheAttributes() {
        assertQueueNameRefused("bad!name", Map.of("VisibilityTimeout", "-1"), SqsQueueNameRefusals.STANDARD);
        assertQueueNameRefused("bad!name", Map.of("FifoQueue", "false"), SqsQueueNameRefusals.STANDARD);
    }

    private void assertQueueNameRefused(String queueName, Map<String, String> attributes, String message) {
        int before = sqsService.listQueues(null, "eu-west-1").size();
        assertRefused("InvalidParameterValue", message,
                () -> sqsService.createQueue(queueName, attributes, "eu-west-1"));
        assertEquals(before, sqsService.listQueues(null, "eu-west-1").size());
    }

    @Test
    void sendMessageToFifoQueueRequiresGroupId() {
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "test.fifo",
                Map.of("ContentBasedDeduplication", "true"), region);
        assertThrows(AwsException.class, () ->
                sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, null, null, region));
    }

    @Test
    void sendMessageToFifoQueueWithContentBasedDedup() {
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "test.fifo",
                Map.of("ContentBasedDeduplication", "true"), region);
        Message msg = sqsService.sendMessage(queue.getQueueUrl(), "Hello FIFO", 0, "group1", null, region);
        assertNotNull(msg.getMessageId());
        assertEquals("group1", msg.getMessageGroupId());
        assertTrue(msg.getSequenceNumber() > 0);
        assertNotNull(msg.getMessageDeduplicationId());
    }

    @Test
    void receiveMessageFromContentBasedFifoQueueExposesSha256OfBodyAsDeduplicationId() {
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "sha.fifo",
                Map.of("ContentBasedDeduplication", "true"), region);
        sqsService.sendMessage(queue.getQueueUrl(), "Hello FIFO", 0, "group1", null, region);
        List<Message> received = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region);
        assertEquals(1, received.size());
        assertEquals("b5e96aefb0edd6cda6902fa13329717f12231718298872fa7f6a822305b743dd",
                received.get(0).getMessageDeduplicationId());
    }

    @Test
    void sendMessageToFifoQueueWithExplicitDedupId() {
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "test.fifo", region);
        Message msg = sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, "group1", "dedup-1", region);
        assertEquals("dedup-1", msg.getMessageDeduplicationId());
    }

    @Test
    void fifoDeduplicationReturnsExistingMessage() {
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "test.fifo", region);
        Message msg1 = sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, "group1", "dedup-1", region);
        Message msg2 = sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, "group1", "dedup-1", region);
        assertEquals(msg1.getMessageId(), msg2.getMessageId());

        // Only one message should be in the queue
        List<Message> received = sqsService.receiveMessage(queue.getQueueUrl(), 10, 30, 0, region);
        assertEquals(1, received.size());
    }

    @Test
    void fifoDeduplicationStillSuppressesMessageAfterOriginalIsDeleted() {
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "deleted-original.fifo", region);
        Message original = sqsService.sendMessage(
                queue.getQueueUrl(), "original", 0, "group-a", "dedup-a", region);

        List<Message> received = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region);
        assertEquals(1, received.size());
        sqsService.deleteMessage(queue.getQueueUrl(), received.getFirst().getReceiptHandle(), region);

        Message duplicateResponse = sqsService.sendMessage(
                queue.getQueueUrl(), "duplicate", 0, "group-a", "dedup-a", region);

        assertNotNull(duplicateResponse.getMessageId());
        assertEquals(original.getMessageId(), duplicateResponse.getMessageId());
        assertEquals(original.getSequenceNumber(), duplicateResponse.getSequenceNumber());
        assertEquals("dedup-a", duplicateResponse.getMessageDeduplicationId());
        assertTrue(sqsService.peekMessages(queue.getQueueUrl(), region).isEmpty(),
                "A duplicate must remain suppressed after its original message is deleted");
        assertTrue(sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region).isEmpty());
    }

    @Test
    void fifoDeduplicationIdentitySurvivesRestartAfterOriginalIsDeleted() {
        String region = "us-east-1";
        InMemoryStorage<String, Queue> queueStore = new InMemoryStorage<>();
        InMemoryStorage<String, List<Message>> messageStore = new InMemoryStorage<>();
        InMemoryStorage<String, Map<String, Long>> dedupStore = new InMemoryStorage<>();
        InMemoryStorage<String, Map<String, Map<String, String>>> identityStore = new InMemoryStorage<>();
        RegionResolver regionResolver = new RegionResolver(region, "000000000000");
        SqsService initialService = new SqsService(queueStore, messageStore, dedupStore, identityStore,
                30, 1048576, BASE_URL, regionResolver, false, null, clock);
        Queue queue = SqsFifoQueues.create(initialService, "deleted-before-restart.fifo", region);
        Message original = initialService.sendMessage(
                queue.getQueueUrl(), "original", 0, "group-a", "dedup-a", region);
        List<Message> received = initialService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region);
        initialService.deleteMessage(queue.getQueueUrl(), received.getFirst().getReceiptHandle(), region);

        SqsService restartedService = new SqsService(queueStore, messageStore, dedupStore, identityStore,
                30, 1048576, BASE_URL, regionResolver, false, null, clock);
        Message duplicateResponse = restartedService.sendMessage(
                queue.getQueueUrl(), "duplicate", 0, "group-a", "dedup-a", region);

        assertEquals(original.getMessageId(), duplicateResponse.getMessageId());
        assertEquals(original.getSequenceNumber(), duplicateResponse.getSequenceNumber());
        assertTrue(restartedService.peekMessages(queue.getQueueUrl(), region).isEmpty());
    }

    @Test
    void fifoDeduplicationExpiresAtTheFiveMinuteBoundary() {
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "expired-dedup.fifo", region);
        sqsService.sendMessage(queue.getQueueUrl(), "original", 0, "group-a", "dedup-a", region);

        clock.advance(Duration.ofMinutes(5));
        sqsService.sendMessage(queue.getQueueUrl(), "after-window", 0, "group-a", "dedup-a", region);

        List<Message> received = sqsService.receiveMessage(queue.getQueueUrl(), 2, 30, 0, region);
        assertEquals(2, received.size());
        assertTrue(received.stream().anyMatch(message -> "after-window".equals(message.getBody())));
    }

    @Test
    void concurrentFifoSendsAfterExpiryKeepTheNewDeduplicationEntry() throws Exception {
        String region = "eu-west-1";
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 25; round++) {
                Queue queue = SqsFifoQueues.create(sqsService, "expired-concurrent-" + round + ".fifo", region);
                String queueUrl = queue.getQueueUrl();
                sqsService.sendMessage(queueUrl, "original", 0, "group-a", "dedup-a", region);
                Message original = sqsService.receiveMessage(queueUrl, 1, 30, 0, region).getFirst();
                sqsService.deleteMessage(queueUrl, original.getReceiptHandle(), region);
                clock.advance(Duration.ofMinutes(5));

                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch start = new CountDownLatch(1);
                Future<Message> first = executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return sqsService.sendMessage(queueUrl, "renewed", 0, "group-a", "dedup-a", region);
                });
                Future<Message> second = executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return sqsService.sendMessage(queueUrl, "renewed", 0, "group-a", "dedup-a", region);
                });
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                start.countDown();

                Message firstResponse = first.get(5, TimeUnit.SECONDS);
                Message secondResponse = second.get(5, TimeUnit.SECONDS);
                assertEquals(firstResponse.getMessageId(), secondResponse.getMessageId());
                assertEquals(firstResponse.getSequenceNumber(), secondResponse.getSequenceNumber());
                assertEquals(1, sqsService.peekMessages(queueUrl, region).size());
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void duplicateInAnotherGroupDoesNotWaitForBlockedMessageWrite() throws Exception {
        String region = "us-east-1";
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        InMemoryStorage<String, List<Message>> messageStore = new InMemoryStorage<>() {
            @Override
            public void put(String key, List<Message> messages) {
                if (messages.stream().anyMatch(message -> "slow".equals(message.getBody()))) {
                    writing.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting to release message write");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
                super.put(key, messages);
            }
        };
        SqsService service = new SqsService(new InMemoryStorage<>(), messageStore,
                new InMemoryStorage<>(), new InMemoryStorage<>(), 30, 1048576, BASE_URL,
                new RegionResolver(region, "000000000000"), false, null, clock);
        Queue queue = SqsFifoQueues.create(service, "unrelated-send.fifo", region);
        Message original = service.sendMessage(queue.getQueueUrl(), "original", 0,
                "group-a", "dedup-a", region);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Message> slow = executor.submit(() -> service.sendMessage(queue.getQueueUrl(),
                    "slow", 0, "group-b", "dedup-b", region));
            assertTrue(writing.await(5, TimeUnit.SECONDS));
            Future<Message> duplicate = executor.submit(() -> service.sendMessage(queue.getQueueUrl(),
                    "duplicate", 0, "group-a", "dedup-a", region));
            assertEquals(original.getMessageId(), duplicate.get(2, TimeUnit.SECONDS).getMessageId());
            release.countDown();
            slow.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentFifoSendsRetainAllDeduplicationEntriesAfterRestart() throws Exception {
        String region = "us-east-1";
        InMemoryStorage<String, Queue> queueStore = new InMemoryStorage<>();
        InMemoryStorage<String, List<Message>> messageStore = new InMemoryStorage<>();
        InMemoryStorage<String, Map<String, Long>> dedupStore = new InMemoryStorage<>();
        InMemoryStorage<String, Map<String, Map<String, String>>> identityStore = new InMemoryStorage<>();
        RegionResolver regionResolver = new RegionResolver(region, "000000000000");
        SqsService service = new SqsService(queueStore, messageStore, dedupStore, identityStore,
                30, 1048576, BASE_URL, regionResolver, false, null, clock);
        Queue queue = SqsFifoQueues.create(service, "concurrent-persist.fifo", region);
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Future<Message>> sent = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                int id = i;
                sent.add(executor.submit(() -> service.sendMessage(queue.getQueueUrl(),
                        "message-" + id, 0, "group-" + id, "dedup-" + id, region)));
            }
            List<Message> originals = new ArrayList<>();
            for (Future<Message> send : sent) {
                originals.add(send.get(5, TimeUnit.SECONDS));
            }
            SqsService restarted = new SqsService(queueStore, messageStore, dedupStore, identityStore,
                    30, 1048576, BASE_URL, regionResolver, false, null, clock);
            for (int i = 0; i < originals.size(); i++) {
                Message duplicate = restarted.sendMessage(queue.getQueueUrl(),
                        "duplicate-" + i, 0, "group-" + i, "dedup-" + i, region);
                assertEquals(originals.get(i).getMessageId(), duplicate.getMessageId());
            }
            assertEquals(32, restarted.peekMessages(queue.getQueueUrl(), region).size());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void contentBasedFifoDeduplicationStillSuppressesMessageAfterOriginalIsDeleted() {
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "content-deleted-original.fifo",
                Map.of("ContentBasedDeduplication", "true"), region);
        sqsService.sendMessage(queue.getQueueUrl(), "same-body", 0, "group-a", null, region);

        List<Message> received = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region);
        assertEquals(1, received.size());
        sqsService.deleteMessage(queue.getQueueUrl(), received.getFirst().getReceiptHandle(), region);

        sqsService.sendMessage(queue.getQueueUrl(), "same-body", 0, "group-a", null, region);

        assertTrue(sqsService.peekMessages(queue.getQueueUrl(), region).isEmpty(),
                "Content-based duplicate IDs must remain suppressed after deletion");
    }

    @Test
    void fifoQueueReceiveReturnsMultipleMessagesPerGroupInOrder() {
        // AWS FIFO: a single ReceiveMessage call may return multiple messages
        // from the same MessageGroupId (in order), up to MaxNumberOfMessages.
        // The group lock only blocks subsequent ReceiveMessage calls.
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "test.fifo", region);
        sqsService.sendMessage(queue.getQueueUrl(), "g1-msg1", 0, "group1", "d1", region);
        sqsService.sendMessage(queue.getQueueUrl(), "g1-msg2", 0, "group1", "d2", region);
        sqsService.sendMessage(queue.getQueueUrl(), "g2-msg1", 0, "group2", "d3", region);

        List<Message> first = sqsService.receiveMessage(queue.getQueueUrl(), 10, 30, 0, region);
        assertEquals(3, first.size(),
                "Single FIFO ReceiveMessage should drain all visible messages up to MaxNumberOfMessages");
        List<String> bodies = first.stream().map(Message::getBody).toList();
        // Inter-group ordering is not guaranteed by FIFO; only within-group order is.
        assertTrue(bodies.contains("g2-msg1"), "batch must contain group2 message");
        int g1m1Idx = bodies.indexOf("g1-msg1");
        int g1m2Idx = bodies.indexOf("g1-msg2");
        assertTrue(g1m1Idx >= 0 && g1m2Idx >= 0, "batch must contain both group1 messages");
        assertTrue(g1m1Idx < g1m2Idx, "group1 messages must be in insertion order");

        // Both groups are now in-flight; second call returns empty.
        List<Message> second = sqsService.receiveMessage(queue.getQueueUrl(), 10, 30, 0, region);
        assertTrue(second.isEmpty());
    }

    @Test
    void fifoQueueRequiresDedupIdWhenContentBasedDisabled() {
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "test.fifo", region);
        // ContentBasedDeduplication is false by default
        assertThrows(AwsException.class, () ->
                sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, "group1", null, region));
    }

    @Test
    void receiveMessageUsesQueueVisibilityTimeoutWhenNotSpecified() {
        String region = "eu-west-1";

        // Create queue with a short visibility timeout (1 second)
        Queue queue = sqsService.createQueue("short-vt-queue",
                Map.of("VisibilityTimeout", "1"), region);
        sqsService.sendMessage(queue.getQueueUrl(), "test-msg", 0, region);

        // Receive without specifying visibility timeout (-1 means "use queue default")
        List<Message> first = sqsService.receiveMessage(queue.getQueueUrl(), 1, -1, 0, region);
        assertEquals(1, first.size());

        // Message should be invisible immediately after receive
        List<Message> second = sqsService.receiveMessage(queue.getQueueUrl(), 1, -1, 0, region);
        assertTrue(second.isEmpty());

        clock.advance(Duration.ofSeconds(1));

        // Message should now be visible again
        List<Message> third = sqsService.receiveMessage(queue.getQueueUrl(), 1, -1, 0, region);
        assertEquals(1, third.size(), "Message should become visible after queue's VisibilityTimeout (1s), not global default (30s)");
    }

    // --- Queue-level DelaySeconds for FIFO queues (issue #475) ---

    @Test
    void queueLevelDelaySecondsAppliesToFifoQueue() {
        String region = "eu-west-1";

        Queue queue = SqsFifoQueues.create(sqsService, "delay-fifo.fifo",
                Map.of("ContentBasedDeduplication", "true", "DelaySeconds", "1"), region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, "group1", null, region);

        List<Message> immediate = sqsService.receiveMessage(queue.getQueueUrl(), 1, 0, 0, region);
        assertTrue(immediate.isEmpty(),
                "FIFO queue should honor queue-level DelaySeconds (issue #475)");

        clock.advance(Duration.ofSeconds(1));

        List<Message> later = sqsService.receiveMessage(queue.getQueueUrl(), 1, 0, 0, region);
        assertEquals(1, later.size(),
                "Message should become visible once DelaySeconds elapses");
    }

    @Test
    void fifoDelayedMessageDoesNotBlockVisibleMessageInSameGroup() {
        // Issue #2104: only in-flight messages lock a FIFO message group. A
        // newly sent, still-delayed message must not make an already-visible
        // message in the same group unreceivable.
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "delay-group-lock.fifo",
                Map.of("ContentBasedDeduplication", "true", "DelaySeconds", "1"), region);
        sqsService.sendMessage(queue.getQueueUrl(), "A", 0, "group1", null, region);

        clock.advance(Duration.ofSeconds(1));

        sqsService.sendMessage(queue.getQueueUrl(), "B", 0, "group1", null, region);

        List<Message> received = sqsService.receiveMessage(queue.getQueueUrl(), 10, 0, 0, region);
        assertEquals(1, received.size(),
                "The already-visible message must be returned despite a delayed message in its group");
        assertEquals("A", received.get(0).getBody());
    }

    @Test
    void changingVisibilityRestartsTheFifoReceiptTimeout() {
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "visibility-change.fifo", region);
        String url = queue.getQueueUrl();
        sqsService.sendMessage(url, "message", 0, "group", "dedup", region);
        Message received = sqsService.receiveMessage(url, 1, 30, 0, region).getFirst();
        String receipt = received.getReceiptHandle();

        clock.advance(Duration.ofSeconds(20));
        sqsService.changeMessageVisibility(url, receipt, 15, region);
        clock.advance(Duration.ofSeconds(10));
        assertTrue(sqsService.receiveMessage(url, 1, 30, 0, region).isEmpty());

        clock.advance(Duration.ofSeconds(5));
        AwsException expired = assertThrows(AwsException.class,
                () -> sqsService.changeMessageVisibility(url, receipt, 30, region));
        assertEquals("InvalidParameterValue", expired.getErrorCode());
        assertTrue(expired.getMessage().contains("receipt handle has expired"));
        assertEquals(received.getMessageId(), sqsService.receiveMessage(url, 1, 30, 0, region).getFirst().getMessageId());
    }

    @Test
    void fifoQueueRejectsNonZeroPerMessageDelaySeconds() {
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "fifo-rejects-per-msg.fifo",
                Map.of("ContentBasedDeduplication", "true"), region);

        AwsException ex = assertThrows(AwsException.class,
                () -> sqsService.sendMessage(queue.getQueueUrl(), "msg", 60, "group1", null, region));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals("Value 60 for parameter DelaySeconds is invalid. "
                + "Reason: The request include parameter that is not valid for this queue type.", ex.getMessage());
        assertTrue(sqsService.receiveMessage(queue.getQueueUrl(), 1, 0, 0, region).isEmpty(),
                "A rejected send must not enqueue the message");
    }

    @Test
    void fifoQueueAcceptsZeroOrAbsentPerMessageDelaySeconds() {
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "fifo-accepts-zero-delay.fifo",
                Map.of("ContentBasedDeduplication", "true"), region);

        sqsService.sendMessage(queue.getQueueUrl(), "zero", 0, "group1", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "absent", null, "group2", null, region);

        assertEquals(2, sqsService.receiveMessage(queue.getQueueUrl(), 10, 0, 0, region).size());
    }

    // --- Queue-level DelaySeconds for standard queues ---

    @Test
    void queueLevelDelaySecondsAppliesToStandardQueue() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("delay-standard",
                Map.of("DelaySeconds", "1"), region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg", null, region);

        List<Message> immediate = sqsService.receiveMessage(queue.getQueueUrl(), 1, 0, 0, region);
        assertTrue(immediate.isEmpty(),
                "Standard queue should honor queue-level DelaySeconds");

        clock.advance(Duration.ofSeconds(1));

        List<Message> later = sqsService.receiveMessage(queue.getQueueUrl(), 1, 0, 0, region);
        assertEquals(1, later.size(),
                "Message should become visible once DelaySeconds elapses");
    }

    @Test
    void explicitZeroDelayOverridesQueueDefault() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("delay-override",
                Map.of("DelaySeconds", "10"), region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, region);

        List<Message> immediate = sqsService.receiveMessage(queue.getQueueUrl(), 1, 0, 0, region);
        assertEquals(1, immediate.size(),
                "Explicit DelaySeconds=0 must override queue-level default");
    }

    // --- clearFifoDeduplicationCacheOnPurge tests ---

    @Test
    void purgeQueueClearsFifoDeduplicationCacheWhenEnabled() {
        String region = "eu-west-1";
        SqsService service = new SqsService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                30, 1048576, BASE_URL, new RegionResolver("us-east-1", "000000000000"), true, null);

        Queue queue = SqsFifoQueues.create(service, "dedup-clear.fifo",
                Map.of("ContentBasedDeduplication", "true"), region);

        // First send — message M1 added, dedup cache populated with "dedup-1"
        Message m1 = service.sendMessage(queue.getQueueUrl(), "msg", 0, "group1", "dedup-1", region);
        assertNotNull(m1.getMessageId());

        // Purge clears both messages and the dedup cache
        service.purgeQueue(queue.getQueueUrl(), region);
        assertTrue(service.receiveMessage(queue.getQueueUrl(), 10, 0, 0, region).isEmpty(),
                "Queue must be empty after purge");

        // Re-send with the same dedup ID — cache was cleared so this is treated as a fresh send
        Message m2 = service.sendMessage(queue.getQueueUrl(), "msg", 0, "group1", "dedup-1", region);
        assertNotNull(m2.getMessageId());

        List<Message> received = service.receiveMessage(queue.getQueueUrl(), 10, 30, 0, region);
        assertEquals(1, received.size(), "One message must be in the queue after re-send");

        // Third send with same dedup ID — fresh cache entry from m2 deduplicates correctly
        Message m3 = service.sendMessage(queue.getQueueUrl(), "msg", 0, "group1", "dedup-1", region);
        assertEquals(m2.getMessageId(), m3.getMessageId(),
                "Dedup must work with the fresh cache entry after purge");
    }

    @Test
    void purgeQueuePreservesFifoDeduplicationCacheByDefault() {
        String region = "eu-west-1";
        // Default service has clearFifoDeduplicationCacheOnPurge=false
        Queue queue = SqsFifoQueues.create(sqsService, "dedup-preserve.fifo",
                Map.of("ContentBasedDeduplication", "true"), region);

        // Send and then purge — messages are gone but dedup cache is intact
        sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, "group1", "dedup-1", region);
        sqsService.purgeQueue(queue.getQueueUrl(), region);

        assertTrue(sqsService.receiveMessage(queue.getQueueUrl(), 10, 0, 0, region).isEmpty(),
                "Queue must be empty after purge");

        // Re-send with the same dedup ID. Purging removed the original message,
        // but does not end its five-minute deduplication interval.
        sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, "group1", "dedup-1", region);

        List<Message> received = sqsService.receiveMessage(queue.getQueueUrl(), 10, 30, 0, region);
        assertTrue(received.isEmpty(),
                "A duplicate must remain suppressed after purge during the deduplication interval");
    }

    @Test
    void purgeQueueClearsDedupStoreWhenEnabled() {
        String region = "eu-west-1";

        InMemoryStorage<String, Map<String, Long>> dedupStore = new InMemoryStorage<>();
        SqsService service = new SqsService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), dedupStore,
                30, 1048576, BASE_URL, new RegionResolver("us-east-1", "000000000000"), true, null);

        Queue queue = SqsFifoQueues.create(service, "dedup-store-clear.fifo",
                Map.of("ContentBasedDeduplication", "true"), region);

        // Send a message — dedup entry must be persisted to the store
        service.sendMessage(queue.getQueueUrl(), "msg", 0, "group1", "dedup-1", region);
        assertFalse(dedupStore.keys().isEmpty(),
                "Dedup store must have an entry after sending a FIFO message");

        // Purge with flag enabled — dedupStore entry for the queue must be removed
        service.purgeQueue(queue.getQueueUrl(), region);
        assertTrue(dedupStore.keys().isEmpty(),
                "Dedup store must be empty after purge with clearFifoDeduplicationCacheOnPurge=true");
    }

    @Test
    void sendMessage_usesQueueMaximumMessageSizeAttribute() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("big-queue",
                Map.of("MaximumMessageSize", "524288"), region);
        String body = "x".repeat(300_000);

        assertDoesNotThrow(() -> sqsService.sendMessage(queue.getQueueUrl(), body, 0, region),
                "Body within the queue's MaximumMessageSize must be accepted");
    }

    @Test
    void sendMessage_oversize_errorReportsQueueLimit() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("limited-queue",
                Map.of("MaximumMessageSize", "2048"), region);
        String oversized = "x".repeat(3000);

        AwsException ex = assertThrows(AwsException.class,
                () -> sqsService.sendMessage(queue.getQueueUrl(), oversized, 0, region));
        assertTrue(ex.getMessage().contains("2048"),
                "Error message must reference the queue's configured MaximumMessageSize, got: " + ex.getMessage());
    }

    @Test
    void sendMessage_attributesCountTowardsLimit() {
        Queue queue = sqsService.createQueue("attr-limit-queue",
                Map.of("MaximumMessageSize", "2048"), "us-west-1");
        String body = "x".repeat(2040);
        Map<String, MessageAttributeValue> attrs = Map.of(
                "key", new MessageAttributeValue("value", "String"));

        // Body alone fits; body + attributes exceed the 2048 byte limit.
        assertThrows(AwsException.class,
                () -> sqsService.sendMessage(queue.getQueueUrl(), body, 0, null, null, attrs, "us-east-1"));
    }

    @Test
    void messageAttributeSize_countsUtf8BytesOfNameTypeAndStringValue() {
        assertEquals(6 + 6 + 6, SqsService.messageAttributeSize("na\u00efve", "String", "\u20acuro", null));
    }

    @Test
    void messageAttributeSize_countsDecodedBinaryLength() {
        assertEquals(3 + 6 + 6, SqsService.messageAttributeSize("bin", "Binary", null, "AAECAwQF"));
    }

    @Test
    void messageAttributeSize_countsInvalidBase64AsItsUtf8Length() {
        assertEquals(3 + 6 + 11, SqsService.messageAttributeSize("bin", "Binary", null, "not base64!"));
    }

    @Test
    void messageAttributeSize_countsAnAttributeWithNoDataType() {
        assertEquals(3 + 5, SqsService.messageAttributeSize("big", null, "value", null));
    }

    @Test
    void computeMessageSize_countsEachAttributeLikeItsWireFields() {
        Map<String, MessageAttributeValue> attrs = Map.of(
                "na\u00efve", new MessageAttributeValue("\u20acuro", "String"),
                "bin", new MessageAttributeValue(new byte[] {0, 1, 2, 3, 4, 5}, "Binary"));

        assertEquals(4 + 18 + 15, SqsService.computeMessageSize("body", attrs));
    }

    @Test
    void addPermission_appendsLabelledStatementToPolicy() {
        Queue queue = sqsService.createQueue("perm-queue", null, "us-east-1");
        sqsService.addPermission(queue.getQueueUrl(), "share",
                List.of("111122223333"), List.of("SendMessage", "ReceiveMessage"), "us-east-1");

        String policy = sqsService.getQueueAttributes(queue.getQueueUrl(),
                List.of("Policy"), "us-east-1").get("Policy");
        assertNotNull(policy, "Policy attribute must be set after AddPermission");
        assertTrue(policy.contains("\"Sid\":\"share\""));
        assertTrue(policy.contains("arn:aws:iam::111122223333:root"));
        assertTrue(policy.contains("SQS:SendMessage"));
        assertTrue(policy.contains("SQS:ReceiveMessage"));
    }

    @Test
    void addPermission_duplicateLabel_throws() {
        Queue queue = sqsService.createQueue("perm-queue", null, "us-east-1");
        sqsService.addPermission(queue.getQueueUrl(), "share",
                List.of("111122223333"), List.of("SendMessage"), "us-east-1");
        AwsException ex = assertThrows(AwsException.class, () ->
                sqsService.addPermission(queue.getQueueUrl(), "share",
                        List.of("444455556666"), List.of("ReceiveMessage"), "us-east-1"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
    }

    @Test
    void addPermission_queueDoesNotExist_throws() {
        AwsException ex = assertThrows(AwsException.class, () ->
                sqsService.addPermission(BASE_URL + "/000000000000/missing", "share",
                        List.of("111122223333"), List.of("SendMessage"), "us-east-1"));
        assertEquals("AWS.SimpleQueueService.NonExistentQueue", ex.getErrorCode());
    }

    @Test
    void removePermission_removesLabelledStatement() {
        Queue queue = sqsService.createQueue("perm-queue", null, "us-east-1");
        sqsService.addPermission(queue.getQueueUrl(), "a",
                List.of("111122223333"), List.of("SendMessage"), "us-east-1");
        sqsService.addPermission(queue.getQueueUrl(), "b",
                List.of("444455556666"), List.of("ReceiveMessage"), "us-east-1");

        sqsService.removePermission(queue.getQueueUrl(), "a", "us-east-1");

        String policy = sqsService.getQueueAttributes(queue.getQueueUrl(),
                List.of("Policy"), "us-east-1").get("Policy");
        assertNotNull(policy);
        assertFalse(policy.contains("\"Sid\":\"a\""));
        assertTrue(policy.contains("\"Sid\":\"b\""));
    }

    @Test
    void removePermission_lastStatement_removesPolicyAttribute() {
        Queue queue = sqsService.createQueue("perm-queue", null, "us-east-1");
        sqsService.addPermission(queue.getQueueUrl(), "only",
                List.of("111122223333"), List.of("SendMessage"), "us-east-1");
        sqsService.removePermission(queue.getQueueUrl(), "only", "us-east-1");

        String policy = sqsService.getQueueAttributes(queue.getQueueUrl(),
                List.of("Policy"), "us-east-1").get("Policy");
        assertNull(policy, "Policy must be removed when last statement is dropped");
    }

    @Test
    void removePermission_unknownLabel_throws() {
        Queue queue = sqsService.createQueue("perm-queue", null, "us-east-1");
        AwsException ex = assertThrows(AwsException.class, () ->
                sqsService.removePermission(queue.getQueueUrl(), "ghost", "us-east-1"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
    }

    @Test
    void removePermission_queueDoesNotExist_throws() {
        AwsException ex = assertThrows(AwsException.class, () ->
                sqsService.removePermission(BASE_URL + "/000000000000/missing", "share", "us-east-1"));
        assertEquals("AWS.SimpleQueueService.NonExistentQueue", ex.getErrorCode());
    }

    @Test
    void fifoQueueGroupLockBlocksAcrossCallsButNotWithin() {
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "group-lock.fifo", region);
        for (int i = 1; i <= 5; i++) {
            sqsService.sendMessage(queue.getQueueUrl(), "msg" + i, 0, "g1", "d" + i, region);
        }

        // First call drains all five from the single group.
        List<Message> first = sqsService.receiveMessage(queue.getQueueUrl(), 10, 30, 0, region);
        assertEquals(5, first.size());

        // Second call returns nothing because g1 is in-flight.
        assertTrue(sqsService.receiveMessage(queue.getQueueUrl(), 10, 30, 0, region).isEmpty());
    }

    @Test
    void fifoQueueGroupUnlocksAfterAllInFlightMessagesDeleted() {
        String region = "eu-west-1";
        Queue queue = SqsFifoQueues.create(sqsService, "unlock-test.fifo", region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg1", 0, "g1", "d1", region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg2", 0, "g1", "d2", region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg3", 0, "g1", "d3", region);

        // Partial drain: MaxNumberOfMessages=2 returns msg1 + msg2
        List<Message> first = sqsService.receiveMessage(queue.getQueueUrl(), 2, 30, 0, region);
        assertEquals(2, first.size());
        assertEquals("msg1", first.get(0).getBody());
        assertEquals("msg2", first.get(1).getBody());

        // Group still locked — msg3 is not returned
        assertTrue(sqsService.receiveMessage(queue.getQueueUrl(), 10, 30, 0, region).isEmpty());

        // Delete both in-flight messages → group unlocks
        sqsService.deleteMessage(queue.getQueueUrl(), first.get(0).getReceiptHandle(), region);
        sqsService.deleteMessage(queue.getQueueUrl(), first.get(1).getReceiptHandle(), region);

        // Now msg3 should be available
        List<Message> third = sqsService.receiveMessage(queue.getQueueUrl(), 10, 30, 0, region);
        assertEquals(1, third.size());
        assertEquals("msg3", third.get(0).getBody());
    }

    private static String queueArn(String name) {
        return "arn:aws:sqs:us-east-1:000000000000:" + name;
    }

    @Test
    void startMessageMoveTask_storesTaskRetrievableByListMessageMoveTasks() {
        sqsService.createQueue("orders-dlq", null, "us-east-1");
        String dlqArn = queueArn("orders-dlq");
        sqsService.createQueue("orders",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}"), "us-east-1");
        sqsService.createQueue("orders-replay", null, "us-east-1");
        String destArn = queueArn("orders-replay");

        String taskHandle = sqsService.startMessageMoveTask(dlqArn, destArn, 25, "us-east-1");

        assertNotNull(taskHandle);
        List<SqsService.MoveTask> tasks = sqsService.listMessageMoveTasks(dlqArn, "us-east-1");
        SqsService.MoveTask task = tasks.get(0);
        assertEquals(taskHandle, task.taskHandle());
        assertEquals(dlqArn, task.sourceArn());
        assertEquals(destArn, task.destinationArn());
        assertEquals(25, task.maxNumberOfMessagesPerSecond());
    }

    /**
     * The DLQ redrive path resolves a queue URL from the {@code deadLetterTargetArn} a client read
     * back out of GetQueueAttributes, and SQS mints that ARN with the region's own partition. The
     * resolver used to require a literal {@code arn:aws:sqs:}, so in GovCloud or China it returned
     * null, the move block was skipped, and messages stayed on the source queue with nothing
     * logged. A silent redrive failure is the worst shape this bug takes.
     */
    @ParameterizedTest
    @CsvSource({
            "us-east-1,      arn:aws:sqs:us-east-1:000000000000:",
            "us-gov-west-1,  arn:aws-us-gov:sqs:us-gov-west-1:000000000000:",
            "cn-north-1,     arn:aws-cn:sqs:cn-north-1:000000000000:"})
    void startMessageMoveTask_acceptsAQueueArnFromAnyPartition(String region, String arnPrefix) {
        sqsService.createQueue("p-dlq", null, region);
        String dlqArn = arnPrefix + "p-dlq";
        sqsService.createQueue("p-src",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}"), region);
        sqsService.createQueue("p-dest", null, region);

        String taskHandle = sqsService.startMessageMoveTask(dlqArn, arnPrefix + "p-dest", 5, region);

        assertNotNull(taskHandle);
        assertEquals(dlqArn, sqsService.listMessageMoveTasks(dlqArn, region).get(0).sourceArn());
    }

    /**
     * The ARN the emulator itself hands back must be the one it accepts. This is the assertion
     * that ties the two halves together rather than trusting a hand-written prefix.
     */
    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1", "cn-north-1"})
    void startMessageMoveTask_acceptsTheQueueArnGetQueueAttributesReturned(String region) {
        sqsService.createQueue("rt-dlq", null, region);
        String dlqArn = sqsService.getQueueAttributes(
                sqsService.getQueueUrl("rt-dlq", region), List.of("QueueArn"), region).get("QueueArn");
        sqsService.createQueue("rt-src",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}"), region);
        sqsService.createQueue("rt-dest", null, region);
        String destArn = sqsService.getQueueAttributes(
                sqsService.getQueueUrl("rt-dest", region), List.of("QueueArn"), region).get("QueueArn");

        assertNotNull(sqsService.startMessageMoveTask(dlqArn, destArn, 5, region));
    }

    /**
     * Widening the partition must not turn "queue does not exist" into something softer: an ARN
     * naming a queue nobody created is still ResourceNotFound, exactly as a commercial one is.
     *
     * <p>Note the resolver takes only the account and queue name out of the ARN and looks them up
     * in the caller's region, so the ARN's own region is not enforced. That is pre-existing and
     * already applied to a cross-region commercial ARN; this change does not alter it.
     */
    @Test
    void startMessageMoveTask_foreignPartitionQueueThatDoesNotExistIsNotFound() {
        sqsService.createQueue("fp-dlq", null, "us-east-1");
        String dlqArn = queueArn("fp-dlq");
        sqsService.createQueue("fp-src",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}"), "us-east-1");

        AwsException ex = assertThrows(AwsException.class, () -> sqsService.startMessageMoveTask(
                dlqArn, "arn:aws-cn:sqs:cn-north-1:000000000000:never-created", 0, "us-east-1"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void startMessageMoveTask_destinationDoesNotExist_throwsResourceNotFound() {
        sqsService.createQueue("a-dlq", null, "us-east-1");
        String dlqArn = queueArn("a-dlq");
        sqsService.createQueue("a",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}"), "us-east-1");

        assertRefused("ResourceNotFoundException", 404,
                "The resource that you specified for the DestinationArn parameter doesn't exist.",
                () -> sqsService.startMessageMoveTask(dlqArn, queueArn("nope"), 0, "us-east-1"));
    }

    @Test
    void startMessageMoveTask_sourceDoesNotExist_throwsResourceNotFound() {
        assertRefused("ResourceNotFoundException", 404,
                "The resource that you specified for the SourceArn parameter doesn't exist.",
                () -> sqsService.startMessageMoveTask(queueArn("nope"), null, 0, "us-east-1"));
    }

    @Test
    void startMessageMoveTask_withoutDestinationKeepsMessageWithoutOriginalSource() throws Exception {
        Queue dlq = sqsService.createQueue("orphan-dlq", null, "us-east-1");
        String dlqArn = queueArn("orphan-dlq");
        sqsService.createQueue("orphan-source", Map.of("RedrivePolicy", redrivePolicy(dlqArn)), "us-east-1");
        sqsService.sendMessage(dlq.getQueueUrl(), "orphan", 0, null, null, "us-east-1");
        sqsService.sendMessage(dlq.getQueueUrl(), "next", 0, null, null, "us-east-1");

        String taskHandle = sqsService.startMessageMoveTask(dlqArn, null, 0, "us-east-1");

        awaitMoveTaskStatus(dlqArn, taskHandle, "COMPLETED");
        assertEquals(List.of("orphan", "next"), bodies(sqsService.peekMessages(dlq.getQueueUrl(), "us-east-1")));
    }

    @Test
    void startMessageMoveTask_withoutDestinationKeepsMessageWhoseOriginalSourceWasDeleted() throws Exception {
        Queue dlq = sqsService.createQueue("gone-dlq", null, "us-east-1");
        String dlqArn = queueArn("gone-dlq");
        Queue source = sqsService.createQueue("gone-source", Map.of("RedrivePolicy", redrivePolicy(dlqArn)), "us-east-1");
        // A sibling keeps the DLQ referenced by a redrive policy after the original source is gone.
        sqsService.createQueue("gone-sibling", Map.of("RedrivePolicy", redrivePolicy(dlqArn)), "us-east-1");
        sqsService.sendMessage(source.getQueueUrl(), "stranded", 0, null, null, "us-east-1");
        // Receiving past maxReceiveCount redrives the message into the DLQ with its original source recorded.
        assertEquals(1, sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, "us-east-1").size());
        assertEquals(0, sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, "us-east-1").size());
        assertEquals(List.of("stranded"), bodies(sqsService.peekMessages(dlq.getQueueUrl(), "us-east-1")));
        sqsService.deleteQueue(source.getQueueUrl(), "us-east-1");

        String taskHandle = sqsService.startMessageMoveTask(dlqArn, null, 0, "us-east-1");

        awaitMoveTaskStatus(dlqArn, taskHandle, "COMPLETED");
        assertEquals(List.of("stranded"), bodies(sqsService.peekMessages(dlq.getQueueUrl(), "us-east-1")));
    }

    @Test
    void createQueue_redrivePolicyNamingAMissingQueueIsRejectedAndTheQueueIsNotCreated() {
        String policy = redrivePolicy(queueArn("no-such-dlq"));

        AwsException ex = assertThrows(AwsException.class, () -> sqsService.createQueue("orders",
                Map.of("RedrivePolicy", policy), "us-east-1"));

        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(redrivePolicyRefusal(policy, MISSING_TARGET), ex.getMessage());
        assertThrows(AwsException.class, () -> sqsService.getQueueUrl("orders", "us-east-1"));
    }

    @Test
    void setQueueAttributes_redrivePolicyNamingAMissingQueueIsRejectedAndChangesNothing() {
        String policy = redrivePolicy(queueArn("no-such-dlq"));

        assertSetRefusedAndNothingStored("orders", Map.of("VisibilityTimeout", "7", "RedrivePolicy", policy),
                "InvalidParameterValue", redrivePolicyRefusal(policy, MISSING_TARGET));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-json", "[]", "5", "null", "   "})
    void redrivePolicyThatIsNotAJsonMapIsRefused(String policy) {
        assertRedrivePolicyRefused("orders", policy, "InvalidAttributeValue", NOT_A_JSON_MAP);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "1001", "-1", "4294967297", "\"0\"", "\"1001\""})
    void redrivePolicyWithAMaxReceiveCountOutOfRangeIsRefused(String count) {
        sqsService.createQueue("orders-dlq", null, "us-east-1");
        String policy = "{\"deadLetterTargetArn\": \"" + queueArn("orders-dlq") + "\", \"maxReceiveCount\": " + count + "}";

        assertRedrivePolicyRefused("orders", policy, "InvalidParameterValue",
                redrivePolicyRefusal(policy, countOutOfRange(count.replace("\"", ""))));
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '`', value = {
            "maxReceiveCount, {\"deadLetterTargetArn\": \"arn:aws:sqs:us-east-1:000000000000:orders-dlq\"}",
            "deadLetterTargetArn, {\"maxReceiveCount\": 5}"})
    void redrivePolicyWithoutAMandatoryAttributeIsRefused(String missing, String policy) {
        sqsService.createQueue("orders-dlq", null, "us-east-1");

        assertRedrivePolicyRefused("orders", policy, "InvalidParameterValue", redrivePolicyRefusal(policy,
                "Redrive policy does not contain mandatory attribute: " + missing + "."));
    }

    @ParameterizedTest
    @CsvSource({"orders, orders-dlq.fifo", "orders.fifo, orders-dlq"})
    void redrivePolicyNamingAQueueOfTheOtherTypeIsRefused(String sourceName, String dlqName) {
        createQueueOfNamedType(dlqName, Map.of());
        String policy = redrivePolicy(queueArn(dlqName));

        assertRedrivePolicyRefused(sourceName, policy, "InvalidParameterValue",
                redrivePolicyRefusal(policy, OTHER_QUEUE_TYPE));
    }

    @Test
    void redrivePolicyNamingAQueueInAnotherRegionIsRefusedEvenWhenBothRegionsHoldTheName() {
        sqsService.createQueue("orders-dlq", null, "us-east-1");
        sqsService.createQueue("orders-dlq", null, "eu-west-1");
        String policy = redrivePolicy(queueArn("orders-dlq").replace("us-east-1", "eu-west-1"));

        assertRedrivePolicyRefused("orders", policy, "InvalidParameterValue", redrivePolicyRefusal(policy,
                "Dead-letter target must be in same region as the source."));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:sns:us-east-1:000000000000:orders-topic",
            "arn:aws:sns:eu-west-1:000000000000:orders-topic",
            "arn:aws:lambda:us-east-1:000000000000:function:orders",
            "arn:aws-cn:sns:cn-north-1:000000000000:orders-topic"})
    void redrivePolicyNamingAResourceOfAnotherServiceIsRefused(String targetArn) {
        String policy = redrivePolicy(targetArn);

        assertRedrivePolicyRefused("orders", policy, "InvalidParameterValue",
                redrivePolicyRefusal(policy, NOT_A_QUEUE));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"not-an-arn\"",
            "\"http://localhost:4566/000000000000/kept-dlq\"",
            "[\"arn:aws:sqs:us-east-1:000000000000:kept-dlq\"]"})
    void redrivePolicyWithATargetThatIsNotAnArnIsRefused(String target) {
        String policy = "{\"deadLetterTargetArn\":" + target + ",\"maxReceiveCount\":3}";

        assertRedrivePolicyRefused("orders", policy, "InvalidParameterValue",
                redrivePolicyRefusal(policy, NOT_AN_ARN));
    }

    @Test
    void redrivePolicyWithACountOutOfRangeIsRefusedForItsCountBeforeItsTarget() {
        String policy = redrivePolicy("not-an-arn", 0);

        assertRedrivePolicyRefused("orders", policy, "InvalidParameterValue",
                redrivePolicyRefusal(policy, countOutOfRange("0")));
    }

    @ParameterizedTest
    @CsvSource({"aws-cn, cn-north-1", "aws-us-gov, us-gov-west-1"})
    void redrivePolicyNamingAQueueInAnotherPartitionsRegionIsStored(String partition, String region) {
        sqsService.createQueue("orders-dlq", null, region);
        String policy = storedRedrivePolicy("arn:" + partition + ":sqs:" + region + ":000000000000:orders-dlq", 3);

        assertRedrivePolicyReadsBack(policy, policy, region);
    }

    @Test
    void aQueueStoredWithATargetThatIsNotAQueueKeepsWorking() {
        String region = "us-east-1";
        InMemoryStorage<String, Queue> store = new InMemoryStorage<>();
        String queueUrl = new SqsService(store, 30, 1048576, BASE_URL, clock)
                .createQueue("orders", null, region).getQueueUrl();
        String policy = redrivePolicy("arn:aws:sns:us-east-1:000000000000:orders-topic");
        SqsService service = reopenWithStoredAttributes(store, "orders",
                attributes -> attributes.put("RedrivePolicy", policy));

        assertEquals(queueUrl, service.createQueue("orders", Map.of("RedrivePolicy", policy), region).getQueueUrl());
        service.sendMessage(queueUrl, "body", 0, region);
        for (int receive = 0; receive < 2; receive++) {
            assertEquals("body", service.receiveMessage(queueUrl, 1, 0, 0, region).getFirst().getBody());
        }
        service.setQueueAttributes(queueUrl, Map.of("VisibilityTimeout", "7"), region);
        assertEquals(policy, service.getQueueAttributes(queueUrl, List.of("RedrivePolicy"), region)
                .get("RedrivePolicy"));
        service.setQueueAttributes(queueUrl, Map.of("RedrivePolicy", ""), region);
        assertFalse(service.getQueueAttributes(queueUrl, List.of("All"), region).containsKey("RedrivePolicy"));
    }

    @Test
    void redrivePolicyNamingAMissingQueueIsRefusedWithThePolicyAsSent() {
        String policy = redrivePolicy(queueArn("no-such-dlq")).replace(":\"", ": \"");

        assertRedrivePolicyRefused("orders", policy, "InvalidParameterValue",
                redrivePolicyRefusal(policy, MISSING_TARGET));
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '`', value = {"1, 1", "1000, 1000", "\"3\", 3", "\"1000\", 1000", "\"003\", 3"})
    void redrivePolicyWithAMaxReceiveCountInRangeIsStoredWithANumber(String count, int stored) {
        sqsService.createQueue("orders-dlq", null, "us-east-1");
        String dlqArn = queueArn("orders-dlq");

        assertRedrivePolicyReadsBack("{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":" + count + "}",
                storedRedrivePolicy(dlqArn, stored), "us-east-1");
    }

    /** A FIFO queue when the name ends in {@code .fifo}, otherwise a standard one. */
    private Queue createQueueOfNamedType(String queueName, Map<String, String> attributes) {
        return queueName.endsWith(".fifo")
                ? SqsFifoQueues.create(sqsService, queueName, attributes, "us-east-1")
                : sqsService.createQueue(queueName, attributes, "us-east-1");
    }

    /** SetQueueAttributes keeps the policy the queue had, and CreateQueue makes no queue. */
    private void assertRedrivePolicyRefused(String queueName, String policy, String code, String message) {
        String suffix = queueName.endsWith(".fifo") ? ".fifo" : "";
        createQueueOfNamedType("kept-dlq" + suffix, Map.of());
        String kept = redrivePolicy(queueArn("kept-dlq" + suffix));
        String queueUrl = createQueueOfNamedType(queueName, Map.of("RedrivePolicy", kept)).getQueueUrl();
        String createdName = "created-" + queueName;

        assertRefused(code, message,
                () -> sqsService.setQueueAttributes(queueUrl, Map.of("RedrivePolicy", policy), "us-east-1"));
        assertRefused(code, message, () -> createQueueOfNamedType(createdName, Map.of("RedrivePolicy", policy)));
        assertEquals(storedRedrivePolicy(queueArn("kept-dlq" + suffix), 1), sqsService.getQueueAttributes(queueUrl,
                List.of("RedrivePolicy"), "us-east-1").get("RedrivePolicy"));
        assertThrows(AwsException.class, () -> sqsService.getQueueUrl(createdName, "us-east-1"));
    }

    @Test
    void redrivePolicyWithAStringMaxReceiveCountKeepsItsOtherMembersAndTheirOrder() {
        sqsService.createQueue("orders-dlq", null, "us-east-1");
        String policy = "{\"maxReceiveCount\":%s,\"note\":\"7\",\"deadLetterTargetArn\":\"" + queueArn("orders-dlq") + "\"}";

        assertRedrivePolicyReadsBack(policy.formatted("\"3\""), policy.formatted("3"), "us-east-1");
    }

    @Test
    void redrivePolicyWithAMaxReceiveCountThatIsNotAnIntegerIsStoredAsSent() {
        sqsService.createQueue("orders-dlq", null, "us-east-1");
        String policy = "{\"deadLetterTargetArn\":\"" + queueArn("orders-dlq") + "\",\"maxReceiveCount\":\"many\"}";

        assertRedrivePolicyReadsBack(policy, policy, "us-east-1");
    }

    /** CreateQueue and SetQueueAttributes both store {@code policy} as {@code stored}. */
    private void assertRedrivePolicyReadsBack(String policy, String stored, String region) {
        Queue created = sqsService.createQueue("orders-created", Map.of("RedrivePolicy", policy), region);
        Queue updated = sqsService.createQueue("orders-updated", null, region);
        sqsService.setQueueAttributes(updated.getQueueUrl(), Map.of("RedrivePolicy", policy), region);

        for (Queue queue : List.of(created, updated)) {
            assertEquals(stored, sqsService.getQueueAttributes(queue.getQueueUrl(), List.of("RedrivePolicy"), region)
                    .get("RedrivePolicy"));
        }
    }

    @Test
    void createQueue_recreateMatchesAMaxReceiveCountSentAsAStringOrANumber() {
        sqsService.createQueue("orders-dlq", null, "us-east-1");
        String dlqArn = queueArn("orders-dlq");
        String queueUrl = sqsService.createQueue("orders", Map.of("RedrivePolicy", redrivePolicy(dlqArn, 3)),
                "us-east-1").getQueueUrl();

        assertRecreateMatchesCountThree(sqsService, queueUrl, dlqArn);
    }

    @Test
    void aQueueSavedWithAStringMaxReceiveCountKeepsWorking() {
        InMemoryStorage<String, Queue> store = new InMemoryStorage<>();
        SqsService original = new SqsService(store, 30, 1048576, BASE_URL, clock);
        Queue dlq = original.createQueue("orders-dlq", null, "us-east-1");
        String dlqArn = queueArn("orders-dlq");
        String queueUrl = original.createQueue("orders", null, "us-east-1").getQueueUrl();
        // What a build that stored the string wrote.
        String saved = redrivePolicy(dlqArn, 3);
        SqsService service = reopenWithStoredAttributes(store, "orders",
                attributes -> attributes.put("RedrivePolicy", saved));

        assertEquals(saved, service.getQueueAttributes(queueUrl, List.of("RedrivePolicy"), "us-east-1")
                .get("RedrivePolicy"));
        assertEquals(List.of(queueUrl), service.listDeadLetterSourceQueues(dlq.getQueueUrl(), "us-east-1"));
        assertRecreateMatchesCountThree(service, queueUrl, dlqArn);

        service.sendMessage(queueUrl, "m", 0, null, null, "us-east-1");
        for (int receive = 1; receive <= 3; receive++) {
            assertEquals(1, service.receiveMessage(queueUrl, 1, 0, 0, "us-east-1").size());
        }
        assertEquals(0, service.receiveMessage(queueUrl, 1, 0, 0, "us-east-1").size());
        assertEquals(List.of("m"), bodies(service.peekMessages(dlq.getQueueUrl(), "us-east-1")));

        service.setQueueAttributes(queueUrl, Map.of("RedrivePolicy", saved), "us-east-1");
        assertEquals(storedRedrivePolicy(dlqArn, 3), service.getQueueAttributes(queueUrl, List.of("RedrivePolicy"),
                "us-east-1").get("RedrivePolicy"));
    }

    private static void assertRecreateMatchesCountThree(SqsService service, String queueUrl, String dlqArn) {
        for (String same : List.of(redrivePolicy(dlqArn, 3), storedRedrivePolicy(dlqArn, 3))) {
            assertEquals(queueUrl, service.createQueue("orders", Map.of("RedrivePolicy", same), "us-east-1")
                    .getQueueUrl());
        }
        AwsException conflict = assertThrows(AwsException.class, () -> service.createQueue("orders",
                Map.of("RedrivePolicy", redrivePolicy(dlqArn, 4)), "us-east-1"));
        assertEquals("QueueAlreadyExists", conflict.getErrorCode());
    }

    @Test
    void receiveMessage_deadLetterQueueDeletedAfterThePolicyWasSet_keepsTheMessage() {
        Queue dlq = sqsService.createQueue("deleted-dlq", null, "us-east-1");
        Queue source = sqsService.createQueue("deleted-dlq-source",
                Map.of("RedrivePolicy", redrivePolicy(queueArn("deleted-dlq"), 1)), "us-east-1");
        sqsService.sendMessage(source.getQueueUrl(), "m", 0, null, null, "us-east-1");
        assertEquals(1, sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, "us-east-1").size());
        sqsService.deleteQueue(dlq.getQueueUrl(), "us-east-1");

        assertEquals(1, sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, "us-east-1").size());
        assertEquals(List.of("m"), bodies(sqsService.peekMessages(source.getQueueUrl(), "us-east-1")));
    }

    @Test
    void receiveMessage_redrivePolicyChangedAfterFirstReceive_usesNewMaxReceiveCount() {
        Queue dlq = sqsService.createQueue("chg-dlq", null, "us-east-1");
        String dlqArn = queueArn("chg-dlq");
        Queue source = sqsService.createQueue("chg-source",
                Map.of("RedrivePolicy", redrivePolicy(dlqArn, 5)), "us-east-1");
        sqsService.sendMessage(source.getQueueUrl(), "m", 0, null, null, "us-east-1");
        assertEquals(1, sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, "us-east-1").size());

        sqsService.setQueueAttributes(source.getQueueUrl(),
                Map.of("RedrivePolicy", redrivePolicy(dlqArn, 1)), "us-east-1");

        assertEquals(0, sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, "us-east-1").size());
        assertEquals(List.of("m"), bodies(sqsService.peekMessages(dlq.getQueueUrl(), "us-east-1")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void receiveMessage_staleCachedPolicyWrittenBackAfterChange_isNotUsed() throws Exception {
        Queue dlq = sqsService.createQueue("stale-dlq", null, "us-east-1");
        String dlqArn = queueArn("stale-dlq");
        Queue source = sqsService.createQueue("stale-source",
                Map.of("RedrivePolicy", redrivePolicy(dlqArn, 5)), "us-east-1");
        sqsService.sendMessage(source.getQueueUrl(), "m", 0, null, null, "us-east-1");
        assertEquals(1, sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, "us-east-1").size());
        Field cacheField = SqsService.class.getDeclaredField("redrivePolicyCache");
        cacheField.setAccessible(true);
        Map<String, Object> cache = (Map<String, Object>) cacheField.get(sqsService);
        Map<String, Object> parsedFromOldPolicy = new HashMap<>(cache);

        sqsService.setQueueAttributes(source.getQueueUrl(),
                Map.of("RedrivePolicy", redrivePolicy(dlqArn, 1)), "us-east-1");
        // A receive that read the old policy text before the change writes its parse back late.
        cache.putAll(parsedFromOldPolicy);

        assertEquals(0, sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, "us-east-1").size());
        assertEquals(List.of("m"), bodies(sqsService.peekMessages(dlq.getQueueUrl(), "us-east-1")));
    }

    @Test
    void receiveMessage_redrivePolicyRemovedAfterFirstReceive_stopsRedriving() {
        Queue dlq = sqsService.createQueue("rm-dlq", null, "us-east-1");
        String dlqArn = queueArn("rm-dlq");
        Queue source = sqsService.createQueue("rm-source",
                Map.of("RedrivePolicy", redrivePolicy(dlqArn, 1)), "us-east-1");
        sqsService.sendMessage(source.getQueueUrl(), "m", 0, null, null, "us-east-1");
        assertEquals(1, sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, "us-east-1").size());

        sqsService.setQueueAttributes(source.getQueueUrl(), Map.of("RedrivePolicy", ""), "us-east-1");

        assertEquals(1, sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, "us-east-1").size());
        assertEquals(0, sqsService.peekMessages(dlq.getQueueUrl(), "us-east-1").size());
    }

    @Test
    void receiveMessage_queueRecreatedWithDifferentRedrivePolicy_doesNotInheritOldPolicy() {
        sqsService.createQueue("rc-dlq", null, "us-east-1");
        String dlqArn = queueArn("rc-dlq");
        Queue first = sqsService.createQueue("rc-source",
                Map.of("RedrivePolicy", redrivePolicy(dlqArn, 1)), "us-east-1");
        sqsService.sendMessage(first.getQueueUrl(), "old", 0, null, null, "us-east-1");
        assertEquals(1, sqsService.receiveMessage(first.getQueueUrl(), 1, 0, 0, "us-east-1").size());
        sqsService.deleteQueue(first.getQueueUrl(), "us-east-1");

        Queue second = sqsService.createQueue("rc-source",
                Map.of("RedrivePolicy", redrivePolicy(dlqArn, 5)), "us-east-1");
        sqsService.sendMessage(second.getQueueUrl(), "new", 0, null, null, "us-east-1");

        assertEquals(1, sqsService.receiveMessage(second.getQueueUrl(), 1, 0, 0, "us-east-1").size());
        assertEquals(1, sqsService.receiveMessage(second.getQueueUrl(), 1, 0, 0, "us-east-1").size());
    }

    @Test
    void startMessageMoveTask_movesEveryMessageOfANonDefaultAccountQueue() throws Exception {
        String account = "111111111111";
        RequestContext requestContext = new RequestContext();
        requestContext.setAccountId(account);
        Thread caller = Thread.currentThread();
        @SuppressWarnings("unchecked")
        Instance<RequestContext> requestContextInstance = mock(Instance.class);
        // Only the calling thread has a request scope; the move worker runs outside any request.
        when(requestContextInstance.get()).thenAnswer(invocation -> {
            if (Thread.currentThread() != caller) {
                throw new ContextNotActiveException();
            }
            return requestContext;
        });
        SqsService service = new SqsService(
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), requestContextInstance, "000000000000"),
                null, null, 30, 1048576, BASE_URL, new RegionResolver("us-east-1", account), false, null, clock);
        String dlqArn = "arn:aws:sqs:us-east-1:" + account + ":acct-dlq";
        Queue dlq = service.createQueue("acct-dlq", null, "us-east-1");
        service.createQueue("acct-source", Map.of("RedrivePolicy", redrivePolicy(dlqArn)), "us-east-1");
        Queue replay = service.createQueue("acct-replay", null, "us-east-1");
        for (String body : List.of("one", "two", "three")) {
            service.sendMessage(dlq.getQueueUrl(), body, 0, null, null, "us-east-1");
        }

        String taskHandle = service.startMessageMoveTask(
                dlqArn, "arn:aws:sqs:us-east-1:" + account + ":acct-replay", 0, "us-east-1");

        SqsMoveTasks.awaitStatus(service, dlqArn, taskHandle, "COMPLETED", "us-east-1");
        assertEquals(List.of("one", "two", "three"), bodies(service.peekMessages(replay.getQueueUrl(), "us-east-1")));
        assertEquals(List.of(), bodies(service.peekMessages(dlq.getQueueUrl(), "us-east-1")));
    }

    @Test
    void startMessageMoveTask_failedDeliveryLeavesSourceQueueOrderIntact() throws Exception {
        AtomicBoolean destinationStoreDown = new AtomicBoolean();
        SqsService service = serviceWithMessageStoreFailingFor("fail-replay", destinationStoreDown);
        Queue dlq = service.createQueue("fail-dlq", null, "us-east-1");
        String dlqArn = queueArn("fail-dlq");
        service.createQueue("fail-source", Map.of("RedrivePolicy", redrivePolicy(dlqArn)), "us-east-1");
        service.createQueue("fail-replay", null, "us-east-1");
        for (String body : List.of("first", "second", "third")) {
            service.sendMessage(dlq.getQueueUrl(), body, 0, null, null, "us-east-1");
        }
        destinationStoreDown.set(true);

        String taskHandle = service.startMessageMoveTask(dlqArn, queueArn("fail-replay"), 0, "us-east-1");

        SqsMoveTasks.awaitStatus(service, dlqArn, taskHandle, "COMPLETED", "us-east-1");
        assertEquals(List.of("first", "second", "third"), bodies(service.peekMessages(dlq.getQueueUrl(), "us-east-1")));
    }

    @Test
    void startMessageMoveTask_failedDeliveryRestoresTheSourceMessageUnchanged() throws Exception {
        AtomicBoolean destinationStoreDown = new AtomicBoolean();
        SqsService service = serviceWithMessageStoreFailingFor("held-replay", destinationStoreDown);
        Queue dlq = service.createQueue("held-dlq", null, "us-east-1");
        String dlqArn = queueArn("held-dlq");
        service.createQueue("held-source", Map.of("RedrivePolicy", redrivePolicy(dlqArn)), "us-east-1");
        service.createQueue("held-replay", null, "us-east-1");
        service.sendMessage(dlq.getQueueUrl(), "held", 0, null, null, "us-east-1");
        service.sendMessage(dlq.getQueueUrl(), "next", 0, null, null, "us-east-1");
        // A consumer holds the head message when the redrive starts.
        Message held = service.receiveMessage(dlq.getQueueUrl(), 1, 30, 0, "us-east-1").getFirst();
        String messageId = held.getMessageId();
        String receiptHandle = held.getReceiptHandle();
        Instant firstReceive = held.getFirstReceiveTimestamp();
        Instant visibleAt = held.getVisibleAt();
        assertEquals(1, held.getReceiveCount());
        destinationStoreDown.set(true);

        String taskHandle = service.startMessageMoveTask(dlqArn, queueArn("held-replay"), 0, "us-east-1");

        SqsMoveTasks.awaitStatus(service, dlqArn, taskHandle, "COMPLETED", "us-east-1");
        List<Message> dlqMessages = service.peekMessages(dlq.getQueueUrl(), "us-east-1");
        assertEquals(List.of("held", "next"), bodies(dlqMessages));
        Message restored = dlqMessages.getFirst();
        assertEquals(messageId, restored.getMessageId());
        assertEquals(1, restored.getReceiveCount());
        assertEquals(firstReceive, restored.getFirstReceiveTimestamp());
        assertEquals(receiptHandle, restored.getReceiptHandle());
        assertEquals(visibleAt, restored.getVisibleAt());
        Map<String, String> attributes = service.getQueueAttributes(dlq.getQueueUrl(),
                List.of("ApproximateNumberOfMessages", "ApproximateNumberOfMessagesNotVisible"), "us-east-1");
        assertEquals("1", attributes.get("ApproximateNumberOfMessages"));
        assertEquals("1", attributes.get("ApproximateNumberOfMessagesNotVisible"));
    }

    @Test
    void startMessageMoveTask_failedDeliveryLeavesNoCopyInTheDestination() throws Exception {
        AtomicBoolean destinationStoreDown = new AtomicBoolean();
        SqsService service = serviceWithMessageStoreFailingFor("dup-replay", destinationStoreDown);
        Queue dlq = service.createQueue("dup-dlq", null, "us-east-1");
        String dlqArn = queueArn("dup-dlq");
        service.createQueue("dup-source", Map.of("RedrivePolicy", redrivePolicy(dlqArn)), "us-east-1");
        Queue replay = service.createQueue("dup-replay", null, "us-east-1");
        for (String body : List.of("first", "second", "third")) {
            service.sendMessage(dlq.getQueueUrl(), body, 0, null, null, "us-east-1");
        }
        destinationStoreDown.set(true);

        String taskHandle = service.startMessageMoveTask(dlqArn, queueArn("dup-replay"), 0, "us-east-1");

        SqsMoveTasks.awaitStatus(service, dlqArn, taskHandle, "COMPLETED", "us-east-1");
        assertEquals(List.of(), bodies(service.peekMessages(replay.getQueueUrl(), "us-east-1")));
        assertEquals("0", service.getQueueAttributes(replay.getQueueUrl(),
                List.of("ApproximateNumberOfMessages"), "us-east-1").get("ApproximateNumberOfMessages"));
        assertTrue(service.receiveMessage(replay.getQueueUrl(), 10, 0, 0, "us-east-1").isEmpty());
        assertEquals(List.of("first", "second", "third"), bodies(service.peekMessages(dlq.getQueueUrl(), "us-east-1")));
    }

    /** A service whose message store rejects writes for {@code queueName} while {@code down} is set. */
    private SqsService serviceWithMessageStoreFailingFor(String queueName, AtomicBoolean down) {
        InMemoryStorage<String, List<Message>> messageStore = new InMemoryStorage<>() {
            @Override
            public void put(String key, List<Message> value) {
                if (down.get() && key.endsWith("/" + queueName)) {
                    throw new IllegalStateException("destination store unavailable");
                }
                super.put(key, value);
            }
        };
        return new SqsService(new InMemoryStorage<>(), messageStore, null, 30, 1048576, BASE_URL,
                new RegionResolver("us-east-1", "000000000000"), false, null, clock);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> bodies(List<Message> messages) {
        return messages.stream().map(Message::getBody).toList();
    }

    @Test
    void startMessageMoveTask_sourceIsNotDeadLetterQueue_throwsInvalidParameterValue() {
        sqsService.createQueue("just-a-queue", null, "us-east-1");
        sqsService.createQueue("dest", null, "us-east-1");

        AwsException ex = assertThrows(AwsException.class, () ->
                sqsService.startMessageMoveTask(queueArn("just-a-queue"),
                        queueArn("dest"), 0, "us-east-1"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
    }

    @Test
    void startMessageMoveTask_doesNotMatchSubstringOfAnotherQueueArn() {
        // Regression: isDeadLetterQueue / listDeadLetterSourceQueues used to
        // substring-match the raw RedrivePolicy JSON, so a queue named "foo"
        // would be falsely treated as a DLQ when another queue's redrive policy
        // referenced ":foo-bar". Now both look at the parsed deadLetterTargetArn.
        sqsService.createQueue("dlq-real", null, "us-east-1");
        String realDlqArn = queueArn("dlq-real");
        sqsService.createQueue("main-real",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + realDlqArn + "\",\"maxReceiveCount\":\"1\"}"), "us-east-1");

        // Create a queue whose ARN is a strict prefix of realDlqArn.
        sqsService.createQueue("dlq", null, "us-east-1");
        String prefixArn = queueArn("dlq");
        sqsService.createQueue("dest", null, "us-east-1");

        AwsException ex = assertThrows(AwsException.class, () ->
                sqsService.startMessageMoveTask(prefixArn, queueArn("dest"), 0, "us-east-1"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());

        // listDeadLetterSourceQueues should also only return source queues whose
        // redrive policy references the exact ARN, not a substring match.
        assertEquals(0, sqsService.listDeadLetterSourceQueues(
                sqsService.getQueueUrl("dlq", "us-east-1"), "us-east-1").size());
        assertEquals(1, sqsService.listDeadLetterSourceQueues(
                sqsService.getQueueUrl("dlq-real", "us-east-1"), "us-east-1").size());
    }

    @Test
    void startMessageMoveTask_concurrentSecondTaskOnSameSource_throwsInvalidParameterValue() {
        sqsService.createQueue("d-concurrent", null, "us-east-1");
        String dlqArn = queueArn("d-concurrent");
        sqsService.createQueue("p-concurrent",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}"), "us-east-1");
        sqsService.createQueue("dest-concurrent", null, "us-east-1");
        String destArn = queueArn("dest-concurrent");

        sqsService.startMessageMoveTask(dlqArn, destArn, 0, "us-east-1");

        AwsException ex = assertThrows(AwsException.class, () ->
                sqsService.startMessageMoveTask(dlqArn, destArn, 0, "us-east-1"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertTrue(ex.getMessage().toLowerCase().contains("already a task running"));
    }

    @Test
    void cancelMessageMoveTask_unknownHandle_throwsResourceNotFound() {
        AwsException ex = assertThrows(AwsException.class, () ->
                sqsService.cancelMessageMoveTask("task-does-not-exist", "us-east-1"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void cancelMessageMoveTask_knownHandle_stopsBackgroundWorker() throws Exception {
        Queue dlq = sqsService.createQueue("d", null, "us-east-1");
        String dlqArn = queueArn("d");
        sqsService.createQueue("p",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}"), "us-east-1");
        sqsService.createQueue("dest", null, "us-east-1");
        String destArn = queueArn("dest");

        // Load enough messages that, at the throttled rate, the worker can't possibly
        // drain the queue before cancel is observed.
        for (int i = 0; i < 50; i++) {
            sqsService.sendMessage(dlq.getQueueUrl(), "msg-" + i, 0, null, null, "us-east-1");
        }

        String taskHandle = sqsService.startMessageMoveTask(dlqArn, destArn, 1, "us-east-1");
        assertEquals(1, sqsService.cancelMessageMoveTask(taskHandle, "us-east-1"));

        awaitMoveTaskStatus(dlqArn, taskHandle, "CANCELLED");
    }

    @Test
    void cancelMessageMoveTask_takesEffectWithoutWaitingOutTheRateInterval() throws Exception {
        Queue dlq = sqsService.createQueue("cancel-latency-dlq", null, "us-east-1");
        String dlqArn = queueArn("cancel-latency-dlq");
        sqsService.createQueue("cancel-latency-source",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}"),
                "us-east-1");
        sqsService.createQueue("cancel-latency-destination", null, "us-east-1");
        String destinationArn = queueArn("cancel-latency-destination");
        for (int i = 0; i < 50; i++) {
            sqsService.sendMessage(dlq.getQueueUrl(), "msg-" + i, 0, null, null, "us-east-1");
        }

        // At one message per second the worker sleeps a full second between moves. AWS
        // reflects a cancel immediately (CANCELLING, then CANCELLED once nothing is in
        // flight); the worker must be woken, not left to sleep out its interval.
        String taskHandle = sqsService.startMessageMoveTask(dlqArn, destinationArn, 1, "us-east-1");
        sqsService.cancelMessageMoveTask(taskHandle, "us-east-1");

        String statusRightAfterCancel = moveTaskStatus(dlqArn, taskHandle);
        assertTrue("CANCELLING".equals(statusRightAfterCancel) || "CANCELLED".equals(statusRightAfterCancel),
                "expected CANCELLING or CANCELLED right after CancelMessageMoveTask returned, was " + statusRightAfterCancel);

        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300);
        while (!"CANCELLED".equals(moveTaskStatus(dlqArn, taskHandle))) {
            assertTrue(System.nanoTime() < deadline,
                    "move task still " + moveTaskStatus(dlqArn, taskHandle) + " 300 ms after the cancel");
            Thread.sleep(5);
        }
        assertEquals(1, sqsService.listMessageMoveTasks(dlqArn, "us-east-1").size());
    }

    @Test
    void cancelMessageMoveTask_statusNeverRegressesToRunningWhileTheWorkerRecordsProgress() throws Exception {
        Queue dlq = sqsService.createQueue("cancel-stomp-dlq", null, "us-east-1");
        String dlqArn = queueArn("cancel-stomp-dlq");
        sqsService.createQueue("cancel-stomp-source",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}"),
                "us-east-1");
        sqsService.createQueue("cancel-stomp-destination", null, "us-east-1");
        String destinationArn = queueArn("cancel-stomp-destination");
        for (int i = 0; i < 3000; i++) {
            sqsService.sendMessage(dlq.getQueueUrl(), "msg-" + i, 0, null, null, "us-east-1");
        }

        // Unthrottled, so the worker records its count after every message while the cancel
        // lands: the two writers share the store's lock, and once the cancel has returned the
        // task must only ever read CANCELLING or CANCELLED.
        String taskHandle = sqsService.startMessageMoveTask(dlqArn, destinationArn, "us-east-1");
        sqsService.cancelMessageMoveTask(taskHandle, "us-east-1");

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        String status;
        while (!"CANCELLED".equals(status = moveTaskStatus(dlqArn, taskHandle))) {
            assertNotEquals("RUNNING", status, "a cancelled task reported RUNNING again");
            assertTrue(System.nanoTime() < deadline, "move task never reached CANCELLED, last seen " + status);
        }
    }

    @Test
    void cancelMessageMoveTask_acceptedCancelIsNotOverwrittenByTheWorkersTerminalWrite() throws Exception {
        sqsService = spy(sqsService);
        CountDownLatch terminalWriteReady = new CountDownLatch(1);
        CountDownLatch releaseTerminalWrite = new CountDownLatch(1);
        CompletableFuture<Void> terminalWriteFinished = new CompletableFuture<>();
        AtomicReference<Boolean> cancellationObserved = new AtomicReference<>();
        doAnswer(invocation -> {
            cancellationObserved.set(invocation.getArgument(2));
            terminalWriteReady.countDown();
            try {
                assertTrue(releaseTerminalWrite.await(5, TimeUnit.SECONDS));
                invocation.callRealMethod();
                terminalWriteFinished.complete(null);
                return null;
            } catch (Throwable failure) {
                terminalWriteFinished.completeExceptionally(failure);
                throw failure;
            }
        }).when(sqsService).finishMoveTask(any(), anyLong(),
                anyBoolean());

        Queue dlq = sqsService.createQueue("cancel-terminal-dlq", null, "us-east-1");
        String dlqArn = queueArn("cancel-terminal-dlq");
        sqsService.createQueue("cancel-terminal-source",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}"),
                "us-east-1");
        sqsService.createQueue("cancel-terminal-destination", null, "us-east-1");
        String destinationArn = queueArn("cancel-terminal-destination");
        sqsService.sendMessage(dlq.getQueueUrl(), "msg", 0, null, null, "us-east-1");

        try {
            String taskHandle = sqsService.startMessageMoveTask(dlqArn, destinationArn, "us-east-1");
            assertTrue(terminalWriteReady.await(5, TimeUnit.SECONDS));
            assertEquals(Boolean.FALSE, cancellationObserved.get());
            sqsService.cancelMessageMoveTask(taskHandle, "us-east-1");
            assertEquals("CANCELLING", moveTaskStatus(dlqArn, taskHandle));
            releaseTerminalWrite.countDown();
            terminalWriteFinished.get(5, TimeUnit.SECONDS);
            assertEquals("CANCELLED", moveTaskStatus(dlqArn, taskHandle));
        } finally {
            releaseTerminalWrite.countDown();
            sqsService.stop();
        }
    }

    private String moveTaskStatus(String sourceArn, String taskHandle) {
        return sqsService.listMessageMoveTasks(sourceArn, "us-east-1").stream()
                .filter(task -> task.taskHandle().equals(taskHandle))
                .map(SqsService.MoveTask::status)
                .findFirst()
                .orElse("<absent>");
    }

    @Test
    void completedMessageMoveTasks_areBoundedToRecentSummaries() throws Exception {
        sqsService.createQueue("terminal-cap-dlq", null, "us-east-1");
        String dlqArn = queueArn("terminal-cap-dlq");
        sqsService.createQueue("terminal-cap-source",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}"),
                "us-east-1");
        sqsService.createQueue("terminal-cap-destination", null, "us-east-1");
        String destinationArn = queueArn("terminal-cap-destination");

        List<String> taskHandles = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            String taskHandle = sqsService.startMessageMoveTask(dlqArn, destinationArn, 0, "us-east-1");
            taskHandles.add(taskHandle);
            for (int attempt = 0; attempt < 50; attempt++) {
                if (sqsService.listMessageMoveTasks(dlqArn, "us-east-1").stream()
                        .anyMatch(task -> task.taskHandle().equals(taskHandle) && "COMPLETED".equals(task.status()))) {
                    break;
                }
                Thread.sleep(10);
            }
            assertTrue(sqsService.listMessageMoveTasks(dlqArn, "us-east-1").stream()
                    .anyMatch(task -> task.taskHandle().equals(taskHandle) && "COMPLETED".equals(task.status())));
            if (i < 10) {
                clock.advance(Duration.ofSeconds(2));
            }
        }

        List<SqsService.MoveTask> recentTasks = sqsService.listMessageMoveTasks(dlqArn, "us-east-1");
        assertEquals(10, recentTasks.size());
        assertFalse(recentTasks.stream().anyMatch(task -> task.taskHandle().equals(taskHandles.getFirst())));

        clock.advance(Duration.ofHours(1).plusMillis(1));
        assertTrue(sqsService.listMessageMoveTasks(dlqArn, "us-east-1").isEmpty());
        AwsException ex = assertThrows(AwsException.class, () ->
                sqsService.cancelMessageMoveTask(taskHandles.getLast(), "us-east-1"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void completedMessageMoveTasks_areBoundedPerSourceQueue() throws Exception {
        sqsService.createQueue("per-source-dlq-a", null, "us-east-1");
        String sourceArnA = queueArn("per-source-dlq-a");
        sqsService.createQueue("per-source-source-a",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + sourceArnA + "\",\"maxReceiveCount\":\"1\"}"),
                "us-east-1");
        sqsService.createQueue("per-source-destination-a", null, "us-east-1");
        String destinationArnA = queueArn("per-source-destination-a");

        sqsService.createQueue("per-source-dlq-b", null, "us-east-1");
        String sourceArnB = queueArn("per-source-dlq-b");
        sqsService.createQueue("per-source-source-b",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + sourceArnB + "\",\"maxReceiveCount\":\"1\"}"),
                "us-east-1");
        sqsService.createQueue("per-source-destination-b", null, "us-east-1");
        String destinationArnB = queueArn("per-source-destination-b");

        for (int i = 0; i < 10; i++) {
            String taskHandle = sqsService.startMessageMoveTask(sourceArnA, destinationArnA, 0, "us-east-1");
            awaitMoveTaskStatus(sourceArnA, taskHandle, "COMPLETED");
            clock.advance(Duration.ofSeconds(2));
        }
        String taskHandleB = sqsService.startMessageMoveTask(sourceArnB, destinationArnB, 0, "us-east-1");
        awaitMoveTaskStatus(sourceArnB, taskHandleB, "COMPLETED");

        assertEquals(10, sqsService.listMessageMoveTasks(sourceArnA, "us-east-1").size());
        assertEquals(1, sqsService.listMessageMoveTasks(sourceArnB, "us-east-1").size());
    }

    @Test
    void cancelledMessageMoveTasks_areBoundedAndAllowTheNextTask() throws Exception {
        Queue dlq = sqsService.createQueue("cancel-cap-dlq", null, "us-east-1");
        String dlqArn = queueArn("cancel-cap-dlq");
        sqsService.createQueue("cancel-cap-source",
                Map.of("RedrivePolicy",
                        "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}"),
                "us-east-1");
        sqsService.createQueue("cancel-cap-destination", null, "us-east-1");
        String destinationArn = queueArn("cancel-cap-destination");
        for (int i = 0; i < 50; i++) {
            sqsService.sendMessage(dlq.getQueueUrl(), "msg-" + i, 0, null, null, "us-east-1");
        }

        List<String> taskHandles = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            String taskHandle = sqsService.startMessageMoveTask(dlqArn, destinationArn, 1, "us-east-1");
            taskHandles.add(taskHandle);
            sqsService.cancelMessageMoveTask(taskHandle, "us-east-1");
            awaitMoveTaskStatus(dlqArn, taskHandle, "CANCELLED");
            if (i < 10) {
                clock.advance(Duration.ofSeconds(2));
            }
        }

        List<SqsService.MoveTask> recentTasks = sqsService.listMessageMoveTasks(dlqArn, "us-east-1");
        assertEquals(10, recentTasks.size());
        assertFalse(recentTasks.stream().anyMatch(task -> task.taskHandle().equals(taskHandles.getFirst())));

        clock.advance(Duration.ofSeconds(2));
        String nextTask = sqsService.startMessageMoveTask(dlqArn, destinationArn, 1, "us-east-1");
        sqsService.cancelMessageMoveTask(nextTask, "us-east-1");
        awaitMoveTaskStatus(dlqArn, nextTask, "CANCELLED");

        clock.advance(Duration.ofHours(1).plusMillis(1));
        assertTrue(sqsService.listMessageMoveTasks(dlqArn, "us-east-1").isEmpty());
    }

    private void awaitMoveTaskStatus(String sourceArn, String taskHandle, String expectedStatus) {
        SqsMoveTasks.awaitStatus(sqsService, sourceArn, taskHandle, expectedStatus, "us-east-1");
    }

    @Test
    void fifoDedup_scopedToMessageGroup_acceptsSameDedupIdAcrossGroups() {
        String region = "eu-west-1";
        Queue fifo = sqsService.createQueue("fair.fifo",
                Map.of("FifoQueue", "true",
                        "DeduplicationScope", "messageGroup",
                        "FifoThroughputLimit", "perMessageGroupId"), region);
        sqsService.sendMessage(fifo.getQueueUrl(), "A", 0, "groupA", "sameDedup", region);
        sqsService.sendMessage(fifo.getQueueUrl(), "B", 0, "groupB", "sameDedup", region);
        List<Message> received = sqsService.receiveMessage(fifo.getQueueUrl(), 10, 30, 0, region);
        assertEquals(2, received.size());
    }

    @Test
    void fifoDedup_scopedToMessageGroup_dedupKeyHasNoCollisionFromDelimiterInIds() {
        // AWS allows '|' (and other punctuation) in both MessageGroupId and
        // MessageDeduplicationId, so a naive "group|dedup" cache key could collide:
        // (group="a",   dedup="b|c") and (group="a|b", dedup="c") both yield "a|b|c".
        // Both pairs must be treated as distinct messages.
        String region = "eu-west-1";
        Queue fifo = sqsService.createQueue("collision.fifo",
                Map.of("FifoQueue", "true",
                        "DeduplicationScope", "messageGroup",
                        "FifoThroughputLimit", "perMessageGroupId"), region);
        sqsService.sendMessage(fifo.getQueueUrl(), "A", 0, "a", "b|c", region);
        sqsService.sendMessage(fifo.getQueueUrl(), "B", 0, "a|b", "c", region);
        List<Message> received = sqsService.receiveMessage(fifo.getQueueUrl(), 10, 30, 0, region);
        assertEquals(2, received.size());
    }

    @Test
    void fifoDedup_queueScope_rejectsSameDedupIdAcrossGroups() {
        String region = "eu-west-1";
        Queue fifo = sqsService.createQueue("queue-scoped.fifo",
                Map.of("FifoQueue", "true"), region);
        sqsService.sendMessage(fifo.getQueueUrl(), "A", 0, "groupA", "sameDedup", region);
        sqsService.sendMessage(fifo.getQueueUrl(), "B", 0, "groupB", "sameDedup", region);
        List<Message> received = sqsService.receiveMessage(fifo.getQueueUrl(), 10, 30, 0, region);
        assertEquals(1, received.size());
    }

    @Test
    void validateBatchPayloadSize_underQueueLimit_succeeds() {
        Queue queue = sqsService.createQueue("batch-q", null, "us-east-1");
        sqsService.validateBatchPayloadSize(queue.getQueueUrl(), "us-east-1", 100_000);
    }

    @Test
    void validateBatchPayloadSize_overQueueLimit_throwsBatchRequestTooLong() {
        Queue queue = sqsService.createQueue("batch-q", null, "us-east-1");
        AwsException ex = assertThrows(AwsException.class, () ->
                sqsService.validateBatchPayloadSize(queue.getQueueUrl(), "us-east-1", 1_100_000));
        assertEquals("AWS.SimpleQueueService.BatchRequestTooLong", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("1048576"));
    }

    @Test
    void validateBatchPayloadSize_respectsCustomMaximumMessageSize() {
        Queue queue = sqsService.createQueue("batch-q",
                Map.of("MaximumMessageSize", "1048576"), "us-east-1");
        sqsService.validateBatchPayloadSize(queue.getQueueUrl(), "us-east-1", 1_000_000);
        AwsException ex = assertThrows(AwsException.class, () ->
                sqsService.validateBatchPayloadSize(queue.getQueueUrl(), "us-east-1", 1_048_577));
        assertEquals("AWS.SimpleQueueService.BatchRequestTooLong", ex.getErrorCode());
    }

    @Test
    void validateBatchPayloadSize_smallQueueMaximumMessageSize_usesFixedBatchLimit() {
        Queue queue = sqsService.createQueue("batch-small-q",
                Map.of("MaximumMessageSize", "1024"), "us-east-1");
        sqsService.validateBatchPayloadSize(queue.getQueueUrl(), "us-east-1", 3_000);
        sqsService.validateBatchPayloadSize(queue.getQueueUrl(), "us-east-1", 1_048_576);
        AwsException ex = assertThrows(AwsException.class, () ->
                sqsService.validateBatchPayloadSize(queue.getQueueUrl(), "us-east-1", 1_048_577));
        assertEquals("AWS.SimpleQueueService.BatchRequestTooLong", ex.getErrorCode());
    }

    @Test
    void validateBatchPayloadSize_raisedConfiguredMaxMessageSize_raisesBatchLimit() {
        SqsService raised = new SqsService(new InMemoryStorage<>(), 30, 2_097_152, BASE_URL, clock);
        Queue queue = raised.createQueue("batch-raised-q", null, "us-east-1");
        raised.validateBatchPayloadSize(queue.getQueueUrl(), "us-east-1", 1_572_864);
        AwsException ex = assertThrows(AwsException.class, () ->
                raised.validateBatchPayloadSize(queue.getQueueUrl(), "us-east-1", 2_097_153));
        assertEquals("AWS.SimpleQueueService.BatchRequestTooLong", ex.getErrorCode());
    }

    @Test
    void sendMessage_withAwsTraceHeader_isStoredAndReturnedOnReceive() {
        Queue q = sqsService.createQueue("traced", null, "us-east-1");
        sqsService.sendMessage(q.getQueueUrl(), "hi", 0, null, null, null,
                List.of(new SqsSystemAttributes.Attribute("AWSTraceHeader", "String",
                        "Root=1-5759e988-bd862e3fe1be46a994272793", null)), "us-east-1");
        List<Message> received = sqsService.receiveMessage(q.getQueueUrl(), 1, 30, 0, "us-east-1");
        assertEquals(1, received.size());
        assertEquals("Root=1-5759e988-bd862e3fe1be46a994272793", received.get(0).getAwsTraceHeader());
    }

    @Test
    void purgeQueueWithClearFifoDelegatesToSnsForFifoDedupOnSubscribedTopics() {
        String region = "us-east-1";
        SnsService sns = mock(SnsService.class);
        SqsService service = new SqsService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                30, 1048576, BASE_URL, new RegionResolver("us-east-1", "000000000000"), true, sns);
        Queue queue = service.createQueue("sns-dedup-delegate.fifo", Map.of("FifoQueue", "true"), region);
        service.purgeQueue(queue.getQueueUrl(), region);
        verify(sns).clearFifoDeduplicationCacheForSqsQueueSubscriptions(
                queue.getQueueUrl(), "us-east-1");
    }

    @Test
    void sendAndReceiveMessage_bareQueueName() {
        String region = "eu-west-1";
        sqsService.createQueue("bare-name-queue", null, region);

        Message sent = sqsService.sendMessage("bare-name-queue", "hello", 0, region);
        assertNotNull(sent.getMessageId());

        List<Message> received = sqsService.receiveMessage("bare-name-queue", 1, 30, 0, region);
        assertEquals(1, received.size());
        assertEquals("hello", received.get(0).getBody());
    }

    @Test
    void deleteQueue_bareQueueName() {
        String region = "eu-west-1";
        sqsService.createQueue("delete-bare", null, region);
        assertDoesNotThrow(() -> sqsService.deleteQueue("delete-bare", region));
        assertThrows(AwsException.class, () -> sqsService.deleteQueue("delete-bare", region));
    }

    @Test
    void getQueueAttributes_bareQueueName() {
        String region = "eu-west-1";
        sqsService.createQueue("attrs-bare", Map.of("VisibilityTimeout", "45"), region);
        Map<String, String> attrs = sqsService.getQueueAttributes("attrs-bare", List.of("VisibilityTimeout"), region);
        assertEquals("45", attrs.get("VisibilityTimeout"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deletingFifoHeadWakesParkedReceive(boolean inBatch) throws Exception {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("delete-wakeup.fifo", Map.of("FifoQueue", "true"), region);
        String queueUrl = queue.getQueueUrl();
        sqsService.sendMessage(queueUrl, "head", 0, "group", "head", region);
        Message next = sqsService.sendMessage(queueUrl, "next", 0, "group", "next", region);
        Message head = sqsService.receiveMessage(queueUrl, 1, 30, 0, region).getFirst();
        assertEquals("head", head.getBody());
        assertTrue(sqsService.receiveMessage(queueUrl, 1, 30, 0, region).isEmpty(),
                "The next message must remain blocked while the head is in flight");

        List<Message> received = receiveAfterAction(queueUrl, region, () -> {
            if (inBatch) {
                sqsService.deleteMessageInBatch(queueUrl, head.getReceiptHandle(), region);
            } else {
                sqsService.deleteMessage(queueUrl, head.getReceiptHandle(), region);
            }
        });
        assertEquals(1, received.size());
        assertEquals(next.getMessageId(), received.getFirst().getMessageId());
        assertEquals(1, received.getFirst().getReceiveCount());
    }

    @ParameterizedTest
    @CsvSource({"false,single", "true,single", "false,batch", "true,batch", "false,conditional", "true,conditional"})
    void returningMessageToQueueWakesParkedReceive(boolean fifo, String operation) throws Exception {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("visibility-wakeup" + (fifo ? ".fifo" : ""),
                fifo ? Map.of("FifoQueue", "true") : null, region);
        String queueUrl = queue.getQueueUrl();
        sqsService.sendMessage(queueUrl, "returned", 0, fifo ? "group" : null, fifo ? "message" : null, region);
        Message head = sqsService.receiveMessage(queueUrl, 1, 30, 0, region).getFirst();
        assertTrue(sqsService.receiveMessage(queueUrl, 1, 30, 0, region).isEmpty());

        List<Message> received = receiveAfterAction(queueUrl, region, () -> {
            switch (operation) {
                case "single" -> sqsService.changeMessageVisibility(queueUrl, head.getReceiptHandle(), 0, region);
                case "batch" -> {
                    List<SqsService.BatchResultEntry> results = sqsService.changeMessageVisibilityBatch(queueUrl,
                            List.of(new SqsService.ChangeVisibilityBatchEntry("return", head.getReceiptHandle(), 0)),
                            region);
                    assertTrue(results.getFirst().success());
                }
                case "conditional" -> assertTrue(sqsService.changeMessageVisibilityIfUnchanged(queueUrl,
                        head.getReceiptHandle(), head.getVisibleAt(), 0, region));
                default -> throw new AssertionError("Unknown visibility operation: " + operation);
            }
        });
        assertEquals(1, received.size());
        assertEquals(head.getMessageId(), received.getFirst().getMessageId());
        assertEquals(2, received.getFirst().getReceiveCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deadLetterRedriveWakesParkedReceive(boolean fifo) throws Exception {
        String region = "eu-west-1";
        String suffix = fifo ? ".fifo" : "";
        Map<String, String> attributes = fifo ? Map.of("FifoQueue", "true") : null;
        Queue dlq = sqsService.createQueue("wakeup-dlq" + suffix, attributes, region);
        String dlqArn = sqsService.getQueueAttributes(dlq.getQueueUrl(), List.of("QueueArn"), region).get("QueueArn");
        String policy = "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}";
        Queue source = sqsService.createQueue("wakeup-source" + suffix,
                fifo ? Map.of("FifoQueue", "true", "RedrivePolicy", policy) : Map.of("RedrivePolicy", policy), region);
        Message sent = sqsService.sendMessage(source.getQueueUrl(), "dead-lettered", 0,
                fifo ? "group" : null, fifo ? "message" : null, region);
        assertEquals(1, sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, region).size());

        List<Message> received = receiveAfterAction(dlq.getQueueUrl(), region, () ->
                assertTrue(sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, region).isEmpty()));
        assertEquals(1, received.size());
        assertEquals(sent.getMessageId(), received.getFirst().getMessageId());
        assertEquals("dead-lettered", received.getFirst().getBody());
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void messageMoveTaskWakesParkedDestination(boolean fifo, boolean explicitDestination) throws Exception {
        String region = "eu-west-1";
        String suffix = fifo ? ".fifo" : "";
        Map<String, String> attributes = fifo ? Map.of("FifoQueue", "true") : null;
        Queue dlq = sqsService.createQueue("move-wakeup-dlq" + suffix, attributes, region);
        String dlqArn = sqsService.getQueueAttributes(dlq.getQueueUrl(), List.of("QueueArn"), region).get("QueueArn");
        String policy = "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}";
        Queue source = sqsService.createQueue("move-wakeup-origin" + suffix,
                fifo ? Map.of("FifoQueue", "true", "RedrivePolicy", policy) : Map.of("RedrivePolicy", policy), region);
        Message sent = sqsService.sendMessage(source.getQueueUrl(), "moved", 0,
                fifo ? "group" : null, fifo ? "message" : null, region);
        sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, region);
        assertTrue(sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, region).isEmpty());
        Queue destination = explicitDestination
                ? sqsService.createQueue("move-wakeup-destination" + suffix, attributes, region) : source;
        String destinationArn = explicitDestination
                ? sqsService.getQueueAttributes(destination.getQueueUrl(), List.of("QueueArn"), region).get("QueueArn")
                : null;
        AtomicReference<String> task = new AtomicReference<>();

        List<Message> received = receiveAfterAction(destination.getQueueUrl(), region,
                () -> task.set(sqsService.startMessageMoveTask(dlqArn, destinationArn, region)));
        assertEquals(1, received.size());
        assertEquals("moved", received.getFirst().getBody());
        assertNotEquals(sent.getMessageId(), received.getFirst().getMessageId());
        assertEquals(1, received.getFirst().getReceiveCount());
        awaitMoveTaskStatus(dlqArn, task.get(), "COMPLETED");
    }

    @Test
    void messageMoveTaskWakesParkedFifoSource() throws Exception {
        String region = "eu-west-1";
        Queue dlq = sqsService.createQueue("moving-head-dlq.fifo", Map.of("FifoQueue", "true"), region);
        String dlqArn = sqsService.getQueueAttributes(dlq.getQueueUrl(), List.of("QueueArn"), region).get("QueueArn");
        String policy = "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}";
        sqsService.createQueue("moving-head-origin.fifo",
                Map.of("FifoQueue", "true", "RedrivePolicy", policy), region);
        Queue destination = sqsService.createQueue("moving-head-destination.fifo", Map.of("FifoQueue", "true"), region);
        String destinationArn = sqsService.getQueueAttributes(
                destination.getQueueUrl(), List.of("QueueArn"), region).get("QueueArn");
        sqsService.sendMessage(dlq.getQueueUrl(), "head", 0, "group", "head", region);
        Message next = sqsService.sendMessage(dlq.getQueueUrl(), "next", 0, "group", "next", region);
        assertEquals("head", sqsService.receiveMessage(dlq.getQueueUrl(), 1, 30, 0, region).getFirst().getBody());
        assertTrue(sqsService.receiveMessage(dlq.getQueueUrl(), 1, 30, 0, region).isEmpty());
        AtomicReference<String> task = new AtomicReference<>();
        try {
            List<Message> received = receiveAfterAction(dlq.getQueueUrl(), region,
                    () -> task.set(sqsService.startMessageMoveTask(dlqArn, destinationArn, 1, region)));
            assertEquals(1, received.size());
            assertEquals(next.getMessageId(), received.getFirst().getMessageId());
            assertEquals(1, received.getFirst().getReceiveCount());
        } finally {
            if (task.get() != null) {
                sqsService.cancelMessageMoveTask(task.get(), region);
                awaitMoveTaskStatus(dlqArn, task.get(), "CANCELLED");
            }
        }
    }

    @Test
    void redriveBetweenEmptyCheckAndWaitDoesNotLoseWakeup() throws Exception {
        String region = "eu-west-1";
        Queue dlq = sqsService.createQueue("check-wait-dlq", null, region);
        String dlqArn = sqsService.getQueueAttributes(dlq.getQueueUrl(), List.of("QueueArn"), region).get("QueueArn");
        String policy = "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}";
        Queue source = sqsService.createQueue("check-wait-source", Map.of("RedrivePolicy", policy), region);
        Message sent = sqsService.sendMessage(source.getQueueUrl(), "redriven", 0, region);
        sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, region);
        assertTrue(sqsService.receiveMessage(dlq.getQueueUrl(), 1, 30, 0, region).isEmpty());

        // Hold the actual wait monitor to stop the receiver after its empty check, before wait().
        Field locksField = SqsService.class.getDeclaredField("queueLocks");
        locksField.setAccessible(true);
        Map<?, ?> locks = (Map<?, ?>) locksField.get(sqsService);
        Object lock = locks.get(region + "::" + URI.create(dlq.getQueueUrl()).getPath());
        assertNotNull(lock);
        FutureTask<List<Message>> receive = new FutureTask<>(
                () -> sqsService.receiveMessage(dlq.getQueueUrl(), 1, 30, 20, region));
        Thread poller = new Thread(receive, "sqs-check-wait-redrive");
        try {
            synchronized (lock) {
                poller.start();
                await().pollInterval(Duration.ofMillis(1)).atMost(Duration.ofSeconds(5))
                        .until(() -> poller.getState() == Thread.State.BLOCKED);
                assertTrue(sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, region).isEmpty());
            }
            List<Message> received = receive.get(750, TimeUnit.MILLISECONDS);
            assertEquals(1, received.size());
            assertEquals(sent.getMessageId(), received.getFirst().getMessageId());
        } finally {
            poller.interrupt();
            poller.join(5000);
        }
        assertFalse(poller.isAlive());
    }

    private List<Message> receiveAfterAction(String queueUrl, String region, Runnable action) throws Exception {
        FutureTask<List<Message>> receive = new FutureTask<>(
                () -> sqsService.receiveMessage(queueUrl, 1, 30, 20, region));
        Thread poller = new Thread(receive, "sqs-wakeup");
        poller.start();
        List<Message> received;
        try {
            await().pollInterval(Duration.ofMillis(1)).atMost(Duration.ofSeconds(5))
                    .until(() -> poller.getState() == Thread.State.TIMED_WAITING);
            action.run();
            // Require a wakeup before the one-second polling retry.
            received = receive.get(750, TimeUnit.MILLISECONDS);
        } finally {
            poller.interrupt();
            poller.join(5000);
        }
        assertFalse(poller.isAlive());
        return received;
    }

    // --- DeleteQueue releases in-flight ReceiveMessage long polls ---

    @Test
    void deleteQueueReleasesParkedLongPoll() throws InterruptedException {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("longpoll-release-queue", null, region);
        String queueUrl = queue.getQueueUrl();

        CountDownLatch pollerEntered = new CountDownLatch(1);
        AtomicReference<List<Message>> staleResult = new AtomicReference<>();
        Thread stalePoller = new Thread(() -> {
            pollerEntered.countDown();
            staleResult.set(sqsService.receiveMessage(queueUrl, 1, 30, 8, region));
        });
        stalePoller.start();
        assertTrue(pollerEntered.await(5, TimeUnit.SECONDS));
        Thread.sleep(300); // let the poller park inside its long-poll wait

        sqsService.deleteQueue(queueUrl, region);
        stalePoller.join(2000);

        assertFalse(stalePoller.isAlive(),
                "DeleteQueue must release a parked long poll promptly, not leave it to wait out its full WaitTimeSeconds");
        assertTrue(staleResult.get().isEmpty(),
                "A long poll released by DeleteQueue must complete without messages");
    }

    @Test
    void purgingAnAccountEndsTheLongPollsOnItsQueues() throws Exception {
        String queueUrl = sqsService.createQueue("purged-longpoll", null, "us-east-1").getQueueUrl();

        assertEquals(List.of(),
                receiveAfterAction(queueUrl, "us-east-1", () -> sqsService.purgeAccount("000000000000")));
    }

    @Test
    void purgingAnAccountDropsOnlyItsMessagesAndDeduplicationIds() {
        String region = "us-east-1";
        String queueUrl = sqsService.createQueue("purged.fifo", Map.of("FifoQueue", "true"), region).getQueueUrl();
        sqsService.sendMessage(queueUrl, "first", 0, "group", "same-id", region);

        sqsService.purgeAccount("111111111111");
        sqsService.sendMessage(queueUrl, "duplicate", 0, "group", "same-id", region);
        assertEquals(List.of("first"), bodies(sqsService.peekMessages(queueUrl, region)));
        sqsService.purgeAccount("000000000000");

        assertEquals(List.of(), sqsService.peekMessages(queueUrl, region));
        sqsService.sendMessage(queueUrl, "second", 0, "group", "same-id", region);
        assertEquals(List.of("second"), bodies(sqsService.peekMessages(queueUrl, region)));
    }

    @Test
    void purgingAnAccountStopsOnlyItsMessageMoveTasks() {
        String region = "us-east-1";
        String dlqUrl = sqsService.createQueue("purged-dlq", null, region).getQueueUrl();
        String dlqArn = queueArn("purged-dlq");
        sqsService.createQueue("purged-source", Map.of("RedrivePolicy", redrivePolicy(dlqArn)), region);
        String replayUrl = sqsService.createQueue("purged-replay", null, region).getQueueUrl();
        for (int i = 0; i < 50; i++) {
            sqsService.sendMessage(dlqUrl, "msg-" + i, 0, null, null, region);
        }
        String taskHandle = sqsService.startMessageMoveTask(dlqArn, queueArn("purged-replay"), 1, region);
        await().atMost(Duration.ofSeconds(5)).until(() -> !sqsService.peekMessages(replayUrl, region).isEmpty());

        sqsService.purgeAccount("111111111111");
        assertEquals("RUNNING", moveTaskStatus(dlqArn, taskHandle));
        sqsService.purgeAccount("000000000000");
        assertEquals(List.of(), sqsService.listMessageMoveTasks(dlqArn, region));
    }

    @Test
    void purgingAnAccountWaitsForTheMessageBeingMoved() throws Exception {
        String region = "us-east-1";
        CountDownLatch delivering = new CountDownLatch(1);
        CountDownLatch resumeDelivery = new CountDownLatch(1);
        InMemoryStorage<String, List<Message>> messageStore = new InMemoryStorage<>() {
            @Override
            public void put(String key, List<Message> value) {
                // StartMessageMoveTask moves the first message itself, the background worker the second.
                if (key.endsWith("/waited-replay") && value.size() == 2) {
                    delivering.countDown();
                    awaitLatch(resumeDelivery);
                }
                super.put(key, value);
            }
        };
        SqsService service = new SqsService(new InMemoryStorage<>(), messageStore, null, 30, 1048576, BASE_URL,
                new RegionResolver(region, "000000000000"), false, null, clock);
        String dlqUrl = service.createQueue("waited-dlq", null, region).getQueueUrl();
        String dlqArn = queueArn("waited-dlq");
        service.createQueue("waited-source", Map.of("RedrivePolicy", redrivePolicy(dlqArn)), region);
        String replayUrl = service.createQueue("waited-replay", null, region).getQueueUrl();
        for (String body : List.of("moved", "moving", "waiting")) {
            service.sendMessage(dlqUrl, body, 0, null, null, region);
        }
        service.startMessageMoveTask(dlqArn, queueArn("waited-replay"), 20, region);
        assertTrue(delivering.await(5, TimeUnit.SECONDS));

        Thread purge = Thread.ofPlatform().start(() -> service.purgeAccount("000000000000"));
        try {
            await().atMost(Duration.ofSeconds(5)).until(() ->
                    purge.getState() == Thread.State.BLOCKED || purge.getState() == Thread.State.TERMINATED);
            assertEquals(Thread.State.BLOCKED, purge.getState(), "the purge must not finish during a move");
        } finally {
            resumeDelivery.countDown();
        }
        assertTrue(purge.join(Duration.ofSeconds(5)));

        // The purge cancels the task before it waits, so no move is left to deliver once it returns.
        assertEquals(List.of(), service.peekMessages(replayUrl, region));
    }

    @Test
    void staleLongPollMustNotConsumeMessagesFromARecreatedQueue() throws InterruptedException {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("recreate-longpoll-queue", null, region);
        String queueUrl = queue.getQueueUrl();

        // A long poll opened before the delete, e.g. a listener generation
        // that is being torn down while its queue is recreated.
        CountDownLatch pollerEntered = new CountDownLatch(1);
        AtomicReference<List<Message>> staleResult = new AtomicReference<>();
        Thread stalePoller = new Thread(() -> {
            pollerEntered.countDown();
            staleResult.set(sqsService.receiveMessage(queueUrl, 1, 30, 8, region));
        });
        stalePoller.start();
        assertTrue(pollerEntered.await(5, TimeUnit.SECONDS));
        Thread.sleep(300); // let the poller park inside its long-poll wait

        sqsService.deleteQueue(queueUrl, region);
        Queue recreated = sqsService.createQueue("recreate-longpoll-queue", null, region);
        sqsService.sendMessage(recreated.getQueueUrl(), "for-the-new-queue", 0, region);
        // Give a surviving stale poll every chance to (incorrectly) grab the
        // message before the legitimate receive arrives.
        Thread.sleep(200);

        List<Message> fresh = sqsService.receiveMessage(recreated.getQueueUrl(), 1, 30, 1, region);
        stalePoller.join(9000);
        assertFalse(stalePoller.isAlive());

        assertEquals(1, fresh.size(),
                "A receive opened after the recreate must get the new queue's message");
        assertEquals("for-the-new-queue", fresh.get(0).getBody());
        assertEquals(1, fresh.get(0).getReceiveCount(),
                "The delivery to the live receiver must be the first receive (ApproximateReceiveCount = 1)");
        assertTrue(staleResult.get().isEmpty(),
                "The pre-delete long poll must not consume the recreated queue's delivery");
    }


    // --- ReceiveMessage falls back to the queue's ReceiveMessageWaitTimeSeconds ---

    @Test
    void receiveMessageWithoutWaitTimeUsesQueueReceiveMessageWaitTimeSeconds() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("queue-default-longpoll",
                Map.of("ReceiveMessageWaitTimeSeconds", "1"), region);

        long start = System.nanoTime();
        List<Message> result = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, null, region);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertTrue(result.isEmpty());
        assertTrue(elapsedMs >= 900,
                "A receive that omits WaitTimeSeconds must long poll for the queue's ReceiveMessageWaitTimeSeconds, but returned after " + elapsedMs + "ms");
    }

    @Test
    void explicitWaitTimeOverridesQueueReceiveMessageWaitTimeSeconds() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("queue-longpoll-override",
                Map.of("ReceiveMessageWaitTimeSeconds", "20"), region);

        long start = System.nanoTime();
        List<Message> result = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertTrue(result.isEmpty());
        assertTrue(elapsedMs < 1000,
                "WaitTimeSeconds=0 in the request must override the queue attribute, but returned after " + elapsedMs + "ms");
    }

    @Test
    void receiveMessageWithoutWaitTimeReturnsImmediatelyWhenQueueDoesNotLongPoll() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("queue-no-longpoll", null, region);
        assertEquals("0", queue.getAttributes().get("ReceiveMessageWaitTimeSeconds"));

        long start = System.nanoTime();
        List<Message> result = sqsService.receiveMessage(queue.getQueueUrl(), 1, 30, null, region);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertTrue(result.isEmpty());
        assertTrue(elapsedMs < 1000,
                "A queue without ReceiveMessageWaitTimeSeconds must short poll, but returned after " + elapsedMs + "ms");
    }

    @Test
    void receiveMessageRejectsWaitTimeOutsideAwsRange() {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("queue-longpoll-range",
                Map.of("ReceiveMessageWaitTimeSeconds", "20"), region);
        String queueUrl = queue.getQueueUrl();

        for (int invalid : new int[]{-1, 21}) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> sqsService.receiveMessage(queueUrl, 1, 30, invalid, region));
            assertEquals("InvalidParameterValue", ex.getErrorCode());
            assertTrue(ex.getMessage().contains("WaitTimeSeconds"),
                    "The error must name the offending parameter, got: " + ex.getMessage());
        }

        sqsService.sendMessage(queueUrl, "in-range", 0, region);
        List<Message> result = sqsService.receiveMessage(queueUrl, 1, 30, 20, region);
        assertEquals(1, result.size(), "WaitTimeSeconds=20 is the AWS maximum and must be accepted");
    }

    @Test
    void queueDefaultLongPollReturnsAsSoonAsAMessageArrives() throws InterruptedException {
        String region = "eu-west-1";
        Queue queue = sqsService.createQueue("queue-longpoll-wakeup", null, region);
        String queueUrl = queue.getQueueUrl();
        sqsService.setQueueAttributes(queueUrl, Map.of("ReceiveMessageWaitTimeSeconds", "20"), region);

        CountDownLatch pollerEntered = new CountDownLatch(1);
        AtomicReference<List<Message>> result = new AtomicReference<>();
        Thread poller = new Thread(() -> {
            pollerEntered.countDown();
            result.set(sqsService.receiveMessage(queueUrl, 1, 30, null, region));
        });
        poller.start();
        assertTrue(pollerEntered.await(5, TimeUnit.SECONDS));
        Thread.sleep(300);

        sqsService.sendMessage(queueUrl, "wake-up", 0, region);
        poller.join(3000);

        assertFalse(poller.isAlive(),
                "A long poll driven by the queue attribute must return as soon as a message arrives");
        assertEquals(1, result.get().size());
        assertEquals("wake-up", result.get().get(0).getBody());
    }

    @Test
    void messagePastRetentionPeriodIsNotReturned() {
        String region = "us-east-1";
        Queue queue = sqsService.createQueue("retention-queue",
                Map.of("MessageRetentionPeriod", "60"), region);
        Message sent = sqsService.sendMessage(queue.getQueueUrl(), "old", 0, region);
        sqsService.sendMessage(queue.getQueueUrl(), "fresh", 0, region);
        sent.setSentTimestamp(clock.instant().minusSeconds(61));

        Map<String, String> attrs = sqsService.getQueueAttributes(queue.getQueueUrl(),
                List.of("ApproximateNumberOfMessages"), region);
        assertEquals("1", attrs.get("ApproximateNumberOfMessages"));
        List<Message> received = sqsService.receiveMessage(queue.getQueueUrl(), 10, 30, 0, region);
        assertEquals(List.of("fresh"), received.stream().map(Message::getBody).toList());
    }

    @Test
    void shorterRetentionPeriodExpiresExistingMessages() {
        String region = "us-east-1";
        Queue queue = sqsService.createQueue("retention-shrink", null, region);
        Message sent = sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, region);
        sent.setSentTimestamp(clock.instant().minusSeconds(120));
        assertEquals(1, sqsService.peekMessages(queue.getQueueUrl(), region).size());

        sqsService.setQueueAttributes(queue.getQueueUrl(), Map.of("MessageRetentionPeriod", "60"), region);

        assertTrue(sqsService.peekMessages(queue.getQueueUrl(), region).isEmpty());
    }

    @Test
    void standardDeadLetterQueueKeepsOriginalEnqueueTimeForRetention() {
        String region = "us-east-1";
        Queue dlq = sqsService.createQueue("retention-dlq",
                Map.of("MessageRetentionPeriod", "60"), region);
        Queue source = sqsService.createQueue("retention-src",
                Map.of("RedrivePolicy", "{\"deadLetterTargetArn\":\"" + queueArn("retention-dlq")
                        + "\",\"maxReceiveCount\":\"1\"}"), region);
        Message sent = sqsService.sendMessage(source.getQueueUrl(), "msg", 0, region);
        sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, region);
        sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, region);
        assertEquals(1, sqsService.peekMessages(dlq.getQueueUrl(), region).size());

        sent.setSentTimestamp(clock.instant().minusSeconds(61));

        assertTrue(sqsService.peekMessages(dlq.getQueueUrl(), region).isEmpty());
    }

    @Test
    void fifoDeadLetterQueueRestartsRetentionPeriod() {
        String region = "us-east-1";
        Queue dlq = sqsService.createQueue("retention-dlq.fifo",
                Map.of("FifoQueue", "true", "MessageRetentionPeriod", "60"), region);
        Queue source = sqsService.createQueue("retention-src.fifo",
                Map.of("FifoQueue", "true", "RedrivePolicy", "{\"deadLetterTargetArn\":\""
                        + queueArn("retention-dlq.fifo") + "\",\"maxReceiveCount\":\"1\"}"), region);
        Message sent = sqsService.sendMessage(source.getQueueUrl(), "msg", 0, "g1", "d1", region);
        sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, region);
        sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, region);

        sent.setSentTimestamp(clock.instant().minusSeconds(61));

        assertEquals(1, sqsService.peekMessages(dlq.getQueueUrl(), region).size());
    }

    @Test
    void messageMoveTaskRestartsRetentionPeriod() {
        String region = "us-east-1";
        sqsService.createQueue("retention-mv-dlq", null, region);
        Queue source = sqsService.createQueue("retention-mv-src",
                Map.of("RedrivePolicy", "{\"deadLetterTargetArn\":\"" + queueArn("retention-mv-dlq")
                        + "\",\"maxReceiveCount\":\"1\"}"), region);
        Queue dest = sqsService.createQueue("retention-mv-dest",
                Map.of("MessageRetentionPeriod", "60"), region);
        Message sent = sqsService.sendMessage(source.getQueueUrl(), "msg", 0, region);
        sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, region);
        sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, region);
        Instant sentAt = clock.instant().minusSeconds(61);
        sent.setSentTimestamp(sentAt);

        sqsService.startMessageMoveTask(queueArn("retention-mv-dlq"), queueArn("retention-mv-dest"), region);

        List<Message> moved = sqsService.peekMessages(dest.getQueueUrl(), region);
        assertEquals(1, moved.size());
        assertEquals(sentAt, moved.get(0).getSentTimestamp());
    }

    @Test
    void rateLimitedMessageMoveTaskDropsMessagesThatExpireDuringTheMove() throws Exception {
        // The worker paces moves in real time, so retention must advance with it in this test.
        sqsService = new SqsService(new InMemoryStorage<>(), 30, 1048576, BASE_URL);
        String region = "us-east-1";
        sqsService.createQueue("retention-rl-dlq", Map.of("MessageRetentionPeriod", "60"), region);
        Queue source = sqsService.createQueue("retention-rl-src",
                Map.of("RedrivePolicy", "{\"deadLetterTargetArn\":\"" + queueArn("retention-rl-dlq")
                        + "\",\"maxReceiveCount\":\"1\"}"), region);
        Queue dest = sqsService.createQueue("retention-rl-dest", null, region);
        sqsService.sendMessage(source.getQueueUrl(), "first", 0, region);
        Message second = sqsService.sendMessage(source.getQueueUrl(), "second", 0, region);
        sqsService.receiveMessage(source.getQueueUrl(), 10, 0, 0, region);
        sqsService.receiveMessage(source.getQueueUrl(), 10, 0, 0, region);
        String dlqArn = queueArn("retention-rl-dlq");
        // Still live when the task starts, expired when the worker reaches it a second later.
        second.setSentTimestamp(Instant.now().minusSeconds(59));

        String taskHandle = sqsService.startMessageMoveTask(dlqArn, queueArn("retention-rl-dest"), 1, region);
        awaitMoveTaskStatus(dlqArn, taskHandle, "COMPLETED");
        assertEquals(2, sqsService.listMessageMoveTasks(dlqArn, region).get(0).approximateNumberOfMessagesToMove());

        List<Message> moved = sqsService.peekMessages(dest.getQueueUrl(), region);
        assertEquals(List.of("first"), moved.stream().map(Message::getBody).toList());
    }

    @Test
    void deleteExpiredMessagesRemovesThemFromStorage() {
        String region = "us-east-1";
        InMemoryStorage<String, List<Message>> messageStore = new InMemoryStorage<>();
        SqsService service = new SqsService(new InMemoryStorage<>(), messageStore, new InMemoryStorage<>(),
                30, 1048576, BASE_URL, new RegionResolver("us-east-1", "000000000000"));
        Queue queue = service.createQueue("retention-sweep", Map.of("MessageRetentionPeriod", "60"), region);
        Message sent = service.sendMessage(queue.getQueueUrl(), "msg", 0, region);
        sent.setSentTimestamp(Instant.now().minusSeconds(61));
        String storageKey = region + "::/000000000000/retention-sweep";
        assertEquals(1, messageStore.get(storageKey).orElseThrow().size());

        service.deleteExpiredMessages();

        assertTrue(messageStore.get(storageKey).orElseThrow().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "delete, empty", "delete, malformed", "delete, edited", "delete, otherQueue", "delete, otherSecret",
            "changeVisibility, empty", "changeVisibility, malformed", "changeVisibility, edited",
            "changeVisibility, otherQueue", "changeVisibility, otherSecret"})
    void unusableReceiptHandleIsRejected(String operation, String kind) {
        String region = "us-east-1";
        Queue queue = sqsService.createQueue("handle-queue", null, region);
        Queue other = sqsService.createQueue("handle-other", null, region);
        Message sent = sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, region);
        sqsService.sendMessage(other.getQueueUrl(), "msg", 0, region);
        String handle = switch (kind) {
            case "empty" -> "";
            case "malformed" -> "abc";
            case "edited" -> receivedHandle(queue.getQueueUrl(), 30, region).replace(":receipt=", ":receipt=0");
            case "otherQueue" -> receivedHandle(other.getQueueUrl(), 30, region);
            case "otherSecret" -> ReceiptHandle.issue(region + "::/000000000000/handle-queue", sent.getMessageId(),
                    "another-secret").encode();
            default -> throw new IllegalArgumentException(kind);
        };
        String expectedMessage = switch (kind) {
            case "empty" -> "The request must contain the parameter ReceiptHandle.";
            case "malformed" -> "The input receipt handle is invalid.";
            default -> "The receipt handle \"" + handle + "\" is not valid for this queue.";
        };

        AwsException ex = assertThrows(AwsException.class,
                () -> useReceiptHandle(operation, queue.getQueueUrl(), handle, region));

        assertEquals("empty".equals(kind) ? "MissingParameter" : "ReceiptHandleIsInvalid", ex.getErrorCode());
        assertEquals(expectedMessage, ex.getMessage());
        assertEquals(1, sqsService.peekMessages(queue.getQueueUrl(), region).size());
    }

    @Test
    void batchEntryReportsAnEmptyReceiptHandleAsInvalid() {
        String region = "us-east-1";
        Queue queue = sqsService.createQueue("handle-batch-empty", null, region);

        AwsException ex = assertThrows(AwsException.class,
                () -> sqsService.deleteMessageInBatch(queue.getQueueUrl(), "", region));
        assertEquals("ReceiptHandleIsInvalid", ex.getErrorCode());
        assertEquals("The request must contain the parameter ReceiptHandle.", ex.getMessage());

        List<SqsService.BatchResultEntry> results = sqsService.changeMessageVisibilityBatch(queue.getQueueUrl(),
                List.of(new SqsService.ChangeVisibilityBatchEntry("e", "", 10)), region);
        assertEquals("ReceiptHandleIsInvalid", results.get(0).errorCode());
        assertEquals("The request must contain the parameter ReceiptHandle.", results.get(0).errorMessage());
    }

    @Test
    void deletingAMessageThatIsAlreadyGoneSucceeds() {
        String region = "us-east-1";
        Queue queue = sqsService.createQueue("handle-gone", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, region);
        String handle = receivedHandle(queue.getQueueUrl(), 30, region);
        sqsService.deleteMessage(queue.getQueueUrl(), handle, region);

        assertDoesNotThrow(() -> sqsService.deleteMessage(queue.getQueueUrl(), handle, region));
        assertDoesNotThrow(() -> sqsService.deleteMessageInBatch(queue.getQueueUrl(), handle, region));
    }

    @Test
    void changingVisibilityOfAMessageThatIsGoneIsInvalid() {
        String region = "us-east-1";
        Queue queue = sqsService.createQueue("handle-gone-visibility", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, region);
        String handle = receivedHandle(queue.getQueueUrl(), 30, region);
        sqsService.deleteMessage(queue.getQueueUrl(), handle, region);

        AwsException ex = assertThrows(AwsException.class,
                () -> sqsService.changeMessageVisibility(queue.getQueueUrl(), handle, 10, region));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals("Value " + handle + " for parameter ReceiptHandle is invalid. Reason: Message does not exist "
                + "or is not available for visibility timeout change.", ex.getMessage());

        List<SqsService.BatchResultEntry> results = sqsService.changeMessageVisibilityBatch(queue.getQueueUrl(),
                List.of(new SqsService.ChangeVisibilityBatchEntry("g", handle, 10)), region);
        assertEquals("ReceiptHandleIsInvalid", results.get(0).errorCode());
        assertEquals("Message does not exist or is not available for visibility timeout change",
                results.get(0).errorMessage());
    }

    @Test
    void standardQueueAcceptsAnOlderReceiptHandleOfTheMessage() {
        String region = "us-east-1";
        Queue queue = sqsService.createQueue("handle-stale", null, region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, region);
        String older = receivedHandle(queue.getQueueUrl(), 0, region);
        receivedHandle(queue.getQueueUrl(), 30, region);

        sqsService.changeMessageVisibility(queue.getQueueUrl(), older, 30, region);
        sqsService.deleteMessage(queue.getQueueUrl(), older, region);

        assertTrue(sqsService.peekMessages(queue.getQueueUrl(), region).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"delete", "changeVisibility"})
    void fifoQueueRejectsAnOlderReceiptHandleAsExpired(String operation) {
        String region = "us-east-1";
        Queue queue = sqsService.createQueue("handle-stale.fifo", Map.of("FifoQueue", "true"), region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, "g", "d", region);
        String older = receivedHandle(queue.getQueueUrl(), 0, region);
        receivedHandle(queue.getQueueUrl(), 30, region);

        AwsException ex = assertThrows(AwsException.class,
                () -> useReceiptHandle(operation, queue.getQueueUrl(), older, region));

        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals("Value " + older + " for parameter ReceiptHandle is invalid. Reason: The receipt handle has expired.",
                ex.getMessage());
        assertEquals(1, sqsService.peekMessages(queue.getQueueUrl(), region).size());
    }

    @Test
    void fifoQueueRejectsTheHandleOfAReceiveWhoseVisibilityEnded() {
        String region = "us-east-1";
        Queue queue = sqsService.createQueue("handle-visible.fifo", Map.of("FifoQueue", "true"), region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, "g", "d", region);
        String handle = receivedHandle(queue.getQueueUrl(), 0, region);

        AwsException ex = assertThrows(AwsException.class,
                () -> sqsService.deleteMessageInBatch(queue.getQueueUrl(), handle, region));

        assertEquals("ReceiptHandleIsInvalid", ex.getErrorCode());
        assertEquals("The receipt handle has expired", ex.getMessage());
    }

    @Test
    void fifoQueueDeletesWithTheCurrentReceiptHandle() {
        String region = "us-east-1";
        Queue queue = sqsService.createQueue("handle-current.fifo", Map.of("FifoQueue", "true"), region);
        sqsService.sendMessage(queue.getQueueUrl(), "msg", 0, "g", "d", region);
        String handle = receivedHandle(queue.getQueueUrl(), 30, region);

        sqsService.changeMessageVisibility(queue.getQueueUrl(), handle, 60, region);
        sqsService.deleteMessage(queue.getQueueUrl(), handle, region);

        assertTrue(sqsService.peekMessages(queue.getQueueUrl(), region).isEmpty());
    }

    @Test
    void receiptHandleFromBeforeAMoveTaskDoesNotReachTheMovedMessage() throws Exception {
        String region = "us-east-1";
        sqsService.createQueue("handle-moved-dlq", null, region);
        String dlqArn = queueArn("handle-moved-dlq");
        Queue source = sqsService.createQueue("handle-moved-src",
                Map.of("RedrivePolicy", "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"1\"}"),
                region);
        Message sent = sqsService.sendMessage(source.getQueueUrl(), "msg", 0, region);
        String handle = receivedHandle(source.getQueueUrl(), 0, region);
        sqsService.receiveMessage(source.getQueueUrl(), 1, 0, 0, region);
        String taskHandle = sqsService.startMessageMoveTask(dlqArn, null, region);
        awaitMoveTaskStatus(dlqArn, taskHandle, "COMPLETED");

        AwsException ex = assertThrows(AwsException.class,
                () -> sqsService.changeMessageVisibility(source.getQueueUrl(), handle, 10, region));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        sqsService.deleteMessage(source.getQueueUrl(), handle, region);

        List<Message> moved = sqsService.peekMessages(source.getQueueUrl(), region);
        assertEquals(1, moved.size());
        assertNotEquals(sent.getMessageId(), moved.get(0).getMessageId());
    }

    @Test
    void receiptHandleStillWorksAfterARestart() {
        String region = "us-east-1";
        InMemoryStorage<String, Queue> queueStore = new InMemoryStorage<>();
        InMemoryStorage<String, List<Message>> messageStore = new InMemoryStorage<>();
        RegionResolver regionResolver = new RegionResolver(region, "000000000000");
        SqsService before = new SqsService(queueStore, messageStore, new InMemoryStorage<>(),
                30, 1048576, BASE_URL, regionResolver);
        Queue queue = before.createQueue("handle-restart", null, region);
        before.sendMessage(queue.getQueueUrl(), "msg", 0, region);
        String handle = before.receiveMessage(queue.getQueueUrl(), 1, 30, 0, region).get(0).getReceiptHandle();

        SqsService after = new SqsService(queueStore, messageStore, new InMemoryStorage<>(),
                30, 1048576, BASE_URL, regionResolver);
        after.deleteMessage(queue.getQueueUrl(), handle, region);

        assertTrue(after.peekMessages(queue.getQueueUrl(), region).isEmpty());
    }

    private String receivedHandle(String queueUrl, int visibilityTimeout, String region) {
        return sqsService.receiveMessage(queueUrl, 1, visibilityTimeout, 0, region).get(0).getReceiptHandle();
    }

    private void useReceiptHandle(String operation, String queueUrl, String receiptHandle, String region) {
        if ("delete".equals(operation)) {
            sqsService.deleteMessage(queueUrl, receiptHandle, region);
        } else {
            sqsService.changeMessageVisibility(queueUrl, receiptHandle, 10, region);
        }
    }

    @Test
    void copyForRedrivePreservesSenderId() {
        Message message = new Message("body");
        message.setSenderId("AIDAEXAMPLE");
        Message copy = message.copyForRedrive();
        assertEquals("AIDAEXAMPLE", copy.getSenderId());
    }

    @Test
    void sendMessageStampsSenderIdFromCallerPrincipal() {
        String region = "us-east-1";
        @SuppressWarnings("unchecked")
        Instance<RequestContext> requestContextInstance = mock(Instance.class);
        RequestContext requestContext = new RequestContext();
        requestContext.setAccessKeyId("AKIAIOSFODNN7EXAMPLE");
        requestContext.setAccountId("123456789012");
        when(requestContextInstance.get()).thenReturn(requestContext);

        IamService iamService = mock(IamService.class);
        when(iamService.resolveCallerUserId(eq("AKIAIOSFODNN7EXAMPLE"), any())).thenReturn(Optional.of("AIDAUSER123"));

        SqsService service = new SqsService(new InMemoryStorage<>(), 30, 1048576, BASE_URL, clock,
                requestContextInstance, iamService);
        Queue queue = service.createQueue("sender-id-queue", null, region);

        assertEquals("AIDAUSER123", service.resolveCallerSenderId(queue.getQueueUrl()));
    }

    @Test
    void sendMessageWithoutExplicitSenderIdIgnoresRequestScopeCaller() {
        String region = "us-east-1";
        @SuppressWarnings("unchecked")
        Instance<RequestContext> requestContextInstance = mock(Instance.class);
        RequestContext requestContext = new RequestContext();
        requestContext.setAccessKeyId("AKIAIOSFODNN7EXAMPLE");
        requestContext.setAccountId("123456789012");
        when(requestContextInstance.get()).thenReturn(requestContext);

        IamService iamService = mock(IamService.class);
        when(iamService.resolveCallerUserId(eq("AKIAIOSFODNN7EXAMPLE"), any())).thenReturn(Optional.of("AIDAUSER123"));

        SqsService service = new SqsService(new InMemoryStorage<>(), 30, 1048576, BASE_URL, clock,
                requestContextInstance, iamService);
        Queue queue = service.createQueue("internal-producer-queue", null, region);
        Message message = service.sendMessage(queue.getQueueUrl(), "hello", 0, region);

        assertEquals(service.senderIdFor(queue.getQueueUrl()), message.getSenderId());
    }

    @Test
    void sendMessageFallsBackToAccountIdWhenNoCallerPrincipal() {
        String region = "us-east-1";
        @SuppressWarnings("unchecked")
        Instance<RequestContext> requestContextInstance = mock(Instance.class);
        RequestContext requestContext = new RequestContext();
        requestContext.setAccessKeyId("AKIAOTHERKEY");
        requestContext.setAccountId("123456789012");
        when(requestContextInstance.get()).thenReturn(requestContext);

        IamService iamService = mock(IamService.class);
        when(iamService.resolveCallerUserId(eq("AKIAOTHERKEY"), any())).thenReturn(Optional.empty());

        SqsService service = new SqsService(new InMemoryStorage<>(), 30, 1048576, BASE_URL, clock,
                requestContextInstance, iamService);
        Queue queue = service.createQueue("sender-id-fallback-queue", null, region);

        assertEquals("123456789012", service.resolveCallerSenderId(queue.getQueueUrl()));
    }

    @Test
    void sendMessageOutsideRequestContextFallsBackToQueueOwnerAccount() {
        String region = "us-east-1";
        RegionResolver customResolver = new RegionResolver("us-east-1", "999988887777");
        SqsService service = new SqsService(new InMemoryStorage<>(), null, null, null,
                30, 1048576, BASE_URL, customResolver, false, null, clock,
                ReceiptHandle.DEFAULT_SECRET, null, null);
        Queue queue = service.createQueue("foreign-account-queue", null, region);
        Message message = service.sendMessage(queue.getQueueUrl(), "hello", 0, region);

        assertEquals("999988887777", message.getSenderId());
    }

    @Test
    void sendMessageUsesExplicitSenderIdWhenProvided() {
        String region = "us-east-1";
        @SuppressWarnings("unchecked")
        Instance<RequestContext> requestContextInstance = mock(Instance.class);
        RequestContext requestContext = new RequestContext();
        requestContext.setAccessKeyId("AKIAIOSFODNN7EXAMPLE");
        requestContext.setAccountId("123456789012");
        when(requestContextInstance.get()).thenReturn(requestContext);

        IamService iamService = mock(IamService.class);
        when(iamService.resolveCallerUserId(eq("AKIAIOSFODNN7EXAMPLE"), any())).thenReturn(Optional.of("AIDAUSER123"));

        SqsService service = new SqsService(new InMemoryStorage<>(), 30, 1048576, BASE_URL, clock,
                requestContextInstance, iamService);
        Queue queue = service.createQueue("sender-id-explicit-queue", null, region);
        Message message = service.sendMessage(queue.getQueueUrl(), "hello", 0, null, null, null, null,
                "sns.amazonaws.com", region);

        assertEquals("sns.amazonaws.com", message.getSenderId());
    }
}
