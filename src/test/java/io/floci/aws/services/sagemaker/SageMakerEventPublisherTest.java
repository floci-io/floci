package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.TrainingJobResource;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SageMakerEventPublisherTest {
    private static final String ACCOUNT = "111122223333";
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final String REGION = "us-west-2";
    private static final String SOURCE = "aws.sagemaker";
    private static final String TYPE = "SageMaker Training Job State Change";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final EventBridgeService events = mock(EventBridgeService.class);
    private final ServiceRegistry registry = mock(ServiceRegistry.class);
    private final SageMakerEventPublisher publisher = new SageMakerEventPublisher(events, registry, mapper);
    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch delivered = new CountDownLatch(1);

    @BeforeEach
    void enableEventBridge() {
        when(registry.isServiceEnabled("events")).thenReturn(true);
    }

    @AfterEach
    void stopPublisher() {
        release.countDown();
        publisher.shutdown();
    }

    @Test
    void slowOrFailedDeliveryDoesNotAffectTheStoredJobOrStopLaterEvents() throws Exception {
        SageMakerService service = new SageMakerService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(REGION, ACCOUNT), mapper,
                mock(SageMakerEndpointManager.class), mock(SageMakerTrainingRunner.class), publisher);
        blockDelivery(ACCOUNT, "first", true);
        observeDelivery(ACCOUNT, "second");
        try (ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                Future<ObjectNode> response = requests.submit(() -> service.createTrainingJob(request("first"), REGION));
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertEquals(arn(ACCOUNT, "first"), response.get(2, TimeUnit.SECONDS).path("TrainingJobArn").asString());
                assertEquals("InProgress", service.describeTrainingJob(request("first"), REGION)
                        .path("TrainingJobStatus").asString());
                service.createTrainingJob(request("second"), REGION);
                assertEquals(1, delivered.getCount());
            } finally {
                release.countDown();
            }
        }
        assertTrue(delivered.await(5, TimeUnit.SECONDS));
        assertEquals("InProgress", service.describeTrainingJob(request("first"), REGION)
                .path("TrainingJobStatus").asString());
    }

    @Test
    void resetWaitsForCurrentDeliveryAndDiscardsPendingEvents() throws Exception {
        blockDelivery(ACCOUNT, "running", false);
        observeDelivery(ACCOUNT, "after-reset");
        try (ExecutorService lifecycle = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                queue(ACCOUNT, "running");
                assertTrue(started.await(5, TimeUnit.SECONDS));
                queue(ACCOUNT, "stale");
                long oldGeneration = publisher.admissionGeneration();
                Future<?> reset = lifecycle.submit(publisher::beforeReset);
                await().atMost(Duration.ofSeconds(2)).until(() -> !publisher.enabled(publisher.admissionGeneration()));
                assertFalse(reset.isDone());
                release.countDown();
                reset.get(5, TimeUnit.SECONDS);
                publisher.clear();
                publisher.afterReset();
                queue(ACCOUNT, "late", oldGeneration);
                queue(ACCOUNT, "after-reset");
                assertTrue(delivered.await(5, TimeUnit.SECONDS));
                assertNeverDelivered(ACCOUNT, "stale");
                assertNeverDelivered(ACCOUNT, "late");
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void purgeDiscardsOnlyTheClosedAccountsEvents() throws Exception {
        blockDelivery(OTHER_ACCOUNT, "running", false);
        observeDelivery(OTHER_ACCOUNT, "last");
        queue(OTHER_ACCOUNT, "running");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        queue(ACCOUNT, "pending");
        queue(OTHER_ACCOUNT, "keep");
        publisher.purgeAccount(ACCOUNT);
        queue(ACCOUNT, "after-purge");
        queue(OTHER_ACCOUNT, "last");
        release.countDown();
        assertTrue(delivered.await(5, TimeUnit.SECONDS));
        verify(events).publishServiceEvent(eq(SOURCE), eq(TYPE), anyString(), eq(arn(OTHER_ACCOUNT, "keep")), eq(REGION));
        assertNeverDelivered(ACCOUNT, "pending");
        assertNeverDelivered(ACCOUNT, "after-purge");
    }

    private void blockDelivery(String account, String name, boolean fail) {
        doAnswer(call -> {
            started.countDown();
            if (!release.await(5, TimeUnit.SECONDS) || fail) {
                throw new IllegalStateException("EventBridge delivery failed");
            }
            return null;
        }).when(events).publishServiceEvent(eq(SOURCE), eq(TYPE), anyString(), eq(arn(account, name)), eq(REGION));
    }

    private void observeDelivery(String account, String name) {
        doAnswer(call -> {
            delivered.countDown();
            return null;
        }).when(events).publishServiceEvent(eq(SOURCE), eq(TYPE), anyString(), eq(arn(account, name)), eq(REGION));
    }

    private void assertNeverDelivered(String account, String name) {
        verify(events, never()).publishServiceEvent(eq(SOURCE), eq(TYPE), anyString(), eq(arn(account, name)), eq(REGION));
    }

    private void queue(String account, String name) {
        queue(account, name, publisher.admissionGeneration());
    }

    private void queue(String account, String name, long admittedIn) {
        TrainingJobResource job = new TrainingJobResource();
        job.trainingJobName = name;
        job.trainingJobArn = arn(account, name);
        job.trainingJobStatus = "InProgress";
        job.secondaryStatus = "Starting";
        job.region = REGION;
        publisher.queueTrainingJob(job, account, 1, admittedIn);
    }

    private ObjectNode request(String name) {
        ObjectNode node = mapper.createObjectNode().put("TrainingJobName", name);
        node.putObject("AlgorithmSpecification").put("TrainingImage", "busybox:stable");
        node.putObject("OutputDataConfig").put("S3OutputPath", "s3://training-output/jobs");
        return node;
    }

    private static String arn(String account, String name) {
        return "arn:aws:sagemaker:" + REGION + ":" + account + ":training-job/" + name;
    }
}
