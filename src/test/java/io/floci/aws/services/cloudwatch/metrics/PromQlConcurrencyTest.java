package io.floci.aws.services.cloudwatch.metrics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The guide's per-account concurrency limits, here with a limit of two. */
class PromQlConcurrencyTest {

    @Test
    void anAccountRunsAtMostItsLimitAtOnceAndAClosedSlotGivesItsPlaceBackOnce() {
        PromQlConcurrency concurrency = new PromQlConcurrency(2, "query");
        PromQlConcurrency.Slot first = concurrency.enter("111111111111");
        PromQlConcurrency.Slot second = concurrency.enter("111111111111");

        PromQlException refused = assertThrows(PromQlException.class, () -> concurrency.enter("111111111111"));
        assertEquals(429, refused.status());
        assertEquals("unavailable", refused.errorType());
        assertEquals("too many concurrent query requests: an account can have at most 2 running at the same time",
                refused.getMessage());
        // Another account has places of its own.
        concurrency.enter("222222222222").close();

        first.close();
        first.close();
        assertEquals(1, concurrency.running("111111111111"));
        PromQlConcurrency.Slot third = concurrency.enter("111111111111");
        assertThrows(PromQlException.class, () -> concurrency.enter("111111111111"));
        second.close();
        third.close();
        assertEquals(0, concurrency.running("111111111111"));
    }
}
