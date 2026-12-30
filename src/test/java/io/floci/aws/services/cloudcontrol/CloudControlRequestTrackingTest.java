package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudcontrol.CloudControlService.PersistedRequest;
import io.floci.aws.services.cloudcontrol.CloudControlService.ProgressEvent;
import io.floci.aws.services.cloudcontrol.CloudControlService.RequestPage;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ListResourceRequests, CancelResourceRequest and UpdateResource, with one worker so that a test decides what is running. */
class CloudControlRequestTrackingTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::SQS::Queue";
    private static final String CANCELLED = "User Initialized the Cancellation";

    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-27T10:00:00Z"));
    private final AccountAwareStorageBackend<PersistedRequest> requests =
            AccountAwareStorageBackend.inMemory("000000000000");
    private final AccountAwareStorageBackend<CloudControlService.PersistedCreatedResource> created =
            AccountAwareStorageBackend.inMemory("000000000000");
    private final CfnResourceDispatcher provisioner = mock(CfnResourceDispatcher.class);
    private final List<CloudControlService> services = new ArrayList<>();

    @AfterEach
    void shutDown() {
        services.forEach(CloudControlService::shutdown);
    }

    private CloudControlService start() {
        return start(8, clock);
    }

    private CloudControlService start(int queueCapacity, Clock clock) {
        CloudControlService service = new CloudControlService(mock(S3Service.class), mock(Ec2Service.class),
                mock(IamService.class), provisioner, JacksonConfig.jsonMapper(), requests, created, 1, queueCapacity,
                clock);
        services.add(service);
        return service;
    }

    /** Every create answers with the resource its desired state names, once {@code release} is open. */
    private void provisions(CountDownLatch started, CountDownLatch release, String status) {
        doAnswer(invocation -> {
            started.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the test never released the provisioner");
            }
            StackResource resource = new StackResource();
            resource.setPhysicalId("queue");
            resource.setStatus(status);
            resource.setAttributes(Map.of(CfnRollback.ROLLBACK_OWNED_ATTR, "true"));
            return resource;
        }).when(provisioner).provisionStandalone(anyString(), any(), anyString(), anyString());
    }

    /** The test's clock, running {@code onRead} before each reading. */
    private Clock watchedClock(Runnable onRead) {
        return new Clock() {
            @Override
            public ZoneId getZone() {
                return clock.getZone();
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                onRead.run();
                return clock.instant();
            }
        };
    }

    private void provisionsAtOnce() {
        provisions(new CountDownLatch(1), new CountDownLatch(0), "CREATE_COMPLETE");
    }

    private String finishedCreate(CloudControlService service, String account, String region) {
        String token = service.createResource(region, account, TYPE, "{}").requestToken();
        assertEquals("SUCCESS", awaitEnd(service, account, token).operationStatus());
        clock.advance(Duration.ofSeconds(1));
        return token;
    }

    private static ProgressEvent awaitEnd(CloudControlService service, String account, String token) {
        return await("request " + token).atMost(Duration.ofSeconds(10)).pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .until(() -> service.requestStatus(account, token), event -> !event.unfinished());
    }

    private static List<String> tokens(RequestPage page) {
        return page.requests().stream().map(ProgressEvent::requestToken).toList();
    }

    private static RequestPage list(CloudControlService service, int maxResults, String nextToken) {
        return service.listRequests(REGION, ACCOUNT, Set.of(), Set.of(), maxResults, nextToken);
    }

    @Test
    void listsTheRequestsOfTheAccountAndRegionNewestFirst() {
        provisionsAtOnce();
        CloudControlService service = start();
        String first = finishedCreate(service, ACCOUNT, REGION);
        String second = finishedCreate(service, ACCOUNT, REGION);
        finishedCreate(service, "222222222222", REGION);
        finishedCreate(service, ACCOUNT, "eu-west-1");
        String deleted = service.deleteResource(REGION, ACCOUNT, TYPE, "queue").requestToken();

        assertEquals(List.of(deleted, second, first), tokens(list(service, 20, null)));
        assertEquals(Instant.parse("2026-12-27T10:00:00Z").toEpochMilli(),
                service.requestStatus(ACCOUNT, first).eventTime());
        assertEquals(List.of(deleted), tokens(service.listRequests(REGION, ACCOUNT, Set.of("DELETE"), Set.of(), 20,
                null)));
        assertEquals(List.of(second, first), tokens(service.listRequests(REGION, ACCOUNT, Set.of("CREATE"),
                Set.of("SUCCESS"), 20, null)));
        assertEquals(List.of(), tokens(service.listRequests(REGION, ACCOUNT, Set.of(), Set.of("FAILED"), 20, null)));
    }

    @Test
    void aPageTokenResumesWhereThePageEndedForTheSameFilterOnly() {
        provisionsAtOnce();
        CloudControlService service = start();
        String first = finishedCreate(service, ACCOUNT, REGION);
        String second = finishedCreate(service, ACCOUNT, REGION);
        RequestPage page = list(service, 1, null);
        assertEquals(List.of(second), tokens(page));
        assertTrue(page.nextToken().matches("[-A-Za-z0-9+/=]{1,2048}"), page.nextToken());

        finishedCreate(service, ACCOUNT, REGION);
        RequestPage rest = list(service, 1, page.nextToken());
        assertEquals(List.of(first), tokens(rest));
        assertNull(rest.nextToken());

        AwsException foreign = assertThrows(AwsException.class, () -> service.listRequests(REGION, ACCOUNT,
                Set.of("CREATE"), Set.of(), 1, page.nextToken()));
        assertEquals("ValidationException", foreign.getErrorCode());
        assertEquals("Invalid NextToken", foreign.getMessage());
    }

    @Test
    void aRequestExpiresAfterSevenDays() {
        provisionsAtOnce();
        CloudControlService service = start();
        String token = finishedCreate(service, ACCOUNT, REGION);
        clock.advance(Duration.ofDays(7).minusSeconds(2));
        assertEquals(List.of(token), tokens(list(service, 20, null)));

        clock.advance(Duration.ofSeconds(1));
        assertEquals(List.of(), tokens(list(service, 20, null)));
        assertEquals("RequestTokenNotFoundException",
                assertThrows(AwsException.class, () -> service.requestStatus(ACCOUNT, token)).getErrorCode());
        assertTrue(requests.getForAccount(ACCOUNT, token).isEmpty());
    }

    @Test
    void aFinishedRequestExpiresBehindAnOlderUnfinishedOne() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        provisions(started, new CountDownLatch(1), "CREATE_COMPLETE");
        CloudControlService service = start();
        String running = service.createResource(REGION, ACCOUNT, TYPE, "{}").requestToken();
        assertTrue(started.await(10, TimeUnit.SECONDS), "the worker never started");
        String waiting = service.createResource(REGION, ACCOUNT, TYPE, "{}").requestToken();
        service.cancelRequest(REGION, ACCOUNT, waiting);

        clock.advance(Duration.ofDays(7));

        assertEquals(List.of(running), tokens(list(service, 20, null)));
        assertTrue(requests.getForAccount(ACCOUNT, waiting).isEmpty());
    }

    @Test
    void aCreateTheFullQueueRefusesIsNotCancelledFirst() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        provisions(started, new CountDownLatch(1), "CREATE_COMPLETE");
        requests.putForAccount(ACCOUNT, "finished", new PersistedRequest(new ProgressEvent(
                TYPE, "queue", "finished", "CREATE", "SUCCESS", null, null, ACCOUNT), REGION, "{}", clock.millis()));
        AtomicReference<CloudControlService> tracked = new AtomicReference<>();
        FutureTask<ProgressEvent> cancellation = new FutureTask<>(() -> tracked.get().cancelRequest(REGION, ACCOUNT,
                list(tracked.get(), 1, null).requests().getFirst().requestToken()));
        Thread canceller = new Thread(cancellation, "canceller");
        AtomicBoolean refusing = new AtomicBoolean();
        // The fourth request is tracked by the time the finished one's age is read, and not yet refused.
        CloudControlService service = start(1, watchedClock(() -> {
            if (requests.scanAllAccountEntries(key -> true).size() == 4 && refusing.compareAndSet(false, true)) {
                canceller.start();
                await("the cancellation").atMost(Duration.ofSeconds(10)).until(
                        () -> cancellation.isDone() || canceller.getState() == Thread.State.BLOCKED);
            }
        }));
        tracked.set(service);
        service.createResource(REGION, ACCOUNT, TYPE, "{}");
        assertTrue(started.await(10, TimeUnit.SECONDS), "the worker never started");
        clock.advance(Duration.ofSeconds(1));
        service.createResource(REGION, ACCOUNT, TYPE, "{}");
        clock.advance(Duration.ofSeconds(1));

        assertEquals("ThrottlingException", assertThrows(AwsException.class,
                () -> service.createResource(REGION, ACCOUNT, TYPE, "{}")).getErrorCode());

        ExecutionException refused = assertThrows(ExecutionException.class,
                () -> cancellation.get(10, TimeUnit.SECONDS));
        assertEquals("RequestTokenNotFoundException",
                assertInstanceOf(AwsException.class, refused.getCause()).getErrorCode());
    }

    @Test
    void aCreateCancelledWhileItWaitsMakesNothing() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        provisions(started, release, "CREATE_COMPLETE");
        CloudControlService service = start();
        String running = service.createResource(REGION, ACCOUNT, TYPE, "{}").requestToken();
        assertTrue(started.await(10, TimeUnit.SECONDS), "the worker never started");
        String waiting = service.createResource(REGION, ACCOUNT, "AWS::SNS::Topic", "{}").requestToken();

        ProgressEvent cancelled = service.cancelRequest(REGION, ACCOUNT, waiting);
        assertEquals("CANCEL_COMPLETE", cancelled.operationStatus());
        assertEquals(CANCELLED, cancelled.statusMessage());
        String last = service.createResource(REGION, ACCOUNT, TYPE, "{}").requestToken();
        release.countDown();

        awaitEnd(service, ACCOUNT, running);
        assertEquals("SUCCESS", awaitEnd(service, ACCOUNT, last).operationStatus());
        verify(provisioner, never()).provisionStandalone(eq("AWS::SNS::Topic"), any(), anyString(), anyString());
        assertEquals(cancelled, service.cancelRequest(REGION, ACCOUNT, waiting));
    }

    @Test
    void aCreateCancelledWhileItRunsKeepsWhatItMade() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        provisions(started, release, "CREATE_COMPLETE");
        CloudControlService service = start();
        String token = service.createResource(REGION, ACCOUNT, TYPE, "{}").requestToken();
        assertTrue(started.await(10, TimeUnit.SECONDS), "the worker never started");

        assertEquals("CANCEL_IN_PROGRESS", service.cancelRequest(REGION, ACCOUNT, token).operationStatus());
        assertEquals("CANCEL_IN_PROGRESS", service.cancelRequest(REGION, ACCOUNT, token).operationStatus());
        release.countDown();

        ProgressEvent ended = awaitEnd(service, ACCOUNT, token);
        assertEquals("CANCEL_COMPLETE", ended.operationStatus());
        assertEquals(CANCELLED, ended.statusMessage());
        assertEquals("queue", ended.identifier());
        assertEquals("queue", service.getResource(REGION, ACCOUNT, TYPE, "queue").identifier());
        assertEquals("SUCCESS", service.deleteResource(REGION, ACCOUNT, TYPE, "queue").operationStatus());
    }

    @Test
    void aCancelledCreateThatFailsLeavesItsPartialResourceToDelete() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        provisions(started, release, "CREATE_FAILED");
        CloudControlService service = start();
        String token = service.createResource(REGION, ACCOUNT, TYPE, "{}").requestToken();
        assertTrue(started.await(10, TimeUnit.SECONDS), "the worker never started");
        service.cancelRequest(REGION, ACCOUNT, token);
        release.countDown();

        ProgressEvent ended = awaitEnd(service, ACCOUNT, token);
        assertEquals("CANCEL_COMPLETE", ended.operationStatus());
        assertEquals("queue", ended.identifier());
        service.deleteResource(REGION, ACCOUNT, TYPE, "queue");
        verify(provisioner).deleteStandalone(TYPE, "queue", REGION, Map.of(CfnRollback.ROLLBACK_OWNED_ATTR, "true"));
    }

    @Test
    void aFinishedOrForeignRequestIsNotCancelled() {
        provisionsAtOnce();
        CloudControlService service = start();
        String token = finishedCreate(service, ACCOUNT, REGION);

        ProgressEvent ended = service.requestStatus(ACCOUNT, token);

        AwsException finished = assertThrows(AwsException.class,
                () -> service.cancelRequest(REGION, ACCOUNT, token));
        assertEquals("ValidationException", finished.getErrorCode());
        assertEquals("Request " + token + " is already in status SUCCESS", finished.getMessage());
        assertEquals(ended, service.requestStatus(ACCOUNT, token));
        assertEquals(ended, requests.getForAccount(ACCOUNT, token).orElseThrow().event());
        for (String[] caller : new String[][] {{REGION, "222222222222"}, {"eu-west-1", ACCOUNT}}) {
            AwsException unknown = assertThrows(AwsException.class,
                    () -> service.cancelRequest(caller[0], caller[1], token));
            assertEquals("RequestTokenNotFoundException", unknown.getErrorCode());
            assertEquals("Request with token " + token + " was not found", unknown.getMessage());
        }
    }

    @Test
    void aCancellationARestartInterruptedEndsWithoutReplayingTheCreate() {
        ProgressEvent cancelling = new ProgressEvent(
                TYPE, "queue", "token", "CREATE", "IN_PROGRESS", null, null, ACCOUNT)
                .cancelled("CANCEL_IN_PROGRESS");
        requests.putForAccount(ACCOUNT, "token", new PersistedRequest(cancelling, REGION, "{}", clock.millis(),
                Map.of(CfnRollback.ROLLBACK_OWNED_ATTR, "true")));
        CloudControlService service = start();

        assertEquals("CANCEL_COMPLETE", service.requestStatus(ACCOUNT, "token").operationStatus());
        assertEquals("CANCEL_COMPLETE",
                requests.getForAccount(ACCOUNT, "token").orElseThrow().event().operationStatus());
        verify(provisioner, never()).provisionStandalone(anyString(), any(), anyString(), anyString());
        verify(provisioner, never()).deleteStandalone(anyString(), anyString(), anyString(), anyMap());
        service.deleteResource(REGION, ACCOUNT, TYPE, "queue");
        verify(provisioner).deleteStandalone(TYPE, "queue", REGION, Map.of(CfnRollback.ROLLBACK_OWNED_ATTR, "true"));
    }

    /** Every update takes the queue to {@code status} once {@code release} is open. */
    private void updates(CountDownLatch started, CountDownLatch release, String status) {
        when(provisioner.provisions(TYPE)).thenReturn(true);
        doAnswer(invocation -> {
            started.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the test never released the provisioner");
            }
            StackResource resource = new StackResource();
            resource.setPhysicalId("queue");
            resource.setStatus(status);
            resource.setStatusReason("CREATE_FAILED".equals(status) ? "refused" : null);
            resource.setAttributes(Map.of("Updated", status));
            return resource;
        }).when(provisioner).updateStandalone(anyString(), any(), any(), anyString(), anyString(), anyString(),
                anyMap());
    }

    private static ProgressEvent delay(CloudControlService service, int seconds) {
        return service.updateResource(REGION, ACCOUNT, TYPE, "queue",
                "[{\"op\":\"add\",\"path\":\"/DelaySeconds\",\"value\":" + seconds + "}]",
                (model, before, after) -> Optional.empty());
    }

    private String persistedState() {
        return created.getForAccount(ACCOUNT, REGION + "|" + TYPE + "|queue").orElseThrow().desiredState();
    }

    @Test
    void anUpdateTakesTheResourceFromItsDesiredStateToThePatchedOne() {
        provisionsAtOnce();
        updates(new CountDownLatch(1), new CountDownLatch(0), "CREATE_COMPLETE");
        CloudControlService service = start();
        finishedCreate(service, ACCOUNT, REGION);

        ProgressEvent accepted = delay(service, 5);
        assertEquals("IN_PROGRESS", accepted.operationStatus());
        assertEquals("UPDATE", accepted.operation());
        assertEquals("queue", accepted.identifier());
        assertTrue(accepted.resourceModel().contains("\"DelaySeconds\":5"), accepted.resourceModel());

        ProgressEvent ended = awaitEnd(service, ACCOUNT, accepted.requestToken());
        assertEquals("SUCCESS", ended.operationStatus());
        assertNull(ended.resourceModel());
        verify(provisioner).updateStandalone(TYPE, JacksonConfig.jsonMapper().readTree("{\"DelaySeconds\":5}"),
                JacksonConfig.jsonMapper().readTree("{}"), REGION, ACCOUNT, "queue",
                Map.of(CfnRollback.ROLLBACK_OWNED_ATTR, "true"));
        assertEquals("{\"DelaySeconds\":5}", persistedState());
        assertTrue(service.getResource(REGION, ACCOUNT, TYPE, "queue").properties().contains("\"DelaySeconds\":5"));

        // The restarted service patches the state the update left.
        CloudControlService restarted = start();
        assertEquals("SUCCESS", awaitEnd(restarted, ACCOUNT, delay(restarted, 6).requestToken()).operationStatus());
        assertEquals("{\"DelaySeconds\":6}", persistedState());
    }

    @Test
    void aFailedUpdateKeepsTheDesiredStateAndWhatTheAttemptLeft() {
        provisionsAtOnce();
        updates(new CountDownLatch(1), new CountDownLatch(0), "CREATE_FAILED");
        CloudControlService service = start();
        finishedCreate(service, ACCOUNT, REGION);

        ProgressEvent ended = awaitEnd(service, ACCOUNT, delay(service, 5).requestToken());

        assertEquals("FAILED", ended.operationStatus());
        assertEquals("refused", ended.statusMessage());
        assertEquals("{}", persistedState());
        service.deleteResource(REGION, ACCOUNT, TYPE, "queue");
        verify(provisioner).deleteStandalone(TYPE, "queue", REGION, Map.of("Updated", "CREATE_FAILED"));
    }

    @Test
    void aResourceTakesOneUpdateOrDeleteAtATime() throws Exception {
        provisionsAtOnce();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        updates(started, release, "CREATE_COMPLETE");
        CloudControlService service = start();
        finishedCreate(service, ACCOUNT, REGION);
        String running = delay(service, 5).requestToken();
        assertTrue(started.await(10, TimeUnit.SECONDS), "the worker never started");

        for (AwsException refused : List.of(assertThrows(AwsException.class, () -> delay(service, 6)),
                assertThrows(AwsException.class,
                        () -> service.deleteResource(REGION, ACCOUNT, TYPE, "queue")))) {
            assertEquals("ConcurrentOperationException", refused.getErrorCode());
            assertEquals("Concurrent operation found for resource queue with RequestToken " + running,
                    refused.getMessage());
        }
        release.countDown();

        assertEquals("SUCCESS", awaitEnd(service, ACCOUNT, running).operationStatus());
        assertEquals("SUCCESS", service.deleteResource(REGION, ACCOUNT, TYPE, "queue").operationStatus());
    }

    @Test
    void anUpdateCancelledWhileItWaitsChangesNothingAndFreesTheResource() throws Exception {
        provisionsAtOnce();
        updates(new CountDownLatch(1), new CountDownLatch(0), "CREATE_COMPLETE");
        CloudControlService service = start();
        finishedCreate(service, ACCOUNT, REGION);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        provisions(started, release, "CREATE_FAILED");
        String running = service.createResource(REGION, ACCOUNT, TYPE, "{}").requestToken();
        assertTrue(started.await(10, TimeUnit.SECONDS), "the worker never started");
        String waiting = delay(service, 5).requestToken();

        assertEquals("CANCEL_COMPLETE", service.cancelRequest(REGION, ACCOUNT, waiting).operationStatus());
        String next = delay(service, 6).requestToken();
        release.countDown();

        awaitEnd(service, ACCOUNT, running);
        assertEquals("SUCCESS", awaitEnd(service, ACCOUNT, next).operationStatus());
        assertEquals("{\"DelaySeconds\":6}", persistedState());
    }

    @Test
    void anUpdateThatCannotBeRecordedFreesTheResource() {
        provisionsAtOnce();
        updates(new CountDownLatch(1), new CountDownLatch(0), "CREATE_COMPLETE");
        AtomicBoolean failing = new AtomicBoolean();
        CloudControlService service = start(8, watchedClock(() -> {
            // The update reads the clock for its own time, then while it is remembered.
            if (failing.get() && requests.scanAllAccountEntries(key -> true).size() == 2) {
                failing.set(false);
                throw new IllegalStateException("unavailable");
            }
        }));
        finishedCreate(service, ACCOUNT, REGION);
        failing.set(true);

        assertThrows(IllegalStateException.class, () -> delay(service, 5));

        assertEquals(1, requests.scanAllAccountEntries(key -> true).size());
        assertEquals("SUCCESS", awaitEnd(service, ACCOUNT, delay(service, 6).requestToken()).operationStatus());
    }

    @Test
    void anUpdateARestartInterruptedRunsAgain() {
        provisionsAtOnce();
        updates(new CountDownLatch(1), new CountDownLatch(0), "CREATE_COMPLETE");
        finishedCreate(start(), ACCOUNT, REGION);
        requests.putForAccount(ACCOUNT, "token", new PersistedRequest(new ProgressEvent(TYPE, "queue", "token",
                "UPDATE", "IN_PROGRESS", null, null, ACCOUNT), REGION, "{\"DelaySeconds\":5}", clock.millis()));

        CloudControlService restarted = start();

        assertEquals("SUCCESS", awaitEnd(restarted, ACCOUNT, "token").operationStatus());
        assertEquals("{\"DelaySeconds\":5}", persistedState());
        assertEquals("SUCCESS", awaitEnd(restarted, ACCOUNT, delay(restarted, 6).requestToken()).operationStatus());
    }

    @Test
    void anUpdateFlociCannotCarryOutIsRefusedAtOnce() {
        provisionsAtOnce();
        updates(new CountDownLatch(1), new CountDownLatch(0), "CREATE_COMPLETE");
        CloudControlService service = start();
        // Recorded by a Floci that kept no desired state.
        created.putForAccount(ACCOUNT, REGION + "|" + TYPE + "|old", new CloudControlService.PersistedCreatedResource(
                "old", ACCOUNT, REGION, TYPE, "old", Map.of(), "{\"Id\":\"old\"}"));
        CloudControlService restarted = start();

        AwsException unknown = assertThrows(AwsException.class, () -> delay(service, 5));
        assertEquals("ResourceNotFoundException", unknown.getErrorCode());
        assertTrue(unknown.getMessage().startsWith("AWS::SQS::Queue Handler returned status FAILED: Resource of type "
                + "'AWS::SQS::Queue' with identifier 'queue' was not found. (HandlerErrorCode: NotFound, "),
                unknown.getMessage());
        assertEquals("UnsupportedActionException", assertThrows(AwsException.class, () -> restarted.updateResource(
                REGION, ACCOUNT, TYPE, "old", "[]", (model, before, after) -> Optional.empty())).getErrorCode());
        AwsException noHandler = assertThrows(AwsException.class, () -> service.updateResource(REGION, ACCOUNT,
                "AWS::EC2::VPCGatewayAttachment", "a", "[]", (model, before, after) -> Optional.empty()));
        assertEquals("UnsupportedActionException", noHandler.getErrorCode());
        assertEquals("TypeNotFoundException", assertThrows(AwsException.class, () -> service.updateResource(REGION,
                ACCOUNT, "AWS::Nope::Nothing", "a", "[]", (model, before, after) -> Optional.empty())).getErrorCode());
    }
}
