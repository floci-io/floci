package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.IdentityProvider;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * A first federated sign-in runs the pool's pre sign-up trigger with {@code PreSignUp_ExternalProvider} before it
 * creates the user, as the Amazon Cognito Developer Guide's "Federated user trigger sources" lists it; later sign-ins
 * don't.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoFederatedPreSignUpServiceTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String FUNCTION = "pre-sign-up";
    private static final String SUBJECT = "google-subject";
    private static final String FEDERATED_USERNAME = "Google_" + SUBJECT;

    private LambdaService lambdaService;
    private CognitoService service;
    private ExecutorService callbackExecutor;
    private UserPool pool;
    private UserPoolClient client;
    private IdentityProvider provider;
    private final List<JsonNode> events = new ArrayList<>();

    @BeforeEach
    void setUp() {
        lambdaService = mock(LambdaService.class);
        service = new CognitoService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), "http://localhost:4566",
                new RegionResolver("us-east-1", "000000000000"), lambdaService, null, null, null, null);
        callbackExecutor = Executors.newSingleThreadExecutor();
        pool = service.createUserPool(Map.of("PoolName", "federated-pre-sign-up",
                "LambdaConfig", Map.of("PreSignUp", FUNCTION)), "us-east-1");
        client = service.createUserPoolClient(pool.getId(), "client", false, false, List.of(), List.of());
        provider = service.createIdentityProvider(pool.getId(), "Google", "Google",
                Map.of("client_id", "google-client"), Map.of(), List.of());
    }

    @AfterEach
    void stopCallbackExecutor() throws InterruptedException {
        callbackExecutor.shutdownNow();
        assertTrue(callbackExecutor.awaitTermination(5, TimeUnit.SECONDS),
                "trigger callback executor must terminate after the sign-in releases its locks");
    }

    @Test
    void firstSignInRunsPreSignUpWithTheMappedAttributesAndTheClientBeforeCreatingTheUser() {
        AtomicReference<List<CognitoUser>> usersDuringTrigger = new AtomicReference<>();
        answer(event -> {
            usersDuringTrigger.set(service.listUsers(pool.getId(), null));
            return response(Map.of());
        });

        CognitoUser user = signIn(Map.of("email", "federated@example.test"));

        assertEquals(1, events.size());
        JsonNode event = events.getFirst();
        assertEquals("PreSignUp_ExternalProvider", event.path("triggerSource").asString());
        assertEquals(FEDERATED_USERNAME, event.path("userName").asString());
        assertEquals(client.getClientId(), event.path("callerContext").path("clientId").asString());
        JsonNode attributes = event.path("request").path("userAttributes");
        assertEquals("federated@example.test", attributes.path("email").asString());
        assertEquals(user.getAttributes().get("sub"), attributes.path("sub").asString());
        assertEquals(List.of(), usersDuringTrigger.get(), "the trigger runs before the user is created");
        assertEquals(FEDERATED_USERNAME, user.getUsername());
        assertEquals("EXTERNAL_PROVIDER", user.getUserStatus());
    }

    @Test
    void laterSignInDoesNotRunPreSignUp() {
        answer(event -> response(Map.of()));

        CognitoUser first = signIn(Map.of("email", "first@example.test"));
        CognitoUser second = signIn(Map.of("email", "second@example.test"));

        assertEquals(first.getUsername(), second.getUsername());
        assertEquals("second@example.test", second.getAttributes().get("email"));
        verify(lambdaService, times(1)).invoke(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse));
    }

    @Test
    void rejectedFirstSignInCreatesNoUserAndTheNextOneRunsTheTriggerAgain() {
        answer(event -> functionError("Not on the list"));

        CognitoService.PreSignUpRejected rejected = assertThrows(CognitoService.PreSignUpRejected.class,
                () -> signIn(Map.of("email", "federated@example.test")));

        assertEquals("UserLambdaValidationException", rejected.getErrorCode());
        assertEquals("PreSignUp failed with error Not on the list.", rejected.getMessage());
        assertEquals(List.of(), service.listUsers(pool.getId(), null));

        answer(event -> response(Map.of()));
        CognitoUser user = signIn(Map.of("email", "federated@example.test"));

        assertEquals(FEDERATED_USERNAME, user.getUsername());
        assertEquals(2, events.size());
    }

    @Test
    void autoVerifyFlagsVerifyTheNewUsersContactsAndAutoConfirmLeavesItExternalProvider() {
        answer(event -> response(Map.of("autoConfirmUser", true, "autoVerifyEmail", true,
                "autoVerifyPhone", true)));

        CognitoUser user = signIn(Map.of("email", "federated@example.test", "phone_number", "+12025550123"));

        assertEquals("true", user.getAttributes().get("email_verified"));
        assertEquals("true", user.getAttributes().get("phone_number_verified"));
        assertEquals("EXTERNAL_PROVIDER", user.getUserStatus());
    }

    /**
     * "If an alias with that email address already exists, the alias is moved to the new user and the previous user's
     * email address is marked as unverified."
     */
    @Test
    void autoVerifiedEmailAliasMovesFromTheUserWhoHeldIt() {
        AliasPool alias = aliasPoolWithBobHoldingTheEmail();

        CognitoUser user = signIn(alias);

        assertEquals("true", user.getAttributes().get("email_verified"));
        assertEquals("false", service.adminGetUser(alias.pool().getId(), "bob").getAttributes().get("email_verified"));
        assertEquals(FEDERATED_USERNAME,
                service.adminGetUser(alias.pool().getId(), "shared@example.test").getUsername());
    }

    @Test
    void firstSignInThatCreatesNoUserGivesTheMovedAliasBack() {
        AliasPool alias = aliasPoolWithBobHoldingTheEmail();
        service.adminCreateUser(alias.pool().getId(), FEDERATED_USERNAME, Map.of(), "Password123!");

        AwsException refused = assertThrows(AwsException.class, () -> signIn(alias));

        assertEquals("UsernameExistsException", refused.getErrorCode());
        assertEquals("true", service.adminGetUser(alias.pool().getId(), "bob").getAttributes().get("email_verified"));
        assertEquals("bob", service.adminGetUser(alias.pool().getId(), "shared@example.test").getUsername());
    }

    private AliasPool aliasPoolWithBobHoldingTheEmail() {
        UserPool aliasPool = service.createUserPool(Map.of("PoolName", "federated-alias",
                "AliasAttributes", List.of("email"), "LambdaConfig", Map.of("PreSignUp", FUNCTION)), "us-east-1");
        UserPoolClient aliasClient = service.createUserPoolClient(aliasPool.getId(), "client", false, false,
                List.of(), List.of());
        IdentityProvider aliasProvider = service.createIdentityProvider(aliasPool.getId(), "Google", "Google",
                Map.of("client_id", "google-client"), Map.of(), List.of());
        answer(event -> response(Map.of("autoVerifyEmail", true)));
        service.adminCreateUser(aliasPool.getId(), "bob",
                Map.of("email", "shared@example.test", "email_verified", "true"), "Password123!");
        return new AliasPool(aliasPool, aliasClient, aliasProvider);
    }

    private CognitoUser signIn(AliasPool alias) {
        return service.provisionFederatedUser(alias.pool().getId(), alias.client().getClientId(), alias.provider(),
                SUBJECT, null, Map.of("email", "shared@example.test"));
    }

    /** A pool using email as an alias, with bob holding shared@example.test verified. */
    private record AliasPool(UserPool pool, UserPoolClient client, IdentityProvider provider) {
    }

    /**
     * "You can create a local profile and link it to your federated user at any time before their first sign-in,
     * in an AdminLinkProviderForUser API request, either in a planned prestaging task or in a Pre sign-up Lambda
     * trigger." The function links from another thread, as a real function calls back over HTTP, so a trigger run
     * under the sign-in's locks would never see the link land.
     */
    @Test
    void identityTheFunctionLinksSignsInToTheLinkedProfile() {
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        answer(event -> {
            if ("PreSignUp_ExternalProvider".equals(event.path("triggerSource").asString())) {
                callback(() -> service.adminLinkProviderForUser(pool.getId(), "alice", "Google", SUBJECT),
                        callbackFailure);
            }
            return response(Map.of());
        });
        service.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.test"), "Password123!");

        CognitoUser user = signIn(Map.of("email", "alice@federated.example.test"));

        assertNull(callbackFailure.get(), () -> "linking from the trigger failed: " + callbackFailure.get());
        assertEquals("alice", user.getUsername());
        assertEquals("alice@federated.example.test", user.getAttributes().get("email"));
        assertEquals("FORCE_CHANGE_PASSWORD", user.getUserStatus());
        assertTrue(service.listUsers(pool.getId(), null).stream()
                .noneMatch(listed -> FEDERATED_USERNAME.equals(listed.getUsername())));
    }

    /**
     * Two first sign-ins of one identity that overlap run the trigger once: the second waits for the first, then finds
     * the profile the first one's function linked, rather than running a function whose link would now be refused.
     */
    @Test
    void overlappingFirstSignInsOfOneIdentityRunTheTriggerOnce() throws Exception {
        CountDownLatch inTrigger = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        answer(event -> {
            if ("PreSignUp_ExternalProvider".equals(event.path("triggerSource").asString())) {
                inTrigger.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                callback(() -> service.adminLinkProviderForUser(pool.getId(), "alice", "Google", SUBJECT),
                        callbackFailure);
            }
            return response(Map.of());
        });
        service.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.test"), "Password123!");
        FutureTask<CognitoUser> first = new FutureTask<>(() -> signIn(Map.of("email", "first@example.test")));
        FutureTask<CognitoUser> second = new FutureTask<>(() -> signIn(Map.of("email", "second@example.test")));
        Thread secondThread = new Thread(second);

        new Thread(first).start();
        assertTrue(inTrigger.await(5, TimeUnit.SECONDS));
        secondThread.start();
        await().atMost(Duration.ofSeconds(5)).until(() -> secondThread.getState() == Thread.State.BLOCKED);
        release.countDown();

        assertEquals("alice", first.get(5, TimeUnit.SECONDS).getUsername());
        assertEquals("alice", second.get(5, TimeUnit.SECONDS).getUsername());
        assertNull(callbackFailure.get(), () -> "linking from the trigger failed: " + callbackFailure.get());
        assertEquals(1, events.size());
    }

    private CognitoUser signIn(Map<String, String> mappedAttributes) {
        return service.provisionFederatedUser(pool.getId(), client.getClientId(), provider, SUBJECT, null,
                mappedAttributes);
    }

    private void answer(TriggerAnswer answer) {
        doAnswer(invocation -> {
            JsonNode event = MAPPER.readTree((byte[]) invocation.getArgument(2));
            if ("PreSignUp_ExternalProvider".equals(event.path("triggerSource").asString())) {
                events.add(event);
            }
            return answer.apply(event);
        }).when(lambdaService).invoke(anyString(), eq(FUNCTION), any(byte[].class), eq(InvocationType.RequestResponse));
    }

    private void callback(Runnable action, AtomicReference<Throwable> failure) {
        Future<?> task = callbackExecutor.submit(action);
        try {
            task.get(5, TimeUnit.SECONDS);
        } catch (ExecutionException exception) {
            failure.set(exception.getCause());
        } catch (TimeoutException exception) {
            failure.set(exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            failure.set(exception);
        } finally {
            task.cancel(true);
        }
    }

    private static InvokeResult response(Map<String, Object> response) {
        return new InvokeResult(200, null, MAPPER.writeValueAsBytes(Map.of("response", response)), null, "request");
    }

    private static InvokeResult functionError(String message) {
        return new InvokeResult(200, "Unhandled",
                MAPPER.writeValueAsBytes(Map.of("errorType", "Error", "errorMessage", message)), null, "request");
    }

    @FunctionalInterface
    private interface TriggerAnswer {
        InvokeResult apply(JsonNode event) throws Exception;
    }
}
