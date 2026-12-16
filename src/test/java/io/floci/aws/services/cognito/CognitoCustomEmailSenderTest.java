package io.floci.aws.services.cognito;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.verification.CognitoMessageDispatcher;
import io.floci.aws.services.cognito.verification.CustomSenderCodeEncryptor;
import io.floci.aws.services.cognito.verification.VerificationCode;
import io.floci.aws.services.cognito.verification.VerificationCodeService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.time.Clock;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The CustomEmailSender trigger: Cognito hands its email codes, encrypted under the pool's KMS key
 * as AWS Encryption SDK messages, to a Lambda function instead of sending the email itself.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoCustomEmailSenderTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "000000000000";
    private static final String SENDER = "arn:aws:lambda:us-east-1:000000000000:function:email-sender";
    private static final String CUSTOM_MESSAGE = "arn:aws:lambda:us-east-1:000000000000:function:custom-message";
    private static final List<String> AUTH_FLOWS = List.of("ALLOW_USER_PASSWORD_AUTH", "ALLOW_USER_AUTH",
            "ALLOW_REFRESH_TOKEN_AUTH");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private KmsService kms;
    private String keyArn;
    private LambdaService lambda;
    private SesService ses;
    private SnsService sns;
    private CognitoService service;
    private VerificationCodeService codes;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT_ID);
        StorageFactory storageFactory = new InMemoryStorageFactory();
        kms = new KmsService(storageFactory, regionResolver);
        keyArn = kms.createKey("custom sender codes", REGION).getArn();
        lambda = mock(LambdaService.class);
        ses = mock(SesService.class);
        sns = mock(SnsService.class);
        codes = new VerificationCodeService(storageFactory, Clock.systemUTC());
        service = new CognitoService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                "http://localhost:4566", "cloudfront.net", regionResolver, lambda, mock(AcmService.class),
                codes,
                new CognitoMessageDispatcher(ses, sns, regionResolver), mock(TlsCertificateManager.class),
                Clock.systemUTC(), true, new CustomSenderCodeEncryptor(kms));
    }

    @ParameterizedTest
    @CsvSource({"false, false, false", "true, false, false", "false, true, false", "true, true, false",
            "false, false, true", "true, false, true", "false, true, true", "true, true, true"})
    void failedAdminSenderKeepsTheWholeUpdate(boolean emailFirst, boolean pending, boolean invocationFailure) {
        UserPool pool = pool(Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender()),
                List.of("email", "phone_number"));
        service.adminCreateUser(pool.getId(), "alice", Map.of(
                "email", "old@example.com", "email_verified", "true",
                "phone_number", "+12025550100", "phone_number_verified", "true", "name", "Original"), null);
        service.adminSetUserPassword(pool.getId(), "alice", "Passw0rd!", true);
        if (pending) {
            service.updateUserPool(Map.of("UserPoolId", pool.getId(), "UserAttributeUpdateSettings",
                    Map.of("AttributesRequireVerificationBeforeUpdate", List.of("email", "phone_number"))), REGION);
        }
        if (invocationFailure) {
            when(lambda.invoke(eq(REGION), eq(SENDER), any(byte[].class), any()))
                    .thenThrow(new AwsException("AccessDeniedException", "Sender unavailable", 400));
        } else {
            kms.disableKey(keyArn, REGION);
        }
        Map<String, String> attributes = new LinkedHashMap<>();
        if (emailFirst) {
            attributes.put("email", "new@example.com");
        }
        attributes.put("phone_number", "+12025550101");
        attributes.put("name", "Renamed");
        if (!emailFirst) {
            attributes.put("email", "new@example.com");
        }

        AwsException failure = assertThrows(AwsException.class,
                () -> service.adminUpdateUserAttributes(pool.getId(), "alice", attributes));

        assertEquals(invocationFailure ? "UnexpectedLambdaException" : "CodeDeliveryFailureException",
                failure.getErrorCode());
        CognitoUser stored = service.adminGetUser(pool.getId(), "alice");
        assertEquals("Renamed", stored.getAttributes().get("name"));
        assertEquals(pending ? "old@example.com" : "new@example.com", stored.getAttributes().get("email"));
        assertEquals(pending ? "+12025550100" : "+12025550101", stored.getAttributes().get("phone_number"));
        assertEquals(pending ? "true" : "false", stored.getAttributes().get("email_verified"));
        assertEquals(pending ? "true" : "false", stored.getAttributes().get("phone_number_verified"));
        if (pending) {
            assertEquals(Map.of("email", "new@example.com", "phone_number", "+12025550101"),
                    stored.getPendingAttributes());
        } else {
            assertTrue(stored.getPendingAttributes().isEmpty());
        }
        assertFalse(codes.hasUsableCode(pool.getId(), "alice", VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION));
        assertFalse(codes.hasUsableCode(pool.getId(), "alice", VerificationCode.Purpose.PHONE_ATTRIBUTE_VERIFICATION));
    }

    @Test
    @SuppressWarnings("unchecked")
    void signUpHandsTheEncryptedCodeToTheFunctionInsteadOfSendingEmail() throws Exception {
        UserPool pool = pool(Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender(),
                "CustomMessage", CUSTOM_MESSAGE), List.of("email"));
        UserPoolClient client = client(pool);

        service.signUp(client.getClientId(), "alice", "Passw0rd!", Map.of("email", "alice@example.com"), Map.of(), Map.of());

        Map<String, Object> event = senderEvent();
        assertEquals("1", event.get("version"));
        assertEquals("CustomEmailSender_SignUp", event.get("triggerSource"));
        assertEquals(REGION, event.get("region"));
        assertEquals(pool.getId(), event.get("userPoolId"));
        assertEquals("alice", event.get("userName"));
        assertEquals(client.getClientId(), ((Map<String, Object>) event.get("callerContext")).get("clientId"));
        Map<String, Object> request = (Map<String, Object>) event.get("request");
        assertEquals("customEmailSenderRequestV1", request.get("type"));
        assertTrue(request.containsKey("clientMetadata"));
        assertNull(request.get("clientMetadata"));
        Map<String, Object> userAttributes = (Map<String, Object>) request.get("userAttributes");
        assertEquals("alice@example.com", userAttributes.get("email"));
        assertEquals("UNCONFIRMED", userAttributes.get("cognito:user_status"));

        verify(ses, never()).sendEmail(any());
        verify(lambda, never()).invoke(anyString(), eq(CUSTOM_MESSAGE), any(byte[].class), any());

        service.confirmSignUp(client.getClientId(), "alice", decrypt(request).plaintext());
        assertEquals("CONFIRMED", service.adminGetUser(pool.getId(), "alice").getUserStatus());
    }

    @Test
    void theCodeIsAnEncryptionSdkMessageUnderThePoolKey() throws Exception {
        UserPool pool = pool(Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender()), List.of("email"));
        UserPoolClient client = client(pool);

        service.signUp(client.getClientId(), "alice", "Passw0rd!", Map.of("email", "alice@example.com"), Map.of(), Map.of());

        DecryptedMessage message = decrypt(request(senderEvent()));
        assertEquals(0x0378, message.algorithmSuiteId());
        assertEquals("aws-kms", message.keyProviderId());
        assertEquals(keyArn, message.keyProviderInfo());
        assertEquals(pool.getId(), message.encryptionContext().get("userpool-id"));
        assertTrue(message.encryptionContext().containsKey("aws-crypto-public-key"));
        assertEquals(103, message.signatureLength());
        assertTrue(message.plaintext().matches("\\d{6}"), message.plaintext());
    }

    @Test
    void resendAndForgotPasswordCodesNameTheirTriggerSources() throws Exception {
        UserPool pool = pool(Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender()), List.of("email"));
        UserPoolClient client = client(pool);
        service.signUp(client.getClientId(), "alice", "Passw0rd!", Map.of("email", "alice@example.com"), Map.of(), Map.of());

        service.resendConfirmationCode(client.getClientId(), "alice");
        Map<String, Object> resent = senderEvent();
        assertEquals("CustomEmailSender_ResendCode", resent.get("triggerSource"));
        service.confirmSignUp(client.getClientId(), "alice", decrypt(request(resent)).plaintext());

        service.forgotPassword(client.getClientId(), "alice");
        Map<String, Object> forgot = senderEvent();
        assertEquals("CustomEmailSender_ForgotPassword", forgot.get("triggerSource"));
        service.confirmForgotPassword(client.getClientId(), "alice", decrypt(request(forgot)).plaintext(),
                "N3wPassw0rd!");
        assertNotNull(signIn(client, "alice", "N3wPassw0rd!"));
        verify(ses, never()).sendEmail(any());
    }

    /**
     * Measured (eu-west-1, 2026-10-20): SignUp, ResendConfirmationCode, ForgotPassword,
     * GetUserAttributeVerificationCode and UpdateUserAttributes hand the function the request's
     * ClientMetadata; a request without one gives it null (2026-10-16).
     */
    @Test
    void theRequestsClientMetadataReachesTheFunction() throws Exception {
        UserPool pool = pool(Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender()), List.of("email"));
        UserPoolClient client = client(pool);

        service.signUp(client.getClientId(), "alice", "Passw0rd!", Map.of("email", "alice@example.com"), Map.of(),
                Map.of("from", "SignUp"));
        assertEquals(Map.of("from", "SignUp"), request(senderEvent()).get("clientMetadata"));
        service.resendConfirmationCode(client.getClientId(), "alice", Map.of("from", "Resend"));
        Map<String, Object> resent = senderEvent();
        assertEquals(Map.of("from", "Resend"), request(resent).get("clientMetadata"));
        service.confirmSignUp(client.getClientId(), "alice", decrypt(request(resent)).plaintext());
        service.forgotPassword(client.getClientId(), "alice", Map.of("from", "ForgotPassword"));
        assertEquals(Map.of("from", "ForgotPassword"), request(senderEvent()).get("clientMetadata"));

        service.getUserAttributeVerificationCode(signIn(client, "alice", "Passw0rd!"), "email",
                Map.of("from", "GetUserAttributeVerificationCode"));
        assertEquals(Map.of("from", "GetUserAttributeVerificationCode"), request(senderEvent()).get("clientMetadata"));
        service.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), null);
        service.adminSetUserPassword(pool.getId(), "bob", "Passw0rd!", true);
        service.updateUserAttributes(signIn(client, "bob", "Passw0rd!"), Map.of("email", "bob@example.org"),
                Map.of("from", "UpdateUserAttributes"));
        assertEquals(Map.of("from", "UpdateUserAttributes"), request(senderEvent()).get("clientMetadata"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void attributeVerificationCodesGoToTheFunction() throws Exception {
        UserPool pool = pool(Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender()), List.of());
        UserPoolClient client = client(pool);
        for (String username : List.of("alice", "bob")) {
            service.adminCreateUser(pool.getId(), username, Map.of("email", username + "@example.com"), null);
            service.adminSetUserPassword(pool.getId(), username, "Passw0rd!", true);
        }

        String aliceToken = signIn(client, "alice", "Passw0rd!");
        service.updateUserAttributes(aliceToken, Map.of("email", "alice@example.org"));
        Map<String, Object> updated = senderEvent();
        assertEquals("CustomEmailSender_UpdateUserAttribute", updated.get("triggerSource"));
        assertEquals(client.getClientId(), ((Map<String, Object>) updated.get("callerContext")).get("clientId"));
        assertEquals("alice@example.org",
                ((Map<String, Object>) request(updated).get("userAttributes")).get("email"));
        service.verifyUserAttribute(aliceToken, "email", decrypt(request(updated)).plaintext());
        assertEquals("true", service.adminGetUser(pool.getId(), "alice").getAttributes().get("email_verified"));

        String bobToken = signIn(client, "bob", "Passw0rd!");
        service.getUserAttributeVerificationCode(bobToken, "email");
        Map<String, Object> verification = senderEvent();
        assertEquals("CustomEmailSender_VerifyUserAttribute", verification.get("triggerSource"));
        assertEquals("bob", verification.get("userName"));
        service.verifyUserAttribute(bobToken, "email", decrypt(request(verification)).plaintext());
        assertEquals("true", service.adminGetUser(pool.getId(), "bob").getAttributes().get("email_verified"));
        verify(ses, never()).sendEmail(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void anEmailSignInCodeGoesToTheFunctionWithANullClientMetadata() throws Exception {
        Map<String, Object> request = new HashMap<>();
        request.put("PoolName", "sender-pool");
        request.put("Policies", Map.of("SignInPolicy",
                Map.of("AllowedFirstAuthFactors", List.of("PASSWORD", "EMAIL_OTP"))));
        request.put("LambdaConfig", Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender()));
        UserPool pool = service.createUserPool(request, REGION);
        UserPoolClient client = client(pool);
        service.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true"), null);
        service.adminSetUserPassword(pool.getId(), "alice", "Passw0rd!", true);

        Map<String, Object> challenge = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "EMAIL_OTP"), Map.of("app", "web"));
        assertEquals("EMAIL_OTP", challenge.get("ChallengeName"));
        Map<String, Object> event = senderEvent();
        assertEquals("CustomEmailSender_Authentication", event.get("triggerSource"));
        // Measured (eu-west-1, 2026-10-20): a sign-in code's event carries no ClientMetadata, though
        // InitiateAuth sends one.
        assertTrue(request(event).containsKey("clientMetadata"));
        assertNull(request(event).get("clientMetadata"));

        Map<String, Object> result = service.respondToAuthChallenge(client.getClientId(), "EMAIL_OTP",
                (String) challenge.get("Session"),
                Map.of("USERNAME", "alice", "EMAIL_OTP_CODE", decrypt(request(event)).plaintext()));
        assertNotNull(result.get("AuthenticationResult"));
        verify(ses, never()).sendEmail(any());
    }

    @Test
    void smsCodesStillGoThroughSns() {
        UserPool pool = pool(Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender()), List.of("phone_number"));
        UserPoolClient client = client(pool);

        service.signUp(client.getClientId(), "alice", "Passw0rd!", Map.of("phone_number", "+15555550100"), Map.of(), Map.of());

        verify(sns).publish(any(), any(), eq("+15555550100"), anyString(), any(), any(), eq(REGION));
        verify(lambda, never()).invoke(anyString(), anyString(), any(byte[].class), any());
    }

    /**
     * Measured (eu-west-1, 2026-10-16): CreateUserPool and UpdateUserPool refuse a custom sender
     * without a KMSKeyID, and CreateUserPool one whose key does not exist.
     */
    @Test
    void aCustomSenderNeedsAKmsKeyThatExists() {
        AwsException noKey = assertThrows(AwsException.class, () -> pool(Map.of("CustomEmailSender", sender()), List.of("email")));
        assertEquals("InvalidParameterException", noKey.getErrorCode());
        assertEquals("KMSKeyId parameter is required when Custom SMS/Email Lambda trigger is used.", noKey.getMessage());

        String missing = "arn:aws:kms:" + REGION + ":000000000000:key/00000000-0000-0000-0000-000000000000";
        AwsException missingKey = assertThrows(AwsException.class,
                () -> pool(Map.of("KMSKeyID", missing, "CustomEmailSender", sender()), List.of("email")));
        assertEquals("InvalidParameterException", missingKey.getErrorCode());
        assertEquals("Encountered error when CreateGrant was attempted on the input KMS key - Key '" + missing
                + "' does not exist", missingKey.getMessage());

        UserPool pool = pool(Map.of(), List.of("email"));
        AwsException update = assertThrows(AwsException.class, () -> service.updateUserPool(
                Map.of("UserPoolId", pool.getId(), "LambdaConfig", Map.of("CustomEmailSender", sender())), REGION));
        assertEquals("KMSKeyId parameter is required when Custom SMS/Email Lambda trigger is used.", update.getMessage());
        verify(lambda, never()).invoke(anyString(), anyString(), any(byte[].class), any());
    }

    /**
     * Measured: a disabled key fails the delivery, the sign-up kept and the sign-in code refused with
     * the same CodeDeliveryFailureException; a key pending deletion with another message.
     */
    @Test
    void aKeyThatCannotEncryptFailsTheDeliveryAndKeepsTheSignUp() {
        UserPool pool = pool(Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender()), List.of("email"));
        UserPoolClient client = client(pool);
        kms.disableKey(keyArn, REGION);

        AwsException signUp = assertThrows(AwsException.class, () -> service.signUp(client.getClientId(), "alice",
                "Passw0rd!", Map.of("email", "alice@example.com"), Map.of(), Map.of()));
        assertEquals("CodeDeliveryFailureException", signUp.getErrorCode());
        assertEquals("Caller needs to enable the configured KMS Key", signUp.getMessage());
        assertNotNull(service.adminGetUser(pool.getId(), "alice"));

        Map<String, Object> request = new HashMap<>();
        request.put("PoolName", "sign-in-pool");
        request.put("Policies", Map.of("SignInPolicy", Map.of("AllowedFirstAuthFactors", List.of("PASSWORD", "EMAIL_OTP"))));
        request.put("LambdaConfig", Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender()));
        UserPool signInPool = service.createUserPool(request, REGION);
        UserPoolClient signInClient = client(signInPool);
        service.adminCreateUser(signInPool.getId(), "bob", Map.of("email", "bob@example.com", "email_verified", "true"), null);
        service.adminSetUserPassword(signInPool.getId(), "bob", "Passw0rd!", true);
        AwsException signIn = assertThrows(AwsException.class, () -> service.initiateAuth(signInClient.getClientId(),
                "USER_AUTH", Map.of("USERNAME", "bob", "PREFERRED_CHALLENGE", "EMAIL_OTP"), Map.of()));
        assertEquals("CodeDeliveryFailureException", signIn.getErrorCode());
        assertEquals("Caller needs to enable the configured KMS Key", signIn.getMessage());

        String pendingKey = kms.createKey("pending deletion", REGION).getArn();
        UserPool pendingPool = pool(Map.of("KMSKeyID", pendingKey, "CustomEmailSender", sender()), List.of("email"));
        UserPoolClient pendingClient = client(pendingPool);
        kms.scheduleKeyDeletion(pendingKey, 7, REGION);
        AwsException pending = assertThrows(AwsException.class, () -> service.signUp(pendingClient.getClientId(),
                "carol", "Passw0rd!", Map.of("email", "carol@example.com"), Map.of(), Map.of()));
        assertEquals("CodeDeliveryFailureException", pending.getErrorCode());
        assertEquals("Unable to encrypt CustomEmailSender/CustomSMSSender code using the configured KMS Key",
                pending.getMessage());
        verify(lambda, never()).invoke(anyString(), anyString(), any(byte[].class), any());
    }

    /** The disabled-key capture on #6207 keeps the whole update, in either attribute order. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aKeyThatCannotEncryptKeepsTheWholeAttributeUpdate(boolean emailFirst) {
        UserPool pool = pool(Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender()), List.of("email"));
        UserPoolClient client = client(pool);
        service.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true", "name", "Original"), null);
        service.adminSetUserPassword(pool.getId(), "alice", "Passw0rd!", true);
        String token = signIn(client, "alice", "Passw0rd!");
        kms.disableKey(keyArn, REGION);
        Map<String, String> attributes = new LinkedHashMap<>();
        if (emailFirst) {
            attributes.put("email", "alice@example.org");
        }
        attributes.put("name", "Renamed");
        if (!emailFirst) {
            attributes.put("email", "alice@example.org");
        }

        AwsException failure = assertThrows(AwsException.class,
                () -> service.updateUserAttributes(token, attributes));

        Map<String, String> stored = service.adminGetUser(pool.getId(), "alice").getAttributes();
        assertAll(
                () -> assertEquals("CodeDeliveryFailureException", failure.getErrorCode()),
                () -> assertEquals("Caller needs to enable the configured KMS Key", failure.getMessage()),
                () -> assertEquals("alice@example.org", stored.get("email")),
                () -> assertEquals("false", stored.get("email_verified")),
                () -> assertEquals("Renamed", stored.get("name")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUndeliveredAttributeUpdateCodeCanBeRequestedAgain(boolean admin) throws Exception {
        UserPool pool = pool(Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender()), List.of("email"));
        UserPoolClient client = client(pool);
        service.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true"), null);
        service.adminSetUserPassword(pool.getId(), "alice", "Passw0rd!", true);
        String token = signIn(client, "alice", "Passw0rd!");
        kms.disableKey(keyArn, REGION);
        assertThrows(AwsException.class,
                () -> updateAttributes(admin, pool, token, Map.of("email", "alice@example.org")));
        kms.enableKey(keyArn, REGION);

        if (admin) {
            service.adminUpdateUserAttributes(pool.getId(), "alice", Map.of("email", "alice@example.org"));
        } else {
            service.getUserAttributeVerificationCode(token, "email");
        }

        Map<String, Object> verification = senderEvent();
        assertEquals(admin ? "CustomEmailSender_AdminUpdateUserAttribute" : "CustomEmailSender_VerifyUserAttribute",
                verification.get("triggerSource"));
        assertEquals(admin ? "CLIENT_ID_NOT_APPLICABLE" : client.getClientId(),
                ((Map<?, ?>) verification.get("callerContext")).get("clientId"));
        assertEquals("alice@example.org",
                ((Map<?, ?>) request(verification).get("userAttributes")).get("email"));
        service.verifyUserAttribute(token, "email", decrypt(request(verification)).plaintext());
        assertEquals("true", service.adminGetUser(pool.getId(), "alice").getAttributes().get("email_verified"));
    }

    @ParameterizedTest
    @CsvSource({"OMIT, false, false", "SAME, false, false", "REPLACE, false, false", "REPLACE, true, false",
            "OMIT, false, true", "SAME, false, true", "REPLACE, false, true", "REPLACE, true, true"})
    void anEmailSenderFailureOnlyWithdrawsCodesForChangedDestinations(
            String phoneUpdate, boolean requiresVerification, boolean admin) {
        UserPool pool = pool(Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender()),
                List.of("email", "phone_number"));
        if (requiresVerification) {
            service.updateUserPool(Map.of("UserPoolId", pool.getId(), "UserAttributeUpdateSettings",
                    Map.of("AttributesRequireVerificationBeforeUpdate", List.of("phone_number"))), REGION);
        }
        UserPoolClient client = client(pool);
        service.adminCreateUser(pool.getId(), "alice", Map.of(
                "email", "alice@example.com", "email_verified", "true",
                "phone_number", "+15555550100", "phone_number_verified", "false"), null);
        service.adminSetUserPassword(pool.getId(), "alice", "Passw0rd!", true);
        String token = signIn(client, "alice", "Passw0rd!");
        clearInvocations(sns);
        service.getUserAttributeVerificationCode(token, "phone_number");
        ArgumentCaptor<String> oldMessage = ArgumentCaptor.forClass(String.class);
        verify(sns).publish(any(), any(), eq("+15555550100"), oldMessage.capture(), any(), any(), eq(REGION));
        String oldCode = oldMessage.getValue().replaceAll("\\D", "");
        assertTrue(oldCode.matches("[0-9]{6}"));
        kms.disableKey(keyArn, REGION);
        Map<String, String> attributes = new LinkedHashMap<>();
        attributes.put("email", "alice@example.org");
        attributes.put("name", "Renamed");
        boolean replacePhone = "REPLACE".equals(phoneUpdate);
        if (replacePhone) {
            attributes.put("phone_number", "+15555550200");
        } else if ("SAME".equals(phoneUpdate)) {
            attributes.put("phone_number", "+15555550100");
        }

        AwsException delivery = assertThrows(AwsException.class,
                () -> updateAttributes(admin, pool, token, attributes));

        assertEquals("CodeDeliveryFailureException", delivery.getErrorCode());
        if (!replacePhone) {
            assertEquals("+15555550100", service.adminGetUser(pool.getId(), "alice").getAttributes().get("phone_number"));
            service.verifyUserAttribute(token, "phone_number", oldCode);
            assertEquals("true", service.adminGetUser(pool.getId(), "alice").getAttributes().get("phone_number_verified"));
            return;
        }
        assertEquals(requiresVerification ? "+15555550100" : "+15555550200",
                service.adminGetUser(pool.getId(), "alice").getAttributes().get("phone_number"));
        if (requiresVerification) {
            assertEquals("+15555550200",
                    service.adminGetUser(pool.getId(), "alice").getPendingAttributes().get("phone_number"));
        }
        AwsException staleCode = assertThrows(AwsException.class,
                () -> service.verifyUserAttribute(token, "phone_number", oldCode));
        assertEquals("CodeMismatchException", staleCode.getErrorCode());
        assertEquals("false", service.adminGetUser(pool.getId(), "alice").getAttributes().get("phone_number_verified"));

        service.getUserAttributeVerificationCode(token, "phone_number");
        ArgumentCaptor<String> newMessage = ArgumentCaptor.forClass(String.class);
        verify(sns).publish(any(), any(), eq("+15555550200"), newMessage.capture(), any(), any(), eq(REGION));
        String newCode = newMessage.getValue().replaceAll("\\D", "");
        assertTrue(newCode.matches("[0-9]{6}"));
        service.verifyUserAttribute(token, "phone_number", newCode);
        assertEquals("+15555550200", service.adminGetUser(pool.getId(), "alice").getAttributes().get("phone_number"));
        assertEquals("true", service.adminGetUser(pool.getId(), "alice").getAttributes().get("phone_number_verified"));
        assertFalse(service.adminGetUser(pool.getId(), "alice").getPendingAttributes().containsKey("phone_number"));
    }

    private void updateAttributes(boolean admin, UserPool pool, String token, Map<String, String> attributes) {
        if (admin) {
            service.adminUpdateUserAttributes(pool.getId(), "alice", attributes);
        } else {
            service.updateUserAttributes(token, attributes);
        }
    }

    /**
     * Measured (eu-west-1, 2026-10-20): Cognito hands out a code again at once, on a healthy pool
     * and once a key that could not encrypt is enabled again. The code a failed delivery issued is
     * withdrawn, so it does not hold back a resend, a password reset or an attribute code asked for
     * right after, and each delivers a code that works.
     */
    @Test
    void anUndeliveredCodeDoesNotHoldBackTheNextOne() throws Exception {
        UserPool pool = pool(Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender()), List.of("email"));
        UserPoolClient client = client(pool);
        service.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com", "email_verified", "true"), null);
        service.adminSetUserPassword(pool.getId(), "bob", "Passw0rd!", true);
        String bobToken = signIn(client, "bob", "Passw0rd!");
        kms.disableKey(keyArn, REGION);
        assertThrows(AwsException.class, () -> service.signUp(client.getClientId(), "alice", "Passw0rd!",
                Map.of("email", "alice@example.com"), Map.of(), Map.of()));
        assertThrows(AwsException.class, () -> service.forgotPassword(client.getClientId(), "bob"));
        assertThrows(AwsException.class, () -> service.getUserAttributeVerificationCode(bobToken, "email"));
        kms.enableKey(keyArn, REGION);

        service.resendConfirmationCode(client.getClientId(), "alice");
        Map<String, Object> resent = senderEvent();
        assertEquals("CustomEmailSender_ResendCode", resent.get("triggerSource"));
        service.confirmSignUp(client.getClientId(), "alice", decrypt(request(resent)).plaintext());
        service.forgotPassword(client.getClientId(), "bob");
        Map<String, Object> forgot = senderEvent();
        assertEquals("CustomEmailSender_ForgotPassword", forgot.get("triggerSource"));
        service.confirmForgotPassword(client.getClientId(), "bob", decrypt(request(forgot)).plaintext(), "N3w-Passw0rd!");
        service.getUserAttributeVerificationCode(bobToken, "email");
        assertEquals("CustomEmailSender_VerifyUserAttribute", senderEvent().get("triggerSource"));
    }

    @Test
    void aFunctionThatCannotBeInvokedFailsTheDelivery() {
        UserPool pool = pool(Map.of("KMSKeyID", keyArn, "CustomEmailSender", sender()), List.of());
        UserPoolClient client = client(pool);
        service.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true"), null);
        when(lambda.invoke(anyString(), eq(SENDER), any(byte[].class), eq(InvocationType.Event)))
                .thenThrow(new AwsException("ResourceNotFoundException", "Function not found: " + SENDER, 404));

        // Measured: a function that is gone, or that Cognito may not invoke, answers this.
        AwsException e = assertThrows(AwsException.class,
                () -> service.forgotPassword(client.getClientId(), "alice"));
        assertEquals("UnexpectedLambdaException", e.getErrorCode());
        assertEquals("CustomEmailSender invocation failed due to error AccessDeniedException.", e.getMessage());
    }

    private static Map<String, Object> sender() {
        return Map.of("LambdaArn", SENDER, "LambdaVersion", "V1_0");
    }

    private UserPool pool(Map<String, Object> lambdaConfig, List<String> autoVerifiedAttributes) {
        Map<String, Object> request = new HashMap<>();
        request.put("PoolName", "sender-pool");
        request.put("AutoVerifiedAttributes", autoVerifiedAttributes);
        request.put("LambdaConfig", lambdaConfig);
        return service.createUserPool(request, REGION);
    }

    private UserPoolClient client(UserPool pool) {
        return service.createUserPoolClient(pool.getId(), "app", false, false, List.of(), List.of(),
                null, List.of(), null, AUTH_FLOWS, null, null, List.of(), null, List.of(), null,
                null, null, List.of(), null, null);
    }

    @SuppressWarnings("unchecked")
    private String signIn(UserPoolClient client, String username, String password) {
        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", username, "PASSWORD", password));
        return (String) ((Map<String, Object>) result.get("AuthenticationResult")).get("AccessToken");
    }

    /** The event of the latest CustomEmailSender invocation, which must have been asynchronous. */
    private Map<String, Object> senderEvent() throws Exception {
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(lambda, atLeastOnce())
                .invoke(eq(REGION), eq(SENDER), payload.capture(), eq(InvocationType.Event));
        return MAPPER.readValue(payload.getValue(), new TypeReference<>() {});
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> request(Map<String, Object> event) {
        return (Map<String, Object>) event.get("request");
    }

    private DecryptedMessage decrypt(Map<String, Object> request) throws Exception {
        return EncryptionSdkReader.decrypt((String) request.get("code"), kms, REGION);
    }

    record DecryptedMessage(int algorithmSuiteId, Map<String, String> encryptionContext, String keyProviderId,
                            String keyProviderInfo, int signatureLength, String plaintext) {}

    /**
     * Reads an AWS Encryption SDK message (format version 1, framed, suite 0x0378) the way the
     * SDK's decrypt does: it unwraps the data key with KMS under the header's encryption context and
     * checks the header tag, the frame tag and the ECDSA P-384 signature over the whole message.
     */
    static final class EncryptionSdkReader {
        private EncryptionSdkReader() {}

        static DecryptedMessage decrypt(String base64Message, KmsService kms, String region) throws Exception {
            byte[] message = Base64.getDecoder().decode(base64Message);
            ByteBuffer in = ByteBuffer.wrap(message);
            assertEquals(1, in.get(), "version");
            assertEquals((byte) 0x80, in.get(), "type");
            int suiteId = Short.toUnsignedInt(in.getShort());
            byte[] messageId = bytes(in, 16);
            int contextLength = Short.toUnsignedInt(in.getShort());
            int contextEnd = in.position() + contextLength;
            Map<String, String> context = new LinkedHashMap<>();
            for (int pairs = Short.toUnsignedInt(in.getShort()); pairs > 0; pairs--) {
                context.put(text(in), text(in));
            }
            assertEquals(contextEnd, in.position(), "encryption context length");
            assertEquals(1, in.getShort(), "encrypted data keys");
            String providerId = text(in);
            String providerInfo = text(in);
            byte[] encryptedDataKey = bytes(in, Short.toUnsignedInt(in.getShort()));
            assertEquals(2, in.get(), "framed content");
            assertEquals(0, in.getInt(), "reserved");
            int ivLength = in.get();
            int frameLength = in.getInt();
            byte[] headerBody = Arrays.copyOf(message, in.position());
            byte[] headerIv = bytes(in, ivLength);
            byte[] headerTag = bytes(in, 16);

            byte[] dataKey = kms.decrypt(encryptedDataKey, context, region);
            SecretKeySpec key = deriveKey(dataKey, suiteId, messageId);
            open(key, headerIv, headerBody, headerTag);

            assertEquals(0xFFFFFFFF, in.getInt(), "final frame");
            int sequenceNumber = in.getInt();
            byte[] frameIv = bytes(in, ivLength);
            int contentLength = in.getInt();
            assertTrue(contentLength <= frameLength);
            byte[] sealed = bytes(in, contentLength + 16);
            byte[] frameAad = ByteBuffer.allocate(16 + 34 + 4 + 8)
                    .put(messageId)
                    .put("AWSKMSEncryptionClient Final Frame".getBytes(StandardCharsets.UTF_8))
                    .putInt(sequenceNumber)
                    .putLong(contentLength)
                    .array();
            byte[] plaintext = open(key, frameIv, frameAad, sealed);

            byte[] signed = Arrays.copyOf(message, in.position());
            byte[] signature = bytes(in, Short.toUnsignedInt(in.getShort()));
            assertFalse(in.hasRemaining(), "trailing bytes");
            Signature verifier = Signature.getInstance("SHA384withECDSA");
            verifier.initVerify(publicKey(context.get("aws-crypto-public-key")));
            verifier.update(signed);
            assertTrue(verifier.verify(signature), "message signature");

            return new DecryptedMessage(suiteId, context, providerId, providerInfo, signature.length,
                    new String(plaintext, StandardCharsets.UTF_8));
        }

        private static SecretKeySpec deriveKey(byte[] dataKey, int suiteId, byte[] messageId) throws Exception {
            Mac mac = Mac.getInstance("HmacSHA384");
            mac.init(new SecretKeySpec(new byte[48], "HmacSHA384"));
            byte[] pseudoRandomKey = mac.doFinal(dataKey);
            mac.init(new SecretKeySpec(pseudoRandomKey, "HmacSHA384"));
            mac.update(new byte[] {(byte) (suiteId >> 8), (byte) suiteId});
            mac.update(messageId);
            mac.update((byte) 1);
            return new SecretKeySpec(Arrays.copyOf(mac.doFinal(), 32), "AES");
        }

        private static byte[] open(SecretKeySpec key, byte[] iv, byte[] aad, byte[] sealed) throws Exception {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            cipher.updateAAD(aad);
            return cipher.doFinal(sealed);
        }

        /** Decompresses the base64 P-384 point the SDK stores under {@code aws-crypto-public-key}. */
        private static PublicKey publicKey(String base64Point) throws Exception {
            byte[] point = Base64.getDecoder().decode(base64Point);
            AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
            parameters.init(new ECGenParameterSpec("secp384r1"));
            ECParameterSpec spec = parameters.getParameterSpec(ECParameterSpec.class);
            BigInteger p = ((ECFieldFp) spec.getCurve().getField()).getP();
            BigInteger x = new BigInteger(1, Arrays.copyOfRange(point, 1, point.length));
            BigInteger rhs = x.pow(3).add(spec.getCurve().getA().multiply(x)).add(spec.getCurve().getB()).mod(p);
            BigInteger y = rhs.modPow(p.add(BigInteger.ONE).shiftRight(2), p);
            if (y.testBit(0) != (point[0] == 0x03)) {
                y = p.subtract(y);
            }
            return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), spec));
        }

        private static byte[] bytes(ByteBuffer in, int length) {
            byte[] value = new byte[length];
            in.get(value);
            return value;
        }

        private static String text(ByteBuffer in) {
            return new String(bytes(in, Short.toUnsignedInt(in.getShort())), StandardCharsets.UTF_8);
        }
    }

    private static final class InMemoryStorageFactory extends StorageFactory {
        private InMemoryStorageFactory() {
            super(null, null);
        }

        @Override
        public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                     TypeReference<Map<String, V>> typeReference) {
            return AccountAwareStorageBackend.inMemory(ACCOUNT_ID);
        }

        @Override
        public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                     TypeReference<Map<String, V>> typeReference,
                                                     WriteProfile profile) {
            return AccountAwareStorageBackend.inMemory(ACCOUNT_ID);
        }
    }
}
