package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudformation.WaitConditionSignals.Outcome;
import io.floci.aws.services.cloudformation.model.WaitConditionHandle;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The signal accounting of a wait condition handle, as the User Guide's "Wait condition signal syntax" sets it. */
class WaitConditionSignalsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String STACK = "arn:aws:cloudformation:us-east-1:000000000000:stack/waits/1";
    private static final String CHILD = "arn:aws:cloudformation:us-east-1:000000000000:stack/waits-Child/2";
    private static final String GRANDCHILD = "arn:aws:cloudformation:us-east-1:000000000000:stack/waits-Grandchild/3";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final WaitConditionSignals signals = new WaitConditionSignals();

    @Test
    void aRepeatedUniqueIdIsARetransmissionAndCountsOnce() {
        String token = signals.createHandle(ACCOUNT, STACK + "/Handle");
        signals.signal(token, signal("SUCCESS", "first", "one"));
        signals.signal(token, signal("SUCCESS", "first", "again"));

        assertEquals(new Outcome(Outcome.Result.TIMEOUT,
                        "WaitCondition timed out. Received 1 conditions when expecting 2", Map.of()),
                signals.await(token, 2, Duration.ZERO, STACK));

        signals.signal(token, signal("SUCCESS", "second", "two"));
        Map<String, String> data = new LinkedHashMap<>();
        data.put("first", "one");
        data.put("second", "two");
        assertEquals(new Outcome(Outcome.Result.SUCCESS, null, data), signals.await(token, 2, Duration.ZERO, STACK));
    }

    @Test
    void aFailureSignalFailsTheWaitWithItsReasonAndUniqueId() {
        String token = signals.createHandle(ACCOUNT, STACK + "/Handle");
        signals.signal(token, signal("SUCCESS", "ok", "fine"));
        JsonNode failure = MAPPER.createObjectNode().put("Status", "FAILURE").put("UniqueId", "bad")
                .put("Reason", "install failed");
        signals.signal(token, failure);

        assertEquals(new Outcome(Outcome.Result.FAILURE,
                        "WaitCondition received failed message: 'install failed' for uniqueId: bad", Map.of()),
                signals.await(token, 3, Duration.ZERO, STACK));
    }

    @Test
    void aSignalWithAnotherStatusOrForNoHandleCountsForNothing() {
        String token = signals.createHandle(ACCOUNT, STACK + "/Handle");
        signals.signal(token, signal("success", "lower", "x"));
        signals.signal("no-such-handle", signal("SUCCESS", "elsewhere", "x"));

        assertEquals(Outcome.Result.TIMEOUT, signals.await(token, 1, Duration.ZERO, STACK).result());
        assertEquals(new Outcome(Outcome.Result.TIMEOUT,
                        "WaitCondition timed out. Received 0 conditions when expecting 1", Map.of()),
                signals.await("no-such-handle", 1, Duration.ZERO, STACK));
    }

    @Test
    void aSignalWakesTheWaitThatIsWaitingForIt() throws Exception {
        String token = signals.createHandle(ACCOUNT, STACK + "/Handle");
        CompletableFuture<Outcome> waiting = CompletableFuture.supplyAsync(
                () -> signals.await(token, 1, Duration.ofHours(12), STACK));

        signals.signal(token, signal("SUCCESS", "only", "done"));

        assertEquals(new Outcome(Outcome.Result.SUCCESS, null, Map.of("only", "done")),
                waiting.get(10, TimeUnit.SECONDS));
    }

    @Test
    void aCancelledStackStopsItsWaitUntilTheCancellationIsCleared() throws Exception {
        String token = signals.createHandle(ACCOUNT, STACK + "/Handle");
        CompletableFuture<Outcome> waiting = CompletableFuture.supplyAsync(
                () -> signals.await(token, 1, Duration.ofHours(12), STACK));

        signals.cancel(STACK);

        Outcome cancelled = new Outcome(Outcome.Result.CANCELLED, "Resource creation cancelled", Map.of());
        assertEquals(cancelled, waiting.get(10, TimeUnit.SECONDS));
        assertEquals(cancelled, signals.await(token, 1, Duration.ofHours(12), STACK));
        signals.clearCancellation(STACK);
        assertEquals(Outcome.Result.TIMEOUT, signals.await(token, 1, Duration.ZERO, STACK).result());
    }

    @Test
    void aHandleUrlNamesItsTokenAndAnyOtherValueNamesNone() {
        String token = signals.createHandle(ACCOUNT, STACK + "/Handle");

        assertEquals(Optional.of(token),
                WaitConditionSignals.tokenOf("https://localhost.floci.io:4566/_floci/cfn-waitcondition/" + token));
        assertEquals(Optional.of(STACK + "/Handle"), signals.handleId(token));
        assertEquals(Optional.empty(), WaitConditionSignals.tokenOf("Handle-6ffdf3d9"));
        assertEquals(Optional.empty(), WaitConditionSignals.tokenOf("http://floci:4566/_floci/cfn-waitcondition/"));
        signals.removeHandle(token);
        assertEquals(Optional.empty(), signals.handleId(token));
    }

    @Test
    void aSignalWithoutAUniqueIdCountsForNothing() {
        String token = signals.createHandle(ACCOUNT, STACK + "/Handle");
        signals.signal(token, MAPPER.createObjectNode().put("Status", "SUCCESS").put("Data", "x"));
        signals.signal(token, signal("SUCCESS", " ", "x"));
        signals.signal(token, MAPPER.createObjectNode().put("Status", "FAILURE").put("Reason", "broken"));

        assertEquals(new Outcome(Outcome.Result.TIMEOUT,
                        "WaitCondition timed out. Received 0 conditions when expecting 1", Map.of()),
                signals.await(token, 1, Duration.ZERO, STACK));
    }

    @Test
    void aStoredHandleKeepsItsSignalsAcrossARestartUntilItIsRemoved() {
        AccountAwareStorageBackend<WaitConditionHandle> store = AccountAwareStorageBackend.inMemory(ACCOUNT);
        WaitConditionSignals before = new WaitConditionSignals(store);
        String token = before.createHandle(ACCOUNT, STACK + "/Handle");
        before.signal(token, signal("SUCCESS", "before", "one"));
        String quiet = before.createHandle(ACCOUNT, STACK + "/Quiet");

        WaitConditionSignals after = restarted(store);
        assertEquals(Optional.of(STACK + "/Handle"), after.handleId(token));
        assertEquals(Optional.of(STACK + "/Quiet"), after.handleId(quiet));
        after.signal(token, signal("SUCCESS", "after", "two"));
        Map<String, String> data = new LinkedHashMap<>();
        data.put("before", "one");
        data.put("after", "two");
        assertEquals(new Outcome(Outcome.Result.SUCCESS, null, data), after.await(token, 2, Duration.ZERO, STACK));

        after.removeHandle(token);
        assertEquals(Optional.empty(), restarted(store).handleId(token));
    }

    @Test
    void cancellingAStackEndsTheWaitsOfTheStacksNestedInIt() throws Exception {
        String token = signals.createHandle(ACCOUNT, GRANDCHILD + "/Handle");
        signals.nestedStackStarted(CHILD, STACK);
        signals.nestedStackStarted(GRANDCHILD, CHILD);
        CompletableFuture<Outcome> waiting = CompletableFuture.supplyAsync(
                () -> signals.await(token, 1, Duration.ofHours(12), GRANDCHILD));

        signals.cancel(STACK);

        assertEquals(Outcome.Result.CANCELLED, waiting.get(10, TimeUnit.SECONDS).result());
        signals.nestedStackEnded(GRANDCHILD);
        signals.nestedStackEnded(CHILD);
        signals.clearCancellation(STACK);
        assertEquals(Outcome.Result.TIMEOUT, signals.await(token, 1, Duration.ZERO, GRANDCHILD).result());
    }

    @Test
    void theListenerIsToldOnlyWhileAWaitHoldsItsThread() throws Exception {
        AtomicInteger started = new AtomicInteger();
        AtomicInteger ended = new AtomicInteger();
        CountDownLatch holding = new CountDownLatch(1);
        signals.setWaitListener(new WaitConditionSignals.WaitListener() {
            @Override
            public void waitStarted() {
                started.incrementAndGet();
                holding.countDown();
            }

            @Override
            public void waitEnded() {
                ended.incrementAndGet();
            }
        });
        String settled = signals.createHandle(ACCOUNT, STACK + "/Settled");
        signals.signal(settled, signal("SUCCESS", "done", "x"));
        assertEquals(Outcome.Result.SUCCESS, signals.await(settled, 1, Duration.ofHours(12), STACK).result());
        assertEquals(0, started.get());

        String token = signals.createHandle(ACCOUNT, STACK + "/Handle");
        CompletableFuture<Outcome> waiting = CompletableFuture.supplyAsync(
                () -> signals.await(token, 1, Duration.ofHours(12), STACK));
        assertTrue(holding.await(10, TimeUnit.SECONDS), "the wait never held its thread");
        assertEquals(0, ended.get());
        signals.signal(token, signal("SUCCESS", "later", "y"));

        assertEquals(Outcome.Result.SUCCESS, waiting.get(10, TimeUnit.SECONDS).result());
        assertEquals(1, started.get());
        assertEquals(1, ended.get());
    }

    private static WaitConditionSignals restarted(AccountAwareStorageBackend<WaitConditionHandle> store) {
        WaitConditionSignals restarted = new WaitConditionSignals(store);
        restarted.loadPersistedHandles();
        return restarted;
    }

    private static JsonNode signal(String status, String uniqueId, String data) {
        return MAPPER.createObjectNode().put("Status", status).put("UniqueId", uniqueId).put("Data", data);
    }
}
