package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import io.floci.aws.testing.ThreadStates;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static io.floci.aws.services.lambda.LambdaLayerFixtures.layer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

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
        layers = new LambdaLayerService(store, null, null, regionResolver, null, mock(ServiceConfigAccess.class));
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

    @Test
    void aPermissionIsCheckedAgainstTheModelsConstraintsOnItsMembersInMemberOrder() {
        AwsException refused = assertThrows(AwsException.class,
                () -> policies.addLayerVersionPermission(REGION, NAME, 1,
                        Map.of("StatementId", "bad id", "Action", "lambda:InvokeFunction", "Principal", "nobody"),
                        null));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("3 validation errors detected: "
                + "Value 'bad id' at 'statementId' failed to satisfy constraint: Member must satisfy regular "
                + "expression pattern: ([a-zA-Z0-9-_]+); "
                + "Value 'lambda:InvokeFunction' at 'action' failed to satisfy constraint: Member must satisfy regular "
                + "expression pattern: lambda:GetLayerVersion; "
                + "Value 'nobody' at 'principal' failed to satisfy constraint: Member must satisfy regular expression "
                + "pattern: \\d{12}|\\*|arn:(aws[a-zA-Z-]*):iam::\\d{12}:root", refused.getMessage());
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

    private static void awaitBlocked(Thread worker) {
        Thread.State state = ThreadStates.awaitBlockedOrTerminated(worker, Duration.ofSeconds(10),
                "the layer version call");
        assertEquals(Thread.State.BLOCKED, state, "the call finished without waiting for the layer version lock");
    }
}
