package io.floci.aws.core.common;

import io.floci.aws.core.common.ClientTokens.Request;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientTokensTest {

    private static final String REGION = "us-east-1";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final AtomicReference<String> account = new AtomicReference<>("111111111111");
    private final ClientTokens tokens = new ClientTokens(account::get);
    private final AtomicInteger runs = new AtomicInteger();

    @Test
    void aRepeatGetsTheFirstAnswerAndDoesNothing() {
        assertEquals(1, start(json("{'Token': 't', 'Name': 'a'}")));
        assertEquals(1, start(json("{'Name': 'a', 'Token': 't'}")));
        assertEquals(1, start(json("{'Name': 'a', 'Token': 't', 'Size': null}")));
        assertEquals(1, runs.get());
    }

    @Test
    void anotherTokenIsAnotherRequest() {
        assertEquals(1, start(json("{'Token': 't', 'Name': 'a'}")));
        assertEquals(2, start(json("{'Token': 'u', 'Name': 'a'}")));
    }

    @Test
    void aRequestWithoutATokenIsAlwaysCarriedOut() {
        for (String request : List.of("{'Name': 'a'}", "{'Name': 'a'}", "{'Name': 'a', 'Token': ''}",
                "{'Name': 'a', 'Token': ''}", "{'Name': 'a', 'Token': null}", "{'Name': 'a', 'Token': null}")) {
            start(json(request));
        }
        assertEquals(6, runs.get());
    }

    @Test
    void aTokenWithOtherParametersIsRefusedAndKeepsItsAnswer() {
        start(json("{'Token': 't', 'Name': 'a'}"));
        AwsException refused = assertThrows(AwsException.class, () -> start(json("{'Token': 't', 'Name': 'b'}")));
        assertEquals("Mismatch", refused.getErrorCode());
        assertEquals(1, start(json("{'Token': 't', 'Name': 'a'}")));
    }

    @Test
    void aTokenBelongsToItsAccountRegionAndOperation() {
        start(request("svc:Start", REGION, "t"));
        start(request("svc:Stop", REGION, "t"));
        start(request("svc:Start", "eu-west-1", "t"));
        account.set("222222222222");
        start(request("svc:Start", REGION, "t"));
        assertEquals(4, runs.get());
    }

    @Test
    void aFailedCallLeavesItsTokenUnused() {
        Request request = json("{'Token': 't', 'Name': 'a'}");
        assertThrows(IllegalStateException.class, () -> tokens.once(request, ClientTokensTest::mismatch, () -> {
            throw new IllegalStateException("no answer");
        }));
        assertEquals(1, start(json("{'Token': 't', 'Name': 'b'}")));
        assertEquals(1, start(json("{'Token': 't', 'Name': 'b'}")));
    }

    /** The first call ends only after every caller has arrived, so the others repeat it while it runs. */
    @Test
    void concurrentRepeatsWaitForTheFirstCall() throws Exception {
        int callers = 8;
        CountDownLatch arrived = new CountDownLatch(callers);
        List<Callable<Integer>> calls = Collections.nCopies(callers, () -> {
            arrived.countDown();
            return tokens.once(json("{'Token': 't', 'Name': 'a'}"), ClientTokensTest::mismatch, () -> {
                awaitAll(arrived);
                return runs.incrementAndGet();
            });
        });
        try (ExecutorService executor = Executors.newFixedThreadPool(callers)) {
            for (Future<Integer> answer : executor.invokeAll(calls)) {
                assertEquals(1, answer.get());
            }
        }
    }

    @Test
    void theOldestTokensAreForgottenFirst() {
        for (int i = 0; i <= ClientTokens.MAX_REMEMBERED; i++) {
            start(request("svc:Start", REGION, "t" + i));
        }
        start(request("svc:Start", REGION, "t" + ClientTokens.MAX_REMEMBERED));
        assertEquals(ClientTokens.MAX_REMEMBERED + 1, runs.get());
        start(request("svc:Start", REGION, "t0"));
        assertEquals(ClientTokens.MAX_REMEMBERED + 2, runs.get());
    }

    @Test
    void failedCallsPushOutNoAnswer() {
        Request good = request("svc:Start", REGION, "good");
        assertEquals(1, start(good));
        for (int i = 0; i < ClientTokens.MAX_REMEMBERED; i++) {
            Request bad = request("svc:Start", REGION, "bad" + i);
            assertThrows(AwsException.class, () -> tokens.once(bad, ClientTokensTest::mismatch, () -> {
                throw mismatch();
            }));
        }
        assertEquals(1, start(good));
    }

    @Test
    void aTokenIsRememberedAlsoWhenManyNewerOnesCameWhileItsCallRan() {
        Request slow = request("svc:Start", REGION, "slow");
        int first = tokens.once(slow, ClientTokensTest::mismatch, () -> {
            for (int i = 0; i < ClientTokens.MAX_REMEMBERED; i++) {
                start(request("svc:Start", REGION, "t" + i));
            }
            return runs.incrementAndGet();
        });
        assertEquals(first, start(slow));
    }

    /** The repeat arrives while the first call runs and after as many newer tokens as are remembered. */
    @Test
    void aRepeatWaitsForARunningCallAlsoAfterManyNewerTokens() throws Exception {
        Request slow = request("svc:Start", REGION, "slow");
        AtomicInteger repeated = new AtomicInteger();
        Thread repeat = new Thread(() -> repeated.set(start(slow)));
        int first = tokens.once(slow, ClientTokensTest::mismatch, () -> {
            for (int i = 0; i < ClientTokens.MAX_REMEMBERED; i++) {
                start(request("svc:Start", REGION, "t" + i));
            }
            repeat.start();
            await().until(() -> repeat.getState() == Thread.State.BLOCKED
                    || repeat.getState() == Thread.State.TERMINATED);
            return runs.incrementAndGet();
        });
        repeat.join();
        assertEquals(first, repeated.get());
    }

    @Test
    void aCallThatRunsDuringAResetOrThePurgeOfItsAccountIsNotRemembered() {
        Request request = request("svc:Start", REGION, "t");
        List<Runnable> during = List.of(tokens::clear, () -> tokens.purgeAccount("111111111111"));
        for (Runnable forget : during) {
            int first = tokens.once(request, ClientTokensTest::mismatch, () -> {
                forget.run();
                return runs.incrementAndGet();
            });
            assertEquals(first + 1, start(request));
            tokens.clear();
        }
        int first = tokens.once(request, ClientTokensTest::mismatch, () -> {
            tokens.purgeAccount("222222222222");
            return runs.incrementAndGet();
        });
        assertEquals(first, start(request));
    }

    @Test
    void aResetForgetsEveryTokenAndAPurgeThoseOfItsAccount() {
        Request request = request("svc:Start", REGION, "t");
        start(request);
        tokens.purgeAccount("222222222222");
        assertEquals(1, start(request));
        tokens.purgeAccount("111111111111");
        assertEquals(2, start(request));
        tokens.clear();
        assertEquals(3, start(request));
    }

    private int start(Request request) {
        return tokens.once(request, ClientTokensTest::mismatch, runs::incrementAndGet);
    }

    private Request json(String request) {
        return Request.of("svc:Start", REGION, mapper.readTree(request.replace('\'', '"')), "Token");
    }

    private Request request(String operation, String region, String token) {
        return new Request(operation, region, token, mapper.createObjectNode());
    }

    private static void awaitAll(CountDownLatch arrived) {
        try {
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static AwsException mismatch() {
        return new AwsException("Mismatch", "changed", 400);
    }
}
