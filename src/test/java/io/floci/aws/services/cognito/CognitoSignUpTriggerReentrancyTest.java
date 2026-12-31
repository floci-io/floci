package io.floci.aws.services.cognito;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.verification.CognitoMessageDispatcher;
import io.floci.aws.services.cognito.verification.VerificationCode;
import io.floci.aws.services.cognito.verification.VerificationCodeException;
import io.floci.aws.services.cognito.verification.VerificationCodeService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
@ResourceLock(ParallelLocks.CONFIG_MAPPING)
class CognitoSignUpTriggerReentrancyTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String FUNCTION = "signup-trigger";
    private static final String PHONE = "+12025550123";

    private LambdaService lambdaService;
    private RegionResolver regionResolver;
    private CognitoService service;
    private VerificationCodeService codes;
    private SnsService sns;
    private ExecutorService callbackExecutor;

    @BeforeEach
    void setUp() {
        lambdaService = mock(LambdaService.class);
        regionResolver = new RegionResolver("us-east-1", "000000000000");
        InMemoryStorageFactory storageFactory = new InMemoryStorageFactory("000000000000");
        EmulatorConfig config = new SmallRyeConfigBuilder().withMapping(EmulatorConfig.class)
                .build().getConfigMapping(EmulatorConfig.class);
        sns = new SnsService(storageFactory, config, regionResolver, null, null, null, MAPPER, null, null);
        codes = new VerificationCodeService(storageFactory, Clock.systemUTC());
        service = serviceWithSns(sns);
        callbackExecutor = Executors.newSingleThreadExecutor();
    }

    private CognitoService serviceWithSns(SnsService smsService) {
        return new CognitoService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), "http://localhost:4566",
                regionResolver, lambdaService, null, codes,
                new CognitoMessageDispatcher(null, smsService, regionResolver), null);
    }

    @AfterEach
    void stopCallbackExecutor() throws InterruptedException {
        if (callbackExecutor != null) {
            callbackExecutor.shutdownNow();
            assertTrue(callbackExecutor.awaitTermination(5, TimeUnit.SECONDS),
                    "trigger callback executor must terminate after the request releases its locks");
        }
    }

    @Test
    void confirmSignUpPostConfirmationCanUpdateTheSameUserBeforeReturning() throws Exception {
        UserPool pool = pool(Map.of("PostConfirmation", FUNCTION));
        UserPoolClient client = client(pool);
        CognitoUser user = service.signUp(client.getClientId(), "alice", "Perm1234!",
                Map.of("phone_number", PHONE), Map.of(), Map.of());
        String code = sns.getSentMessages().getFirst().getMessage().replaceAll("\\D", "");
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        when(lambdaService.invoke(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    JsonNode event = MAPPER.readTree((byte[]) invocation.getArgument(2));
                    assertEquals("PostConfirmation_ConfirmSignUp", event.path("triggerSource").asString());
                    assertEquals("confirm", event.path("request").path("clientMetadata").path("source").asString());
                    callback(() -> service.adminUpdateUserAttributes(pool.getId(), user.getUsername(),
                            Map.of("name", "updated by confirmation trigger")), callbackFailure);
                    return response(Map.of());
                });

        service.confirmSignUp(client.getClientId(), "alice", code, Map.of("source", "confirm"));

        assertNull(callbackFailure.get(), () -> "PostConfirmation callback failed before returning: "
                + callbackFailure.get());
        CognitoUser confirmed = service.adminGetUser(pool.getId(), "alice");
        assertEquals("CONFIRMED", confirmed.getUserStatus());
        assertEquals("true", confirmed.getAttributes().get("phone_number_verified"));
        assertEquals("updated by confirmation trigger", confirmed.getAttributes().get("name"));
        VerificationCodeException consumed = assertThrows(VerificationCodeException.class,
                () -> codes.consume(pool.getId(), "alice", VerificationCode.Purpose.SIGNUP_CONFIRMATION, code));
        assertEquals(VerificationCodeException.Kind.NOT_FOUND, consumed.getKind());
    }

    @Test
    void confirmationStillDispatchesPostConfirmationWhenThePersistedUsersPoolIsDeleted() throws Exception {
        AtomicReference<String> confirmationCode = new AtomicReference<>();
        AtomicBoolean poolDeleted = new AtomicBoolean();
        InMemoryStorage<String, CognitoUser> userStore = new InMemoryStorage<>() {
            @Override
            public void put(String key, CognitoUser user) {
                super.put(key, user);
                if ("CONFIRMED".equals(user.getUserStatus())) {
                    assertEquals("CONFIRMED", get(key).orElseThrow().getUserStatus());
                    assertEquals("true", user.getAttributes().get("phone_number_verified"));
                    VerificationCodeException consumed = assertThrows(VerificationCodeException.class,
                            () -> codes.consume(user.getUserPoolId(), user.getUsername(),
                                    VerificationCode.Purpose.SIGNUP_CONFIRMATION, confirmationCode.get()));
                    assertEquals(VerificationCodeException.Kind.NOT_FOUND, consumed.getKind());
                    service.deleteUserPool(user.getUserPoolId());
                    assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                            () -> service.describeUserPool(user.getUserPoolId())).getErrorCode());
                    poolDeleted.set(true);
                }
            }
        };
        service = new CognitoService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), userStore,
                new InMemoryStorage<>(), new InMemoryStorage<>(), "http://localhost:4566",
                regionResolver, lambdaService, null, codes,
                new CognitoMessageDispatcher(null, sns, regionResolver), null);
        UserPool pool = pool(Map.of("PostConfirmation", FUNCTION));
        UserPoolClient client = client(pool);
        service.signUp(client.getClientId(), "alice", "Perm1234!", Map.of("phone_number", PHONE), Map.of(), Map.of());
        confirmationCode.set(sns.getSentMessages().getFirst().getMessage().replaceAll("\\D", ""));
        AtomicReference<JsonNode> event = new AtomicReference<>();
        when(lambdaService.invoke(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    assertTrue(poolDeleted.get(), "the pool must already be deleted when the trigger is dispatched");
                    event.set(MAPPER.readTree((byte[]) invocation.getArgument(2)));
                    return response(Map.of());
                });

        service.confirmSignUp(client.getClientId(), "alice", confirmationCode.get(), Map.of("source", "confirm"));

        assertTrue(poolDeleted.get());
        assertNotNull(event.get(), "persisted confirmation must still invoke its captured PostConfirmation trigger");
        assertEquals("PostConfirmation_ConfirmSignUp", event.get().path("triggerSource").asString());
        assertEquals(pool.getId(), event.get().path("userPoolId").asString());
        assertEquals("alice", event.get().path("userName").asString());
        assertEquals("true", event.get().path("request").path("userAttributes").path("phone_number_verified").asString());
        assertEquals("confirm", event.get().path("request").path("clientMetadata").path("source").asString());
    }

    @Test
    void autoConfirmedSignUpPostConfirmationCanUpdateTheSameUserBeforeReturning() throws Exception {
        UserPool pool = pool(Map.of("PreSignUp", "auto-confirm", "PostConfirmation", FUNCTION));
        UserPoolClient client = client(pool);
        when(lambdaService.invoke(anyString(), eq("auto-confirm"), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenReturn(response(Map.of("autoConfirmUser", true)));
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        when(lambdaService.invoke(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    JsonNode event = MAPPER.readTree((byte[]) invocation.getArgument(2));
                    assertEquals("PostConfirmation_ConfirmSignUp", event.path("triggerSource").asString());
                    callback(() -> service.adminUpdateUserAttributes(pool.getId(), event.path("userName").asString(),
                            Map.of("name", "updated by auto-confirm trigger")), callbackFailure);
                    return response(Map.of());
                });

        CognitoUser user = service.signUp(client.getClientId(), "alice", "Perm1234!",
                Map.of("phone_number", PHONE), Map.of(), Map.of());

        assertNull(callbackFailure.get(), () -> "auto-confirm PostConfirmation callback failed before returning: "
                + callbackFailure.get());
        assertEquals("CONFIRMED", user.getUserStatus());
        assertEquals("updated by auto-confirm trigger",
                service.adminGetUser(pool.getId(), user.getUsername()).getAttributes().get("name"));
        assertTrue(sns.getSentMessages().isEmpty());
    }

    @Test
    void customMessageSignUpCanUpdateTheSameUserBeforeReturning() throws Exception {
        UserPool pool = pool(Map.of("CustomMessage", FUNCTION));
        UserPoolClient client = client(pool);
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        when(lambdaService.invoke(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    JsonNode event = MAPPER.readTree((byte[]) invocation.getArgument(2));
                    assertEquals("CustomMessage_SignUp", event.path("triggerSource").asString());
                    callback(() -> service.adminUpdateUserAttributes(pool.getId(), event.path("userName").asString(),
                            Map.of("name", "updated by message trigger")), callbackFailure);
                    return response(Map.of("smsMessage", "Use code {####}"));
                });

        CognitoUser user = service.signUp(client.getClientId(), "alice", "Perm1234!",
                Map.of("phone_number", PHONE), Map.of(), Map.of());

        assertNull(callbackFailure.get(), () -> "CustomMessage callback failed before returning: "
                + callbackFailure.get());
        assertEquals("UNCONFIRMED", user.getUserStatus());
        assertEquals("updated by message trigger",
                service.adminGetUser(pool.getId(), user.getUsername()).getAttributes().get("name"));
        assertEquals(1, sns.getSentMessages().size());
        assertTrue(sns.getSentMessages().getFirst().getMessage().matches("Use code \\d{6}"));
    }

    @Test
    void overlappingCustomMessageDoesNotBypassAdminContactVerification() throws Exception {
        UserPool pool = service.createUserPool(Map.of(
                "PoolName", "overlapping-admin-updates",
                "AutoVerifiedAttributes", List.of("phone_number"),
                "UserAttributeUpdateSettings", Map.of(
                        "AttributesRequireVerificationBeforeUpdate", List.of("phone_number")),
                "LambdaConfig", Map.of("CustomMessage", FUNCTION)), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice", Map.of(
                "phone_number", PHONE, "phone_number_verified", "true"), "TempPass1!", "SUPPRESS");
        CountDownLatch firstMessageEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstMessage = new CountDownLatch(1);
        AtomicInteger invocations = new AtomicInteger();
        when(lambdaService.invoke(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    if (invocations.incrementAndGet() == 1) {
                        firstMessageEntered.countDown();
                        assertTrue(releaseFirstMessage.await(5, TimeUnit.SECONDS));
                    }
                    return response(Map.of());
                });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> first = executor.submit(() -> service.adminUpdateUserAttributes(
                    pool.getId(), "alice", Map.of("phone_number", "+12025550124")));
            assertTrue(firstMessageEntered.await(5, TimeUnit.SECONDS));

            service.adminUpdateUserAttributes(pool.getId(), "alice",
                    Map.of("phone_number", "+12025550125"));
            CognitoUser updated = service.adminGetUser(pool.getId(), "alice");
            assertEquals(PHONE, updated.getAttributes().get("phone_number"));
            assertEquals("true", updated.getAttributes().get("phone_number_verified"));
            assertEquals("+12025550125", updated.getPendingAttributes().get("phone_number"));

            releaseFirstMessage.countDown();
            first.get(5, TimeUnit.SECONDS);
        } finally {
            releaseFirstMessage.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void customMessageCallbackDoesNotReissueAnUnchangedContact(boolean writesCurrentContact) throws Exception {
        UserPool pool = service.createUserPool(Map.of(
                "PoolName", "same-contact-callback",
                "AutoVerifiedAttributes", List.of("phone_number"),
                "UserAttributeUpdateSettings", Map.of(
                        "AttributesRequireVerificationBeforeUpdate", List.of("phone_number")),
                "LambdaConfig", Map.of("CustomMessage", FUNCTION)), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice", Map.of(
                "phone_number", PHONE, "phone_number_verified", "true"), "TempPass1!", "SUPPRESS");
        String replacement = "+12025550124";
        AtomicInteger invocations = new AtomicInteger();
        when(lambdaService.invoke(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    if (invocations.incrementAndGet() == 1) {
                        service.adminUpdateUserAttributes(pool.getId(), "alice",
                                Map.of("phone_number", writesCurrentContact ? PHONE : replacement));
                    }
                    return response(Map.of());
                });

        service.adminUpdateUserAttributes(pool.getId(), "alice", Map.of("phone_number", replacement));

        assertEquals(1, invocations.get());
        assertEquals(1, sns.getSentMessages().size());
        assertEquals(replacement, service.adminGetUser(pool.getId(), "alice")
                .getPendingAttributes().get("phone_number"));
    }

    @Test
    void failedOlderSendDoesNotDeleteNewerAttributeCode() throws Exception {
        SnsService selectiveSms = mock(SnsService.class);
        AtomicReference<String> newerCode = new AtomicReference<>();
        String firstPhone = "+12025550124";
        String secondPhone = "+12025550125";
        when(selectiveSms.publish(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    if (firstPhone.equals(invocation.getArgument(2))) {
                        throw new IllegalStateException("first SMS unavailable");
                    }
                    newerCode.set(((String) invocation.getArgument(3)).replaceAll("\\D", ""));
                    return "sent";
                });
        service = serviceWithSns(selectiveSms);
        UserPool pool = service.createUserPool(Map.of(
                "PoolName", "overlapping-code-cleanup",
                "AutoVerifiedAttributes", List.of("phone_number"),
                "UserAttributeUpdateSettings", Map.of(
                        "AttributesRequireVerificationBeforeUpdate", List.of("phone_number")),
                "LambdaConfig", Map.of("CustomMessage", FUNCTION)), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice", Map.of(
                "phone_number", PHONE, "phone_number_verified", "true"), "TempPass1!", "SUPPRESS");
        CountDownLatch firstMessageEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstMessage = new CountDownLatch(1);
        AtomicInteger invocations = new AtomicInteger();
        when(lambdaService.invoke(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    if (invocations.incrementAndGet() == 1) {
                        firstMessageEntered.countDown();
                        assertTrue(releaseFirstMessage.await(5, TimeUnit.SECONDS));
                    }
                    return response(Map.of());
                });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> first = executor.submit(() -> service.adminUpdateUserAttributes(
                    pool.getId(), "alice", Map.of("phone_number", firstPhone)));
            assertTrue(firstMessageEntered.await(5, TimeUnit.SECONDS));
            service.adminUpdateUserAttributes(pool.getId(), "alice", Map.of("phone_number", secondPhone));
            assertNotNull(newerCode.get());
            releaseFirstMessage.countDown();
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> first.get(5, TimeUnit.SECONDS));
            assertEquals("CodeDeliveryFailureException", ((AwsException) failure.getCause()).getErrorCode());
            codes.consume(pool.getId(), "alice", VerificationCode.Purpose.PHONE_ATTRIBUTE_VERIFICATION,
                    newerCode.get());
        } finally {
            releaseFirstMessage.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void failedAttributeDeliveryCanBeRetriedWithTheSameContact() {
        SnsService selectiveSms = mock(SnsService.class);
        AtomicInteger attempts = new AtomicInteger();
        AtomicReference<String> deliveredCode = new AtomicReference<>();
        when(selectiveSms.publish(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    if (attempts.incrementAndGet() == 1) {
                        throw new IllegalStateException("SMS unavailable");
                    }
                    deliveredCode.set(((String) invocation.getArgument(3)).replaceAll("\\D", ""));
                    return "sent";
                });
        service = serviceWithSns(selectiveSms);
        UserPool pool = service.createUserPool(Map.of(
                "PoolName", "retry-attribute-code",
                "AutoVerifiedAttributes", List.of("phone_number"),
                "UserAttributeUpdateSettings", Map.of(
                        "AttributesRequireVerificationBeforeUpdate", List.of("phone_number"))), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice", Map.of(
                "phone_number", PHONE, "phone_number_verified", "true"), "TempPass1!", "SUPPRESS");
        String replacement = "+12025550124";

        AwsException firstFailure = assertThrows(AwsException.class,
                () -> service.adminUpdateUserAttributes(pool.getId(), "alice",
                        Map.of("phone_number", replacement)));
        assertEquals("CodeDeliveryFailureException", firstFailure.getErrorCode());

        service.adminUpdateUserAttributes(pool.getId(), "alice", Map.of("phone_number", replacement));

        assertEquals(2, attempts.get());
        assertNotNull(deliveredCode.get());
        codes.consume(pool.getId(), "alice", VerificationCode.Purpose.PHONE_ATTRIBUTE_VERIFICATION,
                deliveredCode.get());
    }

    @ParameterizedTest
    @CsvSource({"true, alice", "false, alice", "false, ALICE"})
    void preSignUpRejectsSameUsernameAdminCreationWithoutBlockingTheTrigger(
            boolean caseSensitive, String overlappingUsername) throws Exception {
        UserPool pool = pool(Map.of("PreSignUp", FUNCTION));
        pool.setUsernameConfiguration(Map.of("CaseSensitive", caseSensitive));
        UserPoolClient client = client(pool);
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        AtomicReference<AwsException> duplicateFailure = new AtomicReference<>();
        when(lambdaService.invoke(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    JsonNode event = MAPPER.readTree((byte[]) invocation.getArgument(2));
                    if ("PreSignUp_SignUp".equals(event.path("triggerSource").asString())) {
                        callback(() -> {
                            AwsException duplicate = assertThrows(AwsException.class,
                                    () -> service.adminCreateUser(pool.getId(), overlappingUsername,
                                            Map.of("name", "created by trigger"), null, "SUPPRESS"));
                            assertEquals("UsernameExistsException", duplicate.getErrorCode());
                            duplicateFailure.set(duplicate);
                        }, callbackFailure);
                    }
                    return response(Map.of());
                });

        service.signUp(client.getClientId(), "alice", "Perm1234!",
                Map.of("phone_number", PHONE, "name", "created by signup"), Map.of(), Map.of());

        assertNull(callbackFailure.get(), () -> "PreSignUp callback failed before returning: "
                + callbackFailure.get());
        assertNotNull(duplicateFailure.get(), "the PreSignUp trigger must complete its same-username callback");
        assertEquals("created by signup", service.adminGetUser(pool.getId(), "alice").getAttributes().get("name"));
    }

    @Test
    void preSignUpCanUpdateAnExistingUserOnTheSameLockStripe() throws Exception {
        UserPool pool = pool(Map.of());
        UserPoolClient client = client(pool);
        service.adminCreateUser(pool.getId(), "BB", Map.of(), "Perm1234!", "SUPPRESS");
        pool.setLambdaConfig(Map.of("PreSignUp", FUNCTION));
        assertEquals((pool.getId() + "::Aa").hashCode(), (pool.getId() + "::BB").hashCode());
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        when(lambdaService.invoke(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    callback(() -> service.adminUpdateUserAttributes(pool.getId(), "BB",
                            Map.of("name", "updated by PreSignUp")), callbackFailure);
                    return response(Map.of());
                });

        service.signUp(client.getClientId(), "Aa", "Perm1234!", Map.of("phone_number", PHONE), Map.of(), Map.of());

        assertNull(callbackFailure.get());
        assertEquals("updated by PreSignUp", service.adminGetUser(pool.getId(), "BB").getAttributes().get("name"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void signUpDeliveryDetailsDescribeTheSentMessageDespiteCallbackMutation(boolean deletePhone) throws Exception {
        UserPool pool = pool(Map.of("CustomMessage", FUNCTION));
        UserPoolClient client = client(pool);
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        when(lambdaService.invoke(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    JsonNode event = MAPPER.readTree((byte[]) invocation.getArgument(2));
                    if (!"CustomMessage_SignUp".equals(event.path("triggerSource").asString())) {
                        assertEquals("CustomMessage_UpdateUserAttribute", event.path("triggerSource").asString());
                        return response(Map.of());
                    }
                    callback(() -> {
                        if (deletePhone) {
                            service.adminDeleteUserAttributes(pool.getId(), "alice", List.of("phone_number"));
                        } else {
                            service.adminUpdateUserAttributes(pool.getId(), "alice",
                                    Map.of("phone_number", "+12025550999"));
                        }
                    }, callbackFailure);
                    return response(Map.of());
                });

        CognitoUser result = service.signUp(client.getClientId(), "alice", "Perm1234!", Map.of("phone_number", PHONE), Map.of(), Map.of());

        assertNull(callbackFailure.get());
        assertEquals(deletePhone ? 1 : 2, sns.getSentMessages().size());
        assertEquals(1, sns.getSentMessages().stream()
                .filter(message -> PHONE.equals(message.getPhoneNumber())).count());
        assertEquals(Map.of("AttributeName", "phone_number", "DeliveryMedium", "SMS", "Destination", "+*******0123"),
                service.signUpCodeDeliveryDetails(result));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deliveryFailureRollsBackOriginalUserEvenWhenCallbackChangesAttributes(boolean delete) throws Exception {
        service = serviceWithSns(failingSms());
        UserPool pool = pool(Map.of("CustomMessage", FUNCTION));
        UserPoolClient client = client(pool);
        service.createGroup(pool.getId(), "members", null, null, null);
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        when(lambdaService.invoke(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    callback(() -> {
                        service.adminAddUserToGroup(pool.getId(), "members", "alice");
                        if (delete) {
                            service.adminDeleteUserAttributes(pool.getId(), "alice", List.of("name"));
                        } else {
                            service.adminUpdateUserAttributes(pool.getId(), "alice", Map.of("name", "changed"));
                        }
                    }, callbackFailure);
                    return response(Map.of());
                });

        AwsException failure = assertThrows(AwsException.class, () -> service.signUp(client.getClientId(),
                "alice", "Perm1234!", Map.of("phone_number", PHONE, "name", "first"), Map.of(), Map.of()));

        assertEquals("CodeDeliveryFailureException", failure.getErrorCode());
        assertNull(callbackFailure.get());
        assertEquals("UserNotFoundException", assertThrows(AwsException.class,
                () -> service.adminGetUser(pool.getId(), "alice")).getErrorCode());
        assertTrue(service.getGroup(pool.getId(), "members").getUserNames().isEmpty());
        assertEquals(VerificationCodeException.Kind.NOT_FOUND, assertThrows(VerificationCodeException.class,
                () -> codes.consume(pool.getId(), "alice", VerificationCode.Purpose.SIGNUP_CONFIRMATION,
                        "123456")).getKind());
    }

    @Test
    void failedDeliveryDoesNotDeleteACallbackReplacementOrItsConfirmationCode() throws Exception {
        service = serviceWithSns(failingSms());
        UserPool pool = pool(Map.of("CustomMessage", FUNCTION));
        UserPoolClient client = client(pool);
        AtomicReference<String> replacementCode = new AtomicReference<>();
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        when(lambdaService.invoke(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    callback(() -> {
                        service.adminDeleteUser(pool.getId(), "alice");
                        service.adminCreateMigratedUser(pool.getId(), "alice", "Replacement123!",
                                Map.of("phone_number", PHONE, "name", "replacement"), "UNCONFIRMED");
                        codes.invalidatePrevious(pool.getId(), "alice", VerificationCode.Purpose.SIGNUP_CONFIRMATION);
                        replacementCode.set(codes.issue(pool.getId(), "alice",
                                VerificationCode.Purpose.SIGNUP_CONFIRMATION, Duration.ofHours(24)));
                    }, callbackFailure);
                    return response(Map.of());
                });

        AwsException failure = assertThrows(AwsException.class, () -> service.signUp(client.getClientId(),
                "alice", "Perm1234!", Map.of("phone_number", PHONE), Map.of(), Map.of()));

        assertEquals("CodeDeliveryFailureException", failure.getErrorCode());
        assertNull(callbackFailure.get());
        assertEquals("replacement", service.adminGetUser(pool.getId(), "alice").getAttributes().get("name"));
        service.confirmSignUp(client.getClientId(), "alice", replacementCode.get());
        assertEquals("CONFIRMED", service.adminGetUser(pool.getId(), "alice").getUserStatus());
    }

    @Test
    void confirmationCapturesTriggerAttributesBeforeConcurrentAdminMutation() throws Exception {
        UserPool pool = pool(Map.of("PostConfirmation", FUNCTION));
        UserPoolClient client = client(pool);
        service.signUp(client.getClientId(), "alice", "Perm1234!",
                Map.of("phone_number", PHONE, "name", "at confirmation"), Map.of(), Map.of());
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        String code = sns.getSentMessages().getFirst().getMessage().replaceAll("\\D", "");
        AtomicBoolean captureStarted = new AtomicBoolean();
        CountDownLatch mutationStarted = new CountDownLatch(1);
        AtomicReference<Thread> mutationThread = new AtomicReference<>();
        AtomicReference<Future<?>> mutation = new AtomicReference<>();
        user.setAttributes(new HashMap<>(user.getAttributes()) {
            @Override
            public Set<Map.Entry<String, String>> entrySet() {
                if (captureStarted.compareAndSet(false, true)) {
                    mutation.set(callbackExecutor.submit(() -> {
                        mutationThread.set(Thread.currentThread());
                        mutationStarted.countDown();
                        service.adminUpdateUserAttributes(pool.getId(), "alice", Map.of("name", "after confirmation"));
                    }));
                    try {
                        assertTrue(mutationStarted.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("interrupted while coordinating snapshot", exception);
                    }
                    await().pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(1))
                            .until(() -> mutation.get().isDone()
                                    || mutationThread.get().getState() == Thread.State.BLOCKED);
                }
                return super.entrySet();
            }
        });
        AtomicReference<JsonNode> event = new AtomicReference<>();
        when(lambdaService.invoke(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    event.set(MAPPER.readTree((byte[]) invocation.getArgument(2)));
                    return response(Map.of());
                });

        service.confirmSignUp(client.getClientId(), "alice", code);
        mutation.get().get(5, TimeUnit.SECONDS);

        assertEquals("at confirmation", event.get().path("request").path("userAttributes").path("name").asString());
        assertEquals("after confirmation", service.adminGetUser(pool.getId(), "alice").getAttributes().get("name"));
    }

    private SnsService failingSms() {
        SnsService failing = mock(SnsService.class);
        when(failing.publish(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("SMS unavailable"));
        return failing;
    }

    private UserPool pool(Map<String, Object> lambdaConfig) {
        return service.createUserPool(Map.of("PoolName", "signup-reentrancy",
                "AutoVerifiedAttributes", List.of("phone_number"), "LambdaConfig", lambdaConfig), "us-east-1");
    }

    private UserPoolClient client(UserPool pool) {
        return service.createUserPoolClient(pool.getId(), "client", false, false, List.of(), List.of());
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
}
