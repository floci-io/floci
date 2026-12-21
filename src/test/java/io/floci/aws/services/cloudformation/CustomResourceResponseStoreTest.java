package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Exercises idle-time accounting without depending on thread scheduling or wall-clock delays. */
class CustomResourceResponseStoreTest {

    private static final Duration IDLE_TIMEOUT = Duration.ofMillis(300);
    private final AtomicLong now = new AtomicLong();
    private final ScriptedResponse response = new ScriptedResponse();
    private final CustomResourceResponseStore store = new CustomResourceResponseStore(
            new ProviderFrameworkDetector(mock(LambdaService.class)), now::get, () -> response);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ObjectNode success() {
        ObjectNode node = mapper.createObjectNode();
        node.put("Status", "SUCCESS");
        return node;
    }

    private void heartbeatDuringWait(String token) {
        response.onWait(remaining -> {
            now.addAndGet(remaining - 1);
            store.touch(token);
            now.incrementAndGet();
        });
    }

    @Test
    void awaitOutlivesItsBudgetWhileTouchesKeepArriving() throws Exception {
        String token = store.register();
        for (int i = 0; i < 4; i++) {
            heartbeatDuringWait(token);
        }
        response.onWait(remaining -> store.complete(token, success()));

        JsonNode result = store.await(token, IDLE_TIMEOUT);

        assertEquals("SUCCESS", result.get("Status").asString());
        assertTrue(now.get() > IDLE_TIMEOUT.multipliedBy(3).toNanos());
        assertEquals(List.of(IDLE_TIMEOUT.toNanos(), IDLE_TIMEOUT.toNanos() - 1,
                IDLE_TIMEOUT.toNanos() - 1, IDLE_TIMEOUT.toNanos() - 1,
                IDLE_TIMEOUT.toNanos() - 1), response.waits);
        assertThrows(IllegalStateException.class, () -> store.await(token, IDLE_TIMEOUT));
    }

    @Test
    void awaitStillTimesOutOnceTheTouchesStop() {
        String token = store.register();
        heartbeatDuringWait(token);
        heartbeatDuringWait(token);
        response.onWait(now::addAndGet);

        assertThrows(TimeoutException.class, () -> store.await(token, IDLE_TIMEOUT));

        assertEquals(3 * IDLE_TIMEOUT.toNanos() - 2, now.get());
        assertEquals(3, response.waits.size());
        assertThrows(IllegalStateException.class, () -> store.await(token, IDLE_TIMEOUT));
    }

    @Test
    void awaitTimesOutWhenNothingEverHappens() {
        String token = store.register();
        response.onWait(now::addAndGet);

        assertThrows(TimeoutException.class, () -> store.await(token, IDLE_TIMEOUT));

        assertEquals(List.of(IDLE_TIMEOUT.toNanos()), response.waits);
        assertEquals(IDLE_TIMEOUT.toNanos(), now.get());
    }

    @Test
    void awaitReturnsAResponseThatArrivedBeforeTheBudgetWasChecked() throws Exception {
        String token = store.register();
        store.complete(token, success());

        JsonNode result = store.await(token, Duration.ZERO);

        assertEquals("SUCCESS", result.get("Status").asString());
        assertTrue(response.waits.isEmpty());
    }

    @Test
    void awaitBudgetsIdlenessFromWhenTheCallerStartsWaitingNotFromRegistration() throws Exception {
        String token = store.register();
        now.addAndGet(IDLE_TIMEOUT.multipliedBy(4).toNanos());
        response.onWait(remaining -> {
            now.addAndGet(remaining - 1);
            store.complete(token, success());
        });

        JsonNode result = store.await(token, IDLE_TIMEOUT);

        assertEquals("SUCCESS", result.get("Status").asString());
        assertEquals(List.of(IDLE_TIMEOUT.toNanos()), response.waits);
    }

    @Test
    void touchForAnUnknownTokenIsIgnored() {
        assertDoesNotThrow(() -> store.touch("no-such-token"));
    }

    @Test
    void theWaitSliceLogNamesNoToken() throws Exception {
        String[] registered = new String[1];
        List<LogRecord> records = LogCapture.capture(CustomResourceResponseStore.class, () -> {
            String token = store.register();
            registered[0] = token;
            heartbeatDuringWait(token);
            response.onWait(remaining -> store.complete(token, success()));
            try {
                store.await(token, IDLE_TIMEOUT);
            } catch (TimeoutException e) {
                throw new AssertionError("the wait timed out", e);
            }
        });

        assertTrue(records.stream().anyMatch(record -> LogCapture.formatted(record).contains("wait slice")),
                "expected the wait-slice record, got: " + records);
        assertTrue(records.stream().noneMatch(record -> LogCapture.formatted(record).contains(registered[0])),
                "a token in the log: " + records);
    }

    @Test
    void toleratedWaitSliceTimeoutIsLogged() throws Exception {
        List<LogRecord> records = LogCapture.capture(CustomResourceResponseStore.class, () -> {
            String token = store.register();
            heartbeatDuringWait(token);
            response.onWait(remaining -> store.complete(token, success()));
            try {
                store.await(token, IDLE_TIMEOUT);
            } catch (TimeoutException e) {
                throw new AssertionError("the wait timed out", e);
            }
        });

        assertTrue(records.stream().anyMatch(record -> record.getMessage() != null
                        && record.getMessage().contains("wait slice")),
                "expected a log record for a tolerated wait-slice timeout, got: " + records);
    }

    private static final class ScriptedResponse extends CompletableFuture<JsonNode> {
        private final Deque<LongConsumer> events = new ArrayDeque<>();
        private final List<Long> waits = new ArrayList<>();

        private void onWait(LongConsumer event) {
            events.addLast(event);
        }

        @Override
        public JsonNode get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException,
                TimeoutException {
            assertTrue(timeout > 0, "wait slices must have a positive timeout");
            assertTrue(!events.isEmpty(), "unexpected additional wait slice");
            long nanos = unit.toNanos(timeout);
            waits.add(nanos);
            events.removeFirst().accept(nanos);
            return super.get(0, TimeUnit.NANOSECONDS);
        }
    }
}
