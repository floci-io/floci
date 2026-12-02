package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static io.floci.aws.services.lambda.LambdaLayerFixtures.layer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A layer version's deletion and the changes and reads of its policy hold one lock: a permission waiting while its
 * version is deleted is refused as missing rather than saving the version back, deletion waits for a change in
 * progress, and a policy is read with the revision it was written with. The test thread holds the lock itself, which
 * it may take again, and the other call is seen waiting on it before the test thread goes on.
 */
class LambdaLayerPolicyServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String NAME = "shared";
    private static final String ARN = "arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":layer:" + NAME + ":1";

    private LambdaLayerStore store;
    private LambdaLayerService layers;
    private LambdaLayerPolicyService policies;

    @BeforeEach
    void setUp() {
        AccountAwareStorageBackend<LambdaLayerVersion> storage = AccountAwareStorageBackend.inMemory(ACCOUNT);
        storage.putForAccount(ACCOUNT, "layer::" + REGION + "::" + NAME + "::1", layer(ACCOUNT, REGION, NAME, 1));
        store = new LambdaLayerStore(storage);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        layers = new LambdaLayerService(store, null, null, regionResolver, null);
        policies = new LambdaLayerPolicyService(layers, store, regionResolver, JacksonConfig.jsonMapper());
    }

    @Test
    void aVersionDeletedWhileAPermissionWaitsIsRefusedAsMissingAndNotSavedBack() throws Exception {
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread adding = new Thread(() -> outcome.set(attempt(() -> policies.addLayerVersionPermission(REGION, NAME, 1,
                grant("share"), null))));
        synchronized (layers.versionLock(ARN)) {
            adding.start();
            awaitBlocked(adding);
            layers.deleteLayerVersion(REGION, NAME, 1);
        }
        adding.join(TimeUnit.SECONDS.toMillis(10));

        AwsException refused = assertInstanceOf(AwsException.class, outcome.get());
        assertEquals("Layer version " + ARN + " does not exist.", refused.getMessage());
        assertTrue(store.get(REGION, NAME, 1).isEmpty(), "the deleted version was saved back");
    }

    @Test
    void deletionWaitsForAPolicyChangeInProgress() throws Exception {
        Thread deleting = new Thread(() -> layers.deleteLayerVersion(REGION, NAME, 1));
        synchronized (layers.versionLock(ARN)) {
            deleting.start();
            awaitBlocked(deleting);
            policies.addLayerVersionPermission(REGION, NAME, 1, grant("share"), null);
            assertTrue(store.get(REGION, NAME, 1).isPresent());
        }
        deleting.join(TimeUnit.SECONDS.toMillis(10));

        assertTrue(store.get(REGION, NAME, 1).isEmpty());
    }

    @Test
    void aPolicyIsReadWithTheRevisionItWasWrittenWith() throws Exception {
        policies.addLayerVersionPermission(REGION, NAME, 1, grant("first"), null);
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread reading = new Thread(() -> outcome.set(attempt(() -> policies.getLayerVersionPolicy(REGION, NAME, 1))));
        String latest;
        synchronized (layers.versionLock(ARN)) {
            reading.start();
            awaitBlocked(reading);
            latest = policies.addLayerVersionPermission(REGION, NAME, 1, grant("second"), null).revisionId();
        }
        reading.join(TimeUnit.SECONDS.toMillis(10));

        LambdaLayerPolicyService.Policy read = assertInstanceOf(LambdaLayerPolicyService.Policy.class, outcome.get());
        assertEquals(latest, read.revisionId());
        assertTrue(read.policy().contains("\"second\""), read.policy());
    }

    private static Map<String, Object> grant(String statementId) {
        return Map.of("StatementId", statementId, "Action", "lambda:GetLayerVersion", "Principal", "111122223333");
    }

    private static Object attempt(Supplier<Object> call) {
        try {
            return call.get();
        } catch (RuntimeException e) {
            return e;
        }
    }

    /** Waits until the thread is waiting to take a lock, failing if it ends or ten seconds pass first. */
    private static void awaitBlocked(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.BLOCKED) {
            if (!thread.isAlive() || System.nanoTime() > deadline) {
                fail("the call did not wait for the layer version's lock (" + thread.getState() + ")");
            }
            Thread.onSpinWait();
        }
    }
}
