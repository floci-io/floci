package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kms.KmsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StepFunctionsCallbackTokenTest {
    private static final String OWNER = "111111111111";
    private static final String RESOURCE = "arn:aws:states:us-east-1:" + OWNER + ":stateMachine:callback";
    private final RegionResolver resolver = mock(RegionResolver.class);
    private final StepFunctionsService service = new StepFunctionsService(mock(StorageFactory.class),
            resolver, mock(AslExecutor.class), JacksonConfig.jsonMapper(), mock(SfnMockLoader.class),
            mock(StepFunctionsEventPublisher.class), mock(KmsService.class),
            mock(StepFunctionsKeyAuthorizer.class));

    @BeforeEach
    void defaultRegion() {
        when(resolver.getRegion()).thenReturn("us-east-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "failure", "heartbeat", "resource"})
    void callbacksCannotUseATokenFromAnotherRegion(String operation) {
        when(resolver.getAccountId()).thenReturn(OWNER);
        when(resolver.getRegion()).thenReturn("us-west-2");
        CompletableFuture<JsonNode> future = service.registerPendingToken("regional", OWNER, RESOURCE);
        long heartbeat = service.lastTaskHeartbeatNanos("regional");
        refuses("InvalidToken", () -> {
            switch (operation) {
                case "success" -> service.sendTaskSuccess("regional", "{}");
                case "failure" -> service.sendTaskFailure("regional", "cause", "error");
                case "heartbeat" -> service.sendTaskHeartbeat("regional");
                default -> service.callbackResourceArn("regional", OWNER);
            }
        });
        assertFalse(future.isDone());
        assertEquals(heartbeat, service.lastTaskHeartbeatNanos("regional"));
        when(resolver.getRegion()).thenReturn("us-east-1");
        assertTrue(service.sendTaskSuccess("regional", "{}"));
        assertTrue(future.isDone());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void completedAndRetiredTokensKeepTheirRegionBoundary(boolean retired) {
        when(resolver.getAccountId()).thenReturn(OWNER);
        service.registerPendingToken("completed-regional", OWNER, RESOURCE);
        service.sendTaskSuccess("completed-regional", "{}");
        if (retired) {
            service.discardPendingToken("completed-regional");
        }
        when(resolver.getRegion()).thenReturn("us-west-2");
        refuses("InvalidToken", () -> service.sendTaskSuccess("completed-regional", "{}"));
        refuses("InvalidToken", () -> service.sendTaskFailure("completed-regional", "cause", "error"));
        refuses("InvalidToken", () -> service.sendTaskHeartbeat("completed-regional"));
        refuses("InvalidToken", () -> service.callbackResourceArn("completed-regional", OWNER));
        refuses("InvalidToken", () -> service.findByMembers("statemachine", List.of("completed-regional"), "us-west-2"));
        when(resolver.getRegion()).thenReturn("us-east-1");
        assertEquals(RESOURCE, service.callbackResourceArn("completed-regional", OWNER));
        refuses("TaskTimedOut", () -> service.sendTaskHeartbeat("completed-regional"));
    }

    @Test
    void iamTokenLookupHonorsItsExplicitRegion() {
        when(resolver.getAccountId()).thenReturn(OWNER);
        when(resolver.getRegion()).thenReturn("us-east-1");
        service.registerPendingToken("regional", OWNER, RESOURCE);
        refuses("InvalidToken", () -> service.findByMembers("statemachine", List.of("regional"), "us-west-2"));
    }

    @ParameterizedTest
    @CsvSource({
            "arn:aws:states:us-east-1:111111111111:stateMachine:callback,arn:aws:states:us-east-1:111111111111:stateMachine:callback",
            "arn:aws:states:us-east-1:111111111111:stateMachine:callback:7,arn:aws:states:us-east-1:111111111111:stateMachine:callback",
            "arn:aws-cn:states:cn-north-1:111111111111:activity:callback,arn:aws-cn:states:cn-north-1:111111111111:activity:callback"
    })
    void callbackResourceSurvivesCompletionAndRetirementWithoutClaimingTheToken(String resource, String expected) {
        when(resolver.getRegion()).thenReturn(AwsArnUtils.parse(resource).region());
        when(resolver.getAccountId()).thenReturn(OWNER);
        CompletableFuture<JsonNode> future = service.registerPendingToken("resource", OWNER, resource);
        assertEquals(expected, service.callbackResourceArn("resource", OWNER));
        assertFalse(future.isDone());
        service.sendTaskSuccess("resource", "{}");
        assertEquals(expected, service.callbackResourceArn("resource", OWNER));
        service.discardPendingToken("resource");
        assertEquals(expected, service.callbackResourceArn("resource", OWNER));
        service.clear();
        refuses("InvalidToken", () -> service.callbackResourceArn("resource", OWNER));
        refuses("InvalidToken", () -> service.callbackResourceArn(null, OWNER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"activity", "statemachine"})
    void storedLookupSelectsTheTokenResourceAndEnforcesItsOwner(String type) {
        when(resolver.getAccountId()).thenReturn(OWNER);
        service.registerPendingToken("stored", OWNER, RESOURCE);
        assertEquals("states", service.namespace());
        assertEquals(Optional.empty(), service.find(type, List.of("new-resource"), "us-east-1"));
        refuses("InvalidToken", () -> service.findByMembers(type, List.of(), "us-east-1"));
        assertEquals(Optional.of(RESOURCE), service.findByMembers(type, List.of("stored"), "us-east-1"));
        assertEquals(Optional.empty(), service.findByMembers("execution", List.of("stored"), "us-east-1"));
        refuses("InvalidToken", () -> service.findByMembers(type, List.of("unknown"), "us-east-1"));
        when(resolver.getAccountId()).thenReturn("222222222222");
        refuses("AccessDeniedException", () -> service.findByMembers(type, List.of("stored"), "us-east-1"));
    }

    @Test
    void foreignCallbacksCannotClaimOrRefreshAnOwnedToken() throws Exception {
        CompletableFuture<JsonNode> future = service.registerPendingToken("owned", OWNER, RESOURCE);
        long heartbeat = service.lastTaskHeartbeatNanos("owned");
        refuses("AccessDeniedException", () -> service.callbackResourceArn("owned", "222222222222"));
        when(resolver.getAccountId()).thenReturn("222222222222");
        refuses("AccessDeniedException", () -> service.sendTaskSuccess("owned", "{}"));
        refuses("AccessDeniedException", () -> service.sendTaskFailure("owned", "cause", "error"));
        refuses("AccessDeniedException", () -> service.sendTaskHeartbeat("owned"));
        assertFalse(future.isDone());
        assertEquals(heartbeat, service.lastTaskHeartbeatNanos("owned"));
        when(resolver.getAccountId()).thenReturn(OWNER);
        service.sendTaskHeartbeat("owned");
        assertTrue(service.lastTaskHeartbeatNanos("owned") >= heartbeat);
        service.sendTaskSuccess("owned", "{\"first\":true}");
        assertTrue(future.get(1, TimeUnit.SECONDS).path("first").asBoolean());
        refuses("TaskTimedOut", () -> service.sendTaskSuccess("owned", "{}"));
        refuses("TaskTimedOut", () -> service.sendTaskFailure("owned", "cause", "error"));
        refuses("TaskTimedOut", () -> service.sendTaskHeartbeat("owned"));
        when(resolver.getAccountId()).thenReturn("222222222222");
        refuses("AccessDeniedException", () -> service.sendTaskHeartbeat("owned"));
        refuses("AccessDeniedException", () -> service.callbackResourceArn("owned", "222222222222"));
        service.discardPendingToken("owned");
        refuses("AccessDeniedException", () -> service.callbackResourceArn("owned", "222222222222"));
    }

    @Test
    void failureAndDiscardCloseTokensAndUnknownTokensRefuse() {
        when(resolver.getAccountId()).thenReturn(OWNER);
        CompletableFuture<JsonNode> failed = service.registerPendingToken("failed", OWNER, RESOURCE);
        service.sendTaskFailure("failed", "cause", "error");
        assertTrue(failed.isCompletedExceptionally());
        refuses("TaskTimedOut", () -> service.sendTaskSuccess("failed", "{}"));
        service.registerPendingToken("expired", OWNER, RESOURCE);
        service.discardPendingToken("expired");
        refuses("TaskTimedOut", () -> service.sendTaskHeartbeat("expired"));
        refuses("InvalidToken", () -> service.sendTaskHeartbeat(null));
        refuses("InvalidToken", () -> service.sendTaskSuccess("unknown", "{}"));
        refuses("InvalidToken", () -> service.sendTaskFailure("unknown", "cause", "error"));
    }

    @Test
    void racingCallbacksCompleteExactlyOnce() throws Exception {
        when(resolver.getAccountId()).thenReturn(OWNER);
        CompletableFuture<JsonNode> future = service.registerPendingToken("race", OWNER, RESOURCE);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();
        AtomicInteger completions = new AtomicInteger();
        future.whenComplete((value, error) -> completions.incrementAndGet());
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Runnable callback = () -> {
                ready.countDown();
                try {
                    assertTrue(start.await(2, TimeUnit.SECONDS));
                    service.sendTaskSuccess("race", "{\"once\":true}");
                    accepted.incrementAndGet();
                } catch (AwsException error) {
                    assertEquals("TaskTimedOut", error.getErrorCode());
                    refused.incrementAndGet();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(error);
                }
            };
            Future<?> first = executor.submit(callback);
            Future<?> second = executor.submit(callback);
            assertTrue(ready.await(2, TimeUnit.SECONDS));
            start.countDown();
            first.get(2, TimeUnit.SECONDS);
            second.get(2, TimeUnit.SECONDS);
        }
        assertEquals(1, accepted.get());
        assertEquals(1, refused.get());
        assertEquals(1, completions.get());
        assertTrue(future.get().path("once").asBoolean());
    }

    @Test
    void parsingOutputDoesNotBlockOtherTokensOrClaimAClosedToken() throws Exception {
        when(resolver.getAccountId()).thenReturn(OWNER);
        ObjectMapper mapper = mock(ObjectMapper.class);
        StepFunctionsService callbacks = new StepFunctionsService(mock(StorageFactory.class),
                resolver, mock(AslExecutor.class), mapper, mock(SfnMockLoader.class),
                mock(StepFunctionsEventPublisher.class), mock(KmsService.class),
                mock(StepFunctionsKeyAuthorizer.class));
        CountDownLatch parsing = new CountDownLatch(1);
        CountDownLatch finishParsing = new CountDownLatch(1);
        when(mapper.readTree("{}")).thenAnswer(invocation -> {
            parsing.countDown();
            assertTrue(finishParsing.await(5, TimeUnit.SECONDS));
            return JacksonConfig.jsonMapper().readTree("{}");
        });
        CompletableFuture<JsonNode> slow = callbacks.registerPendingToken("slow", OWNER, RESOURCE);
        callbacks.registerPendingToken("other", OWNER, RESOURCE);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> success = executor.submit(() -> callbacks.sendTaskSuccess("slow", "{}"));
            try {
                assertTrue(parsing.await(2, TimeUnit.SECONDS));
                executor.submit(() -> {
                    callbacks.sendTaskHeartbeat("other");
                    callbacks.sendTaskFailure("slow", "cause", "error");
                }).get(2, TimeUnit.SECONDS);
            } finally {
                finishParsing.countDown();
            }
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> success.get(2, TimeUnit.SECONDS));
            assertEquals("TaskTimedOut", ((AwsException) failure.getCause()).getErrorCode());
        }
        assertTrue(slow.isCompletedExceptionally());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{invalid", "", "[1,"})
    void rejectedOutputDoesNotConsumeTheToken(String output) throws Exception {
        when(resolver.getAccountId()).thenReturn(OWNER);
        CompletableFuture<JsonNode> future = service.registerPendingToken("output", OWNER, RESOURCE);
        refuses("InvalidOutput", () -> service.sendTaskSuccess("output", output));
        assertFalse(future.isDone());
        service.sendTaskHeartbeat("output");
        service.sendTaskSuccess("output", "{\"accepted\":true}");
        assertTrue(future.get(1, TimeUnit.SECONDS).path("accepted").asBoolean());
        refuses("InvalidToken", () -> service.sendTaskSuccess("unknown", output));
    }

    @Test
    void closedTokenClassificationIsBoundedAndClearForgetsIt() {
        when(resolver.getAccountId()).thenReturn(OWNER);
        for (int index = 0; index <= 1024; index++) {
            String token = "closed-" + index;
            service.registerPendingToken(token, OWNER, RESOURCE);
            service.discardPendingToken(token);
        }
        refuses("InvalidToken", () -> service.sendTaskHeartbeat("closed-0"));
        refuses("TaskTimedOut", () -> service.sendTaskHeartbeat("closed-1024"));
        refuses("InvalidToken", () -> service.callbackResourceArn("closed-0", OWNER));
        assertEquals(RESOURCE, service.callbackResourceArn("closed-1024", OWNER));
        service.clear();
        refuses("InvalidToken", () -> service.sendTaskHeartbeat("closed-1024"));
    }

    private static void refuses(String code, Runnable callback) {
        AwsException error = assertThrows(AwsException.class, callback::run);
        assertEquals(code, error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }
}
