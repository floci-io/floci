package io.floci.aws.services.sns;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.SqsServiceFactory;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HTTP and HTTPS notifications are retried by the subscription's effective delivery policy, as AWS SNS does.
 * The retry scheduler is replaced by one that records each delay and runs the retry at once, so the default
 * policy's 20-second delays cost nothing here; a test can instead hold the retries to run, or not, later. One test dials a port nothing listens on, hence the
 * read-write ports lock.
 */
@ResourceLock(ParallelLocks.PORTS)
class SnsHttpDeliveryRetryTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String BASE_URL = "http://localhost:4566";
    private static final String DLQ_NAME = "http-retry-dlq";
    private static final String DLQ_ARN = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + DLQ_NAME;
    private static final String DLQ_URL = BASE_URL + "/" + ACCOUNT + "/" + DLQ_NAME;

    private HttpServer server;
    private final Deque<Integer> scriptedStatuses = new ConcurrentLinkedDeque<>();
    private volatile int finalStatus = 200;
    private final AtomicInteger attempts = new AtomicInteger();
    private final BlockingQueue<String> delivered = new LinkedBlockingQueue<>();
    private final List<Duration> scheduledDelays = Collections.synchronizedList(new ArrayList<>());
    private final List<Runnable> heldRetries = Collections.synchronizedList(new ArrayList<>());
    private volatile boolean holdRetries;
    private volatile String subscriptionArn;
    private volatile String accountId = ACCOUNT;
    private volatile CountDownLatch answers = new CountDownLatch(0);
    private RegionResolver regionResolver;
    private SqsService sqsService;
    private SnsService snsService;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/hook", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int status = 200;
            if ("Notification".equals(exchange.getRequestHeaders().getFirst("x-amz-sns-message-type"))) {
                attempts.incrementAndGet();
                awaitLatch(answers);
                Integer scripted = scriptedStatuses.pollFirst();
                status = scripted != null ? scripted : finalStatus;
                if (status >= 200 && status < 300) {
                    delivered.add(body);
                }
            }
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();

        regionResolver = new RegionResolver(REGION, ACCOUNT) {
            @Override
            public String getAccountId() {
                return accountId;
            }
        };
        sqsService = SqsServiceFactory.createInMemory(BASE_URL, regionResolver);
        sqsService.createQueue(DLQ_NAME, Map.of(), REGION);
        snsService = newService();
    }

    private SnsService newService() {
        return new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), regionResolver,
                sqsService, null, null, BASE_URL, JacksonConfig.jsonMapper(), SnsMessageSigner.inMemory(BASE_URL),
                (delay, task) -> {
                    scheduledDelays.add(delay);
                    if (holdRetries) {
                        heldRetries.add(task);
                    } else {
                        task.run();
                    }
                    return CompletableFuture.completedFuture(null);
                });
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void deliversOnTheThirdAttemptAfterTwoServerErrors() throws Exception {
        scriptedStatuses.addAll(List.of(500, 503));
        String topicArn = topicWithConfirmedSubscription(hookUrl(), Map.of(), null);

        snsService.publish(topicArn, null, "third time lucky", null, REGION);

        String body = delivered.poll(10, TimeUnit.SECONDS);
        assertNotNull(body, "the notification should arrive once the endpoint recovers");
        assertTrue(body.contains("third time lucky"));
        assertEquals(3, attempts.get());
        assertEquals(List.of(Duration.ofSeconds(20), Duration.ofSeconds(20)), scheduledDelays,
                "the default policy retries 20 seconds apart");
    }

    @Test
    void retriesTooManyRequests() throws Exception {
        scriptedStatuses.add(429);
        String topicArn = topicWithConfirmedSubscription(hookUrl(), Map.of(), null);

        snsService.publish(topicArn, null, "throttled", null, REGION);

        assertNotNull(delivered.poll(10, TimeUnit.SECONDS));
        assertEquals(2, attempts.get());
    }

    @Test
    void alwaysFailingEndpointGetsOnePlusNumRetriesAttemptsThenTheDeadLetterQueue() throws Exception {
        finalStatus = 500;
        String topicArn = topicWithConfirmedSubscription(hookUrl(), withRedrivePolicy(Map.of()), null);

        snsService.publish(topicArn, null, "never accepted", null, REGION);

        Message deadLettered = awaitDeadLetter();
        assertTrue(deadLettered.getBody().contains("never accepted"));
        assertEquals(4, attempts.get(), "1 attempt plus the default policy's 3 retries");
        assertEquals(3, scheduledDelays.size());
    }

    @Test
    void clientErrorIsNotRetriedAndGoesToTheDeadLetterQueue() throws Exception {
        finalStatus = 400;
        String topicArn = topicWithConfirmedSubscription(hookUrl(), withRedrivePolicy(Map.of()), null);

        snsService.publish(topicArn, null, "rejected", null, REGION);

        assertTrue(awaitDeadLetter().getBody().contains("rejected"));
        assertEquals(1, attempts.get());
        assertTrue(scheduledDelays.isEmpty());
    }

    @Test
    void unreachableEndpointIsRetried() throws Exception {
        String closedEndpoint = "http://127.0.0.1:" + FreePorts.loopbackIpv4Port() + "/hook";
        String topicArn = topicWithConfirmedSubscription(closedEndpoint,
                withRedrivePolicy(Map.of("DeliveryPolicy", "{\"healthyRetryPolicy\":{\"numRetries\":2}}")), null);

        snsService.publish(topicArn, null, "nobody home", null, REGION);

        assertTrue(awaitDeadLetter().getBody().contains("nobody home"));
        assertEquals(2, scheduledDelays.size());
    }

    @Test
    void subscriptionDeliveryPolicyOverridesTheDefault() throws Exception {
        scriptedStatuses.addAll(List.of(500, 500));
        String topicArn = topicWithConfirmedSubscription(hookUrl(), Map.of("DeliveryPolicy",
                "{\"healthyRetryPolicy\":{\"numRetries\":2,\"numNoDelayRetries\":2}}"), null);

        snsService.publish(topicArn, null, "no delay", null, REGION);

        assertNotNull(delivered.poll(10, TimeUnit.SECONDS));
        assertEquals(3, attempts.get());
        assertEquals(List.of(Duration.ZERO, Duration.ZERO), scheduledDelays);
    }

    @Test
    void topicCanDisableSubscriptionOverrides() throws Exception {
        finalStatus = 500;
        String topicPolicy = "{\"http\":{\"defaultHealthyRetryPolicy\":{\"numRetries\":1,\"minDelayTarget\":5,"
                + "\"maxDelayTarget\":5},\"disableSubscriptionOverrides\":true}}";
        String topicArn = topicWithConfirmedSubscription(hookUrl(), withRedrivePolicy(Map.of("DeliveryPolicy",
                "{\"healthyRetryPolicy\":{\"numRetries\":5}}")), topicPolicy);

        snsService.publish(topicArn, null, "topic wins", null, REGION);

        awaitDeadLetter();
        assertEquals(2, attempts.get());
        assertEquals(List.of(Duration.ofSeconds(5)), scheduledDelays);
    }

    @Test
    void resetCancelsPendingRetries() throws Exception {
        holdRetries = true;
        finalStatus = 500;
        String topicArn = topicWithConfirmedSubscription(hookUrl(), withRedrivePolicy(Map.of()), null);

        snsService.publish(topicArn, null, "before reset", null, REGION);
        awaitPendingRetries(1);
        snsService.clear();
        assertEquals(0, snsService.pendingRetryCount());
        runHeldRetries();

        assertEquals(1, attempts.get(), "a retry scheduled before the reset must not post");
        assertNull(receiveDeadLetter(), "nor reach the dead-letter queue");
    }

    @Test
    void unsubscribeCancelsTheSubscriptionsPendingRetries() throws Exception {
        holdRetries = true;
        finalStatus = 500;
        String topicArn = topicWithConfirmedSubscription(hookUrl(), withRedrivePolicy(Map.of()), null);

        snsService.publish(topicArn, null, "unsubscribed", null, REGION);
        awaitPendingRetries(1);
        snsService.unsubscribe(subscriptionArn, REGION);

        assertEquals(0, snsService.pendingRetryCount());
        runHeldRetries();
        assertEquals(1, attempts.get(), "a retry of a deleted subscription must not post");
        assertNull(receiveDeadLetter(), "nor reach the dead-letter queue");
    }

    @Test
    void deleteTopicCancelsItsSubscriptionsPendingRetries() throws Exception {
        holdRetries = true;
        finalStatus = 500;
        String topicArn = topicWithConfirmedSubscription(hookUrl(), withRedrivePolicy(Map.of()), null);

        snsService.publish(topicArn, null, "topic deleted", null, REGION);
        awaitPendingRetries(1);
        snsService.deleteTopic(topicArn, REGION);

        assertEquals(0, snsService.pendingRetryCount());
        runHeldRetries();
        assertEquals(1, attempts.get(), "a retry of a deleted topic's subscription must not post");
    }

    @Test
    void purgingAnAccountCancelsOnlyItsPendingRetries() throws Exception {
        holdRetries = true;
        finalStatus = 500;
        String topicArn = topicWithConfirmedSubscription(hookUrl(), withRedrivePolicy(Map.of()), null);
        snsService.publish(topicArn, null, "account closed", null, REGION);
        awaitPendingRetries(1);

        snsService.purgeAccount("111111111111");
        assertEquals(1, snsService.pendingRetryCount());
        snsService.purgeAccount(ACCOUNT);

        assertEquals(0, snsService.pendingRetryCount());
        runHeldRetries();
        assertEquals(1, attempts.get(), "a retry of a purged account's topic must not post");
        assertNull(receiveDeadLetter(), "nor reach the dead-letter queue");
    }

    @Test
    void purgingAnAccountDropsItsDeliveriesInFlight() throws Exception {
        holdRetries = true;
        finalStatus = 500;
        String topicArn = topicWithConfirmedSubscription(hookUrl(), withRedrivePolicy(Map.of()), null);
        accountId = "111111111111";
        String otherTopicArn = topicWithConfirmedSubscription(hookUrl(), Map.of(), null);
        // The server answers one request at a time, so the second delivery is answered after the first.
        answers = new CountDownLatch(1);
        snsService.publish(topicArn, null, "account closed", null, REGION);
        awaitAttempts(1);
        snsService.publish(otherTopicArn, null, "account open", null, REGION);

        snsService.purgeAccount(ACCOUNT);
        answers.countDown();

        awaitAttempts(2);
        awaitPendingRetries(1);
        finalStatus = 200;
        runHeldRetries();
        String body = delivered.poll(10, TimeUnit.SECONDS);
        assertNotNull(body, "the open account's notification is still retried");
        assertTrue(body.contains("account open"));
        assertEquals(1, scheduledDelays.size(), "a purged account's delivery must not schedule a retry");
        accountId = ACCOUNT;
        assertNull(receiveDeadLetter(), "nor reach the dead-letter queue");
    }

    private void awaitAttempts(int expected) {
        await().atMost(Duration.ofSeconds(10)).until(() -> attempts.get() == expected);
    }

    private void awaitPendingRetries(int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (snsService.pendingRetryCount() != expected) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("expected " + expected + " pending retries, found "
                        + snsService.pendingRetryCount());
            }
            Thread.sleep(10);
        }
    }

    private void runHeldRetries() {
        List<Runnable> held;
        synchronized (heldRetries) {
            held = new ArrayList<>(heldRetries);
            heldRetries.clear();
        }
        held.forEach(Runnable::run);
    }

    private Message receiveDeadLetter() {
        List<Message> messages = sqsService.receiveMessage(DLQ_URL, 1, 30, 0, REGION);
        return messages.isEmpty() ? null : messages.get(0);
    }

    private String topicWithConfirmedSubscription(String endpoint, Map<String, String> subscriptionAttributes,
                                                  String topicDeliveryPolicy) {
        String topicArn = snsService.createTopic("http-retry-" + System.nanoTime(), Map.of(), Map.of(), REGION)
                .getTopicArn();
        if (topicDeliveryPolicy != null) {
            snsService.setTopicAttributes(topicArn, "DeliveryPolicy", topicDeliveryPolicy, REGION);
        }
        Subscription subscription = snsService.subscribe(topicArn, "http", endpoint, REGION, subscriptionAttributes);
        subscriptionArn = snsService.confirmSubscription(topicArn,
                subscription.getAttributes().get("ConfirmationToken"), REGION);
        return topicArn;
    }

    private static Map<String, String> withRedrivePolicy(Map<String, String> attributes) {
        Map<String, String> withDlq = new HashMap<>(attributes);
        withDlq.put("RedrivePolicy", "{\"deadLetterTargetArn\":\"" + DLQ_ARN + "\"}");
        return withDlq;
    }

    private Message awaitDeadLetter() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            List<Message> messages = sqsService.receiveMessage(DLQ_URL, 1, 30, 0, REGION);
            if (!messages.isEmpty()) {
                return messages.get(0);
            }
            Thread.sleep(20);
        }
        throw new AssertionError("no notification reached the subscription's dead-letter queue");
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private String hookUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
    }
}
