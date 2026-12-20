package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An alias is read once in an API request ({@link KmsAliasReads}), so the key the enforcement filter checks through an
 * alias is the key the operation acts on, however another request moves the alias in between. A test method runs in a
 * request scope of its own, so each request here runs on a pooled thread, which has none until the request opens one,
 * and is marked an API request as the server's {@code AccountContextFilter} marks one.
 */
@QuarkusTest
class KmsAliasReadIntegrationTest {

    private static final String ACCOUNT = "210987654321";
    private static final String REGION = "us-east-1";

    private static ExecutorService threads;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    KmsService kms;

    @Inject
    RequestContext requestContext;

    @BeforeAll
    static void startThreads() {
        threads = Executors.newCachedThreadPool();
    }

    @AfterAll
    static void stopThreads() {
        threads.shutdownNow();
    }

    @Test
    void anOperationActsOnTheKeyItsRequestFirstReadTheAliasPointingAt() throws Exception {
        String first = createKey("first");
        String second = createKey("second");
        String alias = createAlias("alias/read-once-", first);

        String acted = request(() -> {
            // The enforcement filter's read, then another request moving the alias before the operation runs.
            assertTrue(kms.findKeyArnOfAccount(alias, ACCOUNT, REGION).orElseThrow().endsWith("/" + first));
            run(() -> kms.updateAlias(alias, second, REGION));
            return kms.describeKey(alias, REGION).getKeyId();
        });
        assertEquals(first, acted);
        assertEquals(second, request(() -> kms.describeKey(alias, REGION).getKeyId()),
                "a later request reads where the alias points now");
        assertEquals(first, request(() -> {
            kms.describeKey(alias, REGION);
            kms.updateAlias(alias, first, REGION);
            return kms.describeKey(alias, REGION).getKeyId();
        }), "a request moving the alias itself reads the move");
        assertTrue(threads.submit(() -> kms.findKeyArnOfAccount(alias, ACCOUNT, REGION)).get().orElseThrow()
                .endsWith("/" + first), "outside a request the alias is read as it stands");
    }

    @Test
    void anAliasMissingWhenItsRequestFirstReadItStaysMissingForThatRequest() throws Exception {
        String key = createKey("target");
        String alias = "alias/read-missing-" + UUID.randomUUID();

        request(() -> {
            assertEquals(Optional.empty(), kms.findKeyArnOfAccount(alias, ACCOUNT, REGION));
            run(() -> kms.createAlias(alias, key, REGION));
            cleanup.register(() -> run(() -> kms.deleteAlias(alias, REGION)));
            AwsException missing = assertThrows(AwsException.class, () -> kms.describeKey(alias, REGION));
            assertEquals("NotFoundException", missing.getErrorCode());
            return null;
        });
        assertEquals(key, request(() -> kms.describeKey(alias, REGION).getKeyId()));
    }

    /**
     * UpdateAlias and DeleteAlias take the alias off the key it points at, which their check reads through the alias,
     * so neither acts once another request has moved the alias since: the AWS KMS developer guide has a change not
     * yet visible answer "unexpected errors, such as a NotFoundException".
     */
    @Test
    void anAliasMovedSinceItsCheckIsNeitherMovedAgainNorDeleted() throws Exception {
        String first = createKey("checked");
        String second = createKey("moved-to");
        String third = createKey("replacement");
        String alias = createAlias("alias/moved-since-check-", first);

        assertRefusedOnceMoved(alias, first, second, () -> kms.updateAlias(alias, third, REGION));
        assertRefusedOnceMoved(alias, first, second, () -> kms.deleteAlias(alias, REGION));
    }

    /** Runs {@code write} in a request that checks {@code alias} on {@code checked}, after another moved it. */
    private void assertRefusedOnceMoved(String alias, String checked, String movedTo, Runnable write)
            throws Exception {
        run(() -> kms.updateAlias(alias, checked, REGION));
        AwsException refused = assertThrows(AwsException.class, () -> request(() -> {
            assertTrue(kms.findKeyArnOfAccount(alias, ACCOUNT, REGION).orElseThrow().endsWith("/" + checked));
            run(() -> kms.updateAlias(alias, movedTo, REGION));
            write.run();
            return null;
        }));
        assertEquals("NotFoundException", refused.getErrorCode());
        assertEquals(movedTo, request(() -> kms.describeKey(alias, REGION).getKeyId()),
                "the alias stays where the other request moved it");
    }

    /**
     * Work that is no API request reads an alias as it stands each time, as a Step Functions execution does through
     * its whole run, and so does work an API request has another service do on its behalf, after which the request
     * reads the alias where its own check found it again.
     */
    @Test
    void workThatIsNoApiRequestReadsTheAliasAsItStands() throws Exception {
        String first = createKey("before");
        String second = createKey("after");
        String alias = createAlias("alias/not-an-api-request-", first);

        assertEquals(second, threads.submit(() -> RequestScopes.callAsChecked(ACCOUNT, REGION, () -> {
            kms.describeKey(alias, REGION);
            run(() -> kms.updateAlias(alias, second, REGION));
            return kms.describeKey(alias, REGION).getKeyId();
        })).get());

        request(() -> {
            assertEquals(second, kms.describeKey(alias, REGION).getKeyId());
            run(() -> kms.updateAlias(alias, first, REGION));
            assertEquals(first, RequestScopes.callAsChecked(ACCOUNT, REGION,
                    () -> kms.describeKey(alias, REGION).getKeyId()), "work on the request's behalf");
            assertEquals(second, kms.describeKey(alias, REGION).getKeyId(), "the request itself, afterwards");
            return null;
        });
    }

    private String createKey(String description) throws Exception {
        String key = request(() -> kms.createKey(description, REGION).getKeyId());
        cleanup.register(() -> run(() -> kms.scheduleKeyDeletion(key, 7, REGION)));
        return key;
    }

    private String createAlias(String prefix, String key) throws Exception {
        String alias = prefix + UUID.randomUUID();
        run(() -> kms.createAlias(alias, key, REGION));
        cleanup.register(() -> run(() -> kms.deleteAlias(alias, REGION)));
        return alias;
    }

    /** Runs {@code body} as an API request of the account, in a request scope of its own. */
    private <T> T request(Callable<T> body) throws Exception {
        try {
            return threads.submit(() -> RequestScopes.callAsChecked(ACCOUNT, REGION, () -> {
                requestContext.setApiRequest(true);
                return body.call();
            })).get();
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        }
    }

    /** {@link #request} for a body answering nothing, failing with what it throws. */
    private void run(Runnable body) {
        try {
            request(() -> {
                body.run();
                return null;
            });
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
