package io.floci.aws.services.cognito;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.cognito.model.CognitoGroup;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.IdentityProvider;
import io.floci.aws.services.cognito.model.ResourceServerScope;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.verification.CognitoMessageDispatcher;
import io.floci.aws.services.cognito.verification.VerificationCode;
import io.floci.aws.services.cognito.verification.VerificationCodeException;
import io.floci.aws.services.cognito.verification.VerificationCodeService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.model.EmailContent;
import io.floci.aws.services.ses.model.SendEmailRequest;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.invocation.InvocationOnMock;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.services.cognito.CognitoSecretHashTestHelper.secretHash;
import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies that Cognito user-pool Lambda triggers fire on the right events with the right
 * triggerSource, and that their responses are correctly applied to the auth flow.
 */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoLambdaTriggersTest {
    private static final List<String> AUTH_FLOWS = List.of("ALLOW_USER_PASSWORD_AUTH",
            "ALLOW_ADMIN_USER_PASSWORD_AUTH", "ALLOW_CUSTOM_AUTH", "ALLOW_USER_SRP_AUTH", "ALLOW_REFRESH_TOKEN_AUTH");


    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private LambdaService lambdaService;
    private RegionResolver regionResolver;
    private CognitoService service;

    @BeforeEach
    void setUp() {
        lambdaService = mock(LambdaService.class);
        regionResolver = new RegionResolver("us-east-1", "000000000000");
        service = new CognitoService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), // revokedTokenStore
                "http://localhost:4566", regionResolver, lambdaService, mock(AcmService.class));
    }

    /**
     * Builds a CognitoService with a real {@link CognitoMessageDispatcher} (backed by the given
     * mocked {@link SesService}/{@link SnsService}) so tests can assert on the message actually
     * delivered, not just that dispatch() was called.
     */
    private CognitoService createServiceWithMessaging(SesService ses, SnsService sns,
                                                       VerificationCodeService verificationCodeService) {
        return createServiceWithMessaging(ses, sns, verificationCodeService, new InMemoryStorage<>());
    }

    /** The same, keeping its users in {@code users}. */
    private CognitoService createServiceWithMessaging(SesService ses, SnsService sns,
                                                       VerificationCodeService verificationCodeService,
                                                       InMemoryStorage<String, CognitoUser> users) {
        return new CognitoService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                users, new InMemoryStorage<>(), new InMemoryStorage<>(),
                "http://localhost:4566", regionResolver, lambdaService, mock(AcmService.class),
                verificationCodeService, new CognitoMessageDispatcher(ses, sns, regionResolver),
                mock(TlsCertificateManager.class));
    }

    private UserPool createPoolWithLambdaConfig(Map<String, Object> lambdaConfig) {
        Map<String, Object> req = new HashMap<>();
        req.put("PoolName", "trigger-pool");
        req.put("LambdaConfig", lambdaConfig);
        return service.createUserPool(req, "us-east-1");
    }

    private UserPoolClient createClient(UserPool pool) {
        return service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of(),
                null, List.of(), null, AUTH_FLOWS, null, null, List.of(), null, List.of(), null,
                null, null, List.of(), null, null);
    }

    /** An OAuth client for the authorization-code flow, allowed exactly {@code allowedScopes}. */
    private UserPoolClient createOAuthClient(UserPool pool, List<String> allowedScopes) {
        return service.createUserPoolClient(pool.getId(), "oauth", false, true, List.of("code"), allowedScopes,
                null, List.of("https://application.example.test/callback"), null, AUTH_FLOWS, null, null,
                List.of(), null, List.of(), null, null, null, List.of(), null, null);
    }

    private void seedUser(UserPool pool, String username, String password) {
        service.adminCreateUser(pool.getId(), username,
                Map.of("email", username + "@example.com"), null);
        service.adminSetUserPassword(pool.getId(), username, password, true);
    }

    /** Builds a Lambda-style response payload with the given {@code response} block. */
    private static byte[] lambdaPayload(Map<String, Object> response) {
        try {
            return MAPPER.writeValueAsBytes(Map.of("response", response));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static InvokeResult ok(Map<String, Object> response) {
        return new InvokeResult(200, null, lambdaPayload(response), null, "req-id");
    }

    private static InvokeResult lambdaError(String error) {
        return new InvokeResult(200, error, new byte[0], null, "req-id");
    }

    private static InvokeResult lambdaError(String error, String errorMessage) {
        try {
            byte[] payload = MAPPER.writeValueAsBytes(Map.of(
                    "errorType", "Error",
                    "errorMessage", errorMessage));
            return new InvokeResult(200, error, payload, null, "req-id");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void assertVerificationEmail(SesService ses, String to, String subject, String body) {
        ArgumentCaptor<SendEmailRequest> captor = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(ses).sendServiceEmail(captor.capture());
        SendEmailRequest sent = captor.getValue();
        assertEquals(SendEmailRequest.builder()
                .source(sent.source())
                .toAddresses(List.of(to))
                .region("us-east-1")
                .content(new EmailContent.Simple(subject, body, null, List.of()))
                .build(), sent);
    }

    private static InvokeResult rawPayload(String payload) {
        return new InvokeResult(200, null, payload.getBytes(StandardCharsets.UTF_8), null, "req-id");
    }

    private static String decodeJwtPayload(String jwt) {
        return new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8);
    }

    // =========================================================================
    // PreAuthentication
    // =========================================================================

    @Test
    void preAuthenticationFiresOnUserPasswordAuth() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreAuthentication", "arn:aws:lambda:::pre"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(ok(Map.of()));

        service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));

        verify(lambdaService, atLeastOnce())
                .invoke(anyString(), eq("arn:aws:lambda:::pre"), any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preAuthenticationIncludesCognitoUserStatusAttribute(boolean adminAuth) throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreAuthentication", "arn:aws:lambda:::pre"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre"), any(byte[].class),
                eq(InvocationType.RequestResponse)))
                .thenReturn(ok(Map.of()));

        if (adminAuth) {
            service.adminInitiateAuth(pool.getId(), client.getClientId(), "ADMIN_USER_PASSWORD_AUTH",
                    Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        } else {
            service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                    Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        }

        ArgumentCaptor<byte[]> payloadCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::pre"), payloadCaptor.capture(),
                eq(InvocationType.RequestResponse));

        Map<String, Object> event = MAPPER.readValue(payloadCaptor.getValue(), new TypeReference<>() {});
        @SuppressWarnings("unchecked")
        Map<String, Object> request = (Map<String, Object>) event.get("request");
        @SuppressWarnings("unchecked")
        Map<String, Object> userAttributes = (Map<String, Object>) request.get("userAttributes");
        assertEquals("CONFIRMED", userAttributes.get("cognito:user_status"));
        assertEquals("alice@example.com", userAttributes.get("email"));
        assertFalse(service.adminGetUser(pool.getId(), "alice").getAttributes()
                .containsKey("cognito:user_status"));
    }

    @Test
    void preAuthenticationLambdaErrorBlocksAuthentication() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreAuthentication", "arn:aws:lambda:::pre"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre"), any(byte[].class), any()))
                .thenReturn(lambdaError("Unhandled"));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("UserLambdaValidationException", ex.getErrorCode());
        assertEquals("PreAuthentication failed with error Unhandled.", ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preAuthenticationLambdaErrorPreservesThrownMessage(boolean adminAuth) {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreAuthentication", "arn:aws:lambda:::pre"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre"), any(byte[].class), any()))
                .thenReturn(lambdaError("Unhandled", "Email not verified"));

        AwsException ex = assertThrows(AwsException.class, () -> {
            if (adminAuth) {
                service.adminInitiateAuth(pool.getId(), client.getClientId(), "ADMIN_USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
            } else {
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
            }
        });

        assertEquals("UserLambdaValidationException", ex.getErrorCode());
        assertEquals("PreAuthentication failed with error Email not verified.", ex.getMessage());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"not-json", "{}", "{\"errorMessage\":null}",
            "{\"errorMessage\":\"\"}", "{\"errorMessage\":\" \"}",
            "{\"errorMessage\":123}", "{\"errorMessage\":true}",
            "{\"errorMessage\":[]}", "{\"errorMessage\":{}}"})
    void preAuthenticationLambdaErrorFallsBackWithoutUsableMessage(String errorPayload) {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreAuthentication", "arn:aws:lambda:::pre"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);
        byte[] payload = errorPayload == null ? null : errorPayload.getBytes(StandardCharsets.UTF_8);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre"), any(byte[].class), any()))
                .thenReturn(new InvokeResult(200, "Unhandled", payload, null, "req-id"));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));

        assertEquals("UserLambdaValidationException", ex.getErrorCode());
        assertEquals("PreAuthentication failed with error Unhandled.", ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preAuthenticationUninvokableFunctionIsAnUnexpectedLambdaException(boolean adminAuth) {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreAuthentication", "arn:aws:lambda:::pre"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre"), any(byte[].class), any()))
                .thenThrow(new AwsException("ResourceNotFoundException",
                        "Function not found: arn:aws:lambda:::pre", 404));

        AwsException ex = assertThrows(AwsException.class, () -> {
            if (adminAuth) {
                service.adminInitiateAuth(pool.getId(), client.getClientId(), "ADMIN_USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
            } else {
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
            }
        });

        assertEquals("UnexpectedLambdaException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("PreAuthentication trigger failed: Function not found: arn:aws:lambda:::pre", ex.getMessage());
    }

    @Test
    void preAuthenticationRuntimeFailureIsAnUnexpectedLambdaException() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreAuthentication", "arn:aws:lambda:::pre"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre"), any(byte[].class), any()))
                .thenThrow(new IllegalStateException("runtime container crashed"));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));

        assertEquals("UnexpectedLambdaException", ex.getErrorCode());
        assertEquals("PreAuthentication trigger failed: runtime container crashed", ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-json", "null", "{\"response\":\"not-an-object\"}", ""})
    void preAuthenticationMalformedResponseIsAnInvalidLambdaResponseException(String payload) {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreAuthentication", "arn:aws:lambda:::pre"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre"), any(byte[].class), any()))
                .thenReturn(rawPayload(payload));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));

        assertEquals("InvalidLambdaResponseException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("PreAuthentication trigger failed: " + malformedResponseReason("PreAuthentication", payload),
                ex.getMessage());
    }

    /** The reason {@code invokeTrigger} attaches to each shape of malformed function output. */
    private static String malformedResponseReason(String trigger, String payload) {
        if (payload.isEmpty()) {
            return trigger + " trigger returned an empty response";
        }
        if ("not-json".equals(payload)) {
            return trigger + " trigger returned malformed JSON";
        }
        return trigger + " trigger returned a non-object response";
    }

    // =========================================================================
    // PostAuthentication
    // =========================================================================

    @Test
    void postAuthenticationFiresAfterSuccessfulAuth() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PostAuthentication", "arn:aws:lambda:::post"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::post"), any(byte[].class), any()))
                .thenReturn(ok(Map.of()));

        service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));

        verify(lambdaService, atLeastOnce())
                .invoke(anyString(), eq("arn:aws:lambda:::post"), any(byte[].class), any());
    }

    @Test
    void postAuthenticationLambdaErrorBlocksAuth() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PostAuthentication", "arn:aws:lambda:::post"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::post"), any(byte[].class), any()))
                .thenReturn(lambdaError("Unhandled"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("UserLambdaValidationException", error.getErrorCode());
    }

    // =========================================================================
    // PostConfirmation
    // =========================================================================

    @Test
    void postConfirmationFiresOnConfirmSignUp() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PostConfirmation", "arn:aws:lambda:::post-confirm"));
        UserPoolClient client = createClient(pool);

        // SignUp creates an UNCONFIRMED user
        service.signUp(client.getClientId(), "alice", "Perm1234!",
                Map.of("email", "alice@example.com"), Map.of(), Map.of());

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::post-confirm"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(ok(Map.of()));

        ObjectNode request = MAPPER.createObjectNode();
        request.put("ClientId", client.getClientId());
        request.put("Username", "alice");
        request.put("ConfirmationCode", "123456");
        request.putObject("ClientMetadata").put("source", "confirm-sign-up");
        new CognitoJsonHandler(service, MAPPER).handle("ConfirmSignUp", request, "us-east-1");

        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::post-confirm"),
                payload.capture(), eq(InvocationType.RequestResponse));
        JsonNode event = MAPPER.readTree(payload.getValue());
        assertEquals("PostConfirmation_ConfirmSignUp", event.path("triggerSource").asString());
        assertEquals("confirm-sign-up", event.path("request").path("clientMetadata").path("source").asString());
    }

    @Test
    void postConfirmationFiresOnAdminConfirmSignUp() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PostConfirmation", "arn:aws:lambda:::post-confirm"));
        UserPoolClient client = createClient(pool);
        service.signUp(client.getClientId(), "alice", "Perm1234!", Map.of("email", "alice@example.com"), Map.of(), Map.of());
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::post-confirm"),
                any(byte[].class), eq(InvocationType.RequestResponse))).thenReturn(ok(Map.of()));

        ObjectNode request = MAPPER.createObjectNode();
        request.put("UserPoolId", pool.getId());
        request.put("Username", "alice");
        request.putObject("ClientMetadata").put("source", "admin-confirm");
        new CognitoJsonHandler(service, MAPPER).handle("AdminConfirmSignUp", request, "us-east-1");

        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::post-confirm"),
                payload.capture(), eq(InvocationType.RequestResponse));
        JsonNode event = MAPPER.readTree(payload.getValue());
        assertEquals("PostConfirmation_ConfirmSignUp", event.path("triggerSource").asString());
        assertEquals("admin-confirm", event.path("request").path("clientMetadata").path("source").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ConfirmSignUp", "AdminConfirmSignUp"})
    void postConfirmationDoesNotFireWhenConfirmationRejectsAnAdminCreatedUser(String operation) {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PostConfirmation", "arn:aws:lambda:::post-confirm"));
        UserPoolClient client = "ConfirmSignUp".equals(operation) ? createClient(pool) : null;
        service.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.com"), null);
        assertEquals("FORCE_CHANGE_PASSWORD", service.adminGetUser(pool.getId(), "alice").getUserStatus());

        AwsException error = assertThrows(AwsException.class, () -> {
            if ("ConfirmSignUp".equals(operation)) {
                ObjectNode request = MAPPER.createObjectNode();
                request.put("ClientId", client.getClientId());
                request.put("Username", "alice");
                request.put("ConfirmationCode", "123456");
                new CognitoJsonHandler(service, MAPPER).handle("ConfirmSignUp", request, "us-east-1");
            } else {
                service.adminConfirmSignUp(pool.getId(), "alice");
            }
        });
        assertEquals("NotAuthorizedException", error.getErrorCode());
        assertEquals("FORCE_CHANGE_PASSWORD", service.adminGetUser(pool.getId(), "alice").getUserStatus());
        verify(lambdaService, never()).invoke(anyString(), eq("arn:aws:lambda:::post-confirm"),
                any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Test
    void postConfirmationFiresOnConfirmForgotPassword() throws Exception {
        VerificationCodeService verificationCodes = inlineMock(VerificationCodeService.class);
        CognitoService svc = createServiceWithMessaging(
                mock(SesService.class), mock(SnsService.class), verificationCodes);
        UserPool pool = svc.createUserPool(Map.of(
                "PoolName", "trigger-pool",
                "LambdaConfig", Map.of("PostConfirmation", "arn:aws:lambda:::post-confirm")), "us-east-1");
        UserPoolClient client = svc.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());
        svc.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.com"), null);
        svc.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::post-confirm"),
                any(byte[].class), eq(InvocationType.RequestResponse))).thenReturn(ok(Map.of()));

        ObjectNode request = MAPPER.createObjectNode();
        request.put("ClientId", client.getClientId());
        request.put("Username", "alice");
        request.put("ConfirmationCode", "123456");
        request.put("Password", "NewPass1234!");
        request.putObject("ClientMetadata").put("source", "forgot-password");
        new CognitoJsonHandler(svc, MAPPER).handle("ConfirmForgotPassword", request, "us-east-1");

        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::post-confirm"),
                payload.capture(), eq(InvocationType.RequestResponse));
        JsonNode event = MAPPER.readTree(payload.getValue());
        assertEquals("PostConfirmation_ConfirmForgotPassword", event.path("triggerSource").asString());
        assertEquals("forgot-password", event.path("request").path("clientMetadata").path("source").asString());
    }

    @Test
    void postConfirmationLambdaErrorDoesNotBlockConfirm() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PostConfirmation", "arn:aws:lambda:::post-confirm"));
        UserPoolClient client = createClient(pool);

        service.signUp(client.getClientId(), "alice", "Perm1234!",
                Map.of("email", "alice@example.com"), Map.of(), Map.of());

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::post-confirm"),
                any(byte[].class), any()))
                .thenReturn(lambdaError("Unhandled"));

        // confirmSignUp must succeed even if the trigger errors (Cognito semantics)
        service.confirmSignUp(client.getClientId(), "alice");
        // Test passes if no exception was thrown.
    }

    @Test
    void postConfirmationDoesNotFireWhenNotConfigured() {
        UserPool pool = createPoolWithLambdaConfig(Map.of());
        UserPoolClient client = createClient(pool);

        service.signUp(client.getClientId(), "alice", "Perm1234!",
                Map.of("email", "alice@example.com"), Map.of(), Map.of());
        service.confirmSignUp(client.getClientId(), "alice");

        verify(lambdaService, never())
                .invoke(anyString(), anyString(), any(byte[].class), any());
    }

    // =========================================================================
    // PreSignUp
    // =========================================================================

    @Test
    void preSignUpFiresOnSignUp() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(ok(Map.of()));

        service.signUp(client.getClientId(), "alice", "Perm1234!",
                Map.of("email", "alice@example.com"), Map.of(), Map.of());

        ArgumentCaptor<byte[]> payloadCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                payloadCaptor.capture(), eq(InvocationType.RequestResponse));
        assertFalse(MAPPER.readTree(payloadCaptor.getValue()).path("request")
                .path("userAttributes").has("cognito:user_status"));
    }

    @Test
    void preSignUpFiresOnSignUpWithValidationDataAndClientMetadata() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(ok(Map.of()));

        ObjectNode request = MAPPER.createObjectNode();
        request.put("ClientId", client.getClientId());
        request.put("Username", "alice");
        request.put("Password", "Perm1234!");
        request.putArray("UserAttributes").addObject().put("Name", "email").put("Value", "alice@example.com");
        request.putArray("ValidationData").addObject().put("Name", "inviteCode").put("Value", "abc123");
        request.putObject("ClientMetadata").put("source", "signup-form");
        new CognitoJsonHandler(service, MAPPER).handle("SignUp", request, "us-east-1");

        ArgumentCaptor<byte[]> payloadCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                payloadCaptor.capture(), eq(InvocationType.RequestResponse));
        JsonNode event = MAPPER.readTree(payloadCaptor.getValue());
        assertEquals("PreSignUp_SignUp", event.path("triggerSource").asString());
        assertEquals(client.getClientId(), event.path("callerContext").path("clientId").asString());
        assertEquals("alice@example.com", event.path("request").path("userAttributes").path("email").asString());
        assertEquals("abc123", event.path("request").path("validationData").path("inviteCode").asString());
        assertEquals("signup-form", event.path("request").path("clientMetadata").path("source").asString());
        assertFalse(service.adminGetUser(pool.getId(), "alice").getAttributes().containsKey("inviteCode"),
                "ValidationData must not be stored as a user attribute");
    }

    @Test
    void postConfirmationFiresWithSignUpClientMetadataWhenAutoConfirmed() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of(
                "PreSignUp", "arn:aws:lambda:::pre-signup",
                "PostConfirmation", "arn:aws:lambda:::post-confirm"));
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(ok(Map.of("autoConfirmUser", true)));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::post-confirm"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(ok(Map.of()));

        ObjectNode request = MAPPER.createObjectNode();
        request.put("ClientId", client.getClientId());
        request.put("Username", "alice");
        request.put("Password", "Perm1234!");
        request.putArray("UserAttributes").addObject().put("Name", "email").put("Value", "alice@example.com");
        request.putObject("ClientMetadata").put("source", "signup-form");
        new CognitoJsonHandler(service, MAPPER).handle("SignUp", request, "us-east-1");

        ArgumentCaptor<byte[]> payloadCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService, times(2)).invoke(anyString(), anyString(),
                payloadCaptor.capture(), eq(InvocationType.RequestResponse));
        JsonNode postConfirmation = MAPPER.readTree(payloadCaptor.getAllValues().get(1));
        assertEquals("PostConfirmation_ConfirmSignUp", postConfirmation.path("triggerSource").asString());
        assertEquals("signup-form", postConfirmation.path("request").path("clientMetadata").path("source").asString());
    }

    @Test
    void preSignUpLambdaErrorBlocksSignUp() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), any()))
                .thenReturn(lambdaError("Unhandled", "Invitations are closed"));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.signUp(client.getClientId(), "alice", "Perm1234!",
                        Map.of("email", "alice@example.com"), Map.of(), Map.of()));
        assertEquals("UserLambdaValidationException", ex.getErrorCode());
        assertEquals("PreSignUp failed with error Invitations are closed.", ex.getMessage());
    }

    @Test
    void federatedPreSignUpFiresOnceBeforeFirstUserIsStored() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        UserPoolClient client = createClient(pool);
        IdentityProvider provider = new IdentityProvider();
        provider.setUserPoolId(pool.getId());
        provider.setProviderName("ExampleOidc");
        provider.setProviderType("OIDC");
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    assertTrue(service.listUsers(pool.getId(), null).isEmpty(),
                            "the trigger must run before the federated user is stored");
                    return ok(Map.of("autoVerifyEmail", true));
                });

        CognitoUser first = service.provisionFederatedUser(pool.getId(), provider, "provider-subject",
                "https://issuer.example.test", Map.of("email", "alice@example.test"), client.getClientId());
        CognitoUser sameContact = service.provisionFederatedUser(pool.getId(), provider, "provider-subject",
                "https://issuer.example.test", Map.of("email", "alice@example.test"), client.getClientId());
        assertEquals("true", sameContact.getAttributes().get("email_verified"));
        CognitoUser second = service.provisionFederatedUser(pool.getId(), provider, "provider-subject",
                "https://issuer.example.test", Map.of("email", "updated@example.test"), client.getClientId());

        ArgumentCaptor<byte[]> payloadCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService, times(1)).invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                payloadCaptor.capture(), eq(InvocationType.RequestResponse));
        JsonNode event = MAPPER.readTree(payloadCaptor.getValue());
        assertEquals("PreSignUp_ExternalProvider", event.path("triggerSource").asString());
        assertEquals(client.getClientId(), event.path("callerContext").path("clientId").asString());
        assertEquals(first.getUsername(), event.path("userName").asString());
        assertEquals("alice@example.test", event.path("request").path("userAttributes").path("email").asString());
        assertEquals(first.getUsername(), second.getUsername());
        assertEquals("EXTERNAL_PROVIDER", second.getUserStatus());
        assertEquals("false", second.getAttributes().get("email_verified"));
        CognitoUser explicitlyVerified = service.provisionFederatedUser(pool.getId(), provider, "provider-subject",
                "https://issuer.example.test", Map.of("email", "mapped@example.test", "email_verified", "true"),
                client.getClientId());
        assertEquals("true", explicitlyVerified.getAttributes().get("email_verified"));
        verify(lambdaService, times(1)).invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Test
    void changedFederatedPhoneDoesNotInheritPreviousVerification() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        IdentityProvider provider = new IdentityProvider();
        provider.setUserPoolId(pool.getId());
        provider.setProviderName("ExampleOidc");
        provider.setProviderType("OIDC");
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(ok(Map.of("autoVerifyPhone", true)));

        CognitoUser first = service.provisionFederatedUser(pool.getId(), provider, "provider-subject",
                "https://issuer.example.test", Map.of("phone_number", "+12025550101"));
        assertEquals("true", first.getAttributes().get("phone_number_verified"));

        CognitoUser sameContact = service.provisionFederatedUser(pool.getId(), provider, "provider-subject",
                "https://issuer.example.test", Map.of("phone_number", "+12025550101"));
        assertEquals("true", sameContact.getAttributes().get("phone_number_verified"));

        CognitoUser changed = service.provisionFederatedUser(pool.getId(), provider, "provider-subject",
                "https://issuer.example.test", Map.of("phone_number", "+12025550102"));
        assertEquals("false", changed.getAttributes().get("phone_number_verified"));

        CognitoUser explicitlyVerified = service.provisionFederatedUser(pool.getId(), provider, "provider-subject",
                "https://issuer.example.test", Map.of("phone_number", "+12025550103", "phone_number_verified", "true"));
        assertEquals("true", explicitlyVerified.getAttributes().get("phone_number_verified"));
        verify(lambdaService, times(1)).invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Test
    void federatedPreSignUpFailureLeavesNoUserAndCanBeRetried() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        IdentityProvider provider = new IdentityProvider();
        provider.setUserPoolId(pool.getId());
        provider.setProviderName("ExampleOidc");
        provider.setProviderType("OIDC");
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(lambdaError("Unhandled", "Invitations are closed"), ok(Map.of()));

        AwsException failure = assertThrows(AwsException.class, () -> service.provisionFederatedUser(
                pool.getId(), provider, "provider-subject", "https://issuer.example.test",
                Map.of("email", "alice@example.test")));
        assertEquals("UserLambdaValidationException", failure.getErrorCode());
        assertTrue(service.listUsers(pool.getId(), null).isEmpty());

        CognitoUser retried = service.provisionFederatedUser(pool.getId(), provider, "provider-subject",
                "https://issuer.example.test", Map.of("email", "alice@example.test"));
        assertEquals("EXTERNAL_PROVIDER", retried.getUserStatus());
        verify(lambdaService, times(2)).invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Test
    void federatedPreSignUpCanLinkTheIdentityToAnExistingUser() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(ok(Map.of()));
        service.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.test"),
                null, "SUPPRESS");
        reset(lambdaService);
        IdentityProvider provider = new IdentityProvider();
        provider.setUserPoolId(pool.getId());
        provider.setProviderName("ExampleOidc");
        provider.setProviderType("OIDC");
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    service.adminLinkProviderForUser(pool.getId(), "alice", "ExampleOidc", "provider-subject");
                    return ok(Map.of());
                });

        CognitoUser user = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> service.provisionFederatedUser(pool.getId(), provider, "provider-subject",
                        "https://issuer.example.test", Map.of("email", "updated@example.test")));

        assertEquals("alice", user.getUsername());
        assertEquals(1, service.listUsers(pool.getId(), null).size());
        assertEquals("updated@example.test", user.getAttributes().get("email"));
        verify(lambdaService, times(1)).invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @ParameterizedTest
    @ValueSource(strings = {"email", "phone_number"})
    void federatedPreSignUpCannotVerifyMissingContact(String contact) {
        assertFederatedAutoVerificationRejects(contact, Map.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"email", "phone_number"})
    void federatedPreSignUpCannotVerifyMalformedContact(String contact) {
        assertFederatedAutoVerificationRejects(contact, Map.of(contact, "not-a-contact"));
    }

    private void assertFederatedAutoVerificationRejects(String contact, Map<String, String> attributes) {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        IdentityProvider provider = new IdentityProvider();
        provider.setUserPoolId(pool.getId());
        provider.setProviderName("ExampleOidc");
        provider.setProviderType("OIDC");
        String flag = "email".equals(contact) ? "autoVerifyEmail" : "autoVerifyPhone";
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(ok(Map.of(flag, true)));

        AwsException failure = assertThrows(AwsException.class, () -> service.provisionFederatedUser(
                pool.getId(), provider, "provider-subject", "https://issuer.example.test", attributes));
        assertEquals(400, failure.getHttpStatus());
        assertTrue(service.listUsers(pool.getId(), null).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Google", "SAML"})
    void deletedCallbackLinkDoesNotOverwriteGeneratedUsernameOwner(String providerType) {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(ok(Map.of()));
        service.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.test"), null, "SUPPRESS");
        String providerName = "SAML".equals(providerType) ? "ExampleSaml" : "Google";
        String generatedUsername = providerName + "_provider-subject";
        CognitoUser existing = service.adminCreateUser(pool.getId(), generatedUsername,
                Map.of("email", "existing@example.test"), null, "SUPPRESS");
        reset(lambdaService);
        service = spy(service);
        IdentityProvider provider = new IdentityProvider();
        provider.setUserPoolId(pool.getId());
        provider.setProviderName(providerName);
        provider.setProviderType(providerType);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    service.adminLinkProviderForUser(pool.getId(), "alice", providerName, "provider-subject");
                    return ok(Map.of());
                });
        AtomicBoolean deleted = new AtomicBoolean();
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Optional<CognitoUser> found = (Optional<CognitoUser>) invocation.callRealMethod();
            if (found.isPresent() && deleted.compareAndSet(false, true)) {
                service.adminDeleteUser(pool.getId(), "alice");
            }
            return found;
        }).when(service).findFederatedUser(pool.getId(), providerName, "provider-subject");

        AwsException collision = assertThrows(AwsException.class, () -> service.provisionFederatedUser(
                pool.getId(), provider, "provider-subject", "https://issuer.example.test",
                Map.of("email", "new@example.test")));
        assertEquals("UsernameExistsException", collision.getErrorCode());
        assertTrue(deleted.get(), "the linked destination must disappear between reconciliation lookups");
        assertEquals(existing.getAttributes().get("sub"),
                service.adminGetUser(pool.getId(), generatedUsername).getAttributes().get("sub"));
    }

    @Test
    void concurrentFederatedSignInsShareTheFirstCreatedUser() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        IdentityProvider provider = new IdentityProvider();
        provider.setUserPoolId(pool.getId());
        provider.setProviderName("ExampleOidc");
        provider.setProviderType("OIDC");
        CountDownLatch triggerEntered = new CountDownLatch(1);
        CountDownLatch releaseTrigger = new CountDownLatch(1);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    triggerEntered.countDown();
                    assertTrue(releaseTrigger.await(10, TimeUnit.SECONDS));
                    return ok(Map.of());
                });

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Callable<CognitoUser> signIn = () -> service.provisionFederatedUser(pool.getId(), provider,
                    "provider-subject", "https://issuer.example.test", Map.of("email", "alice@example.test"));
            Future<CognitoUser> first = executor.submit(signIn);
            assertTrue(triggerEntered.await(5, TimeUnit.SECONDS));
            AtomicReference<Thread> secondThread = new AtomicReference<>();
            CountDownLatch secondStarted = new CountDownLatch(1);
            Future<CognitoUser> second = executor.submit(() -> {
                secondThread.set(Thread.currentThread());
                secondStarted.countDown();
                return signIn.call();
            });
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
            await().atMost(Duration.ofSeconds(5)).until(() -> Arrays.stream(secondThread.get().getStackTrace())
                    .anyMatch(frame -> frame.getClassName().equals("java.util.concurrent.CompletableFuture")
                            && frame.getMethodName().equals("join")));
            assertFalse(first.isDone(), "the first sign-in must still be in its trigger");
            releaseTrigger.countDown();

            assertEquals(first.get(5, TimeUnit.SECONDS).getUsername(), second.get(5, TimeUnit.SECONDS).getUsername());
            assertEquals(1, service.listUsers(pool.getId(), null).size());
            verify(lambdaService, times(1)).invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                    any(byte[].class), eq(InvocationType.RequestResponse));
        } finally {
            releaseTrigger.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void preSignUpUninvokableFunctionIsAnUnexpectedLambdaException() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), any()))
                .thenThrow(new AwsException("ResourceNotFoundException",
                        "Function not found: arn:aws:lambda:::pre-signup", 404));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.signUp(client.getClientId(), "alice", "Perm1234!",
                        Map.of("email", "alice@example.com"), Map.of(), Map.of()));

        assertEquals("UnexpectedLambdaException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("PreSignUp trigger failed: Function not found: arn:aws:lambda:::pre-signup", ex.getMessage());
        AwsException lookup = assertThrows(AwsException.class, () ->
                service.adminGetUser(pool.getId(), "alice"));
        assertEquals("UserNotFoundException", lookup.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-json", "null", "{\"response\":\"not-an-object\"}", ""})
    void preSignUpMalformedResponseIsAnInvalidLambdaResponseException(String payload) {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), any()))
                .thenReturn(rawPayload(payload));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.signUp(client.getClientId(), "alice", "Perm1234!",
                        Map.of("email", "alice@example.com"), Map.of(), Map.of()));

        assertEquals("InvalidLambdaResponseException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("PreSignUp trigger failed: " + malformedResponseReason("PreSignUp", payload), ex.getMessage());
        AwsException lookup = assertThrows(AwsException.class, () ->
                service.adminGetUser(pool.getId(), "alice"));
        assertEquals("UserNotFoundException", lookup.getErrorCode());
    }

    @Test
    void preSignUpAutoConfirmUserResponseSkipsConfirmStep() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), any()))
                .thenReturn(ok(Map.of(
                        "autoConfirmUser", true,
                        "autoVerifyEmail", true)));

        CognitoUser user = service.signUp(client.getClientId(), "alice", "Perm1234!",
                Map.of("email", "alice@example.com"), Map.of(), Map.of());

        assertEquals("CONFIRMED", user.getUserStatus(),
                "autoConfirmUser=true should set status to CONFIRMED at signup");
        assertEquals("true", user.getAttributes().get("email_verified"),
                "autoVerifyEmail=true should set email_verified attribute");
    }

    @Test
    void preSignUpAutoVerifyPhoneSetsPhoneVerifiedAttribute() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), any()))
                .thenReturn(ok(Map.of("autoVerifyPhone", true)));

        CognitoUser user = service.signUp(client.getClientId(), "alice", "Perm1234!",
                Map.of("phone_number", "+15551234567"), Map.of(), Map.of());

        assertEquals("true", user.getAttributes().get("phone_number_verified"),
                "autoVerifyPhone=true should set phone_number_verified attribute");
    }

    @Test
    void preSignUpAutoConfirmAlsoFiresPostConfirmation() {
        // AWS docs: when PreSignUp returns autoConfirmUser=true, PostConfirmation is also invoked.
        UserPool pool = createPoolWithLambdaConfig(Map.of(
                "PreSignUp", "arn:aws:lambda:::pre-signup",
                "PostConfirmation", "arn:aws:lambda:::post-confirm"));
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), any()))
                .thenReturn(ok(Map.of("autoConfirmUser", true)));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::post-confirm"),
                any(byte[].class), any()))
                .thenReturn(ok(Map.of()));

        service.signUp(client.getClientId(), "alice", "Perm1234!",
                Map.of("email", "alice@example.com"), Map.of(), Map.of());

        verify(lambdaService, atLeastOnce())
                .invoke(anyString(), eq("arn:aws:lambda:::post-confirm"),
                        any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Test
    void preSignUpDoesNotFireWhenNotConfigured() {
        UserPool pool = createPoolWithLambdaConfig(Map.of());
        UserPoolClient client = createClient(pool);

        service.signUp(client.getClientId(), "alice", "Perm1234!",
                Map.of("email", "alice@example.com"), Map.of(), Map.of());

        verify(lambdaService, never())
                .invoke(anyString(), anyString(), any(byte[].class), any());
    }

    @Test
    void preSignUpFiresOnAdminCreateUserWithValidationDataAndClientMetadata() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(ok(Map.of()));

        ObjectNode request = MAPPER.createObjectNode();
        request.put("UserPoolId", pool.getId());
        request.put("Username", "alice");
        request.put("MessageAction", "SUPPRESS");
        request.putArray("UserAttributes").addObject().put("Name", "email").put("Value", "alice@example.com");
        request.putArray("ValidationData").addObject().put("Name", "inviteCode").put("Value", "abc123");
        request.putObject("ClientMetadata").put("source", "admin-console");
        new CognitoJsonHandler(service, MAPPER).handle("AdminCreateUser", request, "us-east-1");

        ArgumentCaptor<byte[]> payloadCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                payloadCaptor.capture(), eq(InvocationType.RequestResponse));
        JsonNode event = MAPPER.readTree(payloadCaptor.getValue());
        assertEquals("PreSignUp_AdminCreateUser", event.path("triggerSource").asString());
        assertEquals("CLIENT_ID_NOT_APPLICABLE", event.path("callerContext").path("clientId").asString());
        assertEquals("alice", event.path("userName").asString());
        assertEquals("alice@example.com", event.path("request").path("userAttributes").path("email").asString());
        assertEquals("abc123", event.path("request").path("validationData").path("inviteCode").asString());
        assertEquals("admin-console", event.path("request").path("clientMetadata").path("source").asString());
        assertFalse(service.adminGetUser(pool.getId(), "alice").getAttributes().containsKey("inviteCode"),
                "ValidationData must not be stored as a user attribute");
    }

    @Test
    void preSignUpLambdaErrorBlocksAdminCreateUser() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), any()))
                .thenReturn(lambdaError("Unhandled", "Invitations are closed"));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.adminCreateUser(pool.getId(), "alice",
                        Map.of("email", "alice@example.com"), null, "SUPPRESS"));
        assertEquals("UserLambdaValidationException", ex.getErrorCode());
        assertEquals("PreSignUp failed with error Invitations are closed.", ex.getMessage());

        AwsException lookup = assertThrows(AwsException.class, () ->
                service.adminGetUser(pool.getId(), "alice"));
        assertEquals("UserNotFoundException", lookup.getErrorCode());
    }

    @Test
    void preSignUpAutoConfirmAndVerifyResponseIsIgnoredOnAdminCreateUser() {
        // AWS ignores autoConfirmUser, autoVerifyEmail and autoVerifyPhone for PreSignUp_AdminCreateUser.
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), any()))
                .thenReturn(ok(Map.of(
                        "autoConfirmUser", true,
                        "autoVerifyEmail", true,
                        "autoVerifyPhone", true)));

        CognitoUser user = service.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "phone_number", "+15551234567"),
                "Temp1234!", "SUPPRESS");

        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse));
        assertEquals("FORCE_CHANGE_PASSWORD", user.getUserStatus());
        assertNull(user.getAttributes().get("email_verified"));
        assertNull(user.getAttributes().get("phone_number_verified"));
    }

    @Test
    void preSignUpFunctionCallingBackForTheSameUsernameIsNotBlocked() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    try {
                        callFromFunction(() -> service.adminCreateUser(pool.getId(), "alice",
                                Map.of("name", "created by the function"), null, "SUPPRESS"));
                    } catch (ExecutionException e) {
                        callbackFailure.set(e.getCause());
                    }
                    return ok(Map.of());
                })
                .thenReturn(ok(Map.of()));

        // The function's call is for the username the request is creating. It would wait out the
        // invocation if the request held that username's lock stripe while the function ran, and
        // it is refused rather than invoking the trigger a second time for the same username.
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> service.adminCreateUser(pool.getId(), "alice",
                Map.of("name", "created by the request"), null, "SUPPRESS"));

        assertEquals("UsernameExistsException",
                assertInstanceOf(AwsException.class, callbackFailure.get()).getErrorCode());
        assertEquals("created by the request",
                service.adminGetUser(pool.getId(), "alice").getAttributes().get("name"));
        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Test
    void overlappingAdminCreateUserForTheSameUsernameInvokesPreSignUpOnce() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        List<String> invokedFor = new CopyOnWriteArrayList<>();
        CountDownLatch firstInTrigger = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    String request = nameAttributeOf(invocation);
                    invokedFor.add(request);
                    if ("first".equals(request)) {
                        firstInTrigger.countDown();
                        assertTrue(releaseFirst.await(10, TimeUnit.SECONDS));
                    }
                    return ok(Map.of());
                });

        ExecutorService firstRequest = Executors.newSingleThreadExecutor();
        try {
            Future<CognitoUser> first = firstRequest.submit(() -> service.adminCreateUser(pool.getId(), "alice",
                    Map.of("name", "first"), null, "SUPPRESS"));
            assertTrue(firstInTrigger.await(10, TimeUnit.SECONDS));

            // The first request is still in its trigger, so no user named alice is stored yet.
            AwsException second = assertThrows(AwsException.class, () -> service.adminCreateUser(pool.getId(),
                    "alice", Map.of("name", "second"), null, "SUPPRESS"));
            assertEquals("UsernameExistsException", second.getErrorCode());
            assertEquals("User account already exists", second.getMessage());

            releaseFirst.countDown();
            assertEquals("alice", first.get(10, TimeUnit.SECONDS).getUsername());
        } finally {
            releaseFirst.countDown();
            firstRequest.shutdownNow();
        }

        assertEquals(List.of("first"), invokedFor);
        assertEquals("first", service.adminGetUser(pool.getId(), "alice").getAttributes().get("name"));
    }

    @Test
    void adminCreateUserOverlappingAFailingPreSignUpIsRefusedAndTheUsernameIsFreedAfterwards() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreSignUp", "arn:aws:lambda:::pre-signup"));
        List<String> invokedFor = new CopyOnWriteArrayList<>();
        CountDownLatch firstInTrigger = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        // The function refuses every user but the retried one, so a second request that reached it
        // would fail with the function's error instead of UsernameExistsException.
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-signup"),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    String request = nameAttributeOf(invocation);
                    invokedFor.add(request);
                    if ("first".equals(request)) {
                        firstInTrigger.countDown();
                        assertTrue(releaseFirst.await(10, TimeUnit.SECONDS));
                    }
                    return "retry".equals(request) ? ok(Map.of()) : lambdaError("Unhandled", "Refused");
                });

        ExecutorService firstRequest = Executors.newSingleThreadExecutor();
        try {
            Future<CognitoUser> first = firstRequest.submit(() -> service.adminCreateUser(pool.getId(), "alice",
                    Map.of("name", "first"), null, "SUPPRESS"));
            assertTrue(firstInTrigger.await(10, TimeUnit.SECONDS));

            AwsException second = assertThrows(AwsException.class, () -> service.adminCreateUser(pool.getId(),
                    "alice", Map.of("name", "second"), null, "SUPPRESS"));
            assertEquals("UsernameExistsException", second.getErrorCode());

            releaseFirst.countDown();
            ExecutionException firstFailure = assertThrows(ExecutionException.class,
                    () -> first.get(10, TimeUnit.SECONDS));
            assertEquals("UserLambdaValidationException",
                    assertInstanceOf(AwsException.class, firstFailure.getCause()).getErrorCode());
        } finally {
            releaseFirst.countDown();
            firstRequest.shutdownNow();
        }

        service.adminCreateUser(pool.getId(), "alice", Map.of("name", "retry"), null, "SUPPRESS");

        assertEquals(List.of("first", "retry"), invokedFor);
        assertEquals("retry", service.adminGetUser(pool.getId(), "alice").getAttributes().get("name"));
    }

    /**
     * Makes {@code call} the way a trigger function's SDK call reaches Floci: from another thread,
     * while the request that invoked the function waits for it to return.
     */
    private static <T> T callFromFunction(Callable<T> call) throws Exception {
        ExecutorService functionThread = Executors.newSingleThreadExecutor();
        try {
            return functionThread.submit(call).get(30, TimeUnit.SECONDS);
        } finally {
            functionThread.shutdownNow();
        }
    }

    /**
     * The {@code name} attribute of the user a trigger invocation is for, which tells the tests'
     * requests apart.
     */
    private static String nameAttributeOf(InvocationOnMock invocation) throws IOException {
        byte[] event = invocation.getArgument(2);
        return MAPPER.readTree(event).path("request").path("userAttributes").path("name").asString();
    }

    // =========================================================================
    // PreTokenGeneration
    // =========================================================================

    @Test
    void preTokenGenerationLambdaErrorBlocksTokenIssuance() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(lambdaError("Unhandled"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("UserLambdaValidationException", error.getErrorCode());
    }

    @Test
    void preTokenGenerationMalformedResponseBlocksTokenIssuance() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(rawPayload("not-json"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("InvalidLambdaResponseException", error.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void preTokenGenerationEmptyResponseBlocksTokenIssuance(boolean nullPayload) {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        byte[] payload = nullPayload ? null : new byte[0];
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(new InvokeResult(200, null, payload, null, "req-id"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("InvalidLambdaResponseException", error.getErrorCode());
    }

    @Test
    void newPasswordMfaSetupPreservesPreTokenGenerationSource() throws Exception {
        MutableClock clock = new MutableClock();
        service = serviceWithClock(clock);
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        service.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.com"), "Temp1234!");
        service.setUserPoolMfaConfig(pool.getId(), "ON", true, false);
        UserPoolClient client = createClient(pool);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(ok(Map.of()));

        Map<String, Object> login = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Temp1234!"));
        assertEquals("NEW_PASSWORD_REQUIRED", login.get("ChallengeName"));
        Map<String, Object> setup = service.respondToAuthChallenge(client.getClientId(),
                "NEW_PASSWORD_REQUIRED", (String) login.get("Session"),
                Map.of("USERNAME", "alice", "NEW_PASSWORD", "Perm1234!"));
        assertEquals("MFA_SETUP", setup.get("ChallengeName"));
        Map<String, Object> associated = service.associateSoftwareToken(null, (String) setup.get("Session"));
        String code = CognitoTotp.code((String) associated.get("SecretCode"), clock.instant());
        Map<String, Object> verified = service.verifySoftwareToken(null, (String) associated.get("Session"), code);
        Map<String, Object> tokens = service.respondToAuthChallenge(client.getClientId(),
                "MFA_SETUP", (String) verified.get("Session"), Map.of("USERNAME", "alice"));
        assertNotNull(tokens.get("AuthenticationResult"));

        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::pre-token"), payload.capture(), any());
        Map<String, Object> event = MAPPER.readValue(payload.getValue(), new TypeReference<>() {});
        assertEquals("TokenGeneration_NewPasswordChallenge", event.get("triggerSource"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void preTokenGenerationAddsAndOverridesClaims() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        Map<String, Object> claimsOverride = Map.of(
                "claimsToAddOrOverride", Map.of(
                        "tier", "gold",
                        "email", "override@example.com"),
                "claimsToSuppress", List.of("auth_time"),
                "groupOverrideDetails", Map.of(
                        "groupsToOverride", List.of("admins", "managers")));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("claimsOverrideDetails", claimsOverride)));

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        String accessToken = (String) ((Map<String, Object>) result.get("AuthenticationResult")).get("AccessToken");

        Map<String, Object> claims;
        try {
            claims = MAPPER.readValue(decodeJwtPayload(accessToken), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertEquals("gold", claims.get("tier"), "claimsToAddOrOverride should add 'tier'");
        assertEquals("override@example.com", claims.get("email"), "claimsToAddOrOverride should override 'email'");
        assertNotNull(claims.get("auth_time"), "a trigger cannot suppress 'auth_time'");
        assertEquals(List.of("admins", "managers"), claims.get("cognito:groups"),
                "groupOverrideDetails.groupsToOverride should replace cognito:groups");
    }

    @Test
    @SuppressWarnings("unchecked")
    void preTokenGenerationFiresOnRefreshTokenFlow() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("claimsOverrideDetails",
                        Map.of("claimsToAddOrOverride", Map.of("source", "refresh")))));

        Map<String, Object> initial = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        String refreshToken = (String) ((Map<String, Object>) initial.get("AuthenticationResult")).get("RefreshToken");

        Map<String, Object> refreshResult = service.initiateAuth(client.getClientId(), "REFRESH_TOKEN_AUTH",
                Map.of("REFRESH_TOKEN", refreshToken));
        String accessToken = (String) ((Map<String, Object>) refreshResult.get("AuthenticationResult")).get("AccessToken");

        Map<String, Object> claims;
        try {
            claims = MAPPER.readValue(decodeJwtPayload(accessToken), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertEquals("refresh", claims.get("source"));
    }

    // =========================================================================
    // PreTokenGeneration V2
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void preTokenGenerationV2AppliesPerTokenClaimsSeparately() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        Map<String, Object> v2 = Map.of(
                "claimsAndScopeOverrideDetails", Map.of(
                        "idTokenGeneration", Map.of(
                                "claimsToAddOrOverride", Map.of("id_only", "yes", "tier", "id-gold"),
                                "claimsToSuppress", List.of("email")),
                        "accessTokenGeneration", Map.of(
                                "claimsToAddOrOverride", Map.of("access_only", "yes", "tier", "access-gold"))));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(ok(v2));

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        Map<String, Object> auth = (Map<String, Object>) result.get("AuthenticationResult");

        Map<String, Object> idClaims;
        Map<String, Object> accessClaims;
        try {
            idClaims = MAPPER.readValue(decodeJwtPayload((String) auth.get("IdToken")), new TypeReference<>() {});
            accessClaims = MAPPER.readValue(decodeJwtPayload((String) auth.get("AccessToken")), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        assertEquals("yes", idClaims.get("id_only"));
        assertEquals("id-gold", idClaims.get("tier"));
        assertNull(idClaims.get("access_only"), "access-only override must not leak into id token");
        assertNull(idClaims.get("email"), "id-side claimsToSuppress should drop email");

        assertEquals("yes", accessClaims.get("access_only"));
        assertEquals("access-gold", accessClaims.get("tier"));
        assertNull(accessClaims.get("id_only"), "id-only override must not leak into access token");
    }

    @Test
    @SuppressWarnings("unchecked")
    void preTokenGenerationV2AppliesScopeAddAndSuppressToAccessToken() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        Map<String, Object> v2 = Map.of(
                "claimsAndScopeOverrideDetails", Map.of(
                        "accessTokenGeneration", Map.of(
                                "claimsToAddOrOverride", Map.of("scope", "openid email phone"),
                                "scopesToSuppress", List.of("phone"),
                                "scopesToAdd", List.of("profile", "openid"))));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(ok(v2));

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        String accessToken = (String) ((Map<String, Object>) result.get("AuthenticationResult")).get("AccessToken");

        Map<String, Object> claims;
        try {
            claims = MAPPER.readValue(decodeJwtPayload(accessToken), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        String scope = (String) claims.get("scope");
        assertNotNull(scope);
        List<String> tokens = List.of(scope.split(" "));
        assertTrue(tokens.contains("openid"), "openid retained (already present; scopesToAdd dedups)");
        assertTrue(tokens.contains("email"), "email retained (not suppressed)");
        assertTrue(tokens.contains("profile"), "profile added by scopesToAdd");
        assertTrue(!tokens.contains("phone"), "phone dropped by scopesToSuppress");
    }

    @Test
    @SuppressWarnings("unchecked")
    void preTokenGenerationV2SuppressingEveryScopeRemovesTheScopeClaim() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("claimsAndScopeOverrideDetails", Map.of(
                        "accessTokenGeneration", Map.of(
                                "scopesToSuppress", List.of("aws.cognito.signin.user.admin"))))));

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        String accessToken = (String) ((Map<String, Object>) result.get("AuthenticationResult")).get("AccessToken");

        Map<String, Object> claims = MAPPER.readValue(decodeJwtPayload(accessToken), new TypeReference<>() {});
        assertFalse(claims.containsKey("scope"), "suppressing the only scope leaves no scope claim: " + claims);
    }

    @Test
    @SuppressWarnings("unchecked")
    void preTokenGenerationV2ResolvesArnFromPreTokenGenerationConfigKey() {
        UserPool pool = createPoolWithLambdaConfig(Map.of(
                "PreTokenGenerationConfig", Map.of(
                        "LambdaArn", "arn:aws:lambda:::pre-token-v2",
                        "LambdaVersion", "V2_0")));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token-v2"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("claimsAndScopeOverrideDetails", Map.of(
                        "accessTokenGeneration", Map.of(
                                "claimsToAddOrOverride", Map.of("from_v2_config", "ok"))))));

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        String accessToken = (String) ((Map<String, Object>) result.get("AuthenticationResult")).get("AccessToken");

        Map<String, Object> claims;
        try {
            claims = MAPPER.readValue(decodeJwtPayload(accessToken), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertEquals("ok", claims.get("from_v2_config"),
                "V2 config object form (PreTokenGenerationConfig.LambdaArn) should resolve trigger ARN");
        verify(lambdaService, atLeastOnce())
                .invoke(anyString(), eq("arn:aws:lambda:::pre-token-v2"), any(byte[].class), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void preTokenGenerationV2RequestIncludesScopesField() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        ArgumentCaptor<byte[]> payloadCap = ArgumentCaptor.forClass(byte[].class);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), payloadCap.capture(), any()))
                .thenReturn(ok(Map.of()));

        service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));

        Map<String, Object> event;
        try {
            event = MAPPER.readValue(payloadCap.getValue(), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        Map<String, Object> req = (Map<String, Object>) event.get("request");
        assertNotNull(req.get("scopes"),
                "V2 lambdas (CognitoEventUserPoolsPreTokenGenV2) require `scopes` to deserialize");
        assertTrue(req.get("scopes") instanceof List<?>);
        assertNotNull(req.get("groupConfiguration"));
        assertNotNull(req.get("userAttributes"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void preTokenGenerationGroupConfigurationCarriesTheGroupsRoles() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);
        String admin = "arn:aws:iam::000000000000:role/admin";
        String reader = "arn:aws:iam::000000000000:role/reader";
        service.createGroup(pool.getId(), "admins", null, 1, admin);
        service.createGroup(pool.getId(), "readers", null, 5, reader);
        service.createGroup(pool.getId(), "no-role", null, 0, null);
        service.adminAddUserToGroup(pool.getId(), "admins", "alice");
        service.adminAddUserToGroup(pool.getId(), "readers", "alice");
        service.adminAddUserToGroup(pool.getId(), "no-role", "alice");

        ArgumentCaptor<byte[]> payloadCap = ArgumentCaptor.forClass(byte[].class);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), payloadCap.capture(), any()))
                .thenReturn(ok(Map.of()));
        service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));

        Map<String, Object> event = MAPPER.readValue(payloadCap.getValue(), new TypeReference<>() {});
        Map<String, Object> groups = (Map<String, Object>) ((Map<String, Object>) event.get("request"))
                .get("groupConfiguration");
        assertEquals(Set.of("admins", "readers", "no-role"), Set.copyOf((List<String>) groups.get("groupsToOverride")));
        assertEquals(Set.of(admin, reader), Set.copyOf((List<String>) groups.get("iamRolesToOverride")));
        assertEquals(admin, groups.get("preferredRole"),
                "the role of the lowest-precedence group that has one, as on AWS");
    }

    @Test
    void preferredRoleFollowsAwsPrecedenceRules() {
        String a = "arn:aws:iam::000000000000:role/a";
        String b = "arn:aws:iam::000000000000:role/b";
        assertEquals(a, CognitoAuthFlowHandler.preferredRole(List.of(group(1, a), group(2, b))));
        assertEquals(a, CognitoAuthFlowHandler.preferredRole(List.of(group(null, b), group(3, a))),
                "a group without precedence ranks after every group with one");
        assertEquals(a, CognitoAuthFlowHandler.preferredRole(List.of(group(1, a), group(1, a))),
                "a tie on the same role keeps that role");
        assertNull(CognitoAuthFlowHandler.preferredRole(List.of(group(1, a), group(1, b))),
                "a tie between different roles sets none");
        assertEquals(b, CognitoAuthFlowHandler.preferredRole(List.of(group(null, b))));
        assertNull(CognitoAuthFlowHandler.preferredRole(List.of(group(0, null))));
        assertEquals(b, CognitoAuthFlowHandler.preferredRole(List.of(group(0, null), group(5, b))),
                "a group without a role does not outrank one with a role (CreateGroup: the lowest "
                        + "precedence group whose role ARN is given)");
    }

    private static CognitoGroup group(Integer precedence, String roleArn) {
        CognitoGroup group = new CognitoGroup();
        group.setPrecedence(precedence);
        group.setRoleArn(roleArn);
        return group;
    }

    // =========================================================================
    // PreTokenGeneration for client credentials (M2M)
    // =========================================================================

    private UserPool createPoolWithPreTokenGenerationVersion(String lambdaVersion) {
        return createPoolWithLambdaConfig(Map.of(
                "PreTokenGeneration", "arn:aws:lambda:::pre-token",
                "PreTokenGenerationConfig", Map.of(
                        "LambdaArn", "arn:aws:lambda:::pre-token",
                        "LambdaVersion", lambdaVersion)));
    }

    private UserPoolClient createM2mClient(UserPool pool) {
        ResourceServerScope read = new ResourceServerScope();
        read.setScopeName("read");
        ResourceServerScope write = new ResourceServerScope();
        write.setScopeName("write");
        service.createResourceServer(pool.getId(), "notes", "Notes", List.of(read, write));
        return service.createUserPoolClient(pool.getId(), "m2m", true, true,
                List.of("client_credentials"), List.of("notes/read", "notes/write"));
    }

    private Map<String, Object> clientCredentialsClaims(UserPoolClient client, Map<String, String> metadata)
            throws IOException {
        String accessToken = (String) service.issueClientCredentialsToken(client.getClientId(),
                client.getClientSecret(), "notes/read", null, metadata).get("access_token");
        return MAPPER.readValue(decodeJwtPayload(accessToken), new TypeReference<>() {});
    }

    @Test
    @SuppressWarnings("unchecked")
    void preTokenGenerationV3FiresForClientCredentialsWithAMachineIdentityEvent() throws Exception {
        UserPool pool = createPoolWithPreTokenGenerationVersion("V3_0");
        UserPoolClient client = createM2mClient(pool);
        ArgumentCaptor<byte[]> payloadCap = ArgumentCaptor.forClass(byte[].class);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), payloadCap.capture(),
                eq(InvocationType.RequestResponse))).thenReturn(ok(Map.of()));

        clientCredentialsClaims(client, Map.of("environment", "dev"));

        Map<String, Object> event = MAPPER.readValue(payloadCap.getValue(), new TypeReference<>() {});
        Map<String, Object> request = (Map<String, Object>) event.get("request");
        Map<String, Object> callerContext = (Map<String, Object>) event.get("callerContext");
        Map<String, Object> response = (Map<String, Object>) event.get("response");
        assertAll(
                () -> assertEquals("TokenGeneration_ClientCredentials", event.get("triggerSource")),
                () -> assertEquals("3", event.get("version")),
                () -> assertEquals("ClientCredentials", event.get("userName")),
                () -> assertTrue(response.containsKey("claimsAndScopeOverrideDetails")),
                () -> assertNull(response.get("claimsAndScopeOverrideDetails")),
                () -> assertEquals(pool.getId(), event.get("userPoolId")),
                () -> assertEquals(client.getClientId(), callerContext.get("clientId")),
                () -> assertEquals(List.of("notes/read"), request.get("scopes")),
                () -> assertEquals(Map.of("environment", "dev"), request.get("clientMetadata")),
                () -> assertEquals(Map.of(), request.get("userAttributes")),
                () -> assertTrue(request.containsKey("groupConfiguration")),
                () -> assertNull(request.get("groupConfiguration")));
    }

    @Test
    void preTokenGenerationV3AddsClaimsAndScopesToTheClientCredentialsToken() throws Exception {
        UserPool pool = createPoolWithPreTokenGenerationVersion("V3_0");
        UserPoolClient client = createM2mClient(pool);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("claimsAndScopeOverrideDetails", Map.of(
                        "idTokenGeneration", Map.of("claimsToAddOrOverride", Map.of("id_only", "x")),
                        "accessTokenGeneration", Map.of(
                                "claimsToAddOrOverride", Map.of("marker", "yes", "tenant", Map.of("id", 7)),
                                "scopesToAdd", List.of("notes/write")),
                        "groupOverrideDetails", Map.of("groupsToOverride", List.of("admins"))))));

        Map<String, Object> claims = clientCredentialsClaims(client, Map.of());

        assertAll(
                () -> assertEquals("yes", claims.get("marker")),
                () -> assertEquals(Map.of("id", 7), claims.get("tenant")),
                () -> assertEquals("notes/read notes/write", claims.get("scope")),
                () -> assertFalse(claims.containsKey("id_only"), "an M2M grant issues no ID token"),
                () -> assertFalse(claims.containsKey("cognito:groups"), "a machine identity has no groups"));
    }

    @Test
    void preTokenGenerationV3CannotChangeTheClaimsThatIdentifyTheClient() throws Exception {
        UserPool pool = createPoolWithPreTokenGenerationVersion("V3_0");
        UserPoolClient client = createM2mClient(pool);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("claimsAndScopeOverrideDetails", Map.of(
                        "accessTokenGeneration", Map.of(
                                "claimsToAddOrOverride", Map.of(
                                        "sub", "other", "client_id", "other", "token_use", "id",
                                        "cognito:username", "bob", "aud", "someone-else",
                                        "username", "alice"),
                                "claimsToSuppress", List.of("iss", "exp", "jti", "version"))))));

        Map<String, Object> claims = clientCredentialsClaims(client, Map.of());

        assertAll(
                () -> assertFalse(claims.containsKey("username"), "a machine token names no user"),
                () -> assertEquals(client.getClientId(), claims.get("sub")),
                () -> assertEquals(client.getClientId(), claims.get("client_id")),
                () -> assertEquals("access", claims.get("token_use")),
                () -> assertEquals(2, claims.get("version")),
                () -> assertNotNull(claims.get("iss")),
                () -> assertNotNull(claims.get("exp")),
                () -> assertNotNull(claims.get("jti")),
                () -> assertFalse(claims.containsKey("cognito:username")),
                () -> assertFalse(claims.containsKey("aud"), "aud must name the token's own client"));
    }

    @Test
    void preTokenGenerationV3ChangesTheClientCredentialsScopeOnlyThroughTheScopeFields() throws Exception {
        UserPool pool = createPoolWithPreTokenGenerationVersion("V3_0");
        UserPoolClient client = createM2mClient(pool);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("claimsAndScopeOverrideDetails", Map.of(
                        "accessTokenGeneration", Map.of(
                                "claimsToAddOrOverride", Map.of("scope", "admin/all"),
                                "claimsToSuppress", List.of("scope"))))));

        Map<String, Object> claims = clientCredentialsClaims(client, Map.of());

        assertEquals("notes/read", claims.get("scope"),
                "claimsToAddOrOverride and claimsToSuppress must not replace the granted scope");
    }

    @ParameterizedTest
    @ValueSource(strings = {"V1_0", "V2_0"})
    void preTokenGenerationBelowV3IsNotInvokedForClientCredentials(String lambdaVersion) throws Exception {
        UserPool pool = createPoolWithPreTokenGenerationVersion(lambdaVersion);
        UserPoolClient client = createM2mClient(pool);

        Map<String, Object> claims = clientCredentialsClaims(client, Map.of());

        assertEquals("notes/read", claims.get("scope"));
        verify(lambdaService, never()).invoke(anyString(), anyString(), any(byte[].class), any());
    }

    @Test
    void preTokenGenerationWithoutAVersionIsNotInvokedForClientCredentials() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        UserPoolClient client = createM2mClient(pool);

        clientCredentialsClaims(client, Map.of());

        verify(lambdaService, never()).invoke(anyString(), anyString(), any(byte[].class), any());
    }

    @Test
    void preTokenGenerationV3LambdaErrorBlocksTheClientCredentialsToken() {
        UserPool pool = createPoolWithPreTokenGenerationVersion("V3_0");
        UserPoolClient client = createM2mClient(pool);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(lambdaError("Unhandled", "denied"));

        AwsException failure = assertThrows(AwsException.class,
                () -> clientCredentialsClaims(client, Map.of()));

        assertEquals("UserLambdaValidationException", failure.getErrorCode());
    }

    // =========================================================================
    // UserMigration
    // =========================================================================

    // =========================================================================
    // Managed login shares USER_PASSWORD_AUTH's password check and its triggers
    // =========================================================================

    @Test
    void managedLoginFiresPreAndPostAuthenticationButIssuesNoTokens() {
        UserPool pool = createPoolWithLambdaConfig(Map.of(
                "PreAuthentication", "arn:aws:lambda:::pre",
                "PostAuthentication", "arn:aws:lambda:::post",
                "PreTokenGeneration", "arn:aws:lambda:::pretoken"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);
        when(lambdaService.invoke(anyString(), anyString(), any(byte[].class), any())).thenReturn(ok(Map.of()));

        CognitoUser user = service.authenticateManagedLogin(client, "alice", "Perm1234!");

        assertEquals("alice", user.getUsername());
        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::pre"), any(byte[].class), any());
        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::post"), any(byte[].class), any());
        // Sign-in issues no tokens in the authorization-code flow: it hands back a code, and the
        // token endpoint mints the tokens later. PreTokenGeneration therefore belongs to redemption,
        // not here; see the hostedAuth tests below.
        verify(lambdaService, never()).invoke(anyString(), eq("arn:aws:lambda:::pretoken"), any(byte[].class), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void preTokenGenerationFiresWhenTheTokenEndpointRedeemsAnAuthorizationCode() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createOAuthClient(pool, List.of("openid", "email"));
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");

        ArgumentCaptor<byte[]> payloadCap = ArgumentCaptor.forClass(byte[].class);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), payloadCap.capture(), any()))
                .thenReturn(ok(Map.of("claimsOverrideDetails", Map.of(
                        "claimsToAddOrOverride", Map.of("tenant", "acme"),
                        "groupOverrideDetails", Map.of("groupsToOverride", List.of("admins"))))));

        Map<String, Object> auth = service.generateAuthResultForHostedAuth(user, pool, client, null,
                List.of("openid", "email"), Instant.now());

        Map<String, Object> event;
        Map<String, Object> idClaims;
        Map<String, Object> accessClaims;
        try {
            event = MAPPER.readValue(payloadCap.getValue(), new TypeReference<>() {});
            idClaims = MAPPER.readValue(decodeJwtPayload((String) auth.get("IdToken")), new TypeReference<>() {});
            accessClaims = MAPPER.readValue(decodeJwtPayload((String) auth.get("AccessToken")), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertEquals("TokenGeneration_HostedAuth", event.get("triggerSource"),
                "AWS uses TokenGeneration_HostedAuth for sign-in through the hosted UI");
        assertEquals(List.of("openid", "email"), ((Map<String, Object>) event.get("request")).get("scopes"),
                "a V2 lambda may branch on the scopes the authorization request asked for");
        assertEquals("acme", idClaims.get("tenant"), "the trigger's claims should reach the ID token");
        assertEquals("acme", accessClaims.get("tenant"), "the trigger's claims should reach the access token");
        assertEquals(List.of("admins"), accessClaims.get("cognito:groups"),
                "groupOverrideDetails should apply on redemption as it does on InitiateAuth");
    }

    /**
     * The authorize endpoint refuses a scope the client may not use, but a client's AllowedOAuthScopes
     * can change before its code is redeemed. A V2 trigger may grant claims or scopes from what it is
     * told was requested, so it must never be told about one the client no longer allows.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aScopeTheClientIsNotAllowedNeverReachesTheTrigger() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createOAuthClient(pool, List.of("openid", "email"));
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        ArgumentCaptor<byte[]> payloadCap = ArgumentCaptor.forClass(byte[].class);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), payloadCap.capture(), any()))
                .thenReturn(ok(Map.of()));

        service.generateAuthResultForHostedAuth(user, pool, client, null,
                List.of("openid", "admin/superuser", "email"), Instant.now());

        Map<String, Object> event;
        try {
            event = MAPPER.readValue(payloadCap.getValue(), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertEquals(List.of("openid", "email"), ((Map<String, Object>) event.get("request")).get("scopes"),
                "an unallowed scope must be dropped, so a trigger cannot grant entitlements from it");
    }

    @Test
    void anOAuthClientWithNoAllowedScopesSendsTheTriggerNone() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createOAuthClient(pool, List.of());
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        ArgumentCaptor<byte[]> payloadCap = ArgumentCaptor.forClass(byte[].class);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), payloadCap.capture(), any()))
                .thenReturn(ok(Map.of()));

        service.generateAuthResultForHostedAuth(user, pool, client, null, List.of("openid"), Instant.now());

        Map<String, Object> event;
        try {
            event = MAPPER.readValue(payloadCap.getValue(), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        @SuppressWarnings("unchecked")
        Object scopes = ((Map<String, Object>) event.get("request")).get("scopes");
        assertEquals(List.of(), scopes, "a client allowed no scopes grants the trigger none");
    }

    /** A refresh of a code grant's refresh token tells a V2 trigger the scopes its access token carries, on both APIs. */
    @Test
    @SuppressWarnings("unchecked")
    void preTokenGenerationForARefreshOfACodeGrantIsToldTheGrantedScopes() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createOAuthClient(pool, List.of("openid", "email"));
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        ArgumentCaptor<byte[]> payloadCap = ArgumentCaptor.forClass(byte[].class);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), payloadCap.capture(), any()))
                .thenReturn(ok(Map.of()));
        String refreshToken = (String) service.generateAuthResultForHostedAuth(user, pool, client, null,
                List.of("openid", "email"), Instant.now()).get("RefreshToken");

        service.getTokensFromRefreshToken(client.getClientId(), refreshToken);
        service.initiateAuth(client.getClientId(), "REFRESH_TOKEN_AUTH", Map.of("REFRESH_TOKEN", refreshToken));

        List<byte[]> payloads = payloadCap.getAllValues();
        for (byte[] payload : payloads.subList(payloads.size() - 2, payloads.size())) {
            Map<String, Object> event = MAPPER.readValue(payload, new TypeReference<>() {});
            assertEquals("TokenGeneration_RefreshTokens", event.get("triggerSource"));
            assertEquals(List.of("openid", "email"), ((Map<String, Object>) event.get("request")).get("scopes"),
                    "a V2 lambda may branch on the scopes of the grant being refreshed");
        }
    }

    /** GetTokensFromRefreshToken hands the request's ClientMetadata to PreTokenGeneration, as REFRESH_TOKEN_AUTH does. */
    @Test
    @SuppressWarnings("unchecked")
    void preTokenGenerationOnGetTokensFromRefreshTokenReceivesClientMetadata() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createOAuthClient(pool, List.of("openid", "email"));
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        ArgumentCaptor<byte[]> payloadCap = ArgumentCaptor.forClass(byte[].class);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), payloadCap.capture(), any()))
                .thenReturn(ok(Map.of()));
        String refreshToken = (String) service.generateAuthResultForHostedAuth(user, pool, client, null,
                List.of("openid", "email"), Instant.now()).get("RefreshToken");
        Map<String, String> metadata = Map.of("refreshKey", "refreshValue", "foo", "bar");

        service.getTokensFromRefreshToken(client.getClientId(), refreshToken, metadata);
        service.getTokensFromRefreshToken(client.getClientId(), refreshToken);

        List<byte[]> payloads = payloadCap.getAllValues();
        Map<String, Object> withMetadata = MAPPER.readValue(payloads.get(payloads.size() - 2),
                new TypeReference<>() {});
        Map<String, Object> withoutMetadata = MAPPER.readValue(payloads.get(payloads.size() - 1),
                new TypeReference<>() {});
        assertEquals("TokenGeneration_RefreshTokens", withMetadata.get("triggerSource"));
        assertEquals(metadata, ((Map<String, Object>) withMetadata.get("request")).get("clientMetadata"));
        assertEquals(Map.of(), ((Map<String, Object>) withoutMetadata.get("request")).get("clientMetadata"),
                "the OAuth refresh_token grant has no ClientMetadata");
    }

    /**
     * The OIDC flow owns {@code nonce}, and AWS lists it among the claims this trigger cannot
     * override or suppress. A trigger that tries must not displace the request's value.
     */
    @Test
    @SuppressWarnings("unchecked")
    void redemptionKeepsTheRequestNonceOverATriggerThatTriesToChangeIt() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createOAuthClient(pool, List.of("openid"));
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("claimsOverrideDetails", Map.of(
                        "claimsToAddOrOverride", Map.of("nonce", "trigger-nonce", "tier", "gold"),
                        "claimsToSuppress", List.of("nonce")))));

        Map<String, Object> auth = service.generateAuthResultForHostedAuth(user, pool, client,
                new CognitoService.ClaimsOverride(Map.of("nonce", "request-nonce"), null, null, null,
                        null, null, null, null, null), List.of("openid"), Instant.now());

        Map<String, Object> idClaims;
        try {
            idClaims = MAPPER.readValue(decodeJwtPayload((String) auth.get("IdToken")), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertEquals("request-nonce", idClaims.get("nonce"),
                "the authorization request's nonce must survive a trigger that overrides or suppresses it");
        assertEquals("gold", idClaims.get("tier"), "the trigger's other claims should still apply");
    }

    @Test
    void redemptionMintsTokensWhenNoPreTokenGenerationTriggerIsConfigured() {
        UserPool pool = createPoolWithLambdaConfig(Map.of());
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createOAuthClient(pool, List.of("openid"));
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");

        Map<String, Object> auth = service.generateAuthResultForHostedAuth(user, pool, client,
                new CognitoService.ClaimsOverride(Map.of("nonce", "request-nonce"), null, null, null,
                        null, null, null, null, null), List.of("openid"), Instant.now());

        assertNotNull(auth.get("IdToken"));
        assertNotNull(auth.get("AccessToken"));
        assertNotNull(auth.get("RefreshToken"));
        Map<String, Object> idClaims;
        try {
            idClaims = MAPPER.readValue(decodeJwtPayload((String) auth.get("IdToken")), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertEquals("request-nonce", idClaims.get("nonce"));
        verify(lambdaService, never()).invoke(anyString(), anyString(), any(byte[].class), any());
    }

    /**
     * AWS grants every scope the client allows to a request that names none, and that grant is what
     * the trigger is told and what the access token carries.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aRequestWithoutScopesIsGrantedEveryAllowedScope() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createOAuthClient(pool, List.of("openid", "email", "aws.cognito.signin.user.admin"));
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        ArgumentCaptor<byte[]> payloadCap = ArgumentCaptor.forClass(byte[].class);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), payloadCap.capture(), any()))
                .thenReturn(ok(Map.of()));

        List<String> granted = CognitoService.grantedScopes(client, List.of());
        Map<String, Object> auth = service.generateAuthResultForHostedAuth(user, pool, client, null, granted,
                Instant.now());

        assertEquals(List.of("openid", "email", "aws.cognito.signin.user.admin"), granted);
        Map<String, Object> event;
        Map<String, Object> accessClaims;
        try {
            event = MAPPER.readValue(payloadCap.getValue(), new TypeReference<>() {});
            accessClaims = MAPPER.readValue(decodeJwtPayload((String) auth.get("AccessToken")), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertEquals(granted, ((Map<String, Object>) event.get("request")).get("scopes"));
        assertEquals(Set.copyOf(granted), Set.of(((String) accessClaims.get("scope")).split(" ")));
        assertNotNull(auth.get("IdToken"));
    }

    /** Redemption issues the code's grant and never widens it, even when that grant is empty. */
    @Test
    void redemptionNeverWidensTheCodesGrant() {
        UserPool pool = createPoolWithLambdaConfig(Map.of());
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createOAuthClient(pool, List.of("openid", "email"));
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");

        Map<String, Object> auth = service.generateAuthResultForHostedAuth(user, pool, client, null, List.of(),
                Instant.now());

        Map<String, Object> accessClaims;
        try {
            accessClaims = MAPPER.readValue(decodeJwtPayload((String) auth.get("AccessToken")), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertFalse(accessClaims.containsKey("scope"), "an empty grant stays empty: " + accessClaims);
        assertFalse(auth.containsKey("IdToken"));
    }

    /** A V2 trigger that suppresses every scope of the grant leaves no scope claim. */
    @Test
    void preTokenGenerationV2SuppressingTheWholeCodeGrantRemovesTheScopeClaim() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createOAuthClient(pool, List.of("openid", "email"));
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("claimsAndScopeOverrideDetails", Map.of(
                        "accessTokenGeneration", Map.of("scopesToSuppress", List.of("email"))))));

        Map<String, Object> auth = service.generateAuthResultForHostedAuth(user, pool, client, null, List.of("email"),
                Instant.now());

        Map<String, Object> accessClaims;
        try {
            accessClaims = MAPPER.readValue(decodeJwtPayload((String) auth.get("AccessToken")), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertFalse(accessClaims.containsKey("scope"), "suppressing the only granted scope leaves none: " + accessClaims);
    }

    /** Only a grant with {@code openid} gets an ID token, and the access token carries just the grant. */
    @Test
    void redemptionWithoutOpenidMintsNoIdToken() {
        UserPool pool = createPoolWithLambdaConfig(Map.of());
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createOAuthClient(pool, List.of("openid", "email"));
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");

        Map<String, Object> auth = service.generateAuthResultForHostedAuth(user, pool, client, null, List.of("email"),
                Instant.now());

        Map<String, Object> accessClaims;
        try {
            accessClaims = MAPPER.readValue(decodeJwtPayload((String) auth.get("AccessToken")), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertEquals("email", accessClaims.get("scope"));
        assertFalse(auth.containsKey("IdToken"), "no openid, no ID token: " + auth.keySet());
        assertNotNull(auth.get("RefreshToken"));
    }

    /** V2 scope changes apply on top of the grant, not on top of a fixed default scope. */
    @Test
    void preTokenGenerationV2ScopeChangesApplyOnTopOfTheCodeGrant() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PreTokenGeneration", "arn:aws:lambda:::pre-token"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createOAuthClient(pool, List.of("openid", "email", "profile"));
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre-token"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("claimsAndScopeOverrideDetails", Map.of(
                        "accessTokenGeneration", Map.of(
                                "scopesToSuppress", List.of("email"),
                                "scopesToAdd", List.of("aws.cognito.signin.user.admin"))))));

        Map<String, Object> auth = service.generateAuthResultForHostedAuth(user, pool, client, null,
                List.of("openid", "email"), Instant.now());

        Map<String, Object> accessClaims;
        try {
            accessClaims = MAPPER.readValue(decodeJwtPayload((String) auth.get("AccessToken")), new TypeReference<>() {});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertEquals(Set.of("openid", "aws.cognito.signin.user.admin"),
                Set.of(((String) accessClaims.get("scope")).split(" ")));
    }

    @Test
    void managedLoginPreAuthenticationErrorBlocksSignIn() {
        UserPool pool = createPoolWithLambdaConfig(Map.of(
                "PreAuthentication", "arn:aws:lambda:::pre",
                "PostAuthentication", "arn:aws:lambda:::post"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre"), any(byte[].class), any()))
                .thenReturn(lambdaError("Unhandled", "Email not verified"));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.authenticateManagedLogin(client, "alice", "Perm1234!"));

        assertEquals("PreAuthentication failed with error Email not verified.", ex.getMessage());
        verify(lambdaService, never()).invoke(anyString(), eq("arn:aws:lambda:::post"), any(byte[].class), any());
    }

    @Test
    void managedLoginMigratesAMissingUser() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("UserMigration", "arn:aws:lambda:::migrate"));
        UserPoolClient client = createClient(pool);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::migrate"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("userAttributes", Map.of("email", "newcomer@example.com"),
                        "finalUserStatus", "CONFIRMED")));

        CognitoUser user = service.authenticateManagedLogin(client, "newcomer", "MyPassword1!");

        assertEquals("newcomer", user.getUsername());
        assertEquals("newcomer@example.com", service.adminGetUser(pool.getId(), "newcomer").getAttributes().get("email"));
    }

    /** Managed login needs neither ALLOW_USER_PASSWORD_AUTH nor a SECRET_HASH for a client with a secret. */
    @Test
    void managedLoginIgnoresExplicitAuthFlowsAndSecretHash() {
        UserPool pool = createPoolWithLambdaConfig(Map.of());
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", true, false, List.of(), List.of(),
                null, List.of(), null, List.of("ALLOW_REFRESH_TOKEN_AUTH"), null, null, List.of(), null, List.of(),
                null, null, null, List.of(), null, null);

        assertThrows(AwsException.class, () -> service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("alice", service.authenticateManagedLogin(client, "alice", "Perm1234!").getUsername());
    }

    @Test
    void managedLoginRefusesAUserWhoMustSetANewPassword() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("PostAuthentication", "arn:aws:lambda:::post"));
        service.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.com"), "Temp1234!");
        UserPoolClient client = createClient(pool);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.authenticateManagedLogin(client, "alice", "Temp1234!"));

        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("must set a new password"), ex.getMessage());
        verify(lambdaService, never()).invoke(anyString(), eq("arn:aws:lambda:::post"), any(byte[].class), any());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"ENABLED", "LEGACY"})
    @SuppressWarnings("unchecked")
    void userMigrationCreatesAndAuthenticatesMissingUser(String prevention) {
        UserPool pool = createPoolWithLambdaConfig(Map.of("UserMigration", "arn:aws:lambda:::migrate"));
        UserPoolClient client = createClient(pool);
        client.setPreventUserExistenceErrors(prevention);

        Map<String, Object> migrationResp = Map.of(
                "userAttributes", Map.of(
                        "email", "newcomer@example.com",
                        "email_verified", "true"),
                "finalUserStatus", "CONFIRMED",
                "messageAction", "SUPPRESS");
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::migrate"), any(byte[].class), any()))
                .thenReturn(ok(migrationResp));

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "newcomer", "PASSWORD", "MyPassword1!"));

        Map<String, Object> auth = (Map<String, Object>) result.get("AuthenticationResult");
        assertNotNull(auth, "Migrated user should authenticate successfully");
        assertNotNull(auth.get("AccessToken"));

        CognitoUser user = service.adminGetUser(pool.getId(), "newcomer");
        assertEquals("newcomer@example.com", user.getAttributes().get("email"));
        assertEquals("CONFIRMED", user.getUserStatus());
        assertTrue(user.isEnabled());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"ENABLED", "LEGACY"})
    void userMigrationLambdaErrorHonorsUserExistenceErrorSetting(String prevention) {
        UserPool pool = createPoolWithLambdaConfig(Map.of("UserMigration", "arn:aws:lambda:::migrate"));
        UserPoolClient client = createClient(pool);
        client.setPreventUserExistenceErrors(prevention);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::migrate"), any(byte[].class), any()))
                .thenReturn(lambdaError("Unhandled"));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "ghost", "PASSWORD", "x")));
        boolean hidden = "ENABLED".equals(prevention);
        assertEquals(hidden ? "NotAuthorizedException" : "UserNotFoundException", ex.getErrorCode());
        assertEquals(hidden ? "Incorrect username or password." : "User does not exist.", ex.getMessage());
    }

    @Test
    void userMigrationNotInvokedWhenUserAlreadyExists() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("UserMigration", "arn:aws:lambda:::migrate"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));

        verify(lambdaService, never())
                .invoke(anyString(), eq("arn:aws:lambda:::migrate"), any(byte[].class), any());
    }

    // =========================================================================
    // CUSTOM_AUTH triggers (already covered indirectly; check triggerSource wiring)
    // =========================================================================

    @Test
    void customPasswordChallengeRequiresTotpBeforeIssuingTokens() {
        UserPool pool = createPoolWithLambdaConfig(Map.of(
                "DefineAuthChallenge", "arn:aws:lambda:::define",
                "CreateAuthChallenge", "arn:aws:lambda:::create"));
        seedUser(pool, "alice", "Perm1234!");
        service.setUserPoolMfaConfig(pool.getId(), "ON", true, false);
        UserPoolClient client = createClient(pool);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("challengeName", "PASSWORD_VERIFIER")))
                .thenReturn(ok(Map.of("issueTokens", true)));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::create"), any(byte[].class), any()))
                .thenReturn(ok(Map.of()));

        Map<String, Object> started = service.initiateAuth(client.getClientId(), "CUSTOM_AUTH",
                Map.of("USERNAME", "alice"));
        assertEquals("PASSWORD_VERIFIER", started.get("ChallengeName"));
        Map<String, Object> completed = service.respondToAuthChallenge(client.getClientId(),
                "PASSWORD_VERIFIER", (String) started.get("Session"),
                Map.of("USERNAME", "alice", "ANSWER", "Perm1234!"));
        assertEquals("MFA_SETUP", completed.get("ChallengeName"));
        assertFalse(completed.containsKey("AuthenticationResult"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void customAuthInvokesDefineAndCreateChallengeTriggers() {
        UserPool pool = createPoolWithLambdaConfig(Map.of(
                "DefineAuthChallenge", "arn:aws:lambda:::define",
                "CreateAuthChallenge", "arn:aws:lambda:::create"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("challengeName", "CUSTOM_CHALLENGE")));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::create"), any(byte[].class), any()))
                .thenReturn(ok(Map.of(
                        "publicChallengeParameters", Map.of("question", "favourite-colour"),
                        "privateChallengeParameters", Map.of("answer", "blue"),
                        "challengeMetadata", "QA-V1")));

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "CUSTOM_AUTH",
                Map.of("USERNAME", "alice"));

        assertEquals("CUSTOM_CHALLENGE", result.get("ChallengeName"));
        Map<String, String> params = (Map<String, String>) result.get("ChallengeParameters");
        assertEquals("favourite-colour", params.get("question"),
                "publicChallengeParameters from CreateAuthChallenge should appear in ChallengeParameters");
        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class), any());
        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::create"), any(byte[].class), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void verifyAuthChallengeLambdaDecidesCorrectness() throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of(
                "DefineAuthChallenge", "arn:aws:lambda:::define",
                        "CreateAuthChallenge", "arn:aws:lambda:::create",
                                "VerifyAuthChallengeResponse", "arn:aws:lambda:::verify"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        // First Define call (initiation): present a challenge
        // Second Define call (after verify): issue tokens
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("challengeName", "CUSTOM_CHALLENGE")))
                .thenReturn(ok(Map.of("issueTokens", true)));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::create"), any(byte[].class),
                        any())).thenReturn(
                                        ok(Map.of("publicChallengeParameters",
                                                        Map.of("question", "favourite-colour"),
                                                        "privateChallengeParameters",
                                                        Map.of("answer", "blue"), "challengeMetadata", "QA-V1")));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::verify"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("answerCorrect", true)));

        Map<String, Object> initResult = service.initiateAuth(client.getClientId(), "CUSTOM_AUTH",
                Map.of("USERNAME", "alice"));
        String session = (String) initResult.get("Session");

        Map<String, Object> tokens = service.respondToAuthChallenge(client.getClientId(),
                "CUSTOM_CHALLENGE", session,
                Map.of("USERNAME", "alice", "ANSWER", "anything"));

        assertNotNull(((Map<String, Object>) tokens.get("AuthenticationResult")).get("AccessToken"));
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::verify"), payload.capture(), any());
        assertEquals("blue", MAPPER.readTree(payload.getValue()).path("request")
                .path("privateChallengeParameters").path("answer").asString());
        verify(lambdaService, times(2)).invoke(anyString(), eq("arn:aws:lambda:::define"), payload.capture(), any());
        assertEquals("QA-V1", MAPPER.readTree(payload.getValue()).path("request")
                .path("session").get(0).path("challengeMetadata").asString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("unchecked")
    void aChallengeDefineAuthChallengeNamesIsAnsweredAsCustomChallenge(boolean admin) throws Exception {
        UserPool pool = createPoolWithLambdaConfig(Map.of(
                "DefineAuthChallenge", "arn:aws:lambda:::define",
                "CreateAuthChallenge", "arn:aws:lambda:::create",
                "VerifyAuthChallengeResponse", "arn:aws:lambda:::verify"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("challengeName", "MY_CHALLENGE")))
                .thenReturn(ok(Map.of("challengeName", "MY_CHALLENGE")))
                .thenReturn(ok(Map.of("issueTokens", true)));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::create"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("publicChallengeParameters", Map.of("question", "q"),
                        "privateChallengeParameters", Map.of("answer", "ok"))));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::verify"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("answerCorrect", false)))
                .thenReturn(ok(Map.of("answerCorrect", true)));
        Map<String, Object> init = admin
                ? service.adminInitiateAuth(pool.getId(), client.getClientId(), "CUSTOM_AUTH",
                        Map.of("USERNAME", "alice"))
                : service.initiateAuth(client.getClientId(), "CUSTOM_AUTH", Map.of("USERNAME", "alice"));
        assertEquals("MY_CHALLENGE", init.get("ChallengeName"));

        Map<String, Object> retry = respondToCustomChallenge(pool, client, admin, (String) init.get("Session"), "no");
        assertEquals("MY_CHALLENGE", retry.get("ChallengeName"));
        Map<String, Object> tokens = respondToCustomChallenge(pool, client, admin, (String) retry.get("Session"), "ok");

        assertNotNull(((Map<String, Object>) tokens.get("AuthenticationResult")).get("AccessToken"));
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService, times(3)).invoke(anyString(), eq("arn:aws:lambda:::define"), payload.capture(), any());
        JsonNode session = MAPPER.readTree(payload.getValue()).path("request").path("session");
        assertEquals("MY_CHALLENGE", session.get(0).path("challengeName").asString());
        assertFalse(session.get(0).path("challengeResult").asBoolean());
        assertEquals("MY_CHALLENGE", session.get(1).path("challengeName").asString());
        assertTrue(session.get(1).path("challengeResult").asBoolean());
    }

    private Map<String, Object> respondToCustomChallenge(UserPool pool, UserPoolClient client, boolean admin,
                                                         String session, String answer) {
        Map<String, String> responses = Map.of("USERNAME", "alice", "ANSWER", answer);
        return admin
                ? service.adminRespondToAuthChallenge(pool.getId(), client.getClientId(), "CUSTOM_CHALLENGE",
                        session, responses)
                : service.respondToAuthChallenge(client.getClientId(), "CUSTOM_CHALLENGE", session, responses);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void customAuthWithoutCreateMatchesNoOpCreate(boolean configureCreate) throws Exception {
        Map<String, Object> config = new HashMap<>(Map.of(
                "DefineAuthChallenge", "arn:aws:lambda:::define",
                "VerifyAuthChallengeResponse", "arn:aws:lambda:::verify"));
        if (configureCreate) {
            config.put("CreateAuthChallenge", "arn:aws:lambda:::create");
            when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::create"), any(byte[].class), any()))
                    .thenReturn(ok(Map.of()));
        }
        UserPool pool = createPoolWithLambdaConfig(config);
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("challengeName", "CUSTOM_CHALLENGE")))
                .thenReturn(ok(Map.of("issueTokens", true)));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::verify"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("answerCorrect", true)));

        Map<String, Object> started = service.initiateAuth(client.getClientId(), "CUSTOM_AUTH",
                Map.of("USERNAME", "alice"));
        assertEquals("CUSTOM_CHALLENGE", started.get("ChallengeName"));
        assertEquals(Map.of("USERNAME", "alice"), started.get("ChallengeParameters"));
        assertFalse(((String) started.get("Session")).isBlank());
        Map<String, Object> completed = service.respondToAuthChallenge(client.getClientId(),
                "CUSTOM_CHALLENGE", (String) started.get("Session"), Map.of("USERNAME", "alice", "ANSWER", "blue"));
        assertTrue(completed.containsKey("AuthenticationResult"));
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invoke(anyString(), eq("arn:aws:lambda:::verify"), payload.capture(), any());
        JsonNode request = MAPPER.readTree(payload.getValue()).path("request");
        assertEquals("blue", request.path("challengeAnswer").asString());
        assertEquals(MAPPER.createObjectNode(), request.path("privateChallengeParameters"));
        verify(lambdaService, times(configureCreate ? 1 : 0))
                .invoke(anyString(), eq("arn:aws:lambda:::create"), any(byte[].class), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"lambdaError", "malformed", "invocation"})
    void configuredCreateAuthChallengeFailuresRemainErrors(String failure) {
        UserPool pool = createPoolWithLambdaConfig(Map.of(
                "DefineAuthChallenge", "arn:aws:lambda:::define",
                "CreateAuthChallenge", "arn:aws:lambda:::create"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("challengeName", "CUSTOM_CHALLENGE")));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::create"), any(byte[].class), any()))
                .thenAnswer(invocation -> switch (failure) {
                    case "lambdaError" -> lambdaError("Unhandled");
                    case "malformed" -> rawPayload("{\"response\":\"invalid\"}");
                    default -> throw new IllegalStateException("invocation failed");
                });
        AwsException error = assertThrows(AwsException.class, () -> service.initiateAuth(
                client.getClientId(), "CUSTOM_AUTH", Map.of("USERNAME", "alice")));
        assertEquals(switch (failure) {
            case "lambdaError" -> "UserLambdaValidationException";
            case "malformed" -> "InvalidLambdaResponseException";
            default -> "UnexpectedLambdaException";
        }, error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"issueTokens", "failAuthentication", "missingDefine", "missingVerify"})
    void customAuthWithoutCreateRetainsRequiredDecisions(String decision) {
        UserPool pool = createPoolWithLambdaConfig("missingDefine".equals(decision)
                ? Map.of() : Map.of("DefineAuthChallenge", "arn:aws:lambda:::define"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);
        if (!"missingDefine".equals(decision)) {
            when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class), any()))
                    .thenReturn(ok("missingVerify".equals(decision)
                            ? Map.of("challengeName", "CUSTOM_CHALLENGE") : Map.of(decision, true)))
                    .thenReturn(ok(Map.of("issueTokens", true)));
        }
        if ("issueTokens".equals(decision)) {
            assertTrue(service.initiateAuth(client.getClientId(), "CUSTOM_AUTH", Map.of("USERNAME", "alice"))
                    .containsKey("AuthenticationResult"));
        } else if ("missingVerify".equals(decision)) {
            Map<String, Object> started = service.initiateAuth(client.getClientId(), "CUSTOM_AUTH",
                    Map.of("USERNAME", "alice"));
            AwsException error = assertThrows(AwsException.class, () -> service.respondToAuthChallenge(
                    client.getClientId(), "CUSTOM_CHALLENGE", (String) started.get("Session"),
                    Map.of("USERNAME", "alice", "ANSWER", "blue")));
            assertEquals("InvalidUserPoolConfigurationException", error.getErrorCode());
            verify(lambdaService, times(1)).invoke(anyString(), eq("arn:aws:lambda:::define"),
                    any(byte[].class), any());
        } else {
            AwsException error = assertThrows(AwsException.class, () -> service.initiateAuth(
                    client.getClientId(), "CUSTOM_AUTH", Map.of("USERNAME", "alice")));
            assertEquals("missingDefine".equals(decision)
                    ? "InvalidUserPoolConfigurationException" : "NotAuthorizedException", error.getErrorCode());
        }
    }

    private CognitoService serviceWithClock(MutableClock clock) {
        return new CognitoService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                "http://localhost:4566", "cloudfront.net", regionResolver, lambdaService, mock(AcmService.class),
                null, null, mock(TlsCertificateManager.class), clock);
    }

    private UserPoolClient customAuthClient(CognitoService clockedService) {
        Map<String, Object> req = new HashMap<>();
        req.put("PoolName", "trigger-pool");
        req.put("LambdaConfig", Map.of(
                "DefineAuthChallenge", "arn:aws:lambda:::define",
                "CreateAuthChallenge", "arn:aws:lambda:::create",
                "VerifyAuthChallengeResponse", "arn:aws:lambda:::verify"));
        UserPool pool = clockedService.createUserPool(req, "us-east-1");
        clockedService.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.com"), null);
        clockedService.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);
        return clockedService.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of(),
                null, List.of(), null, AUTH_FLOWS, null, null, List.of(), null, List.of(), null,
                null, null, List.of(), null, null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void customAuthSessionValidityStartsWhenTheSessionIsIssued() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPoolClient client = customAuthClient(clockedService);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("challengeName", "CUSTOM_CHALLENGE")))
                .thenReturn(ok(Map.of("issueTokens", true)));
        // A slow CreateAuthChallenge trigger: two minutes pass before the session is handed out.
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::create"), any(byte[].class), any()))
                .thenAnswer(invocation -> {
                    clock.advance(Duration.ofMinutes(2));
                    return ok(Map.of("privateChallengeParameters", Map.of("answer", "blue")));
                });
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::verify"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("answerCorrect", true)));

        String session = (String) clockedService.initiateAuth(client.getClientId(), "CUSTOM_AUTH",
                Map.of("USERNAME", "alice")).get("Session");
        clock.advance(Duration.ofMinutes(2));

        Map<String, Object> tokens = clockedService.respondToAuthChallenge(client.getClientId(),
                "CUSTOM_CHALLENGE", session, Map.of("USERNAME", "alice", "ANSWER", "blue"));

        assertNotNull(((Map<String, Object>) tokens.get("AuthenticationResult")).get("AccessToken"));
    }

    @Test
    void customAuthSessionExpiresThreeMinutesAfterItIsIssued() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPoolClient client = customAuthClient(clockedService);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("challengeName", "CUSTOM_CHALLENGE")));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::create"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("privateChallengeParameters", Map.of("answer", "blue"))));

        String session = (String) clockedService.initiateAuth(client.getClientId(), "CUSTOM_AUTH",
                Map.of("USERNAME", "alice")).get("Session");
        clock.advance(Duration.ofMinutes(client.getAuthSessionValidity()).plusSeconds(1));

        AwsException ex = assertThrows(AwsException.class, () ->
                clockedService.respondToAuthChallenge(client.getClientId(), "CUSTOM_CHALLENGE", session,
                        Map.of("USERNAME", "alice", "ANSWER", "blue")));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertEquals("Invalid session for the user, session is expired.", ex.getMessage());
        verify(lambdaService, never()).invoke(anyString(), eq("arn:aws:lambda:::verify"), any(byte[].class), any());
    }

    @Test
    void customAuthSessionUsesConfiguredClientValidityAcrossOtherClientInitiation() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPoolClient longClient = customAuthClient(clockedService);
        longClient.setAuthSessionValidity(10);
        UserPoolClient shortClient = clockedService.createUserPoolClient(
                longClient.getUserPoolId(), "short", false, false, List.of(), List.of(),
                null, List.of(), null, AUTH_FLOWS, null, null, List.of(), null, List.of(), null,
                null, null, List.of(), null, null);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("challengeName", "CUSTOM_CHALLENGE")))
                .thenReturn(ok(Map.of("challengeName", "CUSTOM_CHALLENGE")))
                .thenReturn(ok(Map.of("issueTokens", true)))
                .thenReturn(ok(Map.of("challengeName", "CUSTOM_CHALLENGE")));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::create"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("privateChallengeParameters", Map.of("answer", "blue"))));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::verify"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("answerCorrect", true)));

        String longSession = (String) clockedService.initiateAuth(longClient.getClientId(), "CUSTOM_AUTH",
                Map.of("USERNAME", "alice")).get("Session");
        clock.advance(Duration.ofMinutes(4));
        clockedService.initiateAuth(shortClient.getClientId(), "CUSTOM_AUTH", Map.of("USERNAME", "alice"));

        Map<String, Object> result = clockedService.respondToAuthChallenge(longClient.getClientId(),
                "CUSTOM_CHALLENGE", longSession, Map.of("USERNAME", "alice", "ANSWER", "blue"));
        assertNotNull(result.get("AuthenticationResult"));

        String expiringSession = (String) clockedService.initiateAuth(longClient.getClientId(), "CUSTOM_AUTH",
                Map.of("USERNAME", "alice")).get("Session");
        clock.advance(Duration.ofMinutes(longClient.getAuthSessionValidity()).plusSeconds(1));
        AwsException expired = assertThrows(AwsException.class, () -> clockedService.respondToAuthChallenge(
                longClient.getClientId(), "CUSTOM_CHALLENGE", expiringSession,
                Map.of("USERNAME", "alice", "ANSWER", "blue")));
        assertEquals("Invalid session for the user, session is expired.", expired.getMessage());
    }

    @Test
    void customAuthDoesNotIssueTokensWhenVerifyAuthChallengeTriggerErrors() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("DefineAuthChallenge",
                        "arn:aws:lambda:::define", "CreateAuthChallenge",
                        "arn:aws:lambda:::create", "VerifyAuthChallengeResponse",
                        "arn:aws:lambda:::verify"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        // First Define call presents a challenge. If the flow incorrectly falls back after
        // verify trigger failure, the second Define call will issue tokens and this test will
        // fail.
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class),
                        any())).thenReturn(ok(Map.of("challengeName", "CUSTOM_CHALLENGE")))
                                        .thenReturn(ok(Map.of("issueTokens", true)));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::create"), any(byte[].class),
                        any())).thenReturn(
                                        ok(Map.of("publicChallengeParameters",
                                                        Map.of("question", "favourite-colour"),
                                                        "privateChallengeParameters",
                                                        Map.of("answer", "blue"))));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::verify"), any(byte[].class),
                        any())).thenReturn(lambdaError("Unhandled"));

        Map<String, Object> initResult = service.initiateAuth(client.getClientId(),
                        "CUSTOM_AUTH", Map.of("USERNAME", "alice"));
        String session = (String) initResult.get("Session");

        AwsException ex = assertThrows(AwsException.class,
                        () -> service.respondToAuthChallenge(client.getClientId(),
                                        "CUSTOM_CHALLENGE", session,
                                        Map.of("USERNAME", "alice", "ANSWER", "anything")));

        assertEquals("UserLambdaValidationException", ex.getErrorCode());
        assertEquals("VerifyAuthChallengeResponse failed with error Unhandled", ex.getMessage());
    }

    @Test
    void customAuthFailsWhenTriggerReturnsNonObjectResponse() {
        UserPool pool = createPoolWithLambdaConfig(Map.of("DefineAuthChallenge", "arn:aws:lambda:::define"));
        seedUser(pool, "alice", "Perm1234!");
        UserPoolClient client = createClient(pool);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class),
                        any())).thenReturn(rawPayload("{\"response\":\"not-an-object\"}"));

        AwsException ex = assertThrows(AwsException.class,
                        () -> service.initiateAuth(client.getClientId(),
                                        "CUSTOM_AUTH", Map.of("USERNAME", "alice")));

        assertEquals("InvalidLambdaResponseException", ex.getErrorCode());
        assertEquals("DefineAuthChallenge trigger failed: DefineAuthChallenge trigger returned a non-object response",
                        ex.getMessage());
    }

    // =========================================================================
    // UsernameAttributes=email: triggers receive the canonical UUID as event.userName
    // =========================================================================

    private UserPool createEmailAliasPoolWithLambdaConfig(Map<String, Object> lambdaConfig) {
        Map<String, Object> req = new HashMap<>();
        req.put("PoolName", "alias-trigger-pool");
        req.put("UsernameAttributes", List.of("email"));
        req.put("LambdaConfig", lambdaConfig);
        return service.createUserPool(req, "us-east-1");
    }

    @Test
    void aliasPoolTriggerReceivesUuidUserNameAndEmailAttribute() throws Exception {
        UserPool pool = createEmailAliasPoolWithLambdaConfig(
                Map.of("PreAuthentication", "arn:aws:lambda:::pre"));
        UserPoolClient client = createClient(pool);

        // Alias pool: the supplied value is the email; canonical username is a minted UUID == sub.
        CognitoUser user = service.adminCreateUser(pool.getId(), "person@example.com",
                Map.of("email", "person@example.com"), null);
        service.adminSetUserPassword(pool.getId(), "person@example.com", "Perm1234!", true);
        String uuid = user.getUsername();

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::pre"), any(byte[].class), any()))
                .thenReturn(ok(Map.of()));

        // Sign in with the email alias.
        service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "person@example.com", "PASSWORD", "Perm1234!"));

        ArgumentCaptor<byte[]> payloadCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService, atLeastOnce())
                .invoke(anyString(), eq("arn:aws:lambda:::pre"), payloadCaptor.capture(), any());

        Map<String, Object> event = MAPPER.readValue(payloadCaptor.getValue(), new TypeReference<>() {});
        assertEquals(uuid, event.get("userName"), "trigger event.userName must be the canonical UUID");
        assertNotEquals("person@example.com", event.get("userName"));

        @SuppressWarnings("unchecked")
        Map<String, Object> request = (Map<String, Object>) event.get("request");
        @SuppressWarnings("unchecked")
        Map<String, Object> userAttributes = (Map<String, Object>) request.get("userAttributes");
        assertEquals("person@example.com", userAttributes.get("email"),
                "trigger event.request.userAttributes.email must be the sign-in email");
        assertEquals(uuid, userAttributes.get("sub"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aliasPoolCustomAuthEchoesUuidUsernameAndValidatesSecretHashAgainstSentValue() {
        Map<String, Object> req = new HashMap<>();
        req.put("PoolName", "alias-custom-pool");
        req.put("UsernameAttributes", List.of("email"));
        req.put("LambdaConfig", Map.of(
                "DefineAuthChallenge", "arn:aws:lambda:::define",
                "CreateAuthChallenge", "arn:aws:lambda:::create",
                "VerifyAuthChallengeResponse", "arn:aws:lambda:::verify"));
        UserPool pool = service.createUserPool(req, "us-east-1");
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", true, false, List.of(), List.of());
        String secret = client.getClientSecret();
        assertNotNull(secret);

        CognitoUser user = service.adminCreateUser(pool.getId(), "custom@example.com",
                Map.of("email", "custom@example.com"), null);
        service.adminSetUserPassword(pool.getId(), "custom@example.com", "Perm1234!", true);
        String uuid = user.getUsername();

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("challengeName", "CUSTOM_CHALLENGE")))
                .thenReturn(ok(Map.of("issueTokens", true)));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::create"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("publicChallengeParameters", Map.of("question", "q"),
                        "privateChallengeParameters", Map.of("answer", "blue"))));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::verify"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("answerCorrect", true)));

        // Round 1: sign in with the email alias.
        Map<String, Object> init = service.initiateAuth(client.getClientId(), "CUSTOM_AUTH",
                Map.of("USERNAME", "custom@example.com"));
        Map<String, String> challengeParams = (Map<String, String>) init.get("ChallengeParameters");
        // ChallengeParameters.USERNAME must echo the canonical UUID (as real AWS does), not the email.
        assertEquals(uuid, challengeParams.get("USERNAME"));
        assertNotEquals("custom@example.com", challengeParams.get("USERNAME"));
        String session = (String) init.get("Session");

        // Round 2 with USERNAME=UUID but SECRET_HASH computed over the email -> rejected
        // (SECRET_HASH is validated against the sent USERNAME).
        AwsException ex = assertThrows(AwsException.class, () ->
                service.respondToAuthChallenge(client.getClientId(), "CUSTOM_CHALLENGE", session,
                        Map.of("USERNAME", uuid, "ANSWER", "blue",
                                "SECRET_HASH", secretHash(client.getClientId(), secret, "custom@example.com"))));
        assertEquals("NotAuthorizedException", ex.getErrorCode());

        // Round 2 with USERNAME=UUID and a matching SECRET_HASH over the UUID -> tokens issued.
        Map<String, Object> tokens = service.respondToAuthChallenge(client.getClientId(),
                "CUSTOM_CHALLENGE", session,
                Map.of("USERNAME", uuid, "ANSWER", "blue",
                        "SECRET_HASH", secretHash(client.getClientId(), secret, uuid)));
        assertNotNull(((Map<String, Object>) tokens.get("AuthenticationResult")).get("AccessToken"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void customAuthRejectsChallengeResponseUsernameThatIsNotTheSessionUser() {
        Map<String, Object> req = new HashMap<>();
        req.put("PoolName", "alias-custom-binding-pool");
        req.put("UsernameAttributes", List.of("email"));
        req.put("LambdaConfig", Map.of(
                "DefineAuthChallenge", "arn:aws:lambda:::define",
                "CreateAuthChallenge", "arn:aws:lambda:::create",
                "VerifyAuthChallengeResponse", "arn:aws:lambda:::verify"));
        UserPool pool = service.createUserPool(req, "us-east-1");
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", true, false, List.of(), List.of());
        String secret = client.getClientSecret();
        assertNotNull(secret);

        service.adminCreateUser(pool.getId(), "victim@example.com",
                Map.of("email", "victim@example.com"), null);
        CognitoUser other = service.adminCreateUser(pool.getId(), "other@example.com",
                Map.of("email", "other@example.com"), null);

        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::define"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("challengeName", "CUSTOM_CHALLENGE")))
                .thenReturn(ok(Map.of("issueTokens", true)));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::create"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("publicChallengeParameters", Map.of("question", "q"),
                        "privateChallengeParameters", Map.of("answer", "blue"))));
        when(lambdaService.invoke(anyString(), eq("arn:aws:lambda:::verify"), any(byte[].class), any()))
                .thenReturn(ok(Map.of("answerCorrect", true)));

        Map<String, Object> init = service.initiateAuth(client.getClientId(), "CUSTOM_AUTH",
                Map.of("USERNAME", "victim@example.com"));
        String session = (String) init.get("Session");

        // A SECRET_HASH that is valid for a *different* user must not satisfy the challenge:
        // the sent USERNAME has to resolve to the session's user, as it does in real Cognito.
        AwsException ex = assertThrows(AwsException.class, () ->
                service.respondToAuthChallenge(client.getClientId(), "CUSTOM_CHALLENGE", session,
                        Map.of("USERNAME", other.getUsername(), "ANSWER", "blue",
                                "SECRET_HASH", secretHash(client.getClientId(), secret, other.getUsername()))));
        assertEquals("NotAuthorizedException", ex.getErrorCode());

        // The session user's own email alias still resolves to the session user, so it is accepted
        // even though the session was keyed off the canonical UUID.
        Map<String, Object> tokens = service.respondToAuthChallenge(client.getClientId(),
                "CUSTOM_CHALLENGE", session,
                Map.of("USERNAME", "victim@example.com", "ANSWER", "blue",
                        "SECRET_HASH", secretHash(client.getClientId(), secret, "victim@example.com")));
        assertNotNull(((Map<String, Object>) tokens.get("AuthenticationResult")).get("AccessToken"));
    }

    // =========================================================================
    // CustomMessage
    // =========================================================================

    private static final String CUSTOM_MESSAGE = "arn:aws:lambda:::custom-message";

    /** A service that delivers through {@code ses} and issues {@code code} for every {@code purpose} code. */
    private CognitoService customMessageService(SesService ses, VerificationCode.Purpose purpose, String code) {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        if (purpose != null) {
            when(verificationCodeService.issue(any(), any(), eq(purpose), any())).thenReturn(code);
            when(verificationCodeService.issueTracked(any(), any(), eq(purpose), any()))
                    .thenReturn(new VerificationCodeService.IssuedCode(code, "test-hash"));
        }
        return createServiceWithMessaging(ses, mock(SnsService.class), verificationCodeService);
    }

    /** A pool with {@code settings} whose CustomMessage trigger is {@link #CUSTOM_MESSAGE}. */
    private static UserPool customMessagePool(CognitoService svc, Map<String, Object> settings) {
        Map<String, Object> request = new HashMap<>(settings);
        request.put("PoolName", "trigger-pool");
        request.put("LambdaConfig", Map.of("CustomMessage", CUSTOM_MESSAGE));
        return svc.createUserPool(request, "us-east-1");
    }

    private static UserPoolClient customMessageClient(CognitoService svc, UserPool pool) {
        return svc.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of(),
                null, List.of(), null, AUTH_FLOWS, null, null, List.of(), null, List.of(), null,
                null, null, List.of(), null, null);
    }

    /** Signs in a confirmed user {@code spike} with a verified email and a name; returns the access token. */
    @SuppressWarnings("unchecked")
    private static String customMessageUser(CognitoService svc, UserPool pool, UserPoolClient client) {
        svc.adminCreateUser(pool.getId(), "spike",
                Map.of("email", "spike@example.com", "email_verified", "true", "name", "Spike"), null);
        svc.adminSetUserPassword(pool.getId(), "spike", "Spike@Test1", true);
        Map<String, Object> result = svc.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "spike", "PASSWORD", "Spike@Test1"));
        return (String) ((Map<String, Object>) result.get("AuthenticationResult")).get("AccessToken");
    }

    /** Issues 777888 for an email's verification and 555666 for a phone number's. */
    private static VerificationCodeService attributeCodes() {
        VerificationCodeService codes = inlineMock(VerificationCodeService.class);
        when(codes.issue(any(), any(), eq(VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION), any()))
                .thenReturn("777888");
        when(codes.issueTracked(any(), any(), eq(VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION), any()))
                .thenReturn(new VerificationCodeService.IssuedCode("777888", "email-hash"));
        when(codes.issue(any(), any(), eq(VerificationCode.Purpose.PHONE_ATTRIBUTE_VERIFICATION), any()))
                .thenReturn("555666");
        when(codes.issueTracked(any(), any(), eq(VerificationCode.Purpose.PHONE_ATTRIBUTE_VERIFICATION), any()))
                .thenReturn(new VerificationCodeService.IssuedCode("555666", "phone-hash"));
        return codes;
    }

    /** A new email, then a phone number: two codes, the email's issued first. */
    private static Map<String, String> newEmailAndPhoneNumber() {
        Map<String, String> attributes = new LinkedHashMap<>();
        attributes.put("email", "spike@example.org");
        attributes.put("phone_number", "+12025550123");
        return attributes;
    }

    /** The email first, so a code sent as soon as the email is read would miss the name. */
    private static Map<String, String> newEmailAndName() {
        Map<String, String> attributes = new LinkedHashMap<>();
        attributes.put("email", "spike@example.org");
        attributes.put("name", "Renamed");
        return attributes;
    }

    /** Answers the CustomMessage function with {@code response} and captures the events it is sent. */
    private ArgumentCaptor<byte[]> customMessageAnswers(Map<String, Object> response) {
        ArgumentCaptor<byte[]> events = ArgumentCaptor.forClass(byte[].class);
        when(lambdaService.invoke(anyString(), eq(CUSTOM_MESSAGE), events.capture(),
                eq(InvocationType.RequestResponse))).thenReturn(ok(response));
        return events;
    }

    @Test
    void customMessageOverridesSignUpVerificationEmail() {
        SesService ses = mock(SesService.class);
        CognitoService svc = customMessageService(ses, VerificationCode.Purpose.SIGNUP_CONFIRMATION, "246962");
        UserPoolClient client = customMessageClient(svc,
                customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email"))));
        customMessageAnswers(Map.of(
                "emailSubject", "TRIGGER-FIRED",
                "emailMessage", "TRIGGER-FIRED code={####}"));

        svc.signUp(client.getClientId(), "spike", "Spike@Test1", Map.of("email", "spike@example.com"), Map.of(), Map.of());

        assertVerificationEmail(ses, "spike@example.com", "TRIGGER-FIRED", "TRIGGER-FIRED code=246962");
    }

    @Test
    @SuppressWarnings("unchecked")
    void customMessageSignUpTriggerReceivesCodeParameterAndNullUsername() throws Exception {
        CognitoService svc = customMessageService(mock(SesService.class),
                VerificationCode.Purpose.SIGNUP_CONFIRMATION, "246962");
        UserPoolClient client = customMessageClient(svc,
                customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email"))));
        ArgumentCaptor<byte[]> events = customMessageAnswers(Map.of());

        svc.signUp(client.getClientId(), "spike", "Spike@Test1", Map.of("email", "spike@example.com"), Map.of(), Map.of());

        Map<String, Object> event = MAPPER.readValue(events.getValue(), new TypeReference<>() {});
        assertEquals("CustomMessage_SignUp", event.get("triggerSource"));
        Map<String, Object> request = (Map<String, Object>) event.get("request");
        assertEquals("{####}", request.get("codeParameter"));
        assertCustomMessageShape(events.getValue(), "UNCONFIRMED", null);
    }

    @Test
    void customMessageSignUpTriggerCarriesClientMetadata() throws Exception {
        CognitoService svc = customMessageService(mock(SesService.class),
                VerificationCode.Purpose.SIGNUP_CONFIRMATION, "246962");
        UserPoolClient client = customMessageClient(svc,
                customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email"))));
        ArgumentCaptor<byte[]> events = customMessageAnswers(Map.of());

        svc.signUp(client.getClientId(), "spike", "Spike@Test1", Map.of("email", "spike@example.com"),
                Map.of(), Map.of("source", "signup-form"));

        JsonNode event = MAPPER.readTree(events.getValue());
        assertEquals("CustomMessage_SignUp", event.path("triggerSource").asString());
        assertEquals("signup-form", event.path("request").path("clientMetadata").path("source").asString());
    }

    @Test
    void customMessageLambdaErrorFallsBackToDefaultSignUpMessage() {
        SesService ses = mock(SesService.class);
        CognitoService svc = customMessageService(ses, VerificationCode.Purpose.SIGNUP_CONFIRMATION, "246962");
        UserPoolClient client = customMessageClient(svc,
                customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email"))));
        when(lambdaService.invoke(anyString(), eq(CUSTOM_MESSAGE), any(byte[].class), any()))
                .thenReturn(lambdaError("Unhandled"));

        // SignUp must still succeed and deliver the default message when CustomMessage errors.
        svc.signUp(client.getClientId(), "spike", "Spike@Test1", Map.of("email", "spike@example.com"), Map.of(), Map.of());

        assertVerificationEmail(ses, "spike@example.com", "Your verification code",
                "Your verification code is 246962.");
    }

    @Test
    void customMessageEchoKeepsTheDefaultSignUpMessage() throws Exception {
        SesService ses = mock(SesService.class);
        CognitoService svc = customMessageService(ses, VerificationCode.Purpose.SIGNUP_CONFIRMATION, "246962");
        UserPoolClient client = customMessageClient(svc,
                customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email"))));
        when(lambdaService.invoke(anyString(), eq(CUSTOM_MESSAGE), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    byte[] payload = invocation.getArgument(2);
                    assertCustomMessageShape(payload, "UNCONFIRMED", null);
                    return new InvokeResult(200, null, payload, null, "req-id");
                });

        svc.signUp(client.getClientId(), "spike", "Spike@Test1", Map.of("email", "spike@example.com"), Map.of(), Map.of());

        assertVerificationEmail(ses, "spike@example.com", "Your verification code",
                "Your verification code is 246962.");
        verify(lambdaService).invoke(anyString(), eq(CUSTOM_MESSAGE), any(byte[].class),
                eq(InvocationType.RequestResponse));
    }

    @Test
    void customMessageDoesNotFireWhenNotConfigured() {
        SesService ses = mock(SesService.class);
        CognitoService svc = customMessageService(ses, VerificationCode.Purpose.SIGNUP_CONFIRMATION, "246962");
        UserPool pool = svc.createUserPool(Map.of(
                "PoolName", "trigger-pool",
                "AutoVerifiedAttributes", List.of("email")), "us-east-1");
        UserPoolClient client = customMessageClient(svc, pool);

        svc.signUp(client.getClientId(), "spike", "Spike@Test1", Map.of("email", "spike@example.com"), Map.of(), Map.of());

        verify(lambdaService, never()).invoke(anyString(), anyString(), any(byte[].class), any());
        assertVerificationEmail(ses, "spike@example.com", "Your verification code",
                "Your verification code is 246962.");
    }

    @Test
    @SuppressWarnings("unchecked")
    void customMessageFiresWithResendCodeTriggerSourceAndClientMetadataOnResendConfirmationCode() throws Exception {
        CognitoService svc = customMessageService(mock(SesService.class),
                VerificationCode.Purpose.SIGNUP_CONFIRMATION, "111222");
        UserPoolClient client = customMessageClient(svc,
                customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email"))));
        svc.signUp(client.getClientId(), "spike", "Spike@Test1", Map.of("email", "spike@example.com"), Map.of(), Map.of());
        ArgumentCaptor<byte[]> events = customMessageAnswers(Map.of());

        svc.resendConfirmationCode(client.getClientId(), "spike", Map.of("source", "resend"));

        Map<String, Object> event = MAPPER.readValue(events.getValue(), new TypeReference<>() {});
        assertEquals("CustomMessage_ResendCode", event.get("triggerSource"));
        assertEquals(Map.of("source", "resend"), ((Map<String, Object>) event.get("request")).get("clientMetadata"));
        assertCustomMessageShape(events.getValue(), "UNCONFIRMED", null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void customMessageFiresWithForgotPasswordTriggerSourceAndClientMetadataOnForgotPassword() throws Exception {
        CognitoService svc = customMessageService(mock(SesService.class),
                VerificationCode.Purpose.PASSWORD_RESET, "333444");
        UserPool pool = customMessagePool(svc, Map.of());
        UserPoolClient client = customMessageClient(svc, pool);
        svc.adminCreateUser(pool.getId(), "spike",
                Map.of("email", "spike@example.com", "email_verified", "true"), null);
        svc.adminSetUserPassword(pool.getId(), "spike", "Spike@Test1", true);
        ArgumentCaptor<byte[]> events = customMessageAnswers(Map.of());

        svc.forgotPassword(client.getClientId(), "spike", Map.of("source", "forgot"));

        Map<String, Object> event = MAPPER.readValue(events.getValue(), new TypeReference<>() {});
        assertEquals("CustomMessage_ForgotPassword", event.get("triggerSource"));
        assertEquals(Map.of("source", "forgot"), ((Map<String, Object>) event.get("request")).get("clientMetadata"));
        assertCustomMessageShape(events.getValue(), "CONFIRMED", null);
    }

    /** Measured (eu-west-1, 2026-10-21): the event carries the user as the whole update leaves them. */
    @Test
    void customMessageFiresWithUpdateUserAttributeTriggerSourceOnUpdateUserAttributes() throws Exception {
        SesService ses = mock(SesService.class);
        CognitoService svc = customMessageService(ses, VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION, "777888");
        UserPool pool = customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email")));
        UserPoolClient client = customMessageClient(svc, pool);
        String accessToken = customMessageUser(svc, pool, client);
        ArgumentCaptor<byte[]> events = customMessageAnswers(Map.of(
                "emailSubject", "Confirm your address",
                "emailMessage", "Your code is {####}"));

        svc.updateUserAttributes(accessToken, newEmailAndName(), Map.of("source", "profile"));

        JsonNode event = MAPPER.readTree(events.getValue());
        assertEquals("CustomMessage_UpdateUserAttribute", event.path("triggerSource").asString());
        assertCustomMessageShape(events.getValue(), "CONFIRMED", null);
        assertEquals(client.getClientId(), event.path("callerContext").path("clientId").asString());
        JsonNode request = event.path("request");
        assertEquals("{####}", request.path("codeParameter").asString());
        assertEquals("profile", request.path("clientMetadata").path("source").asString());
        assertEquals("spike@example.org", request.path("userAttributes").path("email").asString());
        assertEquals("false", request.path("userAttributes").path("email_verified").asString());
        assertEquals("Renamed", request.path("userAttributes").path("name").asString());
        assertVerificationEmail(ses, "spike@example.org", "Confirm your address", "Your code is 777888");
    }

    @Test
    void customMessageFiresWithVerifyUserAttributeTriggerSourceOnGetUserAttributeVerificationCode() throws Exception {
        SesService ses = mock(SesService.class);
        CognitoService svc = customMessageService(ses, VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION, "777888");
        UserPool pool = customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email")));
        UserPoolClient client = customMessageClient(svc, pool);
        String accessToken = customMessageUser(svc, pool, client);
        ArgumentCaptor<byte[]> events = customMessageAnswers(Map.of(
                "emailSubject", "Verify your address",
                "emailMessage", "Your code is {####}"));

        svc.getUserAttributeVerificationCode(accessToken, "email", Map.of("source", "settings"));

        JsonNode event = MAPPER.readTree(events.getValue());
        assertEquals("CustomMessage_VerifyUserAttribute", event.path("triggerSource").asString());
        assertCustomMessageShape(events.getValue(), "CONFIRMED", null);
        assertEquals(client.getClientId(), event.path("callerContext").path("clientId").asString());
        JsonNode request = event.path("request");
        assertEquals("{####}", request.path("codeParameter").asString());
        assertEquals("settings", request.path("clientMetadata").path("source").asString());
        assertEquals("spike@example.com", request.path("userAttributes").path("email").asString());
        assertVerificationEmail(ses, "spike@example.com", "Verify your address", "Your code is 777888");
    }

    /**
     * Measured (eu-west-1, 2026-10-21 and 2026-10-22): with an email that must be verified before it
     * changes, both events carry the address still in place, and both codes go to the new one; a
     * request without ClientMetadata leaves the key out.
     */
    @Test
    void customMessageForAnEmailAwaitingVerificationCarriesTheAddressStillInPlace() throws Exception {
        SesService ses = mock(SesService.class);
        CognitoService svc = customMessageService(ses, VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION, "777888");
        UserPool pool = customMessagePool(svc, Map.of(
                "AutoVerifiedAttributes", List.of("email"),
                "UserAttributeUpdateSettings", Map.of("AttributesRequireVerificationBeforeUpdate", List.of("email"))));
        UserPoolClient client = customMessageClient(svc, pool);
        String accessToken = customMessageUser(svc, pool, client);
        ArgumentCaptor<byte[]> events = customMessageAnswers(Map.of());

        svc.updateUserAttributes(accessToken, newEmailAndName(), Map.of());
        svc.getUserAttributeVerificationCode(accessToken, "email", Map.of());

        List<byte[]> sent = events.getAllValues();
        assertEquals(2, sent.size());
        for (byte[] payload : sent) {
            JsonNode request = MAPPER.readTree(payload).path("request");
            assertFalse(request.has("clientMetadata"));
            JsonNode userAttributes = request.path("userAttributes");
            assertEquals("spike@example.com", userAttributes.path("email").asString());
            assertEquals("true", userAttributes.path("email_verified").asString());
            assertEquals("Renamed", userAttributes.path("name").asString());
        }
        ArgumentCaptor<SendEmailRequest> emails = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(ses, times(2)).sendServiceEmail(emails.capture());
        assertEquals(List.of(List.of("spike@example.org"), List.of("spike@example.org")),
                emails.getAllValues().stream().map(SendEmailRequest::toAddresses).toList());
    }

    /**
     * Measured (eu-west-1, 2026-10-22): Cognito keeps an update whose code it cannot deliver, and
     * answers CodeDeliveryFailureException.
     */
    @Test
    void anUpdateWhoseCodeCannotBeSentIsKept() {
        SesService ses = mock(SesService.class);
        when(ses.sendServiceEmail(any())).thenThrow(new IllegalStateException("SES unavailable"));
        CognitoService svc = customMessageService(ses, VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION, "777888");
        UserPool pool = customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email")));
        UserPoolClient client = customMessageClient(svc, pool);
        String accessToken = customMessageUser(svc, pool, client);
        customMessageAnswers(Map.of());

        AwsException failure = assertThrows(AwsException.class,
                () -> svc.updateUserAttributes(accessToken, newEmailAndName(), Map.of()));

        assertEquals("CodeDeliveryFailureException", failure.getErrorCode());
        Map<String, String> attributes = svc.adminGetUser(pool.getId(), "spike").getAttributes();
        assertEquals("spike@example.org", attributes.get("email"));
        assertEquals("false", attributes.get("email_verified"));
        assertEquals("Renamed", attributes.get("name"));
    }

    /**
     * An update that cannot issue a later attribute's code stores nothing, and withdraws the codes it
     * issued before it, which no message carried, so they can be asked for again at once.
     */
    @Test
    void anUpdateThatCannotIssueALaterCodeWithdrawsTheCodesBeforeIt() {
        SesService ses = mock(SesService.class);
        VerificationCodeService codes = attributeCodes();
        when(codes.issueTracked(any(), any(), eq(VerificationCode.Purpose.PHONE_ATTRIBUTE_VERIFICATION), any()))
                .thenThrow(new VerificationCodeException(VerificationCodeException.Kind.RATE_LIMIT,
                        "Attempt limit exceeded, please try again later"));
        CognitoService svc = createServiceWithMessaging(ses, mock(SnsService.class), codes);
        UserPool pool = customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email")));
        String accessToken = customMessageUser(svc, pool, customMessageClient(svc, pool));
        customMessageAnswers(Map.of());
        clearInvocations(codes);

        AwsException refused = assertThrows(AwsException.class,
                () -> svc.updateUserAttributes(accessToken, newEmailAndPhoneNumber(), Map.of()));

        assertEquals("LimitExceededException", refused.getErrorCode());
        verify(codes).invalidateIfCurrent(eq(pool.getId()), eq("spike"),
                eq(VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION), any());
        verify(ses, never()).sendServiceEmail(any());
        assertEquals("spike@example.com", svc.adminGetUser(pool.getId(), "spike").getAttributes().get("email"));
    }

    /** One message that cannot be sent holds back no other code of the update, and its own is withdrawn. */
    @Test
    void aCodeThatCannotBeSentHoldsBackNoOther() {
        SesService ses = mock(SesService.class);
        when(ses.sendServiceEmail(any())).thenThrow(new IllegalStateException("SES unavailable"));
        SnsService sns = mock(SnsService.class);
        VerificationCodeService codes = attributeCodes();
        CognitoService svc = createServiceWithMessaging(ses, sns, codes);
        UserPool pool = customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email")));
        String accessToken = customMessageUser(svc, pool, customMessageClient(svc, pool));
        customMessageAnswers(Map.of());
        clearInvocations(codes);

        AwsException failure = assertThrows(AwsException.class,
                () -> svc.updateUserAttributes(accessToken, newEmailAndPhoneNumber(), Map.of()));

        assertEquals("CodeDeliveryFailureException", failure.getErrorCode());
        verify(sns).publish(any(), any(), eq("+12025550123"), contains("555666"), any(), any(), any());
        verify(codes).invalidateIfCurrent(eq(pool.getId()), eq("spike"),
                eq(VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION), any());
        verify(codes, never()).invalidateIfCurrent(eq(pool.getId()), eq("spike"),
                eq(VerificationCode.Purpose.PHONE_ATTRIBUTE_VERIFICATION), any());
    }

    @Test
    void aVerificationCodeThatCannotBeSentIsWithdrawn() {
        SesService ses = mock(SesService.class);
        when(ses.sendServiceEmail(any())).thenThrow(new IllegalStateException("SES unavailable"));
        VerificationCodeService codes = attributeCodes();
        CognitoService svc = createServiceWithMessaging(ses, mock(SnsService.class), codes);
        UserPool pool = customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email")));
        String accessToken = customMessageUser(svc, pool, customMessageClient(svc, pool));
        customMessageAnswers(Map.of());
        clearInvocations(codes);

        AwsException failure = assertThrows(AwsException.class,
                () -> svc.getUserAttributeVerificationCode(accessToken, "email", Map.of()));

        assertEquals("CodeDeliveryFailureException", failure.getErrorCode());
        verify(codes).invalidateIfCurrent(eq(pool.getId()), eq("spike"),
                eq(VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION), any());
    }

    /** What the message goes out with is read before the update is stored: a client deleted after does not stop it. */
    @Test
    void anUpdatesCodeGoesOutThoughItsClientIsDeletedOnceTheUpdateIsStored() throws Exception {
        SesService ses = mock(SesService.class);
        AtomicReference<CognitoService> service = new AtomicReference<>();
        AtomicReference<String> clientId = new AtomicReference<>();
        InMemoryStorage<String, CognitoUser> users = new InMemoryStorage<>() {
            @Override
            public void put(String key, CognitoUser user) {
                super.put(key, user);
                if ("spike@example.org".equals(user.getAttributes().get("email"))) {
                    service.get().deleteUserPoolClient(user.getUserPoolId(), clientId.get());
                }
            }
        };
        CognitoService svc = createServiceWithMessaging(ses, mock(SnsService.class), attributeCodes(), users);
        service.set(svc);
        UserPool pool = customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email")));
        UserPoolClient client = customMessageClient(svc, pool);
        clientId.set(client.getClientId());
        String accessToken = customMessageUser(svc, pool, client);
        ArgumentCaptor<byte[]> events = customMessageAnswers(Map.of(
                "emailSubject", "Confirm your address",
                "emailMessage", "Your code is {####}"));

        svc.updateUserAttributes(accessToken, Map.of("email", "spike@example.org"), Map.of());

        assertEquals(client.getClientId(),
                MAPPER.readTree(events.getValue()).path("callerContext").path("clientId").asString());
        assertVerificationEmail(ses, "spike@example.org", "Confirm your address", "Your code is 777888");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void customMessageFunctionCallingBackForTheUserOfAnAttributeCodeIsNotBlocked(boolean update) {
        CognitoService svc = customMessageService(mock(SesService.class),
                VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION, "777888");
        UserPool pool = customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email")));
        UserPoolClient client = customMessageClient(svc, pool);
        String accessToken = customMessageUser(svc, pool, client);
        when(lambdaService.invoke(anyString(), eq(CUSTOM_MESSAGE), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    callFromFunction(() -> {
                        svc.adminUpdateUserAttributes(pool.getId(), "spike", Map.of("name", "Set by the function"));
                        return null;
                    });
                    return ok(Map.of());
                });

        // The function's call is for the user the request sends a code to. It would wait out the
        // invocation if the request held that user's lock stripe while the function ran.
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            if (update) {
                svc.updateUserAttributes(accessToken, Map.of("email", "spike@example.org"), Map.of());
            } else {
                svc.getUserAttributeVerificationCode(accessToken, "email", Map.of());
            }
        });

        assertEquals("Set by the function", svc.adminGetUser(pool.getId(), "spike").getAttributes().get("name"));
    }

    /** Measured (eu-west-1, 2026-10-21): no ClientMetadata omits the key, including an empty map. */
    @Test
    void customMessageSignUpOmitsMissingOrEmptyClientMetadata() throws Exception {
        CognitoService svc = customMessageService(mock(SesService.class),
                VerificationCode.Purpose.SIGNUP_CONFIRMATION, "246962");
        UserPoolClient client = customMessageClient(svc,
                customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email"))));
        ArgumentCaptor<byte[]> events = customMessageAnswers(Map.of());

        svc.signUp(client.getClientId(), "spike", "Spike@Test1", Map.of("email", "spike@example.com"), Map.of(), null);

        JsonNode request = MAPPER.readTree(events.getValue()).path("request");
        assertFalse(request.has("clientMetadata"));

        svc.signUp(client.getClientId(), "spike2", "Spike@Test1", Map.of("email", "spike2@example.com"),
                Map.of(), Map.of());
        request = MAPPER.readTree(events.getValue()).path("request");
        assertFalse(request.has("clientMetadata"));
    }

    @Test
    void customMessageResendAndForgotPasswordOmitMissingClientMetadata() throws Exception {
        VerificationCodeService codes = inlineMock(VerificationCodeService.class);
        when(codes.issue(any(), any(), eq(VerificationCode.Purpose.SIGNUP_CONFIRMATION), any()))
                .thenReturn("111222");
        when(codes.issue(any(), any(), eq(VerificationCode.Purpose.PASSWORD_RESET), any()))
                .thenReturn("333444");
        CognitoService svc = createServiceWithMessaging(mock(SesService.class), mock(SnsService.class), codes);
        UserPoolClient client = customMessageClient(svc,
                customMessagePool(svc, Map.of("AutoVerifiedAttributes", List.of("email"))));
        ArgumentCaptor<byte[]> events = customMessageAnswers(Map.of());
        svc.signUp(client.getClientId(), "spike", "Spike@Test1", Map.of("email", "spike@example.com"),
                Map.of(), Map.of());

        svc.resendConfirmationCode(client.getClientId(), "spike");
        JsonNode event = MAPPER.readTree(events.getValue());
        assertEquals("CustomMessage_ResendCode", event.path("triggerSource").asString());
        assertFalse(event.path("request").has("clientMetadata"));

        svc.confirmSignUp(client.getClientId(), "spike", "111222");
        svc.forgotPassword(client.getClientId(), "spike");
        event = MAPPER.readTree(events.getValue());
        assertEquals("CustomMessage_ForgotPassword", event.path("triggerSource").asString());
        assertFalse(event.path("request").has("clientMetadata"));
    }

    @Test
    void customMessageAdminCreateUserOmitsMissingClientMetadata() throws Exception {
        CognitoService svc = customMessageService(mock(SesService.class), null, null);
        UserPool pool = customMessagePool(svc, Map.of());
        ArgumentCaptor<byte[]> events = customMessageAnswers(Map.of());

        svc.adminCreateUser(pool.getId(), "spike", Map.of("email", "spike@example.com"), "Spike@Test1", null,
                false, List.of("EMAIL"), Map.of(), null);

        JsonNode event = MAPPER.readTree(events.getValue());
        assertEquals("CustomMessage_AdminCreateUser", event.path("triggerSource").asString());
        assertFalse(event.path("request").has("clientMetadata"));
    }

    /** The raw-event measurement in #6190 distinguishes an absent key from a null value. */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "web")
    void customMessageForASignInCodeOmitsClientMetadata(String metadataValue) throws Exception {
        CognitoService svc = customMessageService(mock(SesService.class), VerificationCode.Purpose.EMAIL_OTP, "555666");
        UserPool pool = customMessagePool(svc, Map.of("Policies", Map.of("SignInPolicy",
                Map.of("AllowedFirstAuthFactors", List.of("PASSWORD", "EMAIL_OTP")))));
        UserPoolClient client = svc.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of(),
                null, List.of(), null, List.of("ALLOW_USER_AUTH"), null, null, List.of(), null, List.of(), null,
                null, null, List.of(), null, null);
        svc.adminCreateUser(pool.getId(), "spike", Map.of("email", "spike@example.com", "email_verified", "true"), null);
        svc.adminSetUserPassword(pool.getId(), "spike", "Spike@Test1", true);
        ArgumentCaptor<byte[]> events = customMessageAnswers(Map.of());

        Map<String, String> metadata = metadataValue == null ? null
                : metadataValue.isEmpty() ? Map.of() : Map.of("app", metadataValue);
        svc.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "spike", "PREFERRED_CHALLENGE", "EMAIL_OTP"), metadata);

        JsonNode event = MAPPER.readTree(events.getValue());
        assertEquals("CustomMessage_Authentication", event.path("triggerSource").asString());
        assertFalse(event.path("request").has("clientMetadata"));
        assertCustomMessageShape(events.getValue(), "CONFIRMED", null);
    }

    @Test
    void customMessageOverridesTheAdminCreateUserInvitation() {
        SesService ses = mock(SesService.class);
        CognitoService svc = customMessageService(ses, null, null);
        UserPool pool = customMessagePool(svc, Map.of());
        customMessageAnswers(Map.of(
                "emailSubject", "Welcome",
                "emailMessage", "Sign in as {username} with {####}"));

        svc.adminCreateUser(pool.getId(), "spike", Map.of("email", "spike@example.com"), "Spike@Test1", null,
                false, List.of("EMAIL"), Map.of(), Map.of());

        assertVerificationEmail(ses, "spike@example.com", "Welcome", "Sign in as spike with Spike@Test1");
    }

    @Test
    @SuppressWarnings("unchecked")
    void customMessageAdminCreateUserTriggerReceivesPlaceholdersAndClientMetadata() throws Exception {
        CognitoService svc = customMessageService(mock(SesService.class), null, null);
        UserPool pool = customMessagePool(svc, Map.of());
        ArgumentCaptor<byte[]> events = customMessageAnswers(Map.of());

        svc.adminCreateUser(pool.getId(), "spike", Map.of("email", "spike@example.com"), "Spike@Test1", null,
                false, List.of("EMAIL"), Map.of(), Map.of("source", "admin"));

        Map<String, Object> event = MAPPER.readValue(events.getValue(), new TypeReference<>() {});
        assertEquals("CustomMessage_AdminCreateUser", event.get("triggerSource"));
        assertEquals("CLIENT_ID_NOT_APPLICABLE", ((Map<String, Object>) event.get("callerContext")).get("clientId"));
        Map<String, Object> request = (Map<String, Object>) event.get("request");
        assertEquals("{####}", request.get("codeParameter"));
        assertEquals("{username}", request.get("usernameParameter"));
        assertEquals(Map.of("source", "admin"), request.get("clientMetadata"));
        assertCustomMessageShape(events.getValue(), "FORCE_CHANGE_PASSWORD", "{username}");
    }

    private static void assertCustomMessageShape(byte[] payload, String status, String usernameParameter)
            throws Exception {
        JsonNode event = MAPPER.readTree(payload);
        JsonNode request = event.path("request");
        JsonNode expectedUsername = usernameParameter == null ? MAPPER.nullNode()
                : MAPPER.getNodeFactory().textNode(usernameParameter);
        ObjectNode response = MAPPER.createObjectNode().putNull("emailMessage")
                .putNull("emailSubject").putNull("smsMessage");
        assertAll(event.path("triggerSource").asString(),
                () -> assertEquals(expectedUsername, request.get("usernameParameter")),
                () -> assertEquals("{##Click Here##}", request.path("linkParameter").asString()),
                () -> assertEquals(status, request.path("userAttributes").path("cognito:user_status").asString()),
                () -> assertEquals(response, event.path("response")));
    }

    @Test
    void customMessageDoesNotFireForAnInvitationWithNowhereToGo() {
        CognitoService svc = customMessageService(mock(SesService.class), null, null);
        UserPool pool = customMessagePool(svc, Map.of());

        // SMS, the default medium, and no phone number.
        svc.adminCreateUser(pool.getId(), "spike", Map.of("email", "spike@example.com"), "Spike@Test1");

        verify(lambdaService, never()).invoke(anyString(), anyString(), any(byte[].class), any());
    }
}
