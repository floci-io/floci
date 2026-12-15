package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.AccessKeyLastUsed;
import io.floci.aws.testing.ManualClock;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a key's use is kept: the first use of each 15-minute span, the credential report's "When an access key is used
 * more than once in a 15-minute span, only the first use is recorded", and never at the cost of a change made to the
 * key meanwhile.
 */
class AccessKeyLastUsedStateTest {

    private static final Instant START = Instant.parse("2026-12-07T10:00:00Z");

    private final ManualClock clock = new ManualClock(START);
    private final IamService iam = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<>(), new RegionResolver("us-east-1", "000000000000"), false, clock);

    @Test
    void aUseWithinFifteenMinutesOfTheRecordedOneIsNotRecorded() {
        AccessKey key = keyOf("span");
        iam.recordAccessKeyUse(key.getAccessKeyId(), "eu-west-1", () -> "sqs");
        clock.advance(Duration.ofMinutes(15).minusSeconds(1));
        iam.recordAccessKeyUse(key.getAccessKeyId(), "us-west-2", () -> "sts");

        assertEquals(new AccessKeyLastUsed(START, "eu-west-1", "sqs"), lastUsed(key));

        clock.advance(Duration.ofSeconds(1));
        iam.recordAccessKeyUse(key.getAccessKeyId(), "us-west-2", () -> "sts");

        assertEquals(new AccessKeyLastUsed(START.plus(Duration.ofMinutes(15)), "us-west-2", "sts"), lastUsed(key));
    }

    @Test
    void theServiceIsNotWorkedOutForAUseThatIsNotRecorded() {
        AccessKey key = keyOf("lazy");
        iam.recordAccessKeyUse(key.getAccessKeyId(), "eu-west-1", () -> "sqs");

        iam.recordAccessKeyUse(key.getAccessKeyId(), "eu-west-1", () -> {
            throw new AssertionError("resolved the service of a use within the span");
        });
    }

    @Test
    void anInactiveOrDeletedKeyIsNotRecordedNorBroughtBack() {
        AccessKey inactive = keyOf("inactive");
        iam.updateAccessKey("inactive", inactive.getAccessKeyId(), "Inactive");
        AccessKey deleted = keyOf("deleted");
        iam.deleteAccessKey("deleted", deleted.getAccessKeyId());

        iam.recordAccessKeyUse(inactive.getAccessKeyId(), "eu-west-1", () -> "sqs");
        iam.recordAccessKeyUse(deleted.getAccessKeyId(), "eu-west-1", () -> "sqs");

        assertNull(lastUsed(inactive));
        assertTrue(iam.findAccessKey(deleted.getAccessKeyId()).isEmpty());
    }

    @Test
    void recordingUsesNeverUndoesAStatusChangeMadeMeanwhile() throws Exception {
        AccessKey key = keyOf("racing");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> users = new ArrayList<>();
            for (int thread = 0; thread < 3; thread++) {
                users.add(pool.submit(() -> {
                    start.await();
                    for (int use = 0; use < 2_000; use++) {
                        clock.advance(Duration.ofMinutes(15));
                        iam.recordAccessKeyUse(key.getAccessKeyId(), "eu-west-1", () -> "sqs");
                    }
                    return null;
                }));
            }
            Future<?> admin = pool.submit(() -> {
                start.await();
                for (int change = 0; change < 1_000; change++) {
                    iam.updateAccessKey("racing", key.getAccessKeyId(), change % 2 == 0 ? "Inactive" : "Active");
                }
                iam.updateAccessKey("racing", key.getAccessKeyId(), "Inactive");
                return null;
            });
            start.countDown();
            admin.get(30, TimeUnit.SECONDS);
            for (Future<?> user : users) {
                user.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals("Inactive", iam.findAccessKey(key.getAccessKeyId()).orElseThrow().getStatus());
    }

    private AccessKey keyOf(String user) {
        iam.createUser(user, "/");
        return iam.createAccessKey(user);
    }

    private AccessKeyLastUsed lastUsed(AccessKey key) {
        return iam.findAccessKey(key.getAccessKeyId()).orElseThrow().getLastUsed();
    }
}
