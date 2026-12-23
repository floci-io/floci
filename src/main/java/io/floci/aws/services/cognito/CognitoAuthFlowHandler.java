package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.LambdaFunctionErrors;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.cognito.model.CognitoGroup;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.verification.VerificationCode;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Owns Cognito authentication-flow protocol logic: USER_PASSWORD_AUTH,
 * USER_SRP_AUTH, REFRESH_TOKEN_AUTH, CUSTOM_AUTH, and challenge responses
 * (PASSWORD_VERIFIER, CUSTOM_CHALLENGE, NEW_PASSWORD_REQUIRED).
 *
 * For CUSTOM_AUTH, dispatches Cognito Lambda triggers
 * (DefineAuthChallenge, CreateAuthChallenge, VerifyAuthChallengeResponse).
 * CreateAuthChallenge is optional; decision and custom-challenge verification triggers are required.
 * CUSTOM_AUTH is trigger-driven: if any required trigger is not configured,
 * invocation fails, or the response is incomplete, authentication fails.
 *
 * Calls back into {@link CognitoService} for user/pool lookup and token
 * generation.
 */
final class CognitoAuthFlowHandler {

    private static final Logger LOG = Logger.getLogger(CognitoAuthFlowHandler.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String CUSTOM_MESSAGE_CODE_PARAMETER = "{####}";
    private static final String CUSTOM_MESSAGE_USERNAME_PARAMETER = "{username}";
    /** The {@code callerContext.clientId} AWS sends for an admin action, which names no app client. */
    private static final String CLIENT_ID_NOT_APPLICABLE = "CLIENT_ID_NOT_APPLICABLE";
    private static final String CLIENT_CREDENTIALS_TRIGGER_SOURCE = "TokenGeneration_ClientCredentials";
    static final int MAX_USER_AUTH_SESSIONS_PER_PARTITION = 4_096;
    /** VerifySoftwareToken's {@code FriendlyDeviceName} length limit in the service model. */
    static final int MAX_FRIENDLY_DEVICE_NAME_LENGTH = 131_072;
    /** The challenges a USER_AUTH PREFERRED_CHALLENGE may name, in the order AWS lists them when refusing another. */
    private static final List<String> PREFERRED_CHALLENGES =
            List.of("PASSWORD", "PASSWORD_SRP", "SMS_OTP", "EMAIL_OTP", "WEB_AUTHN");
    private static final String CODE_MISMATCH = "Invalid verification code provided, please try again.";
    /** The {@code ChallengeNameType} enum of the Cognito model, the names RespondToAuthChallenge accepts. */
    private static final Set<String> CHALLENGE_NAME_TYPES = Set.of("SMS_MFA", "EMAIL_OTP", "SOFTWARE_TOKEN_MFA",
            "SELECT_MFA_TYPE", "MFA_SETUP", "PASSWORD_VERIFIER", "CUSTOM_CHALLENGE", "SELECT_CHALLENGE",
            "DEVICE_SRP_AUTH", "DEVICE_PASSWORD_VERIFIER", "ADMIN_NO_SRP_AUTH", "NEW_PASSWORD_REQUIRED", "SMS_OTP",
            "PASSWORD", "WEB_AUTHN", "PASSWORD_SRP");
    private static final String CONFIRMED_SIGN_UP = "CONFIRM_SIGN_UP";
    private static final String MANAGED_LOGIN = "ManagedLogin";
    private static final String MANAGED_LOGIN_NEW_PASSWORD = "This user must set a new password, which this "
            + "sign-in page does not support. Set a permanent password with AdminSetUserPassword.";

    private final CognitoService service;
    private final LambdaService lambdaService;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final ConcurrentHashMap<String, PasswordChangeSession> passwordChangeSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, SrpSession> srpSessions = new ConcurrentHashMap<>();
    /** The sessions of {@link #simulatedSrpChallenge}: capped, apart from real ones, and guarded by this map. */
    private final LinkedHashMap<String, SrpSession> simulatedSrpSessions = new LinkedHashMap<>();
    private final ConcurrentHashMap<String, CustomAuthToken> customAuthSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TotpSession> totpSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, MfaSession> mfaSessions = new ConcurrentHashMap<>();
    /**
     * Guards both USER_AUTH session maps and nothing else: no storage I/O or Lambda trigger runs under it,
     * so one user's sign-in cannot hold up another's. The code store redeems sign-in codes, once, outside it.
     */
    private final Object userAuthSessionLock = new Object();
    private final LinkedHashMap<String, UserAuthSession> userAuthSessions = new LinkedHashMap<>();
    private final LinkedHashMap<String, UserAuthSession> simulatedUserAuthSessions = new LinkedHashMap<>();

    /** {@code recordAuthEvent}: the sign-in is a monitored flow, so its proof is recorded as a sign-in event. */
    private record SrpSession(String userPoolId, String username, String clientId,
                              String aHex, String bHex, String bPublicHex,
                              String secretBlockBase64, Map<String, String> clientMetadata,
                              Instant expiresAt, boolean recordAuthEvent, boolean userExists) {}

    /** {@code authEventId}, here and in the other challenge sessions, is the sign-in event to finish, or null. */
    private record PasswordChangeSession(String userPoolId, String username, String clientId, Instant expiresAt,
                                         String authEventId) {}

    private enum TotpPhase { SETUP, ASSOCIATED, VERIFIED, CODE_REQUIRED }

    private record TotpSession(String userPoolId, String username, String clientId,
                               TotpPhase phase, Map<String, String> clientMetadata,
                               String triggerSource, Instant expiresAt, String secret,
                               AtomicInteger failedAttempts, String authEventId) {}

    /**
     * A pending SMS_MFA, email MFA (EMAIL_OTP) or SELECT_MFA_TYPE challenge after a first factor.
     * {@code choices} holds SELECT_MFA_TYPE's MFAS_CAN_CHOOSE.
     */
    private record MfaSession(String userPoolId, String username, String clientId, String challengeName,
                              List<String> choices, Map<String, String> clientMetadata, String triggerSource,
                              Instant expiresAt, String authEventId) {}

    /**
     * Correlates a USER_AUTH challenge response back to the InitiateAuth/RespondToAuthChallenge
     * call that issued it, the same way {@link SrpSession} and {@link CustomAuthSession} do for
     * their own challenges. Without this, RespondToAuthChallenge would accept any USERNAME and
     * factor answer with no session at all, bypassing handleUserAuth's tier gate and letting a
     * caller trigger an OTP send without ever starting a flow.
     */
    private record UserAuthSession(String userPoolId, String username, String clientId, String challengeName,
                                   Instant expiresAt, boolean userExists, byte[] webAuthnChallenge,
                                   SignUpProof signUp) {}

    private record SignUpProof(String sub, String attribute, String destination) {
        String factor() {
            return "email".equals(attribute) ? "EMAIL_OTP" : "SMS_OTP";
        }
    }

    static final class CustomAuthSession {
        final String userPoolId;
        final String username;
        final String clientId;
        final List<Map<String, Object>> history = new ArrayList<>();
        Map<String, String> privateChallengeParameters;
        Map<String, String> clientMetadata = Map.of();
        String currentChallengeName;
        SrpSession srpSession;

        CustomAuthSession(String userPoolId, String username, String clientId) {
            this.userPoolId = userPoolId;
            this.username = username;
            this.clientId = clientId;
        }
    }

    /**
     * One issued CUSTOM_AUTH session token. The flow state is shared across rounds, but each token
     * keeps the time it was minted, so issuing the next round's token never extends the old one.
     */
    private record CustomAuthToken(CustomAuthSession state, Instant expiresAt) {}

    CognitoAuthFlowHandler(CognitoService service, LambdaService lambdaService, RegionResolver regionResolver,
                           Clock clock) {
        this.service = service;
        this.lambdaService = lambdaService;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    /**
     * Each token retains the issuing client's validity, so purging one client's sessions cannot
     * expire another client's longer-lived challenge.
     */
    private static Instant sessionExpiry(UserPoolClient client, Instant issuedAt) {
        return issuedAt.plus(Duration.ofMinutes(client.getAuthSessionValidity()));
    }

    private boolean sessionExpired(Instant expiresAt) {
        return sessionExpired(expiresAt, clock.instant());
    }

    private static boolean sessionExpired(Instant expiresAt, Instant now) {
        return now.isAfter(expiresAt);
    }

    private static AwsException sessionExpiredException() {
        return new AwsException("NotAuthorizedException",
                "Invalid session for the user, session is expired.", 400);
    }

    /** Stores a newly minted CUSTOM_AUTH token, stamped now, after dropping expired ones. */
    private void issueCustomAuthToken(String sessionToken, CustomAuthSession state, UserPoolClient client) {
        purgeExpired(customAuthSessions, CustomAuthToken::expiresAt);
        customAuthSessions.put(sessionToken, new CustomAuthToken(state, sessionExpiry(client, clock.instant())));
    }

    /** Drops already-expired entries so an abandoned challenge session doesn't linger forever. */
    private <V> void purgeExpired(ConcurrentHashMap<String, V> sessions, Function<V, Instant> expiresAtOf) {
        sessions.entrySet().removeIf(entry -> sessionExpired(expiresAtOf.apply(entry.getValue())));
    }

    // ──────────────────────────── Public entry points ────────────────────────────

    Map<String, Object> initiateAuth(String clientId, String authFlow, Map<String, String> authParameters,
                                      String session, Map<String, String> clientMetadata) {
        UserPoolClient client = service.describeUserPoolClient(clientId);
        UserPool pool = service.describeUserPool(client.getUserPoolId());

        return switch (authFlow) {
            case "USER_PASSWORD_AUTH" -> {
                requireFlowEnabled(client, authFlow, "ALLOW_USER_PASSWORD_AUTH", "USER_PASSWORD_AUTH");
                yield authenticateWithPassword(pool, client, authParameters, clientMetadata, true);
            }
            case "REFRESH_TOKEN_AUTH", "REFRESH_TOKEN" -> {
                if (refreshGated(client)) {
                    requireFlowEnabled(client, authFlow, "ALLOW_REFRESH_TOKEN_AUTH");
                }
                yield handleRefreshToken(pool, client, authParameters, clientMetadata);
            }
            case "USER_SRP_AUTH" -> {
                requireFlowEnabled(client, authFlow, "ALLOW_USER_SRP_AUTH");
                yield handleUserSrpAuth(pool, client, authParameters, clientMetadata, true);
            }
            case "CUSTOM_AUTH" -> {
                requireFlowEnabled(client, authFlow, "ALLOW_CUSTOM_AUTH", "CUSTOM_AUTH_FLOW_ONLY");
                yield handleCustomAuth(pool, client, authParameters, clientMetadata);
            }
            case "USER_AUTH" -> {
                requireFlowEnabled(client, authFlow, "ALLOW_USER_AUTH");
                yield handleUserAuth(pool, client, authParameters, session, clientMetadata);
            }
            default -> throw unsupportedAuthFlow(authFlow);
        };
    }

    Map<String, Object> adminInitiateAuth(String userPoolId, String clientId, String authFlow,
                                           Map<String, String> authParameters, String session,
                                           Map<String, String> clientMetadata) {
        UserPoolClient client = service.describeUserPoolClient(userPoolId, clientId);
        UserPool pool = service.describeUserPool(userPoolId);

        String username = authParameters.get("USERNAME");
        if (username != null && (session == null || !"USER_AUTH".equals(authFlow))) {
            try {
                CognitoUser user = service.adminGetUser(userPoolId, username);
                if ("RESET_REQUIRED".equals(user.getUserStatus())) {
                    throw new AwsException("PasswordResetRequiredException", "Password reset required", 400);
                }
            } catch (AwsException ae) {
                if (!"UserNotFoundException".equals(ae.getErrorCode())) throw ae;
                // Allow flow to proceed; UserMigration may handle it inside the flow handler.
            }
        }

        return switch (authFlow) {
            case "ADMIN_USER_PASSWORD_AUTH" -> {
                requireAdminFlowEnabled(client, "ALLOW_ADMIN_USER_PASSWORD_AUTH", "ADMIN_NO_SRP_AUTH");
                yield authenticateWithPassword(pool, client, authParameters, clientMetadata, true);
            }
            case "ADMIN_NO_SRP_AUTH" -> {
                requireAdminFlowEnabled(client, "ALLOW_ADMIN_USER_PASSWORD_AUTH", "ADMIN_NO_SRP_AUTH");
                yield authenticateWithPassword(pool, client, authParameters, clientMetadata, true);
            }
            case "USER_PASSWORD_AUTH" -> {
                requireAdminFlowEnabled(client, "ALLOW_USER_PASSWORD_AUTH", "USER_PASSWORD_AUTH",
                        "ALLOW_ADMIN_USER_PASSWORD_AUTH", "ADMIN_NO_SRP_AUTH");
                yield authenticateWithPassword(pool, client, authParameters, clientMetadata, true);
            }
            case "REFRESH_TOKEN_AUTH", "REFRESH_TOKEN" -> {
                if (refreshGated(client)) {
                    requireAdminFlowEnabled(client, "ALLOW_REFRESH_TOKEN_AUTH");
                }
                yield handleRefreshToken(pool, client, authParameters, clientMetadata);
            }
            case "ADMIN_USER_SRP_AUTH", "USER_SRP_AUTH" -> {
                requireAdminFlowEnabled(client, "ALLOW_USER_SRP_AUTH");
                yield handleUserSrpAuth(pool, client, authParameters, clientMetadata, true);
            }
            case "CUSTOM_AUTH" -> {
                requireAdminFlowEnabled(client, "ALLOW_CUSTOM_AUTH", "CUSTOM_AUTH_FLOW_ONLY");
                yield handleCustomAuth(pool, client, authParameters, clientMetadata);
            }
            case "USER_AUTH" -> {
                requireAdminFlowEnabled(client, "ALLOW_USER_AUTH");
                yield handleUserAuth(pool, client, authParameters, session, clientMetadata);
            }
            default -> throw unsupportedAuthFlow(authFlow);
        };
    }

    /**
     * Enforces the app client's {@code ExplicitAuthFlows}: the flow must be covered by one of
     * {@code acceptedValues}.
     */
    private static void requireFlowEnabled(UserPoolClient client, String authFlow, String... acceptedValues) {
        if (!flowEnabled(client, acceptedValues)) {
            throw CognitoErrors.authFlowNotEnabled(authFlow);
        }
    }

    /** {@link #requireFlowEnabled} for AdminInitiateAuth, which words the refusal without the flow. */
    private static void requireAdminFlowEnabled(UserPoolClient client, String... acceptedValues) {
        if (!flowEnabled(client, acceptedValues)) {
            throw CognitoErrors.adminAuthFlowNotEnabled();
        }
    }

    private static boolean flowEnabled(UserPoolClient client, String... acceptedValues) {
        List<String> enabled = enabledAuthFlows(client);
        for (String accepted : acceptedValues) {
            if (enabled.contains(accepted)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A client with no stored {@code ExplicitAuthFlows} gets the AWS default rather than every
     * flow. Floci never materialises the default into storage, so this covers every such client,
     * not just one from before enforcement existed.
     */
    private static List<String> enabledAuthFlows(UserPoolClient client) {
        List<String> enabled = client.getExplicitAuthFlows();
        return enabled == null || enabled.isEmpty() ? CognitoService.DEFAULT_EXPLICIT_AUTH_FLOWS : enabled;
    }

    /**
     * True when refresh has to be listed explicitly via {@code ALLOW_REFRESH_TOKEN_AUTH}: the client
     * uses any {@code ALLOW_} value. Clients with only legacy values were never gated for refresh.
     */
    private static boolean refreshGated(UserPoolClient client) {
        return enabledAuthFlows(client).stream().anyMatch(flow -> flow.startsWith("ALLOW_"));
    }

    private static AwsException unsupportedAuthFlow(String authFlow) {
        return new AwsException("InvalidParameterException", "Unsupported AuthFlow: " + authFlow, 400);
    }

    Map<String, Object> respondToAuthChallenge(String clientId, String challengeName, String session,
                                                Map<String, String> responses, Map<String, String> clientMetadata) {
        UserPoolClient client = service.describeUserPoolClient(clientId);
        UserPool pool = service.describeUserPool(client.getUserPoolId());
        return processChallenge(pool, client, challengeName, session, responses, clientMetadata);
    }

    Map<String, Object> adminRespondToAuthChallenge(String userPoolId, String clientId, String challengeName,
                                                      String session, Map<String, String> responses,
                                                      Map<String, String> clientMetadata) {
        UserPoolClient client = service.describeUserPoolClient(userPoolId, clientId);
        UserPool pool = service.describeUserPool(userPoolId);
        return processChallenge(pool, client, challengeName, session, responses, clientMetadata);
    }

    Map<String, Object> associateSoftwareToken(String accessToken, String session) {
        requireOneTotpCredential(accessToken, session);
        String poolId;
        String username;
        TotpSession state = null;
        if (session != null) {
            state = requireTotpSession(session, TotpPhase.SETUP);
            poolId = state.userPoolId();
            username = state.username();
        } else {
            CognitoService.VerifiedAccessToken token = service.verifyAccessToken(accessToken);
            service.requireScope(accessToken, "aws.cognito.signin.user.admin");
            poolId = token.poolId();
            username = token.username();
        }
        UserPool pool = service.describeUserPool(poolId);
        if (!Boolean.TRUE.equals(pool.getSoftwareTokenMfaEnabled())) {
            throw new AwsException("SoftwareTokenMFANotFoundException",
                    "Software token MFA is not enabled for this user pool", 400);
        }
        String secret = CognitoTotp.newSecret();
        if (state != null && !totpSessions.remove(session, state)) {
            throw new AwsException("NotAuthorizedException", "Session not found", 400);
        }
        service.beginSoftwareTokenMfa(poolId, username, secret);
        Map<String, Object> result = new HashMap<>();
        result.put("SecretCode", secret);
        if (state != null) {
            result.put("Session", issueTotpSession(state.userPoolId(), state.username(), state.clientId(),
                    TotpPhase.ASSOCIATED, state.clientMetadata(), state.triggerSource(), state.expiresAt(), secret,
                    state.authEventId()));
        }
        return result;
    }

    Map<String, Object> verifySoftwareToken(String accessToken, String session, String userCode,
                                            String friendlyDeviceName) {
        // Smithy's @length counts Unicode scalar values, so a supplementary character counts once.
        int nameLength = friendlyDeviceName == null ? 0
                : friendlyDeviceName.codePointCount(0, friendlyDeviceName.length());
        if (nameLength > MAX_FRIENDLY_DEVICE_NAME_LENGTH) {
            throw SmithyValidationErrors.exception("InvalidParameterException", "Value '" + friendlyDeviceName
                    + "' at 'friendlyDeviceName' failed to satisfy constraint: "
                    + "Member must have length less than or equal to " + MAX_FRIENDLY_DEVICE_NAME_LENGTH);
        }
        requireOneTotpCredential(accessToken, session);
        if (userCode == null || !userCode.matches("[0-9]{6}")) {
            throw new AwsException("InvalidParameterException", "UserCode must be a six-digit code", 400);
        }
        String poolId;
        String username;
        TotpSession state = null;
        if (session != null) {
            state = requireTotpSession(session, TotpPhase.ASSOCIATED);
            poolId = state.userPoolId();
            username = state.username();
        } else {
            CognitoService.VerifiedAccessToken token = service.verifyAccessToken(accessToken);
            service.requireScope(accessToken, "aws.cognito.signin.user.admin");
            poolId = token.poolId();
            username = token.username();
        }
        if (!service.activateSoftwareTokenMfa(poolId, username, state == null ? null : state.secret(),
                userCode, friendlyDeviceName, clock.instant())) {
            throw new AwsException("CodeMismatchException",
                    "Invalid verification code provided, please try again.", 400);
        }
        Map<String, Object> result = new HashMap<>();
        result.put("Status", "SUCCESS");
        if (state != null) {
            totpSessions.remove(session, state);
            result.put("Session", issueTotpSession(state.userPoolId(), state.username(), state.clientId(),
                    TotpPhase.VERIFIED, state.clientMetadata(), state.triggerSource(), state.expiresAt(),
                    state.secret(), state.authEventId()));
        }
        return result;
    }

    private static void requireOneTotpCredential(String accessToken, String session) {
        if ((accessToken == null) == (session == null)) {
            throw new AwsException("InvalidParameterException", "Provide either AccessToken or Session", 400);
        }
    }

    private String issueTotpSession(String poolId, String username, String clientId, TotpPhase phase,
                                    Map<String, String> metadata, String triggerSource, Instant expiresAt,
                                    String secret, String authEventId) {
        purgeExpired(totpSessions, TotpSession::expiresAt);
        String token = buildSessionToken(poolId, username, clientId);
        totpSessions.put(token, new TotpSession(poolId, username, clientId, phase, metadata, triggerSource,
                expiresAt, secret, new AtomicInteger(), authEventId));
        return token;
    }

    private TotpSession requireTotpSession(String session, TotpPhase phase) {
        TotpSession state = session == null ? null : totpSessions.get(session);
        if (state == null || state.phase() != phase) {
            throw new AwsException("NotAuthorizedException", "Session not found", 400);
        }
        if (sessionExpired(state.expiresAt())) {
            totpSessions.remove(session, state);
            throw sessionExpiredException();
        }
        return state;
    }

    private Map<String, Object> handleTotpChallenge(UserPool pool, UserPoolClient client, String challengeName,
                                                     String session, Map<String, String> responses,
                                                     Map<String, String> clientMetadata, boolean managed) {
        TotpPhase phase = "MFA_SETUP".equals(challengeName) ? TotpPhase.VERIFIED : TotpPhase.CODE_REQUIRED;
        TotpSession state = requireTotpSession(session, phase);
        if (!pool.getId().equals(state.userPoolId()) || !client.getClientId().equals(state.clientId())) {
            throw new AwsException("NotAuthorizedException", "Session does not match client", 400);
        }
        String username = responses.get("USERNAME");
        if (!isSessionUser(pool, username, state.username())) {
            throw new AwsException("NotAuthorizedException", "Session does not match user", 400);
        }
        validateMfaOrigin(client, responses, username, state.triggerSource(), managed);
        CognitoUser user = service.adminGetUser(pool.getId(), username);
        requireSignInEligible(user);
        synchronized (state) {
            if (phase == TotpPhase.VERIFIED) {
                if (!state.secret().equals(user.getSoftwareTokenMfaSecret())) {
                    throw new AwsException("NotAuthorizedException", "Software token is not verified", 400);
                }
            } else {
                OptionalLong step = state.secret().equals(user.getSoftwareTokenMfaSecret())
                        ? CognitoTotp.matchingStep(state.secret(), responses.get("SOFTWARE_TOKEN_MFA_CODE"),
                                clock.instant())
                        : OptionalLong.empty();
                if (step.isEmpty()) {
                    countFailedTotpAttempt(session, state);
                    throw new AwsException("CodeMismatchException",
                            "Invalid verification code provided, please try again.", 400);
                }
                if (!service.consumeSoftwareTokenStep(pool.getId(), user.getUsername(), step.getAsLong())) {
                    countFailedTotpAttempt(session, state);
                    throw new AwsException("ExpiredCodeException",
                            "Your software token has already been used once.", 400);
                }
            }
            if (!totpSessions.remove(session, state)) {
                throw new AwsException("NotAuthorizedException", "Session not found", 400);
            }
        }
        if (phase == TotpPhase.VERIFIED) {
            service.activateSoftwareTokenMfaAfterSetup(pool.getId(), user.getUsername());
        }
        Map<String, String> metadata = clientMetadata != null && !clientMetadata.isEmpty()
                ? clientMetadata : state.clientMetadata();
        return authenticationResult(pool, client, user, state.triggerSource(), metadata, state.authEventId(), true);
    }

    private void countFailedTotpAttempt(String session, TotpSession state) {
        if (state.failedAttempts().incrementAndGet() >= CognitoTotp.MAX_FAILED_ATTEMPTS) {
            totpSessions.remove(session, state);
        }
    }

    private Map<String, Object> processChallenge(UserPool pool, UserPoolClient client, String challengeName,
                                                   String session, Map<String, String> responses,
                                                   Map<String, String> clientMetadata) {
        if ("PASSWORD_VERIFIER".equals(challengeName)) {
            return handlePasswordVerifierChallenge(pool, client, session, responses, clientMetadata);
        }
        if ("MFA_SETUP".equals(challengeName) || "SOFTWARE_TOKEN_MFA".equals(challengeName)) {
            return handleTotpChallenge(pool, client, challengeName, session, responses, clientMetadata, false);
        }
        if ("CUSTOM_CHALLENGE".equals(challengeName)) {
            return handleCustomChallenge(pool, client, session, responses, clientMetadata);
        }
        if ("SELECT_CHALLENGE".equals(challengeName)) {
            return handleSelectChallenge(pool, client, session, responses, clientMetadata);
        }
        if ("PASSWORD".equals(challengeName)) {
            rejectSimulatedUser(consumeUserAuthSession(pool, client, session, "PASSWORD"));
            return authenticateWithPassword(pool, client, responses, clientMetadata, false);
        }
        if ("PASSWORD_SRP".equals(challengeName)) {
            rejectSimulatedUser(consumeUserAuthSession(pool, client, session, "PASSWORD_SRP"));
            return handleUserSrpAuth(pool, client, responses, clientMetadata, false);
        }
        if ("SMS_MFA".equals(challengeName)) {
            return handleMessageMfaChallenge(pool, client, "SMS_MFA", session, responses, clientMetadata, false);
        }
        // EMAIL_OTP names both the email MFA challenge and USER_AUTH's email first factor; the session tells them apart.
        if (("EMAIL_OTP".equals(challengeName) || "EMAIL_MFA".equals(challengeName))
                && session != null && mfaSessions.containsKey(session)) {
            return handleMessageMfaChallenge(pool, client, "EMAIL_OTP", session, responses, clientMetadata, false);
        }
        if ("SELECT_MFA_TYPE".equals(challengeName)) {
            return handleSelectMfaType(pool, client, session, responses, clientMetadata, false);
        }
        if ("EMAIL_OTP".equals(challengeName) || "SMS_OTP".equals(challengeName)) {
            rejectSimulatedUser(consumeUserAuthSession(pool, client, session, challengeName));
            return handleOtpChallengeResponse(pool, client, challengeName, responses, clientMetadata);
        }
        if ("WEB_AUTHN".equals(challengeName)) {
            return handleWebAuthnChallengeResponse(pool, client, session, responses, clientMetadata);
        }
        if ("NEW_PASSWORD_REQUIRED".equals(challengeName)) {
            CustomAuthToken custom = session == null ? null : customAuthSessions.get(session);
            if (custom != null) {
                CustomAuthSession state = requireCustomSession(pool, client, session, challengeName);
                synchronized (state) {
                    requireCustomSession(pool, client, session, challengeName);
                    validateCustomUsername(pool, client, state, responses);
                    changePassword(pool, responses);
                    consumeCustomSession(session, state);
                    state.history.get(state.history.size() - 1).put("challengeResult", true);
                }
                CognitoUser user = applyNewPasswordAttributes(pool, state.username, responses);
                return continueCustomSrpAuth(pool, client, user, session, state, clientMetadata);
            }
            String username = responses.get("USERNAME");
            PasswordChangeSession pending = session == null ? null : passwordChangeSessions.get(session);
            if (pending == null || sessionExpired(pending.expiresAt())
                    || !pool.getId().equals(pending.userPoolId()) || !client.getClientId().equals(pending.clientId())
                    || !isSessionUser(pool, username, pending.username())) {
                throw new AwsException("NotAuthorizedException", "Invalid session for the user.", 400);
            }
            validateSecretHash(client, responses, username);
            synchronized (pending) {
                if (passwordChangeSessions.get(session) != pending || sessionExpired(pending.expiresAt())) {
                    throw new AwsException("NotAuthorizedException", "Session not found", 400);
                }
                changePassword(pool, responses);
                passwordChangeSessions.remove(session, pending);
            }
            CognitoUser user = applyNewPasswordAttributes(pool, pending.username(), responses);
            return completePrimaryAuth(pool, client, user, "TokenGeneration_NewPasswordChallenge", clientMetadata,
                    pending.authEventId());
        }
        throw new AwsException("InvalidParameterException", "Unsupported challenge: " + challengeName, 400);
    }

    private void changePassword(UserPool pool, Map<String, String> responses) {
        String username = responses.get("USERNAME");
        String newPassword = responses.get("NEW_PASSWORD");
        if (username == null || newPassword == null) {
            throw new AwsException("InvalidParameterException", "USERNAME and NEW_PASSWORD are required", 400);
        }
        CognitoService.validateCustomAttributes(pool, newPasswordAttributes(responses));
        service.adminSetUserPassword(pool.getId(), username, newPassword, true);
    }

    /**
     * Applies the attributes of the response, then reads the user back. {@code username} is the user's own username
     * from the session: the USERNAME of the response may be an alias such as the email, which stops naming the
     * user once the response changes it.
     */
    private CognitoUser applyNewPasswordAttributes(UserPool pool, String username, Map<String, String> responses) {
        Map<String, String> attrUpdates = newPasswordAttributes(responses);
        if (!attrUpdates.isEmpty()) {
            service.adminUpdateUserAttributes(pool.getId(), username, attrUpdates);
        }
        return service.adminGetUser(pool.getId(), username);
    }

    private static Map<String, String> newPasswordAttributes(Map<String, String> responses) {
        Map<String, String> attrUpdates = new HashMap<>();
        for (Map.Entry<String, String> entry : responses.entrySet()) {
            if (entry.getKey() != null && entry.getKey().startsWith("userAttributes.")) {
                attrUpdates.put(entry.getKey().substring("userAttributes.".length()), entry.getValue());
            }
        }
        return attrUpdates;
    }

    // ──────────────────────────── USER_PASSWORD / REFRESH ────────────────────────────

    /** @param recordAuthEvent whether this is one of the flows that record a sign-in event, not USER_AUTH's PASSWORD */
    private Map<String, Object> authenticateWithPassword(UserPool pool, UserPoolClient client,
                                                          Map<String, String> params, Map<String, String> clientMetadata,
                                                          boolean recordAuthEvent) {
        String username = params.get("USERNAME");
        String password = params.get("PASSWORD");
        if (username == null) throw new AwsException("InvalidParameterException", "USERNAME is required", 400);
        if (password == null) throw new AwsException("InvalidParameterException", "PASSWORD is required", 400);
        validateSecretHash(client, params, username);

        CognitoUser user = verifyPassword(pool, client, username, password, clientMetadata, recordAuthEvent);
        String authEventId = recordAuthEvent ? service.recordSignInEvent(pool, user, true) : null;

        if (user.isTemporaryPassword() || "FORCE_CHANGE_PASSWORD".equals(user.getUserStatus())) {
            return buildNewPasswordRequiredChallenge(pool, client, user, authEventId);
        }

        return completePrimaryAuth(pool, client, user, "TokenGeneration_Authentication", clientMetadata, authEventId);
    }

    /**
     * Managed login's username and password sign-in: the checks of USER_PASSWORD_AUTH, without the
     * client's {@code ExplicitAuthFlows} or a {@code SECRET_HASH}, neither of which managed login
     * uses. It issues no tokens, since the token endpoint redeems the authorization code for them,
     * and carries the managed-login origin through any second-factor challenge.
     */
    Map<String, Object> authenticateManagedLogin(UserPool pool, UserPoolClient client, String username, String password) {
        CognitoUser user = verifyPassword(pool, client, username, password, Map.of(), false);
        if (user.isTemporaryPassword() || "FORCE_CHANGE_PASSWORD".equals(user.getUserStatus())) {
            throw new AwsException("NotAuthorizedException", MANAGED_LOGIN_NEW_PASSWORD, 400);
        }
        return completePrimaryAuth(pool, client, user, MANAGED_LOGIN, Map.of());
    }

    Map<String, Object> answerManagedLoginMfa(UserPool pool, UserPoolClient client, String username,
                                              String challenge, String session, String code) {
        Map<String, String> answers = Map.of("USERNAME", username,
                "SELECT_MFA_TYPE".equals(challenge) ? "ANSWER" : challenge + "_CODE", code);
        return switch (challenge) {
            case "SELECT_MFA_TYPE" -> handleSelectMfaType(pool, client, session, answers, Map.of(), true);
            case "SMS_MFA", "EMAIL_OTP" ->
                    handleMessageMfaChallenge(pool, client, challenge, session, answers, Map.of(), true);
            case "SOFTWARE_TOKEN_MFA" -> handleTotpChallenge(pool, client, challenge, session, answers, Map.of(), true);
            case "MFA_SETUP" -> {
                TotpSession state = requireTotpSession(session, TotpPhase.ASSOCIATED);
                if (!MANAGED_LOGIN.equals(state.triggerSource()) || !pool.getId().equals(state.userPoolId())
                        || !client.getClientId().equals(state.clientId()) || !isSessionUser(pool, username, state.username())) {
                    throw new AwsException("NotAuthorizedException", "Invalid setup session", 400);
                }
                Map<String, Object> verified = verifySoftwareToken(null, session, code, null);
                if (!"SUCCESS".equals(verified.get("Status"))) {
                    throw new AwsException("CodeMismatchException", "Invalid code", 400);
                }
                yield handleTotpChallenge(pool, client, challenge, (String) verified.get("Session"), answers, Map.of(), true);
            }
            default -> throw new AwsException("NotAuthorizedException", "Invalid challenge", 400);
        };
    }

    private void validateMfaOrigin(UserPoolClient client, Map<String, String> responses, String username,
                                   String triggerSource, boolean managed) {
        if (managed != MANAGED_LOGIN.equals(triggerSource)) {
            throw new AwsException("NotAuthorizedException", "Invalid challenge session", 400);
        }
        if (!managed) {
            validateSecretHash(client, responses, username);
        }
    }

    /**
     * The first factors in the pool's sign-in policy when the client can use USER_AUTH, which is what
     * managed login's choice-based sign-in may offer. Empty for a Lite pool or a client without
     * {@code ALLOW_USER_AUTH}.
     */
    List<String> managedLoginFirstFactors(UserPool pool, UserPoolClient client) {
        if ("LITE".equals(pool.getUserPoolTier()) || !enabledAuthFlows(client).contains("ALLOW_USER_AUTH")) {
            return List.of();
        }
        return allowedFirstAuthFactors(pool);
    }

    /**
     * Emails {@code username} a code, as answering SELECT_CHALLENGE with EMAIL_OTP does, and returns
     * the USER_AUTH session that {@link #completeManagedLoginEmailOtp} answers. A user who is unknown,
     * cannot sign in, or has no email address gets a session that no code completes, and no message,
     * so the page answers every username alike. Asking again before a new code may be sent gets a
     * session for the code already sent.
     */
    String startManagedLoginEmailOtp(UserPool pool, UserPoolClient client, String username) {
        CognitoUser user = emailOtpRecipient(pool, username);
        if (user == null) {
            return (String) userAuthChallengeResponse(pool, client, username, "EMAIL_OTP", null,
                    Map.of("USERNAME", username), false).get("Session");
        }
        try {
            return (String) startUserAuthChallenge(pool, client, user, "EMAIL_OTP",
                    allowedUserAuthChallenges(pool, user), false, Map.of(), Map.of()).get("Session");
        } catch (AwsException exception) {
            if (!"LimitExceededException".equals(exception.getErrorCode())) {
                throw exception;
            }
            // The code sent moments ago is still live, and this session takes it. Refusing would tell
            // this user from an unknown one, who is never sent a code and so never reaches the limit.
            return (String) userAuthChallengeResponse(pool, client, user, "EMAIL_OTP", null,
                    Map.of("USERNAME", user.getUsername())).get("Session");
        }
    }

    /**
     * The user {@code username} names when an emailed code may sign them in, or null for a user who is
     * unknown, cannot sign in, or has no email address.
     */
    private CognitoUser emailOtpRecipient(UserPool pool, String username) {
        CognitoUser user;
        try {
            user = service.adminGetUser(pool.getId(), username);
        } catch (AwsException exception) {
            if (!"UserNotFoundException".equals(exception.getErrorCode())) {
                throw exception;
            }
            return null;
        }
        try {
            requirePasswordlessEligible(user);
        } catch (AwsException expected) {
            // Why a user cannot sign in shows only after a correct code, which this user is not sent.
            return null;
        }
        return allowedUserAuthChallenges(pool, user).contains("EMAIL_OTP") ? user : null;
    }

    /**
     * Managed login's answer to its EMAIL_OTP challenge: checks the code and returns the signed-in
     * user, issuing no tokens, as {@link #authenticateManagedLogin} does for a password. Unlike
     * RespondToAuthChallenge, a wrong or expired code ({@code CodeMismatchException} or
     * {@code ExpiredCodeException}) leaves the session for another try, since the page asks again; the
     * code itself stops working after too many wrong ones. After any other failure the session is spent
     * or gone. Why a user cannot sign in shows only after a correct code.
     */
    CognitoUser completeManagedLoginEmailOtp(UserPool pool, UserPoolClient client, String session, String code) {
        UserAuthSession state = findUserAuthSession(pool, client, session, "EMAIL_OTP");
        if (!state.userExists()) {
            throw new AwsException("CodeMismatchException", CODE_MISMATCH, 400);
        }
        // The code store redeems a code once, so of the requests answering this session, or another of the
        // user's sessions, with the code at once, one gets past here and the rest get CodeMismatchException.
        String destination = service.consumeSignInOtp(pool.getId(), state.username(),
                VerificationCode.Purpose.EMAIL_OTP, code);
        // RespondToAuthChallenge may have spent the session since it was found. The code is what signs in;
        // removing the session only stops it being answered again.
        synchronized (userAuthSessionLock) {
            userAuthSessions.remove(session, state);
        }
        CognitoUser user = service.adminGetUser(pool.getId(), state.username());
        requirePasswordlessEligible(user);
        if (user.isTemporaryPassword() || "FORCE_CHANGE_PASSWORD".equals(user.getUserStatus())) {
            throw new AwsException("NotAuthorizedException", MANAGED_LOGIN_NEW_PASSWORD, 400);
        }
        service.confirmByOneTimePassword(pool.getId(), state.username());
        service.markAttributeVerified(pool.getId(), state.username(), "email", destination);
        user = service.adminGetUser(pool.getId(), state.username());
        firePostAuthentication(pool, client, user, Map.of(), false);
        return user;
    }

    /**
     * The credential check USER_PASSWORD_AUTH and managed login share: finds the user by username or
     * alias, or through the UserMigration trigger, fires PreAuthentication, refuses a user who cannot
     * sign in, and compares the password.
     */
    private CognitoUser verifyPassword(UserPool pool, UserPoolClient client, String username, String password,
                                       Map<String, String> clientMetadata, boolean recordAuthEvent) {
        CognitoUser user;
        try {
            user = service.adminGetUser(pool.getId(), username);
        } catch (AwsException ae) {
            if (!"UserNotFoundException".equals(ae.getErrorCode())) throw ae;
            user = tryUserMigration(pool, client, username, password, null, clientMetadata,
                    "UserMigration_Authentication");
            if (user == null) {
                if (CognitoErrors.hidesUnknownUser(client, ae)) {
                    throw CognitoErrors.incorrectCredentials();
                }
                throw ae;
            }
        }

        firePreAuthentication(pool, client, user, null, clientMetadata, false);

        requireSignInEligible(user);
        if (user.getPasswordHash() == null || !user.getPasswordHash().equals(service.hashPassword(password))) {
            if (recordAuthEvent) {
                service.recordSignInEvent(pool, user, false);
            }
            throw CognitoErrors.incorrectCredentials();
        }
        return user;
    }

    private Map<String, Object> handleRefreshToken(UserPool pool, UserPoolClient client,
                                                    Map<String, String> params, Map<String, String> clientMetadata) {
        String refreshToken = params.get("REFRESH_TOKEN");
        if (refreshToken == null) throw new AwsException("InvalidParameterException", "REFRESH_TOKEN is required", 400);
        String[] parts = service.parseRefreshToken(refreshToken);
        if (parts == null) {
            throw new AwsException("NotAuthorizedException", CognitoErrors.INVALID_REFRESH_TOKEN, 400);
        }
        // Scope the token to the pool that minted it. HMAC verification only proves the token
        // was signed by parts[0]'s pool, not that parts[0] is the pool serving this request, so
        // a token legitimately issued for pool A must not be replayed against pool B's client.
        // Mirrors getTokensFromRefreshToken's pool-id check.
        if (!pool.getId().equals(parts[0])) {
            throw new AwsException("NotAuthorizedException", CognitoErrors.INVALID_REFRESH_TOKEN, 400);
        }
        CognitoService.requireRefreshTokenOfClient(client, parts);
        List<String> scopes = CognitoService.refreshTokenScopes(parts);
        CognitoService.requireScopesStillAllowed(client, scopes);
        String username = parts[1];
        long iat;
        try {
            iat = parts.length > 3 && !parts[3].isEmpty() ? Long.parseLong(parts[3]) : 0L;
        } catch (NumberFormatException e) {
            throw new AwsException("NotAuthorizedException", CognitoErrors.INVALID_REFRESH_TOKEN, 400);
        }
        String refreshTokenUuid = parts.length > 4 ? parts[4] : null;

        if (service.isRefreshTokenExpired(client, parts)) {
            throw new AwsException("NotAuthorizedException", "Refresh Token has expired", 400);
        }

        // Check revocation before issuing new tokens
        service.validateRefreshTokenNotRevoked(refreshTokenUuid, pool.getId(), username, iat);

        CognitoUser user;
        try {
            user = service.adminGetUser(pool.getId(), username);
        } catch (AwsException ae) {
            // Real Cognito never reveals whether the encoded username exists; any
            // refresh token that doesn't resolve to a real user is simply invalid.
            if ("UserNotFoundException".equals(ae.getErrorCode())) {
                throw new AwsException("NotAuthorizedException", CognitoErrors.INVALID_REFRESH_TOKEN, 400);
            }
            throw ae;
        }
        CognitoService.ClaimsOverride override = firePreTokenGeneration(pool, client, user,
                clientMetadata, "TokenGeneration_RefreshTokens", scopes);
        Map<String, Object> result = new HashMap<>();
        result.put("AuthenticationResult", service.accessAndIdTokens(user, pool, client, override, refreshTokenUuid,
                scopes, CognitoService.refreshTokenAuthTime(parts, iat)));
        return result;
    }

    private Map<String, Object> buildNewPasswordRequiredChallenge(UserPool pool, UserPoolClient client, CognitoUser user) {
        return buildNewPasswordRequiredChallenge(pool, client, user, null);
    }

    private Map<String, Object> buildNewPasswordRequiredChallenge(UserPool pool, UserPoolClient client, CognitoUser user,
                                                                  String authEventId) {
        String session = buildSessionToken(pool.getId(), user.getUsername(), client.getClientId());
        purgeExpired(passwordChangeSessions, PasswordChangeSession::expiresAt);
        passwordChangeSessions.put(session, new PasswordChangeSession(pool.getId(), user.getUsername(),
                client.getClientId(), sessionExpiry(client, clock.instant()), authEventId));
        Map<String, Object> result = new HashMap<>();
        result.put("ChallengeName", "NEW_PASSWORD_REQUIRED");
        result.put("Session", session);
        result.put("ChallengeParameters", newPasswordChallengeParameters(user));
        return result;
    }

    private static Map<String, String> newPasswordChallengeParameters(CognitoUser user) {
        Map<String, String> params = new HashMap<>();
        params.put("USER_ID_FOR_SRP", user.getUsername());
        params.put("requiredAttributes", "[]");
        try {
            params.put("userAttributes",
                    JacksonConfig.jsonMapper().writeValueAsString(user.getAttributes() == null ? Map.of() : user.getAttributes()));
        } catch (Exception e) {
            params.put("userAttributes", "{}");
        }
        return params;
    }

    private static String buildSessionToken(String poolId, String username, String clientId) {
        String raw = poolId + "|" + username + "|" + clientId + "|" + UUID.randomUUID();
        return Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * A USER_AUTH session token. Unlike {@link #buildSessionToken} it does not carry the username, or a
     * simulated challenge's token would tell an unknown or ineligible user from one who can sign in.
     */
    private static String userAuthSessionToken(String poolId, String clientId) {
        String raw = poolId + "|" + clientId + "|" + UUID.randomUUID();
        return Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private void validateSecretHash(UserPoolClient client, Map<String, String> params, String username) {
        String secret = client.getClientSecret();
        if (secret == null || secret.isBlank()) return;
        String provided = params.get("SECRET_HASH");
        if (provided == null || provided.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "Client " + client.getClientId() + " has a secret; SECRET_HASH is required", 400);
        }
        String expected;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] sig = mac.doFinal((username + client.getClientId()).getBytes(StandardCharsets.UTF_8));
            expected = Base64.getEncoder().encodeToString(sig);
        } catch (Exception e) {
            throw new AwsException("InternalErrorException", "SECRET_HASH computation failed", 500);
        }
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8))) {
            throw new AwsException("NotAuthorizedException", "SECRET_HASH does not match", 400);
        }
    }

    private String resolveToCanonicalUsername(UserPool pool, String username) {
        try {
            return service.adminGetUser(pool.getId(), username).getUsername();
        } catch (AwsException e) {
            LOG.debugv("Could not resolve USERNAME {0} in pool {1}: {2}",
                    username, pool.getId(), e.getMessage());
            return null;
        }
    }

    /**
     * Whether {@code supplied}, the USERNAME of a challenge response, names the user a session was issued for.
     * The session keeps the user's own username, which in a pool with {@code UsernameAttributes} is the
     * {@code sub} and not the email or phone number the user signed in with. AWS documents that an SRP
     * response must use that username and not an alias (the SRP paths here stay strict), and documents
     * only {@code USERNAME} for the other challenges, without excluding the alias. The custom-auth
     * challenges here already resolve the alias to the session's user, so the NEW_PASSWORD_REQUIRED and MFA
     * challenges of the other flows do as well. A direct match of the sign-in keys counts, so a pool
     * without aliases and its case sensitivity behave as before; only otherwise is the supplied value
     * resolved to its user, with a single lookup, because every session holds the username of its user
     * already.
     */
    private boolean isSessionUser(UserPool pool, String supplied, String sessionUsername) {
        if (supplied == null) {
            return false;
        }
        if (service.signInKey(pool, supplied).equals(service.signInKey(pool, sessionUsername))) {
            return true;
        }
        String canonical = resolveToCanonicalUsername(pool, supplied);
        return canonical != null && service.signInKey(pool, canonical).equals(service.signInKey(pool, sessionUsername));
    }

    // ──────────────────────────── SRP ────────────────────────────

    /** @param recordAuthEvent whether this is one of the flows that record a sign-in event, not USER_AUTH's PASSWORD_SRP */
    private Map<String, Object> handleUserSrpAuth(UserPool pool, UserPoolClient client,
                                                    Map<String, String> authParameters,
                                                    Map<String, String> clientMetadata, boolean recordAuthEvent) {
        String username = authParameters.get("USERNAME");
        String aHex = authParameters.get("SRP_A");
        if (username == null || aHex == null) {
            throw new AwsException("InvalidParameterException", "USERNAME and SRP_A are required", 400);
        }
        validateSecretHash(client, authParameters, username);

        CognitoUser user;
        try {
            user = service.adminGetUser(pool.getId(), username);
        } catch (AwsException exception) {
            if (!CognitoErrors.hidesUnknownUser(client, exception)) {
                throw exception;
            }
            return simulatedSrpChallenge(pool, client, username, aHex, clientMetadata, recordAuthEvent);
        }
        firePreAuthentication(pool, client, user, null, clientMetadata, false);

        requireSignInEligible(user);
        if (user.getSrpVerifier() == null) {
            throw new AwsException("NotAuthorizedException", "User does not support SRP auth", 400);
        }

        return buildSrpChallenge(pool, client, user, aHex, clientMetadata, null, recordAuthEvent);
    }

    /**
     * The PASSWORD_VERIFIER challenge an unknown user gets when the client prevents user existence errors.
     * AWS answers the first SRP step with a simulated response that carries "the same salt and an internal
     * user ID in UUID format for the same username and user pool combination", so the salt, the verifier
     * behind SRP_B and, in a {@code UsernameAttributes} pool, the user ID each come from their own
     * {@link CognitoService#simulatedUserBytes} rather than at random. The proof then fails as a wrong
     * password does.
     */
    private Map<String, Object> simulatedSrpChallenge(UserPool pool, UserPoolClient client, String username,
                                                      String aHex, Map<String, String> clientMetadata,
                                                      boolean recordAuthEvent) {
        List<String> usernameAttributes = pool.getUsernameAttributes();
        String srpUsername = usernameAttributes == null || usernameAttributes.isEmpty()
                ? username
                : CognitoService.randomStyleUuid(service.simulatedUserBytes(pool, username, "user-id")).toString();
        byte[] salt = Arrays.copyOf(service.simulatedUserBytes(pool, username, "srp-salt"), 16);
        String saltHex = HexFormat.of().formatHex(salt);
        BigInteger privateKey = new BigInteger(1, service.simulatedUserBytes(pool, username, "srp-verifier"));
        String verifierHex = CognitoSrpHelper.G.modPow(privateKey, CognitoSrpHelper.N).toString(16);
        return buildSrpChallenge(pool, client, srpUsername, saltHex, verifierHex, false, aHex, clientMetadata,
                null, recordAuthEvent);
    }

    private Map<String, Object> buildSrpChallenge(UserPool pool, UserPoolClient client, CognitoUser user,
                                                  String aHex, Map<String, String> clientMetadata,
                                                  CustomAuthSession custom, boolean recordAuthEvent) {
        return buildSrpChallenge(pool, client, user.getUsername(), user.getSrpSalt(), user.getSrpVerifier(), true,
                aHex, clientMetadata, custom, recordAuthEvent);
    }

    /** @param userExists false for {@link #simulatedSrpChallenge}, whose proof is refused whatever it is */
    private Map<String, Object> buildSrpChallenge(UserPool pool, UserPoolClient client, String username,
                                                  String saltHex, String verifierHex, boolean userExists,
                                                  String aHex, Map<String, String> clientMetadata,
                                                  CustomAuthSession custom, boolean recordAuthEvent) {
        validateSrpPublicValue(aHex);
        String[] serverB = CognitoSrpHelper.generateServerB(verifierHex);
        String bHex = serverB[0];
        String bPublicHex = serverB[1];

        String sessionToken = buildSessionToken(pool.getId(), username, client.getClientId());

        byte[] secretBlock = new byte[16];
        new SecureRandom().nextBytes(secretBlock);
        String secretBlockBase64 = Base64.getEncoder().encodeToString(secretBlock);

        purgeExpired(srpSessions, SrpSession::expiresAt);
        Instant issuedAt = clock.instant();
        synchronized (simulatedSrpSessions) {
            simulatedSrpSessions.values().removeIf(state -> sessionExpired(state.expiresAt(), issuedAt));
        }
        SrpSession srp = new SrpSession(pool.getId(), username, client.getClientId(),
                aHex, bHex, bPublicHex, secretBlockBase64,
                clientMetadata == null ? Map.of() : clientMetadata, sessionExpiry(client, issuedAt),
                recordAuthEvent, userExists);
        if (!userExists) {
            storeSimulatedSrpSession(sessionToken, srp);
        } else if (custom == null) {
            srpSessions.put(sessionToken, srp);
        } else {
            custom.srpSession = srp;
            custom.currentChallengeName = "PASSWORD_VERIFIER";
            custom.history.add(new HashMap<>(Map.of("challengeName", "PASSWORD_VERIFIER")));
            issueCustomAuthToken(sessionToken, custom, client);
        }

        Map<String, Object> result = new HashMap<>();
        result.put("ChallengeName", "PASSWORD_VERIFIER");
        result.put("Session", sessionToken);
        result.put("ChallengeParameters", Map.of(
                "SALT", saltHex,
                "SRP_B", bPublicHex,
                "SECRET_BLOCK", secretBlockBase64,
                "USERNAME", username,
                "USER_ID_FOR_SRP", username
        ));
        return result;
    }

    /** Any made-up username starts one of these, so past the cap the oldest makes room, never a real user's session. */
    private void storeSimulatedSrpSession(String sessionToken, SrpSession srp) {
        synchronized (simulatedSrpSessions) {
            if (simulatedSrpSessions.size() >= MAX_USER_AUTH_SESSIONS_PER_PARTITION) {
                simulatedSrpSessions.pollFirstEntry();
            }
            simulatedSrpSessions.put(sessionToken, srp);
        }
    }

    private SrpSession findSrpSession(String session) {
        if (session == null) {
            return null;
        }
        SrpSession srp = srpSessions.get(session);
        if (srp != null) {
            return srp;
        }
        synchronized (simulatedSrpSessions) {
            return simulatedSrpSessions.get(session);
        }
    }

    private void removeSrpSession(String session) {
        srpSessions.remove(session);
        synchronized (simulatedSrpSessions) {
            simulatedSrpSessions.remove(session);
        }
    }

    private Map<String, Object> handlePasswordVerifierChallenge(UserPool pool, UserPoolClient client,
                                                                 String session, Map<String, String> responses,
                                                                 Map<String, String> clientMetadata) {
        CustomAuthToken customToken =
                session == null ? null : customAuthSessions.get(session);
        if (customToken != null) {
            if (sessionExpired(customToken.expiresAt())) {
                customAuthSessions.remove(session);
                throw sessionExpiredException();
            }
            return verifyPasswordWithinCustomAuth(pool, client, session, customToken.state(), responses,
                    clientMetadata);
        }

        SrpSession srp = findSrpSession(session);
        if (srp == null) throw new AwsException("NotAuthorizedException", "Session not found", 400);
        if (sessionExpired(srp.expiresAt())) {
            removeSrpSession(session);
            throw sessionExpiredException();
        }
        CognitoUser user = verifySrpProof(pool, client, srp, responses);

        Map<String, String> effectiveMetadata = (clientMetadata != null && !clientMetadata.isEmpty())
                ? clientMetadata : srp.clientMetadata();
        srpSessions.remove(session);
        String authEventId = srp.recordAuthEvent() ? service.recordSignInEvent(pool, user, true) : null;

        if (user.isTemporaryPassword() || "FORCE_CHANGE_PASSWORD".equals(user.getUserStatus())) {
            return buildNewPasswordRequiredChallenge(pool, client, user, authEventId);
        }

        return completePrimaryAuth(pool, client, user, "TokenGeneration_Authentication", effectiveMetadata,
                authEventId);
    }

    private static void validateSrpPublicValue(String aHex) {
        if (aHex == null || aHex.isBlank()) {
            throw new AwsException("InvalidParameterException", "SRP_A is required", 400);
        }
        try {
            BigInteger publicA = new BigInteger(aHex, 16);
            if (publicA.signum() <= 0 || publicA.mod(CognitoSrpHelper.N).signum() == 0) {
                throw new NumberFormatException("Invalid SRP public value");
            }
        } catch (NumberFormatException invalid) {
            throw new AwsException("InvalidParameterException", "Invalid SRP_A", 400);
        }
    }

    private CognitoUser verifySrpProof(UserPool pool, UserPoolClient client, SrpSession srp,
                                       Map<String, String> responses) {
        if (!pool.getId().equals(srp.userPoolId()) || !client.getClientId().equals(srp.clientId())) {
            throw new AwsException("NotAuthorizedException", "Session does not match client", 400);
        }

        String username = responses.get("USERNAME");
        String claimSignature = responses.get("PASSWORD_CLAIM_SIGNATURE");
        String timestamp = responses.get("TIMESTAMP");
        if (username == null || claimSignature == null || timestamp == null) {
            throw new AwsException("InvalidParameterException",
                    "USERNAME, PASSWORD_CLAIM_SIGNATURE and TIMESTAMP are required", 400);
        }
        if (!service.signInKey(pool, username).equals(service.signInKey(pool, srp.username()))) {
            throw new AwsException("NotAuthorizedException", "Session does not match user", 400);
        }
        validateSecretHash(client, responses, username);
        if (!srp.userExists()) {
            throw CognitoErrors.incorrectCredentials();
        }

        CognitoUser user = service.adminGetUser(pool.getId(), username);
        requireSignInEligible(user);
        if (user.getSrpVerifier() == null) {
            throw new AwsException("NotAuthorizedException", "User does not support SRP auth", 400);
        }

        byte[] sessionKey = CognitoSrpHelper.computeSessionKey(srp.aHex(), srp.bHex(), srp.bPublicHex(), user.getSrpVerifier());
        byte[] secretBlock = Base64.getDecoder().decode(srp.secretBlockBase64());
        boolean valid = CognitoSrpHelper.verifySignature(sessionKey, pool.getId(), user.getUsername(),
                secretBlock, timestamp, claimSignature);
        if (!valid || !srp.secretBlockBase64().equals(responses.get("PASSWORD_CLAIM_SECRET_BLOCK"))) {
            if (srp.recordAuthEvent()) {
                service.recordSignInEvent(pool, user, false);
            }
            throw CognitoErrors.incorrectCredentials();
        }
        return user;
    }

    // ──────────────────────────── USER_AUTH (choice-based) ────────────────────────────

    /** Only the OTP factor matching the confirmed contact can stand in for the first sign-in. */
    String confirmedSignUpSession(UserPool pool, UserPoolClient client, CognitoUser user, String attribute) {
        SignUpProof proof = new SignUpProof(user.getAttributes().get("sub"), attribute,
                user.getAttributes().get(attribute));
        if (!eligibleForConfirmation(pool, client, user, proof)) {
            return null;
        }
        return storeUserAuthSession(pool, client, user.getUsername(), CONFIRMED_SIGN_UP, true, null, proof);
    }

    private boolean eligibleForConfirmation(UserPool pool, UserPoolClient client, CognitoUser user, SignUpProof proof) {
        return user.isEnabled() && "CONFIRMED".equals(user.getUserStatus()) && !user.isTemporaryPassword()
                && !"ON".equals(pool.getMfaConfiguration())
                && managedLoginFirstFactors(pool, client).contains(proof.factor())
                && allowedUserAuthChallenges(pool, user).contains(proof.factor())
                && proof.sub() != null && proof.sub().equals(user.getAttributes().get("sub"))
                && proof.destination().equals(user.getAttributes().get(proof.attribute()))
                && Boolean.parseBoolean(user.getAttributes().get(proof.attribute() + "_verified"));
    }

    /** The session determines the user and factor. Recheck eligibility in case either changed since confirmation. */
    private CognitoUser authenticateConfirmation(UserPool pool, UserPoolClient client, UserAuthSession state,
                                                Map<String, String> metadata) {
        CognitoUser user = service.adminGetUser(pool.getId(), state.username());
        if (!eligibleForConfirmation(pool, client, user, state.signUp())) {
            throw new AwsException("NotAuthorizedException", "Invalid sign-up session", 400);
        }
        firePreAuthentication(pool, client, user, null, metadata, false);
        return user;
    }

    CognitoUser signInAfterConfirmation(UserPool pool, UserPoolClient client, String session) {
        UserAuthSession state = consumeUserAuthSession(pool, client, session, CONFIRMED_SIGN_UP);
        CognitoUser user = authenticateConfirmation(pool, client, state, Map.of());
        firePostAuthentication(pool, client, user, Map.of(), false);
        return user;
    }

    /**
     * Entry point for the {@code USER_AUTH} choice-based flow. {@code PASSWORD} and
     * {@code PASSWORD_SRP} reuse {@link #authenticateWithPassword} and {@link #handleUserSrpAuth}
     * unchanged rather than reverifying the same credential a second way.
     */
    private Map<String, Object> handleUserAuth(UserPool pool, UserPoolClient client,
                                                Map<String, String> params, String session,
                                                Map<String, String> clientMetadata) {
        // AWS requires the Essentials tier or higher for USER_AUTH.
        if ("LITE".equals(pool.getUserPoolTier())) {
            throw new AwsException("InvalidParameterException",
                    "USER_AUTH requires the user pool to be in the Essentials tier or higher", 400);
        }
        if (session != null) {
            UserAuthSession state = findUserAuthSession(pool, client, session, CONFIRMED_SIGN_UP);
            String login = params.getOrDefault("USERNAME", state.username());
            if (!isSessionUser(pool, login, state.username())) {
                throw new AwsException("NotAuthorizedException", "Session does not match user", 400);
            }
            validateSecretHash(client, params, login);
            // Only one validated request may run authentication triggers and issue tokens.
            consumeUserAuthSession(pool, client, session, CONFIRMED_SIGN_UP);
            CognitoUser confirmed = authenticateConfirmation(pool, client, state, clientMetadata);
            return completePrimaryAuth(pool, client, confirmed, "TokenGeneration_Authentication", clientMetadata);
        }
        String username = params.get("USERNAME");
        if (username == null) {
            throw new AwsException("InvalidParameterException", "USERNAME is required", 400);
        }
        validateSecretHash(client, params, username);
        String preferred = params.get("PREFERRED_CHALLENGE");
        if (preferred != null && !PREFERRED_CHALLENGES.contains(preferred)) {
            throw new AwsException("InvalidParameterException",
                    "The preferred challenge must be one of the supported challenges. " + PREFERRED_CHALLENGES, 400);
        }
        CognitoUser user;
        try {
            user = service.adminGetUser(pool.getId(), username);
        } catch (AwsException exception) {
            if (!CognitoErrors.hidesUnknownUser(client, exception)) {
                throw exception;
            }
            return simulatedUserAuthChallenge(pool, client, username, preferred);
        }
        List<String> available = signInChallenges(pool, user);
        if (available.isEmpty()) {
            throw new AwsException("NotAuthorizedException",
                    "No USER_AUTH challenge is available for this user", 400);
        }

        // AWS answers a preferred challenge the user cannot take, because the sign-in policy leaves it out
        // or the user has not set it up, as it answers none: with the choice of those they can take.
        if (preferred == null || !available.contains(preferred)) {
            return userAuthChallengeResponse(pool, client, user, "SELECT_CHALLENGE", available,
                    Map.of("USERNAME", user.getUsername()));
        }
        return startUserAuthChallenge(pool, client, user, preferred, available, true, params, clientMetadata);
    }

    /**
     * Responds to {@code SELECT_CHALLENGE}: {@code ANSWER} names the chosen factor. If the same
     * request already carries that factor's answer ({@code PASSWORD} or {@code SRP_A}), this
     * completes in one round trip instead of two.
     */
    private Map<String, Object> handleSelectChallenge(UserPool pool, UserPoolClient client, String session,
                                                        Map<String, String> responses,
                                                        Map<String, String> clientMetadata) {
        rejectSimulatedUser(consumeUserAuthSession(pool, client, session, "SELECT_CHALLENGE"));
        String username = responses.get("USERNAME");
        String answer = responses.get("ANSWER");
        if (username == null || answer == null) {
            throw new AwsException("InvalidParameterException", "USERNAME and ANSWER are required", 400);
        }
        validateSecretHash(client, responses, username);
        CognitoUser user = service.adminGetUser(pool.getId(), username);
        List<String> available = signInChallenges(pool, user);
        return startUserAuthChallenge(pool, client, user, answer, available, false, responses, clientMetadata);
    }

    /**
     * Starts {@code challenge} for {@code user}. {@code advertiseAvailable} says whether the
     * challenge response may carry {@code AvailableChallenges}: only {@code InitiateAuthResponse}
     * and {@code AdminInitiateAuthResponse} declare that member, so the {@code SELECT_CHALLENGE}
     * path (a RespondToAuthChallenge response) passes {@code false}.
     */
    private Map<String, Object> startUserAuthChallenge(UserPool pool, UserPoolClient client, CognitoUser user,
                                                          String challenge, List<String> available,
                                                          boolean advertiseAvailable,
                                                          Map<String, String> params, Map<String, String> clientMetadata) {
        if (!available.contains(challenge)) {
            throw new AwsException("InvalidParameterException",
                    challenge + " is not an available challenge for this user", 400);
        }
        List<String> advertised = advertiseAvailable ? available : null;
        return switch (challenge) {
            case "PASSWORD" -> params.containsKey("PASSWORD")
                    ? authenticateWithPassword(pool, client, params, clientMetadata, false)
                    : userAuthChallengeResponse(pool, client, user, "PASSWORD", advertised,
                            Map.of("USERNAME", user.getUsername()));
            case "PASSWORD_SRP" -> params.containsKey("SRP_A")
                    ? handleUserSrpAuth(pool, client, params, clientMetadata, false)
                    : userAuthChallengeResponse(pool, client, user, "PASSWORD_SRP", advertised,
                            Map.of("USERNAME", user.getUsername()));
            case "EMAIL_OTP" -> issueOtpChallenge(pool, client, user, "EMAIL_OTP", "email", "EMAIL",
                    advertised, clientMetadata);
            case "SMS_OTP" -> issueOtpChallenge(pool, client, user, "SMS_OTP", "phone_number", "SMS",
                    advertised, clientMetadata);
            case "WEB_AUTHN" -> issueWebAuthnChallenge(pool, client, user, advertised, clientMetadata);
            default -> throw new AwsException("InvalidParameterException",
                    challenge + " is not a supported challenge", 400);
        };
    }

    private Map<String, Object> issueOtpChallenge(UserPool pool, UserPoolClient client, CognitoUser user,
                                                    String challengeName, String attributeName, String deliveryMedium,
                                                    List<String> available, Map<String, String> clientMetadata) {
        firePreAuthentication(pool, client, user, null, clientMetadata, false);
        VerificationCode.Purpose purpose = "EMAIL_OTP".equals(challengeName)
                ? VerificationCode.Purpose.EMAIL_OTP : VerificationCode.Purpose.SMS_OTP;
        Map<String, Object> customMessage = customEmailSenderTakesOver(pool, deliveryMedium) ? Map.of()
                : fireCustomMessage(pool, client, user, "CustomMessage_Authentication", null);
        Map<String, String> challengeParams = new HashMap<>(
                service.issueSignInOtp(pool, client, user, purpose, attributeName, deliveryMedium, customMessage));
        challengeParams.put("USERNAME", user.getUsername());
        return userAuthChallengeResponse(pool, client, user, challengeName, available, challengeParams);
    }

    /**
     * Issues a {@code WEB_AUTHN} challenge: {@code CREDENTIAL_REQUEST_OPTIONS} is the
     * {@code PublicKeyCredentialRequestOptionsJSON} to pass to the browser or platform, allowing the
     * user's registered passkeys, and its challenge stays with the session.
     */
    private Map<String, Object> issueWebAuthnChallenge(UserPool pool, UserPoolClient client, CognitoUser user,
                                                       List<String> available, Map<String, String> clientMetadata) {
        firePreAuthentication(pool, client, user, null, clientMetadata, false);
        byte[] challenge = service.newWebAuthnChallenge();
        String options;
        try {
            options = service.webAuthnRequestOptions(pool, user, challenge,
                    Duration.ofMinutes(client.getAuthSessionValidity()).toMillis());
        } catch (AwsException e) {
            if (!"WebAuthnConfigurationMissingException".equals(e.getErrorCode())) {
                throw e;
            }
            throw new AwsException("InvalidUserPoolConfigurationException", e.getMessage(), 400);
        }
        Map<String, String> challengeParams = new HashMap<>();
        challengeParams.put("CREDENTIAL_REQUEST_OPTIONS", options);
        challengeParams.put("USERNAME", user.getUsername());
        return userAuthChallengeResponse(pool, client, user.getUsername(), "WEB_AUTHN", available, challengeParams,
                true, challenge);
    }

    /**
     * Answers a {@code WEB_AUTHN} challenge: {@code CREDENTIAL} is the {@code AuthenticationResponseJSON}
     * signed over the session's challenge by one of the user's passkeys. A passkey that verified the user
     * satisfies MFA for a user who turned passkey MFA on, in a pool whose
     * {@code WebAuthnConfiguration.FactorConfiguration} is {@code MULTI_FACTOR_WITH_USER_VERIFICATION};
     * otherwise the pool's MFA rules apply as after a password.
     */
    private Map<String, Object> handleWebAuthnChallengeResponse(UserPool pool, UserPoolClient client, String session,
                                                                Map<String, String> responses,
                                                                Map<String, String> clientMetadata) {
        UserAuthSession state = consumeUserAuthSession(pool, client, session, "WEB_AUTHN");
        rejectSimulatedUser(state);
        String username = responses.get("USERNAME");
        String credential = responses.get("CREDENTIAL");
        if (username == null || credential == null) {
            throw new AwsException("InvalidParameterException", "USERNAME and CREDENTIAL are required", 400);
        }
        validateSecretHash(client, responses, username);
        CognitoUser user = service.adminGetUser(pool.getId(), username);
        if (!user.getUsername().equals(state.username())) {
            throw new AwsException("NotAuthorizedException", "Session does not match user", 400);
        }
        requireSignInEligible(user);
        // For a user whose passkey stands in for MFA, the assertion must verify the user.
        boolean userVerified = service.verifyWebAuthnSignIn(pool, user.getUsername(), state.webAuthnChallenge(),
                credential);
        user = service.adminGetUser(pool.getId(), user.getUsername());
        if (userVerified && passkeySatisfiesMfa(pool, user)) {
            return authenticationResult(pool, client, user, "TokenGeneration_Authentication", clientMetadata);
        }
        return completePrimaryAuth(pool, client, user, "TokenGeneration_Authentication", clientMetadata);
    }

    /** Whether the pool lets a passkey that verified the user stand in for MFA. */
    static boolean passkeyMfaAllowed(UserPool pool) {
        return pool.getWebAuthnConfiguration() != null
                && "MULTI_FACTOR_WITH_USER_VERIFICATION".equals(pool.getWebAuthnConfiguration().getFactorConfiguration());
    }

    /**
     * Whether a user-verified passkey sign-in satisfies MFA for {@code user}. AWS needs both the pool's
     * {@code FactorConfiguration} and the user's own {@code WebAuthnMfaSettings}: the pool only makes
     * passkey MFA possible, and each user opts in.
     */
    static boolean passkeySatisfiesMfa(UserPool pool, CognitoUser user) {
        return passkeyMfaAllowed(pool) && user.isWebAuthnMfaEnabled();
    }

    private Map<String, Object> handleOtpChallengeResponse(UserPool pool, UserPoolClient client, String challengeName,
                                                             Map<String, String> responses,
                                                             Map<String, String> clientMetadata) {
        String username = responses.get("USERNAME");
        boolean isEmail = "EMAIL_OTP".equals(challengeName);
        String codeParam = isEmail ? "EMAIL_OTP_CODE" : "SMS_OTP_CODE";
        String code = responses.get(codeParam);
        if (username == null || code == null) {
            throw new AwsException("InvalidParameterException", "USERNAME and " + codeParam + " are required", 400);
        }
        validateSecretHash(client, responses, username);
        CognitoUser user = service.adminGetUser(pool.getId(), username);
        requirePasswordlessEligible(user);
        String destination = service.consumeSignInOtp(pool.getId(), user.getUsername(),
                isEmail ? VerificationCode.Purpose.EMAIL_OTP : VerificationCode.Purpose.SMS_OTP, code);
        service.markAttributeVerified(pool.getId(), user.getUsername(), isEmail ? "email" : "phone_number",
                destination);
        service.confirmByOneTimePassword(pool.getId(), user.getUsername());
        user = service.adminGetUser(pool.getId(), user.getUsername());

        if (user.isTemporaryPassword() || "FORCE_CHANGE_PASSWORD".equals(user.getUserStatus())) {
            return buildNewPasswordRequiredChallenge(pool, client, user);
        }
        return completePrimaryAuth(pool, client, user, "TokenGeneration_Authentication", clientMetadata);
    }

    /**
     * Builds a USER_AUTH challenge response and tracks its session. {@code available} is the
     * {@code AvailableChallenges} list to emit, or {@code null} to leave the member out, which
     * RespondToAuthChallenge responses must do because their shape does not declare it.
     */
    private Map<String, Object> userAuthChallengeResponse(UserPool pool, UserPoolClient client, CognitoUser user,
                                                            String challengeName, List<String> available,
                                                            Map<String, String> challengeParameters) {
        return userAuthChallengeResponse(pool, client, user.getUsername(), challengeName, available,
                challengeParameters, true, null);
    }

    private Map<String, Object> userAuthChallengeResponse(UserPool pool, UserPoolClient client, String username,
                                                            String challengeName, List<String> available,
                                                            Map<String, String> challengeParameters,
                                                            boolean userExists) {
        return userAuthChallengeResponse(pool, client, username, challengeName, available, challengeParameters,
                userExists, null);
    }

    /** {@code webAuthnChallenge} is the challenge a {@code WEB_AUTHN} answer must sign, kept with the session. */
    private Map<String, Object> userAuthChallengeResponse(UserPool pool, UserPoolClient client, String username,
                                                            String challengeName, List<String> available,
                                                            Map<String, String> challengeParameters,
                                                            boolean userExists, byte[] webAuthnChallenge) {
        String session = storeUserAuthSession(pool, client, username, challengeName, userExists,
                webAuthnChallenge, null);
        Map<String, Object> result = new HashMap<>();
        result.put("ChallengeName", challengeName);
        result.put("Session", session);
        result.put("ChallengeParameters", challengeParameters);
        if (available != null) {
            result.put("AvailableChallenges", available);
        }
        return result;
    }

    private String storeUserAuthSession(UserPool pool, UserPoolClient client, String username, String challengeName,
                                        boolean userExists, byte[] webAuthnChallenge, SignUpProof proof) {
        String session = userAuthSessionToken(pool.getId(), client.getClientId());
        synchronized (userAuthSessionLock) {
            Instant issuedAt = clock.instant();
            // Each entry uses its own client's lifetime, even after a clock rollback.
            userAuthSessions.values().removeIf(state -> sessionExpired(state.expiresAt(), issuedAt));
            simulatedUserAuthSessions.values().removeIf(state -> sessionExpired(state.expiresAt(), issuedAt));
            LinkedHashMap<String, UserAuthSession> store = userExists
                    ? userAuthSessions : simulatedUserAuthSessions;
            if (store.size() >= MAX_USER_AUTH_SESSIONS_PER_PARTITION) {
                Iterator<String> tokens = store.keySet().iterator();
                tokens.next();
                tokens.remove();
            }
            store.put(session, new UserAuthSession(pool.getId(), username, client.getClientId(),
                    challengeName, sessionExpiry(client, issuedAt), userExists, webAuthnChallenge, proof));
        }
        return session;
    }

    /**
     * Validates that {@code session} was issued by {@link #userAuthChallengeResponse} for
     * {@code expectedChallenge} against this same pool and client, and consumes it so it cannot
     * be replayed against a second RespondToAuthChallenge call.
     */
    private UserAuthSession consumeUserAuthSession(UserPool pool, UserPoolClient client, String session,
                                                   String expectedChallenge) {
        UserAuthSession state;
        synchronized (userAuthSessionLock) {
            state = session == null ? null : userAuthSessions.remove(session);
            if (state == null && session != null) {
                state = simulatedUserAuthSessions.remove(session);
            }
        }
        return checkUserAuthSession(pool, client, state, expectedChallenge);
    }

    /**
     * As {@link #consumeUserAuthSession}, but leaves the session in place, for a caller that removes it only
     * once its answer is right.
     */
    private UserAuthSession findUserAuthSession(UserPool pool, UserPoolClient client, String session,
                                                String expectedChallenge) {
        UserAuthSession state;
        synchronized (userAuthSessionLock) {
            state = session == null ? null : userAuthSessions.get(session);
            if (state == null && session != null) {
                state = simulatedUserAuthSessions.get(session);
            }
        }
        return checkUserAuthSession(pool, client, state, expectedChallenge);
    }

    private UserAuthSession checkUserAuthSession(UserPool pool, UserPoolClient client, UserAuthSession state,
                                                 String expectedChallenge) {
        if (state == null || !expectedChallenge.equals(state.challengeName())) {
            throw new AwsException("NotAuthorizedException", "Session not found", 400);
        }
        if (sessionExpired(state.expiresAt())) {
            throw sessionExpiredException();
        }
        if (!state.userPoolId().equals(pool.getId()) || !state.clientId().equals(client.getClientId())) {
            throw new AwsException("NotAuthorizedException", "Session does not match client", 400);
        }
        return state;
    }

    private void rejectSimulatedUser(UserAuthSession session) {
        if (!session.userExists()) {
            throw CognitoErrors.incorrectCredentials();
        }
    }

    /**
     * The challenge an unknown user gets when the client prevents user existence errors, from the pool's
     * allowed factors. A PREFERRED_CHALLENGE is answered as a known user's is: with that challenge when the
     * policy allows it, and with SELECT_CHALLENGE when not. Without one, the challenge is picked at random.
     */
    private Map<String, Object> simulatedUserAuthChallenge(UserPool pool, UserPoolClient client, String username,
                                                           String preferred) {
        List<String> available = configuredUserAuthChallenges(pool);
        if (available.isEmpty()) {
            throw CognitoErrors.incorrectCredentials();
        }
        String challenge;
        if (preferred == null) {
            challenge = available.get(ThreadLocalRandom.current().nextInt(available.size()));
        } else {
            challenge = available.contains(preferred) ? preferred : "SELECT_CHALLENGE";
        }
        return userAuthChallengeResponse(pool, client, username, challenge, available,
                Map.of("USERNAME", username), false);
    }

    private List<String> configuredUserAuthChallenges(UserPool pool) {
        List<String> supported = new ArrayList<>();
        for (String name : allowedFirstAuthFactors(pool)) {
            if ("PASSWORD".equals(name) || "EMAIL_OTP".equals(name) || "SMS_OTP".equals(name)) {
                supported.add(name);
            }
        }
        return supported;
    }

    /**
     * The pool's {@code SignInPolicy.AllowedFirstAuthFactors} without duplicates, or {@code PASSWORD} alone
     * when it names none: AWS's DescribeUserPool reports {@code ["PASSWORD"]} for a pool created without a
     * sign-in policy. Floci now stores that default too, but a pool it persisted earlier may have none.
     */
    static List<String> allowedFirstAuthFactors(UserPool pool) {
        Map<String, Object> policies = pool.getPolicies();
        if (policies == null || !(policies.get("SignInPolicy") instanceof Map<?, ?> signInPolicy)
                || !(signInPolicy.get("AllowedFirstAuthFactors") instanceof List<?> factors) || factors.isEmpty()) {
            return List.of("PASSWORD");
        }
        List<String> names = new ArrayList<>();
        for (Object factor : factors) {
            if (factor instanceof String name && !names.contains(name)) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * The USER_AUTH challenges this user qualifies for that the pool's sign-in policy allows. The
     * policy's {@code PASSWORD} covers both PASSWORD and PASSWORD_SRP, and a pool with no policy
     * allows PASSWORD alone, as AWS's default does.
     */
    private List<String> allowedUserAuthChallenges(UserPool pool, CognitoUser user) {
        List<String> available = availableUserAuthChallenges(user);
        List<String> allowed = allowedFirstAuthFactors(pool);
        available.removeIf(challenge -> !allowed.contains("PASSWORD_SRP".equals(challenge) ? "PASSWORD" : challenge));
        // Where MFA is optional, AWS lets a user who has turned on an MFA factor sign in with a password
        // only, so that the second factor still follows. A user who turned passkey MFA on keeps WEB_AUTHN,
        // since a user-verified passkey satisfies MFA on its own.
        if ("OPTIONAL".equals(pool.getMfaConfiguration()) && !mfaFactors(pool, user).isEmpty()) {
            boolean passkeyIsMfa = passkeySatisfiesMfa(pool, user);
            available.removeIf(challenge -> !"PASSWORD".equals(challenge) && !"PASSWORD_SRP".equals(challenge)
                    && !(passkeyIsMfa && "WEB_AUTHN".equals(challenge)));
        }
        // Where MFA is required, a passkey is a sign-in choice only for a user whose passkey satisfies MFA.
        if ("ON".equals(pool.getMfaConfiguration()) && !passkeySatisfiesMfa(pool, user)) {
            available.remove("WEB_AUTHN");
        }
        return available;
    }

    private static boolean hasContact(CognitoUser user, String attributeName) {
        String value = user.getAttributes().get(attributeName);
        return value != null && !value.isBlank();
    }

    /**
     * The set of USER_AUTH challenges this user currently qualifies for. A code goes to an unverified email
     * address or phone number too, and answering it verifies the attribute.
     */
    private List<String> availableUserAuthChallenges(CognitoUser user) {
        List<String> available = new ArrayList<>();
        if (hasPassword(user)) {
            available.add("PASSWORD");
        }
        if (user.getSrpVerifier() != null) {
            available.add("PASSWORD_SRP");
        }
        if (service.verificationServicesConfigured()) {
            if (hasContact(user, "email")) {
                available.add("EMAIL_OTP");
            }
            if (hasContact(user, "phone_number")) {
                available.add("SMS_OTP");
            }
        }
        if (!user.getWebAuthnCredentials().isEmpty()) {
            available.add("WEB_AUTHN");
        }
        return available;
    }

    /**
     * The sign-in factors {@code user} has set up, as GetUserAuthFactors reports them, in the
     * {@code AuthFactorType} enum's order. AWS lists what the user holds, not what the pool's
     * {@code AllowedFirstAuthFactors} permits, so neither that policy nor Floci's code-delivery
     * wiring filters this list. {@code WEB_AUTHN} appears once the user has registered a passkey.
     */
    List<String> configuredUserAuthFactors(CognitoUser user) {
        List<String> factors = new ArrayList<>();
        if (hasPassword(user)) {
            factors.add("PASSWORD");
        }
        if (hasVerifiedAttribute(user, "email")) {
            factors.add("EMAIL_OTP");
        }
        if (hasVerifiedAttribute(user, "phone_number")) {
            factors.add("SMS_OTP");
        }
        if (!user.getWebAuthnCredentials().isEmpty()) {
            factors.add("WEB_AUTHN");
        }
        if (user.getSoftwareTokenMfaSecret() != null) {
            factors.add("SOFTWARE_TOKEN");
        }
        return factors;
    }

    private static boolean hasPassword(CognitoUser user) {
        return user.getPasswordHash() != null;
    }

    private static boolean hasVerifiedAttribute(CognitoUser user, String attributeName) {
        Map<String, String> attrs = user.getAttributes();
        return attrs != null
                && Boolean.parseBoolean(attrs.getOrDefault(attributeName + "_verified", "false"))
                && attrs.get(attributeName) != null;
    }

    /**
     * The factors {@code USER_AUTH} may offer. An unconfirmed user can sign in only with a one-time
     * password, so without one to offer they are refused as every other flow refuses them.
     */
    private List<String> signInChallenges(UserPool pool, CognitoUser user) {
        requirePasswordlessEligible(user);
        List<String> available = allowedUserAuthChallenges(pool, user);
        if (!"UNCONFIRMED".equals(user.getUserStatus())) {
            return available;
        }
        List<String> oneTimePasswords = available.stream().filter(CognitoAuthFlowHandler::isOneTimePassword).toList();
        if (oneTimePasswords.isEmpty()) {
            requireSignInEligible(user);
        }
        return oneTimePasswords;
    }

    private static boolean isOneTimePassword(String challenge) {
        return "EMAIL_OTP".equals(challenge) || "SMS_OTP".equals(challenge);
    }

    private void requirePasswordlessEligible(CognitoUser user) {
        requireEnabled(user);
        if ("RESET_REQUIRED".equals(user.getUserStatus())) {
            throw new AwsException("PasswordResetRequiredException", "Password reset required", 400);
        }
    }

    private void requireSignInEligible(CognitoUser user) {
        requirePasswordlessEligible(user);
        if ("UNCONFIRMED".equals(user.getUserStatus())) {
            throw new AwsException("UserNotConfirmedException", "User is not confirmed", 400);
        }
    }

    /** AWS rejects a disabled user with NotAuthorizedException, not UserNotConfirmedException. */
    private static void requireEnabled(CognitoUser user) {
        if (!user.isEnabled()) {
            throw new AwsException("NotAuthorizedException", "User is disabled.", 400);
        }
    }

    // ──────────────────────────── CUSTOM_AUTH ────────────────────────────

    private Map<String, Object> handleCustomAuth(UserPool pool, UserPoolClient client,
                                                  Map<String, String> authParameters,
                                                  Map<String, String> clientMetadata) {
        String username = authParameters.get("USERNAME");
        if (username == null) throw new AwsException("InvalidParameterException", "USERNAME is required", 400);

        CognitoUser user = service.adminGetUser(pool.getId(), username);
        firePreAuthentication(pool, client, user, null, clientMetadata, false);
        requireEnabled(user);
        if ("RESET_REQUIRED".equals(user.getUserStatus())) {
            throw new AwsException("PasswordResetRequiredException", "Password reset required", 400);
        }

        CustomAuthSession state =
                new CustomAuthSession(pool.getId(), user.getUsername(), client.getClientId());
        state.clientMetadata = clientMetadata == null ? Map.of() : clientMetadata;
        boolean srpAuth = "SRP_A".equals(authParameters.get("CHALLENGE_NAME"));
        if (srpAuth) {
            validateSecretHash(client, authParameters, username);
            validateSrpPublicValue(authParameters.get("SRP_A"));
            requireSignInEligible(user);
            if (user.getSrpVerifier() == null) {
                throw new AwsException("NotAuthorizedException", "User does not support SRP auth", 400);
            }
            state.history.add(new HashMap<>(Map.of("challengeName", "SRP_A", "challengeResult", true)));
        }

        Map<String, Object> defineResp = defineAuthChallenge(pool, client, user, state);
        if (Boolean.TRUE.equals(defineResp.get("failAuthentication"))) {
            throw new AwsException("NotAuthorizedException", "Custom auth failed", 400);
        }
        if (Boolean.TRUE.equals(defineResp.get("issueTokens"))) {
            Map<String, Object> result = new HashMap<>();
            result.put("AuthenticationResult",
                    issueTokens(pool, client, user, "TokenGeneration_Authentication", state.clientMetadata));
            return result;
        }

        String challengeName = (String) defineResp.getOrDefault("challengeName", "CUSTOM_CHALLENGE");
        state.currentChallengeName = challengeName;
        if (srpAuth && "PASSWORD_VERIFIER".equals(challengeName)) {
            return buildSrpChallenge(pool, client, user, authParameters.get("SRP_A"), state.clientMetadata, state,
                    false);
        }

        Map<String, String> publicParams = new HashMap<>();
        publicParams.put("USERNAME", user.getUsername());
        for (Map.Entry<String, String> e : authParameters.entrySet()) {
            if (!"USERNAME".equals(e.getKey()) && !"SRP_A".equals(e.getKey())) {
                publicParams.putIfAbsent(e.getKey(), e.getValue());
            }
        }
        applyCreateResponse(state, challengeName,
                createAuthChallenge(pool, client, user, state, challengeName), publicParams);

        String sessionToken = buildSessionToken(pool.getId(), user.getUsername(), client.getClientId());
        issueCustomAuthToken(sessionToken, state, client);

        Map<String, Object> result = new HashMap<>();
        result.put("ChallengeName", challengeName);
        result.put("Session", sessionToken);
        result.put("ChallengeParameters", publicParams);
        return result;
    }

    private Map<String, Object> handleCustomChallenge(UserPool pool, UserPoolClient client,
                                                       String session, Map<String, String> responses,
                                                       Map<String, String> clientMetadata) {
        CustomAuthSession state = requireCustomSession(pool, client, session, "CUSTOM_CHALLENGE");

        String answer = responses.get("ANSWER");
        if (answer == null) answer = responses.get("custom:ANSWER");
        if (answer == null || answer.isBlank()) {
            throw new AwsException("InvalidParameterException", "ANSWER is required", 400);
        }

        String suppliedUsername = responses.getOrDefault("USERNAME", state.username);
        validateSecretHash(client, responses, suppliedUsername);

        CognitoUser user = service.adminGetUser(pool.getId(), state.username);
        if (!isSessionUser(pool, suppliedUsername, user.getUsername())) {
            throw new AwsException("NotAuthorizedException", "Invalid session for the user.", 400);
        }

        consumeCustomSession(session, state);
        if (clientMetadata != null && !clientMetadata.isEmpty()) {
            state.clientMetadata = clientMetadata;
        }
        boolean answerCorrect = verifyAuthChallenge(pool, client, user, state, answer);
        if (!state.history.isEmpty()) {
            state.history.get(state.history.size() - 1).put("challengeResult", answerCorrect);
        }
        if (state.srpSession != null) {
            return continueCustomSrpAuth(pool, client, user, session, state, clientMetadata);
        }

        Map<String, Object> defineResp = defineAuthChallenge(pool, client, user, state);
        if (Boolean.TRUE.equals(defineResp.get("failAuthentication"))) {
            customAuthSessions.remove(session);
            throw new AwsException("NotAuthorizedException", "Incorrect challenge answer", 400);
        }
        if (Boolean.TRUE.equals(defineResp.get("issueTokens"))) {
            customAuthSessions.remove(session);
            Map<String, Object> result = new HashMap<>();
            result.put("AuthenticationResult",
                    issueTokens(pool, client, user, "TokenGeneration_Authentication", state.clientMetadata));
            return result;
        }

        String nextChallenge = (String) defineResp.getOrDefault("challengeName", "CUSTOM_CHALLENGE");
        state.currentChallengeName = nextChallenge;
        Map<String, String> publicParams = new HashMap<>();
        publicParams.put("USERNAME", state.username);
        applyCreateResponse(state, nextChallenge,
                createAuthChallenge(pool, client, user, state, nextChallenge), publicParams);

        String newSession = buildSessionToken(pool.getId(), state.username, client.getClientId());
        customAuthSessions.remove(session);
        issueCustomAuthToken(newSession, state, client);

        Map<String, Object> result = new HashMap<>();
        result.put("ChallengeName", nextChallenge);
        result.put("Session", newSession);
        result.put("ChallengeParameters", publicParams);
        return result;
    }

    private Map<String, Object> verifyPasswordWithinCustomAuth(UserPool pool, UserPoolClient client,
                                                                String session,
                                                                CustomAuthSession state,
                                                                Map<String, String> responses,
                                                                Map<String, String> clientMetadata) {
        requireCustomSession(pool, client, session, "PASSWORD_VERIFIER");
        if (state.srpSession != null) {
            CognitoUser user = verifySrpProof(pool, client, state.srpSession, responses);
            consumeCustomSession(session, state);
            state.history.get(state.history.size() - 1).put("challengeResult", true);
            return continueCustomSrpAuth(pool, client, user, session, state, clientMetadata);
        }
        if (!state.userPoolId.equals(pool.getId()) || !state.clientId.equals(client.getClientId())) {
            throw new AwsException("NotAuthorizedException", "Session does not match client", 400);
        }

        String password = responses.get("ANSWER");
        if (password == null) password = responses.get("PASSWORD_CLAIM_SIGNATURE");
        if (password == null || password.isBlank()) {
            throw new AwsException("InvalidParameterException", "ANSWER (password) is required", 400);
        }

        CognitoUser user = service.adminGetUser(pool.getId(), state.username);
        boolean passwordOK = user.getPasswordHash() != null
                && user.getPasswordHash().equals(service.hashPassword(password));
        consumeCustomSession(session, state);
        if (clientMetadata != null && !clientMetadata.isEmpty()) {
            state.clientMetadata = clientMetadata;
        }
        if (!state.history.isEmpty()) {
            state.history.get(state.history.size() - 1).put("challengeResult", passwordOK);
        }
        if (!passwordOK) {
            customAuthSessions.remove(session);
            throw CognitoErrors.incorrectCredentials();
        }

        Map<String, Object> defineResp = defineAuthChallenge(pool, client, user, state);
        if (Boolean.TRUE.equals(defineResp.get("failAuthentication"))) {
            customAuthSessions.remove(session);
            throw new AwsException("NotAuthorizedException", "Custom auth failed", 400);
        }
        if (Boolean.TRUE.equals(defineResp.get("issueTokens"))) {
            customAuthSessions.remove(session);
            return completePrimaryAuth(pool, client, user, "TokenGeneration_Authentication", state.clientMetadata);
        }

        String nextChallenge = (String) defineResp.getOrDefault("challengeName", "CUSTOM_CHALLENGE");
        state.currentChallengeName = nextChallenge;
        Map<String, String> publicParams = new HashMap<>();
        publicParams.put("USERNAME", state.username);
        applyCreateResponse(state, nextChallenge,
                createAuthChallenge(pool, client, user, state, nextChallenge), publicParams);

        String newSession = buildSessionToken(pool.getId(), state.username, client.getClientId());
        customAuthSessions.remove(session);
        issueCustomAuthToken(newSession, state, client);

        Map<String, Object> result = new HashMap<>();
        result.put("ChallengeName", nextChallenge);
        result.put("Session", newSession);
        result.put("ChallengeParameters", publicParams);
        return result;
    }

    private CustomAuthSession requireCustomSession(UserPool pool, UserPoolClient client,
                                                    String session, String challengeName) {
        CustomAuthToken token = session == null ? null : customAuthSessions.get(session);
        if (token == null) {
            throw new AwsException("NotAuthorizedException", "Session not found", 400);
        }
        if (sessionExpired(token.expiresAt())) {
            customAuthSessions.remove(session, token);
            throw sessionExpiredException();
        }
        CustomAuthSession state = token.state();
        if (!state.userPoolId.equals(pool.getId()) || !state.clientId.equals(client.getClientId())
                || !challengeName.equals(answeredAs(state.currentChallengeName))) {
            throw new AwsException("NotAuthorizedException", "Invalid session for the user.", 400);
        }
        return state;
    }

    /**
     * The {@code ChallengeName} that answers a custom auth session's current challenge. DefineAuthChallenge can
     * name the challenge anything, but RespondToAuthChallenge takes only {@code ChallengeNameType} values, so a name
     * outside them labels a custom challenge, answered as {@code CUSTOM_CHALLENGE}; the label is what the session's
     * history and the next challenge response carry.
     */
    private static String answeredAs(String challengeName) {
        if (challengeName == null || CHALLENGE_NAME_TYPES.contains(challengeName)) {
            return challengeName;
        }
        return "CUSTOM_CHALLENGE";
    }

    private void consumeCustomSession(String session, CustomAuthSession state) {
        CustomAuthToken token = customAuthSessions.get(session);
        if (token == null || token.state() != state || !customAuthSessions.remove(session, token)) {
            throw new AwsException("NotAuthorizedException", "Session not found", 400);
        }
    }

    private void validateCustomUsername(UserPool pool, UserPoolClient client, CustomAuthSession state,
                                          Map<String, String> responses) {
        String supplied = responses.get("USERNAME");
        if (!isSessionUser(pool, supplied, state.username)) {
            throw new AwsException("NotAuthorizedException", "Invalid session for the user.", 400);
        }
        validateSecretHash(client, responses, supplied);
    }

    private Map<String, Object> continueCustomSrpAuth(UserPool pool, UserPoolClient client, CognitoUser user,
                                                       String session, CustomAuthSession state,
                                                       Map<String, String> clientMetadata) {
        if (clientMetadata != null && !clientMetadata.isEmpty()) {
            state.clientMetadata = clientMetadata;
        }
        Map<String, Object> decision = defineAuthChallenge(pool, client, user, state);
        customAuthSessions.remove(session);
        if (Boolean.TRUE.equals(decision.get("failAuthentication"))) {
            throw new AwsException("NotAuthorizedException", "Custom auth failed", 400);
        }
        boolean passwordChange = user.isTemporaryPassword() || "FORCE_CHANGE_PASSWORD".equals(user.getUserStatus());
        if (!passwordChange && Boolean.TRUE.equals(decision.get("issueTokens"))) {
            return completePrimaryAuth(pool, client, user, "TokenGeneration_Authentication", state.clientMetadata);
        }
        String challengeName = passwordChange ? "NEW_PASSWORD_REQUIRED"
                : (String) decision.getOrDefault("challengeName", "CUSTOM_CHALLENGE");
        if (!"CUSTOM_CHALLENGE".equals(challengeName) && !"NEW_PASSWORD_REQUIRED".equals(challengeName)) {
            throw new AwsException("InvalidLambdaResponseException", "Unexpected custom SRP challenge", 400);
        }
        state.currentChallengeName = challengeName;
        Map<String, String> params = "NEW_PASSWORD_REQUIRED".equals(challengeName)
                ? newPasswordChallengeParameters(user) : new HashMap<>();
        params.put("USERNAME", state.username);
        applyCreateResponse(state, challengeName, "CUSTOM_CHALLENGE".equals(challengeName)
                ? createAuthChallenge(pool, client, user, state, challengeName) : Map.of(), params);
        String next = buildSessionToken(pool.getId(), state.username, client.getClientId());
        issueCustomAuthToken(next, state, client);
        return Map.of("ChallengeName", challengeName, "Session", next, "ChallengeParameters", params);
    }

    // ──────────────────────────── CUSTOM_AUTH triggers + helpers ────────────────────────────

    private Map<String, Object> defineAuthChallenge(UserPool pool, UserPoolClient client, CognitoUser user,
                                                     CustomAuthSession state) {
        Map<String, Object> req = new HashMap<>();
        req.put("session", new ArrayList<>(state.history));
        req.put("userNotFound", false);
        req.put("clientMetadata", state.clientMetadata == null ? Map.of() : state.clientMetadata);
        Map<String, Object> resp = requireCustomAuthTriggerResponse(
                invokeTrigger(pool, client, user, "DefineAuthChallenge",
                        "DefineAuthChallenge_Authentication", req),
                "DefineAuthChallenge");
        if (!resp.containsKey("challengeName")
                && !Boolean.TRUE.equals(resp.get("issueTokens"))
                && !Boolean.TRUE.equals(resp.get("failAuthentication"))) {
            throw customAuthTriggerFailure("InvalidLambdaResponseException",
                    "DefineAuthChallenge trigger returned no challenge decision");
        }
        return resp;
    }

    private Map<String, Object> createAuthChallenge(UserPool pool, UserPoolClient client, CognitoUser user,
                                                     CustomAuthSession state, String challengeName) {
        if (resolveTriggerArn(pool, "CreateAuthChallenge") == null) {
            return Map.of();
        }
        Map<String, Object> req = new HashMap<>();
        req.put("challengeName", challengeName);
        req.put("session", new ArrayList<>(state.history));
        req.put("clientMetadata", state.clientMetadata == null ? Map.of() : state.clientMetadata);
        return requireCustomAuthTriggerResponse(
                invokeTrigger(pool, client, user, "CreateAuthChallenge",
                        "CreateAuthChallenge_Authentication", req),
                "CreateAuthChallenge");
    }

    private boolean verifyAuthChallenge(UserPool pool, UserPoolClient client, CognitoUser user,
                                         CustomAuthSession state, String answer) {
        Map<String, Object> req = new HashMap<>();
        req.put("challengeAnswer", answer);
        req.put("privateChallengeParameters",
                state.privateChallengeParameters == null ? Map.of() : state.privateChallengeParameters);
        req.put("clientMetadata", state.clientMetadata == null ? Map.of() : state.clientMetadata);
        Map<String, Object> resp = requireCustomAuthTriggerResponse(
                invokeTrigger(pool, client, user, "VerifyAuthChallengeResponse",
                        "VerifyAuthChallengeResponse_Authentication", req),
                "VerifyAuthChallengeResponse");
        Object v = resp.get("answerCorrect");
        if (v instanceof Boolean b) {
            return b;
        }
        throw customAuthTriggerFailure("InvalidLambdaResponseException",
                "VerifyAuthChallengeResponse trigger returned no answerCorrect flag");
    }

    private Map<String, Object> applyCreateResponse(CustomAuthSession state, String challengeName,
                                                     Map<String, Object> createResp,
                                                     Map<String, String> publicParamsOut) {
        if (createResp != null) {
            Object pub = createResp.get("publicChallengeParameters");
            Object priv = createResp.get("privateChallengeParameters");
            if (pub instanceof Map<?, ?> pubMap) {
                pubMap.forEach((k, v) -> publicParamsOut.put(String.valueOf(k), v == null ? null : String.valueOf(v)));
            }
            if (priv instanceof Map<?, ?> privMap) {
                Map<String, String> typed = new HashMap<>();
                privMap.forEach((k, v) -> typed.put(String.valueOf(k), v == null ? null : String.valueOf(v)));
                state.privateChallengeParameters = typed;
            }
        }
        Map<String, Object> entry = new HashMap<>();
        entry.put("challengeName", challengeName);
        if (createResp != null) entry.put("challengeMetadata", createResp.get("challengeMetadata"));
        state.history.add(entry);
        return entry;
    }

    private enum TriggerErrorKind {
        NOT_CONFIGURED,
        USER_VALIDATION,
        INVOCATION_FAILED,
        INVALID_RESPONSE
    }

    private record TriggerResult(Map<String, Object> response, String errorMessage, boolean configured,
                                 TriggerErrorKind errorKind) {
        static TriggerResult notConfigured() {
            return new TriggerResult(null, null, false, TriggerErrorKind.NOT_CONFIGURED);
        }
        static TriggerResult success(Map<String, Object> response) {
            return new TriggerResult(response, null, true, null);
        }
        static TriggerResult error(TriggerErrorKind kind, String msg) {
            return new TriggerResult(null, msg, true, kind);
        }
        boolean errored() { return configured && errorMessage != null; }
    }

    @SuppressWarnings("unchecked")
    private TriggerResult invokeTrigger(UserPool pool, UserPoolClient client, CognitoUser user,
                                         String triggerKey, String triggerSource,
                                         Map<String, Object> request) {
        if (lambdaService == null) return TriggerResult.notConfigured();
        String functionRef = resolveTriggerArn(pool, triggerKey);
        if (functionRef == null) return TriggerResult.notConfigured();

        String region = regionForPool(pool);
        String clientId = client == null ? CLIENT_ID_NOT_APPLICABLE : client.getClientId();
        Map<String, Object> event = triggerEvent(pool, clientId, user, triggerKey, triggerSource, request);

        try {
            byte[] payload = MAPPER.writeValueAsBytes(event);
            InvokeResult result = lambdaService.invoke(region, functionRef, payload, InvocationType.RequestResponse);
            if (result.getFunctionError() != null) {
                String errorMessage = lambdaFunctionErrorMessage(result);
                String msg = String.format("trigger %s (%s) returned error: %s",
                        triggerKey, functionRef, errorMessage);
                LOG.warnv("Cognito {0}", msg);
                return TriggerResult.error(TriggerErrorKind.USER_VALIDATION, errorMessage);
            }
            if (result.getPayload() == null || result.getPayload().length == 0) {
                return TriggerResult.error(TriggerErrorKind.INVALID_RESPONSE,
                        triggerKey + " trigger returned an empty response");
            }
            Map<String, Object> parsed;
            try {
                parsed = MAPPER.readValue(result.getPayload(), new TypeReference<>() {});
            } catch (JacksonException e) {
                LOG.debugv(e, "Cognito trigger {0} returned malformed JSON", triggerKey);
                return TriggerResult.error(TriggerErrorKind.INVALID_RESPONSE,
                        triggerKey + " trigger returned malformed JSON");
            }
            if (parsed == null) {
                return TriggerResult.error(TriggerErrorKind.INVALID_RESPONSE,
                        triggerKey + " trigger returned a non-object response");
            }
            Object response = parsed.get("response");
            if (response != null && !(response instanceof Map<?, ?>)) {
                return TriggerResult.error(TriggerErrorKind.INVALID_RESPONSE,
                        triggerKey + " trigger returned a non-object response");
            }
            Map<String, Object> respMap = response instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            return TriggerResult.success(respMap);
        } catch (AwsException ae) {
            LOG.warnv("Cognito trigger {0} not invokable: {1}", triggerKey, ae.getMessage());
            return TriggerResult.error(TriggerErrorKind.INVOCATION_FAILED, ae.getMessage());
        } catch (Exception e) {
            LOG.warnv(e, "Cognito trigger {0} invocation failed", triggerKey);
            return TriggerResult.error(TriggerErrorKind.INVOCATION_FAILED, e.getMessage());
        }
    }

    /** The event every trigger receives: the common parameters around the trigger's own request. */
    private Map<String, Object> triggerEvent(UserPool pool, String clientId, CognitoUser user, String triggerKey,
                                             String triggerSource, Map<String, Object> request) {
        Map<String, Object> event = new HashMap<>();
        event.put("version", CLIENT_CREDENTIALS_TRIGGER_SOURCE.equals(triggerSource) ? "3" : "1");
        event.put("region", regionForPool(pool));
        event.put("userPoolId", pool.getId());
        String userName = user == null ? null : user.getUsername();
        if (CLIENT_CREDENTIALS_TRIGGER_SOURCE.equals(triggerSource)) {
            // A client-credentials grant has no user; AWS sends this fixed name in its place.
            userName = "ClientCredentials";
        }
        event.put("userName", userName);
        event.put("callerContext", Map.of(
                "awsSdkVersion", "floci",
                "clientId", clientId));
        event.put("triggerSource", triggerSource);
        Map<String, Object> req = new HashMap<>(request);
        if (user != null) {
            Map<String, String> userAttributes = new LinkedHashMap<>();
            if (user.getAttributes() != null) {
                userAttributes.putAll(user.getAttributes());
            }
            if ("PreAuthentication".equals(triggerKey) || "CustomEmailSender".equals(triggerKey)
                    || "CustomMessage".equals(triggerKey)) {
                userAttributes.put("cognito:user_status", user.getUserStatus());
            }
            req.put("userAttributes", userAttributes);
        }
        event.put("request", req);
        Map<String, Object> response = new HashMap<>();
        if ("CustomMessage".equals(triggerKey)) {
            req.put("linkParameter", "{##Click Here##}");
            response.put("emailMessage", null);
            response.put("emailSubject", null);
            response.put("smsMessage", null);
        }
        if (CLIENT_CREDENTIALS_TRIGGER_SOURCE.equals(triggerSource)) {
            response.put("claimsAndScopeOverrideDetails", null);
        }
        event.put("response", response);
        return event;
    }

    private static String lambdaFunctionErrorMessage(InvokeResult result) {
        String message = LambdaFunctionErrors.errorMessage(MAPPER.reader(), result.getPayload());
        return message != null && !message.isBlank() ? message : result.getFunctionError();
    }

    private Map<String, Object> requireCustomAuthTriggerResponse(TriggerResult result, String triggerName) {
        if (!result.configured()) {
            throw customAuthTriggerFailure("InvalidUserPoolConfigurationException",
                    triggerName + " trigger is not configured");
        }
        if (result.errored()) {
            throw triggerFailure(result, triggerName);
        }
        if (result.response() == null) {
            throw customAuthTriggerFailure("InvalidLambdaResponseException",
                    triggerName + " trigger returned no response");
        }
        return result.response();
    }

    private AwsException triggerFailure(TriggerResult result, String triggerName) {
        if (result.errorKind() == TriggerErrorKind.USER_VALIDATION) {
            return customAuthTriggerFailure("UserLambdaValidationException",
                    triggerName + " failed with error " + result.errorMessage());
        }
        String errorCode = result.errorKind() == TriggerErrorKind.INVALID_RESPONSE
                ? "InvalidLambdaResponseException" : "UnexpectedLambdaException";
        return customAuthTriggerFailure(errorCode, triggerName + " trigger failed: " + result.errorMessage());
    }

    private AwsException customAuthTriggerFailure(String errorCode, String message) {
        return new AwsException(errorCode, message, 400);
    }

    // ──────────────────────────── Pre/Post/PreToken/UserMigration ────────────────────────────

    private void firePreAuthentication(UserPool pool, UserPoolClient client, CognitoUser user,
                                        Map<String, String> validationData, Map<String, String> clientMetadata,
                                        boolean userNotFound) {
        Map<String, Object> req = new HashMap<>();
        req.put("validationData", validationData == null ? Map.of() : validationData);
        req.put("userNotFound", userNotFound);
        req.put("clientMetadata", clientMetadata == null ? Map.of() : clientMetadata);
        TriggerResult result = invokeTrigger(pool, client, user,
                "PreAuthentication", "PreAuthentication_Authentication", req);
        if (result.errored()) {
            throw blockingTriggerFailure(result, "PreAuthentication");
        }
    }

    private void firePostAuthentication(UserPool pool, UserPoolClient client, CognitoUser user,
                                         Map<String, String> clientMetadata, boolean newDeviceUsed) {
        Map<String, Object> req = new HashMap<>();
        req.put("newDeviceUsed", newDeviceUsed);
        req.put("clientMetadata", clientMetadata == null ? Map.of() : clientMetadata);
        TriggerResult result = invokeTrigger(pool, client, user,
                "PostAuthentication", "PostAuthentication_Authentication", req);
        if (result.errored()) {
            throw triggerFailure(result, "PostAuthentication");
        }
    }

    void firePostConfirmation(UserPool pool, UserPoolClient client, CognitoUser user,
                               Map<String, String> clientMetadata, String triggerSource) {
        Map<String, Object> req = new HashMap<>();
        req.put("clientMetadata", clientMetadata == null ? Map.of() : clientMetadata);
        // PostConfirmation is fire-and-forget per AWS Cognito semantics:
        // trigger errors are logged but never block the confirm operation.
        invokeTrigger(pool, client, user, "PostConfirmation", triggerSource, req);
    }

    record PreSignUpResponse(boolean autoConfirmUser, boolean autoVerifyEmail, boolean autoVerifyPhone) {
        static PreSignUpResponse empty() { return new PreSignUpResponse(false, false, false); }
    }

    PreSignUpResponse firePreSignUp(UserPool pool, UserPoolClient client, CognitoUser user,
                                     Map<String, String> validationData,
                                     Map<String, String> clientMetadata,
                                     String triggerSource) {
        Map<String, Object> req = new HashMap<>();
        req.put("validationData", validationData == null ? Map.of() : validationData);
        req.put("clientMetadata", clientMetadata == null ? Map.of() : clientMetadata);
        TriggerResult result = invokeTrigger(pool, client, user, "PreSignUp", triggerSource, req);
        if (result.errored()) {
            throw blockingTriggerFailure(result, "PreSignUp");
        }
        if (!result.configured() || result.response() == null) return PreSignUpResponse.empty();
        Map<String, Object> resp = result.response();
        return new PreSignUpResponse(
                Boolean.TRUE.equals(resp.get("autoConfirmUser")),
                Boolean.TRUE.equals(resp.get("autoVerifyEmail")),
                Boolean.TRUE.equals(resp.get("autoVerifyPhone")));
    }

    /**
     * Fires PreSignUp with triggerSource {@code PreSignUp_AdminCreateUser}. AWS ignores
     * {@code autoConfirmUser}, {@code autoVerifyEmail} and {@code autoVerifyPhone} for this
     * source, so the response is discarded and only a failure changes the outcome.
     */
    void firePreSignUpForAdminCreateUser(UserPool pool, CognitoUser user,
                                         Map<String, String> validationData,
                                         Map<String, String> clientMetadata) {
        Map<String, Object> req = new HashMap<>();
        req.put("validationData", validationData == null ? Map.of() : validationData);
        req.put("clientMetadata", clientMetadata == null ? Map.of() : clientMetadata);
        TriggerResult result = invokeTrigger(pool, null, user, "PreSignUp", "PreSignUp_AdminCreateUser", req);
        if (result.errored()) {
            throw blockingTriggerFailure(result, "PreSignUp");
        }
    }

    /**
     * Maps a failed PreSignUp/PreAuthentication invocation the way Cognito does: a function
     * that returned an error payload surfaces as {@code UserLambdaValidationException}
     * ("&lt;Trigger&gt; failed with error &lt;errorMessage&gt;."), while an uninvokable
     * function or a malformed response keeps the generic Lambda error mapping.
     */
    private AwsException blockingTriggerFailure(TriggerResult result, String triggerName) {
        if (result.errorKind() == TriggerErrorKind.USER_VALIDATION) {
            return new AwsException("UserLambdaValidationException",
                    triggerName + " failed with error " + result.errorMessage() + ".", 400);
        }
        return triggerFailure(result, triggerName);
    }

    /**
     * Fires the CustomMessage trigger, if configured, so the function can override the
     * subject/body Cognito would otherwise deliver. Non-blocking: an unconfigured or
     * failing trigger falls back to the pool's default templated message, mirroring how
     * {@link #firePostConfirmation} tolerates errors. {@code clientMetadata} is the request's
     * ClientMetadata; a sign-in code's event omits the member when it carries none.
     */
    Map<String, Object> fireCustomMessage(UserPool pool, UserPoolClient client, CognitoUser user,
                                           String triggerSource, Map<String, String> clientMetadata) {
        Map<String, Object> req = new HashMap<>();
        req.put("codeParameter", CUSTOM_MESSAGE_CODE_PARAMETER);
        req.put("usernameParameter", null);
        putCustomMessageClientMetadata(req, clientMetadata);
        return customMessageResponse(pool, client, user, triggerSource, req);
    }

    /**
     * Fires the CustomMessage trigger for an AdminCreateUser invitation. The request carries the
     * {@code {username}} and {@code {####}} placeholders, which Cognito fills in after the function
     * returns, and the request's {@code ClientMetadata}. Non-blocking, as for the other sources.
     */
    Map<String, Object> fireCustomMessageForAdminCreateUser(UserPool pool, CognitoUser user,
                                                            Map<String, String> clientMetadata) {
        Map<String, Object> req = new HashMap<>();
        req.put("codeParameter", CUSTOM_MESSAGE_CODE_PARAMETER);
        req.put("usernameParameter", CUSTOM_MESSAGE_USERNAME_PARAMETER);
        putCustomMessageClientMetadata(req, clientMetadata);
        return customMessageResponse(pool, null, user, "CustomMessage_AdminCreateUser", req);
    }

    private static void putCustomMessageClientMetadata(Map<String, Object> request, Map<String, String> clientMetadata) {
        Map<String, String> metadata = requestClientMetadata(clientMetadata);
        if (metadata != null) {
            request.put("clientMetadata", metadata);
        }
    }

    /**
     * Normalizes absent or empty ClientMetadata for each trigger's event shape. CustomMessage
     * omits the member; CustomEmailSender includes it with null.
     */
    private static Map<String, String> requestClientMetadata(Map<String, String> clientMetadata) {
        return clientMetadata == null || clientMetadata.isEmpty() ? null : clientMetadata;
    }

    private Map<String, Object> customMessageResponse(UserPool pool, UserPoolClient client, CognitoUser user,
                                                      String triggerSource, Map<String, Object> request) {
        TriggerResult result = invokeTrigger(pool, client, user, "CustomMessage", triggerSource, request);
        if (!result.configured()) return null;
        if (result.errored()) {
            LOG.warnv("CustomMessage trigger failed for pool {0} (source {1}): {2}",
                    pool.getId(), triggerSource, result.errorMessage());
            return null;
        }
        return result.response();
    }

    boolean hasCustomEmailSender(UserPool pool) {
        return lambdaService != null && resolveTriggerArn(pool, "CustomEmailSender") != null;
    }

    /** Whether a code going by {@code deliveryMedium} goes to the CustomEmailSender, so no CustomMessage shapes it. */
    private boolean customEmailSenderTakesOver(UserPool pool, String deliveryMedium) {
        return "EMAIL".equals(deliveryMedium) && hasCustomEmailSender(pool);
    }

    /**
     * Hands an encrypted code to the pool's CustomEmailSender function, which delivers the email in
     * Cognito's place. Cognito invokes custom sender triggers asynchronously, so the function's own
     * outcome never reaches the caller; a function that cannot be invoked at all throws.
     * {@code clientMetadata} is the request's ClientMetadata, or null when it carries none; the
     * caller passes null for a sign-in code, whose event Cognito sends without InitiateAuth's
     * (measured, eu-west-1, 2026-10-16 and 2026-10-20).
     */
    void fireCustomEmailSender(UserPool pool, String clientId, CognitoUser user, String triggerSource,
                               String encryptedCode, Map<String, String> clientMetadata) {
        Map<String, Object> req = new HashMap<>();
        req.put("type", "customEmailSenderRequestV1");
        req.put("code", encryptedCode);
        req.put("clientMetadata", requestClientMetadata(clientMetadata));
        byte[] payload;
        try {
            payload = MAPPER.writeValueAsBytes(
                    triggerEvent(pool, clientId == null ? CLIENT_ID_NOT_APPLICABLE : clientId,
                            user, "CustomEmailSender", triggerSource, req));
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot serialize the CustomEmailSender event", e);
        }
        lambdaService.invoke(regionForPool(pool), resolveTriggerArn(pool, "CustomEmailSender"), payload,
                InvocationType.Event);
    }

    private CognitoService.ClaimsOverride firePreTokenGeneration(UserPool pool, UserPoolClient client, CognitoUser user,
                                                                  Map<String, String> clientMetadata, String triggerSource,
                                                                  List<String> scopes) {
        if (lambdaService == null || resolveTriggerArn(pool, "PreTokenGeneration") == null) {
            // No trigger to hand the event to: skip reading the user's groups for it.
            return null;
        }
        Map<String, Object> req = new HashMap<>();
        if (user == null) {
            // A machine identity has neither attributes nor groups.
            req.put("userAttributes", Map.of());
            req.put("groupConfiguration", null);
        } else {
            req.put("groupConfiguration", buildGroupConfiguration(pool, user));
        }
        req.put("clientMetadata", clientMetadata == null ? Map.of() : clientMetadata);
        // V2 lambdas (CognitoEventUserPoolsPreTokenGenV2) require `scopes` to deserialize.
        // V1 lambdas tolerate the extra field. Only an OAuth flow has requested scopes to send;
        // the others pass an empty list, which is what the request carries there.
        req.put("scopes", scopes == null ? List.of() : List.copyOf(scopes));
        TriggerResult result = invokeTrigger(pool, client, user, "PreTokenGeneration", triggerSource, req);
        if (!result.configured()) return null;
        if (result.errored()) {
            throw triggerFailure(result, "PreTokenGeneration");
        }

        Map<String, Object> response = result.response();
        if (response == null) return null;

        // V2 response: claimsAndScopeOverrideDetails { idTokenGeneration, accessTokenGeneration, groupOverrideDetails }
        if (response.get("claimsAndScopeOverrideDetails") instanceof Map<?, ?> v2) {
            return parseV2Override(v2);
        }
        // V1 response: claimsOverrideDetails { claimsToAddOrOverride, claimsToSuppress, groupOverrideDetails }
        if (response.get("claimsOverrideDetails") instanceof Map<?, ?> v1) {
            return parseV1Override(v1);
        }
        return null;
    }

    private static CognitoService.ClaimsOverride parseV1Override(Map<?, ?> details) {
        Map<String, Object> claimsToAddOrOverride = asStringObjectMap(details.get("claimsToAddOrOverride"));
        List<String> claimsToSuppress = asStringList(details.get("claimsToSuppress"));

        List<String> groupsToOverride = null;
        List<String> iamRolesToOverride = null;
        String preferredRole = null;
        if (details.get("groupOverrideDetails") instanceof Map<?, ?> g) {
            groupsToOverride = asStringList(g.get("groupsToOverride"));
            iamRolesToOverride = asStringList(g.get("iamRolesToOverride"));
            if (g.get("preferredRole") instanceof String pr) preferredRole = pr;
        }

        if (claimsToAddOrOverride == null && claimsToSuppress == null
                && groupsToOverride == null && iamRolesToOverride == null && preferredRole == null) {
            return null;
        }
        // V1 applies the same claims map to both id and access tokens.
        return new CognitoService.ClaimsOverride(
                claimsToAddOrOverride, claimsToSuppress,
                claimsToAddOrOverride, claimsToSuppress,
                null, null,
                groupsToOverride, iamRolesToOverride, preferredRole);
    }

    private static CognitoService.ClaimsOverride parseV2Override(Map<?, ?> details) {
        Map<String, Object> idAdd = null;
        List<String> idSuppress = null;
        Map<String, Object> accessAdd = null;
        List<String> accessSuppress = null;
        List<String> scopesToAdd = null;
        List<String> scopesToSuppress = null;

        if (details.get("idTokenGeneration") instanceof Map<?, ?> id) {
            idAdd = asStringObjectMap(id.get("claimsToAddOrOverride"));
            idSuppress = asStringList(id.get("claimsToSuppress"));
        }
        if (details.get("accessTokenGeneration") instanceof Map<?, ?> at) {
            accessAdd = asStringObjectMap(at.get("claimsToAddOrOverride"));
            accessSuppress = asStringList(at.get("claimsToSuppress"));
            scopesToAdd = asStringList(at.get("scopesToAdd"));
            scopesToSuppress = asStringList(at.get("scopesToSuppress"));
        }

        List<String> groupsToOverride = null;
        List<String> iamRolesToOverride = null;
        String preferredRole = null;
        if (details.get("groupOverrideDetails") instanceof Map<?, ?> g) {
            groupsToOverride = asStringList(g.get("groupsToOverride"));
            iamRolesToOverride = asStringList(g.get("iamRolesToOverride"));
            if (g.get("preferredRole") instanceof String pr) preferredRole = pr;
        }

        if (idAdd == null && idSuppress == null && accessAdd == null && accessSuppress == null
                && scopesToAdd == null && scopesToSuppress == null
                && groupsToOverride == null && iamRolesToOverride == null && preferredRole == null) {
            return null;
        }
        return new CognitoService.ClaimsOverride(
                idAdd, idSuppress, accessAdd, accessSuppress,
                scopesToAdd, scopesToSuppress,
                groupsToOverride, iamRolesToOverride, preferredRole);
    }

    private static Map<String, Object> asStringObjectMap(Object o) {
        if (!(o instanceof Map<?, ?> m) || m.isEmpty()) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) out.put(String.valueOf(e.getKey()), e.getValue());
        return out;
    }

    private static List<String> asStringList(Object o) {
        if (!(o instanceof List<?> l) || l.isEmpty()) return null;
        List<String> out = new ArrayList<>();
        for (Object v : l) out.add(String.valueOf(v));
        return out;
    }

    /**
     * The groupConfiguration AWS hands the pre token generation trigger: the user's groups, the
     * IAM roles of those groups, and the preferred role Cognito would put in the token.
     */
    private Map<String, Object> buildGroupConfiguration(UserPool pool, CognitoUser user) {
        List<String> names = user.getGroupNames() == null ? List.of() : new ArrayList<>(user.getGroupNames());
        // One read of the pool's groups; a membership whose group is gone carries no role.
        List<CognitoGroup> groups = names.isEmpty() ? List.of() : service.listGroups(pool.getId()).stream()
                .filter(group -> names.contains(group.getGroupName())).toList();
        Map<String, Object> cfg = new HashMap<>();
        cfg.put("groupsToOverride", names);
        cfg.put("iamRolesToOverride", groups.stream().map(CognitoGroup::getRoleArn)
                .filter(role -> role != null && !role.isBlank()).distinct().toList());
        cfg.put("preferredRole", preferredRole(groups));
        return cfg;
    }

    /**
     * The role of the group with the lowest Precedence among the groups that have a role; a group
     * without a Precedence ranks after every group with one. When the groups tied at that rank
     * name different roles, AWS sets no preferred role.
     */
    static String preferredRole(List<CognitoGroup> groups) {
        List<CognitoGroup> withRole = groups.stream()
                .filter(group -> group.getRoleArn() != null && !group.getRoleArn().isBlank()).toList();
        if (withRole.isEmpty()) {
            return null;
        }
        Integer best = withRole.stream().map(CognitoGroup::getPrecedence).filter(Objects::nonNull)
                .min(Integer::compare).orElse(null);
        List<String> roles = withRole.stream().filter(group -> Objects.equals(group.getPrecedence(), best))
                .map(CognitoGroup::getRoleArn).distinct().toList();
        return roles.size() == 1 ? roles.get(0) : null;
    }

    private CognitoUser tryUserMigration(UserPool pool, UserPoolClient client, String username, String password,
                                          Map<String, String> validationData, Map<String, String> clientMetadata,
                                          String triggerSource) {
        if (resolveTriggerArn(pool, "UserMigration") == null) return null;

        Map<String, Object> req = new HashMap<>();
        if (password != null) req.put("password", password);
        req.put("validationData", validationData == null ? Map.of() : validationData);
        req.put("clientMetadata", clientMetadata == null ? Map.of() : clientMetadata);
        req.put("userNotFound", true);
        // No user object yet — pass username through the event manually.
        Map<String, Object> event = new HashMap<>();
        event.put("version", "1");
        event.put("region", regionForPool(pool));
        event.put("userPoolId", pool.getId());
        event.put("userName", username);
        event.put("callerContext", Map.of(
                "awsSdkVersion", "floci",
                "clientId", client.getClientId()));
        event.put("triggerSource", triggerSource);
        event.put("request", req);
        event.put("response", new HashMap<>());

        try {
            byte[] payload = MAPPER.writeValueAsBytes(event);
            InvokeResult result = lambdaService.invoke(regionForPool(pool),
                    resolveTriggerArn(pool, "UserMigration"), payload, InvocationType.RequestResponse);
            if (result.getFunctionError() != null) {
                LOG.warnv("UserMigration trigger errored: {0}", result.getFunctionError());
                return null;
            }
            if (result.getPayload() == null || result.getPayload().length == 0) return null;

            Map<String, Object> parsed = MAPPER.readValue(result.getPayload(), new TypeReference<>() {});
            Object responseObj = parsed.get("response");
            if (!(responseObj instanceof Map<?, ?> response)) return null;
            Object attrsObj = response.get("userAttributes");
            if (!(attrsObj instanceof Map<?, ?> attrs) || attrs.isEmpty()) return null;

            Map<String, String> typedAttrs = new HashMap<>();
            attrs.forEach((k, v) -> {
                if (v != null) typedAttrs.put(String.valueOf(k), String.valueOf(v));
            });
            String finalStatus = response.get("finalUserStatus") instanceof String s ? s : "CONFIRMED";

            service.adminCreateMigratedUser(pool.getId(), username, password, typedAttrs, finalStatus);
            return service.adminGetUser(pool.getId(), username);
        } catch (Exception e) {
            LOG.warnv(e, "UserMigration trigger invocation failed");
            return null;
        }
    }

    /**
     * Ends a successful first factor with tokens, or with the MFA challenge the pool and user call for:
     * the user's preferred factor, the only one, or SELECT_MFA_TYPE between several. A pool that requires
     * MFA sets up an authenticator for a user with no factor it can use, when it offers software-token MFA.
     */
    private Map<String, Object> completePrimaryAuth(UserPool pool, UserPoolClient client, CognitoUser user,
                                                     String triggerSource, Map<String, String> clientMetadata) {
        return completePrimaryAuth(pool, client, user, triggerSource, clientMetadata, null);
    }

    /** @param authEventId the sign-in event this first factor started, finished when tokens are issued, or null */
    private Map<String, Object> completePrimaryAuth(UserPool pool, UserPoolClient client, CognitoUser user,
                                                     String triggerSource, Map<String, String> clientMetadata,
                                                     String authEventId) {
        String mode = pool.getMfaConfiguration();
        if (!"ON".equals(mode) && !"OPTIONAL".equals(mode)) {
            return authenticationResult(pool, client, user, triggerSource, clientMetadata, authEventId, false);
        }
        Map<String, String> metadata = clientMetadata == null ? Map.of() : Map.copyOf(clientMetadata);
        List<String> factors = mfaFactors(pool, user);
        if (factors.isEmpty()) {
            if ("ON".equals(mode) && Boolean.TRUE.equals(pool.getSoftwareTokenMfaEnabled())) {
                return totpChallenge(pool, client, user, TotpPhase.SETUP, triggerSource, metadata, authEventId);
            }
            if ("ON".equals(mode) && MANAGED_LOGIN.equals(triggerSource)) {
                throw new AwsException("NotAuthorizedException", "No usable second factor", 400);
            }
            return authenticationResult(pool, client, user, triggerSource, clientMetadata, authEventId, false);
        }
        String preferred = CognitoService.preferredMfaSetting(pool, user);
        if (preferred != null && factors.contains(preferred)) {
            return startMfaChallenge(pool, client, user, preferred, triggerSource, metadata, authEventId);
        }
        if (factors.size() == 1) {
            return startMfaChallenge(pool, client, user, factors.get(0), triggerSource, metadata, authEventId);
        }
        return selectMfaTypeChallenge(pool, client, user, factors, triggerSource, metadata, authEventId);
    }

    /**
     * The MFA factors a sign-in by {@code user} can be asked for, in the order SELECT_MFA_TYPE lists them.
     * Where MFA is optional, a factor counts once the user has turned it on with SetUserMFAPreference.
     * Where it is required, every factor the pool offers and the user can receive counts, since AWS lets
     * users of such a pool choose only which one is preferred. An SMS factor needs a pool that offers SMS
     * MFA and the user's phone number; an email factor needs the pool's EmailMfaConfiguration and the
     * user's email address.
     * A pool that requires MFA does not assign either one when its attribute is the primary account-recovery
     * destination, as in AWS, unless that would leave the user with no factor and no software-token setup.
     * A factor the user turned on is never left out.
     */
    private List<String> mfaFactors(UserPool pool, CognitoUser user) {
        List<String> factors = mfaFactors(pool, user, true);
        // Leaving the recovery attribute out must never leave a pool that requires MFA with no factor at
        // all: completePrimaryAuth would then issue tokens without a code. When software-token setup is not
        // available as the alternative, offer the factors the filter dropped.
        if (factors.isEmpty() && "ON".equals(pool.getMfaConfiguration())
                && !Boolean.TRUE.equals(pool.getSoftwareTokenMfaEnabled())) {
            return mfaFactors(pool, user, false);
        }
        return factors;
    }

    /**
     * @param skipRecoveryAttribute leave out an email or phone factor that the pool would only assign because
     *                              MFA is required, when that attribute is the primary recovery destination.
     *                              A factor the user turned on themselves is always kept: AWS prompts for the
     *                              user's enabled, preferred factor before it works out an assignment.
     */
    private List<String> mfaFactors(UserPool pool, CognitoUser user, boolean skipRecoveryAttribute) {
        boolean required = "ON".equals(pool.getMfaConfiguration());
        boolean messaging = service.verificationServicesConfigured();
        boolean smsEnabled = user.getSmsMfaSettings() != null && user.getSmsMfaSettings().isEnabled();
        boolean emailEnabled = user.getEmailMfaSettings() != null && user.getEmailMfaSettings().isEnabled();
        List<String> factors = new ArrayList<>();
        if (messaging && smsMfaOffered(pool) && user.getAttributes().get("phone_number") != null
                && (smsEnabled || (required
                        && (!skipRecoveryAttribute || service.isNotPrimaryRecoveryAttribute(pool, "phone_number"))))) {
            factors.add("SMS_MFA");
        }
        if (required ? CognitoService.softwareTokenMfaActive(pool, user) : CognitoService.softwareTokenMfaEnabled(user)) {
            factors.add("SOFTWARE_TOKEN_MFA");
        }
        if (messaging && pool.getEmailMfaConfiguration() != null && user.getAttributes().get("email") != null
                && (emailEnabled || (required
                        && (!skipRecoveryAttribute || service.isNotPrimaryRecoveryAttribute(pool, "email"))))) {
            factors.add("EMAIL_OTP");
        }
        return factors;
    }

    /**
     * Whether the pool offers SMS MFA: SetUserPoolMfaConfig set an SmsMfaConfiguration, or the pool has the
     * SmsConfiguration that CreateUserPool requires alongside MfaConfiguration ON or OPTIONAL. AWS makes SMS
     * an MFA factor for any pool with an SMS configuration.
     */
    private static boolean smsMfaOffered(UserPool pool) {
        return pool.getSmsMfaConfiguration() != null
                || (pool.getSmsConfiguration() != null && !pool.getSmsConfiguration().isEmpty());
    }

    private Map<String, Object> startMfaChallenge(UserPool pool, UserPoolClient client, CognitoUser user,
                                                  String factor, String triggerSource,
                                                  Map<String, String> metadata, String authEventId) {
        if ("SOFTWARE_TOKEN_MFA".equals(factor)) {
            return totpChallenge(pool, client, user, TotpPhase.CODE_REQUIRED, triggerSource, metadata, authEventId);
        }
        boolean sms = "SMS_MFA".equals(factor);
        Map<String, Object> customMessage = customEmailSenderTakesOver(pool, sms ? "SMS" : "EMAIL") ? Map.of()
                : fireCustomMessage(pool, client, user, "CustomMessage_Authentication", null);
        Map<String, String> parameters = new HashMap<>(service.issueMfaCode(pool, client, user,
                sms ? VerificationCode.Purpose.SMS_MFA : VerificationCode.Purpose.EMAIL_MFA,
                sms ? "phone_number" : "email", sms ? "SMS" : "EMAIL", customMessage));
        parameters.put("USERNAME", user.getUsername());
        Map<String, Object> result = new HashMap<>();
        result.put("ChallengeName", factor);
        result.put("Session", issueMfaSession(pool, client, user, factor, List.of(), triggerSource, metadata,
                authEventId));
        result.put("ChallengeParameters", parameters);
        return result;
    }

    private Map<String, Object> selectMfaTypeChallenge(UserPool pool, UserPoolClient client, CognitoUser user,
                                                       List<String> factors, String triggerSource,
                                                       Map<String, String> metadata, String authEventId) {
        Map<String, String> parameters = new HashMap<>();
        parameters.put("USERNAME", user.getUsername());
        try {
            parameters.put("MFAS_CAN_CHOOSE", MAPPER.writeValueAsString(factors));
        } catch (JacksonException e) {
            throw new AwsException("InternalErrorException", "Failed to list the MFA choices", 500);
        }
        Map<String, Object> result = new HashMap<>();
        result.put("ChallengeName", "SELECT_MFA_TYPE");
        result.put("Session", issueMfaSession(pool, client, user, "SELECT_MFA_TYPE", factors, triggerSource,
                metadata, authEventId));
        result.put("ChallengeParameters", parameters);
        return result;
    }

    private Map<String, Object> totpChallenge(UserPool pool, UserPoolClient client, CognitoUser user,
                                              TotpPhase phase, String triggerSource, Map<String, String> metadata,
                                              String authEventId) {
        String challengeName = phase == TotpPhase.SETUP ? "MFA_SETUP" : "SOFTWARE_TOKEN_MFA";
        Map<String, Object> result = new HashMap<>();
        result.put("ChallengeName", challengeName);
        result.put("Session", issueTotpSession(pool.getId(), user.getUsername(), client.getClientId(),
                phase, metadata, triggerSource, sessionExpiry(client, clock.instant()),
                user.getSoftwareTokenMfaSecret(), authEventId));
        Map<String, String> parameters = new HashMap<>();
        if (phase == TotpPhase.SETUP) {
            parameters.put("USERNAME", user.getUsername());
            parameters.put("MFAS_CAN_SETUP", "[\"SOFTWARE_TOKEN_MFA\"]");
        } else {
            // As on AWS: the canonical username (never an alias) to answer with, and the authenticator's name.
            parameters.put("USER_ID_FOR_SRP", user.getUsername());
            if (user.getSoftwareTokenMfaDeviceName() != null) {
                parameters.put("FRIENDLY_DEVICE_NAME", user.getSoftwareTokenMfaDeviceName());
            }
        }
        result.put("ChallengeParameters", parameters);
        return result;
    }

    private String issueMfaSession(UserPool pool, UserPoolClient client, CognitoUser user, String challengeName,
                                   List<String> choices, String triggerSource, Map<String, String> metadata,
                                   String authEventId) {
        purgeExpired(mfaSessions, MfaSession::expiresAt);
        String token = buildSessionToken(pool.getId(), user.getUsername(), client.getClientId());
        mfaSessions.put(token, new MfaSession(pool.getId(), user.getUsername(), client.getClientId(), challengeName,
                List.copyOf(choices), metadata, triggerSource, sessionExpiry(client, clock.instant()), authEventId));
        return token;
    }

    private MfaSession requireMfaSession(UserPool pool, UserPoolClient client, String session,
                                         String challengeName, Map<String, String> responses, boolean managed) {
        MfaSession state = session == null ? null : mfaSessions.get(session);
        if (state == null || !challengeName.equals(state.challengeName())) {
            throw new AwsException("NotAuthorizedException", "Session not found", 400);
        }
        if (sessionExpired(state.expiresAt())) {
            mfaSessions.remove(session, state);
            throw sessionExpiredException();
        }
        if (!pool.getId().equals(state.userPoolId()) || !client.getClientId().equals(state.clientId())) {
            throw new AwsException("NotAuthorizedException", "Session does not match client", 400);
        }
        String username = responses.get("USERNAME");
        if (!isSessionUser(pool, username, state.username())) {
            throw new AwsException("NotAuthorizedException", "Session does not match user", 400);
        }
        validateMfaOrigin(client, responses, username, state.triggerSource(), managed);
        return state;
    }

    /**
     * Answers an SMS_MFA or email (EMAIL_OTP) MFA challenge with the code sent for it. A wrong code
     * leaves the session for another try, until the code itself stops working. The phone number or
     * email address the code went to counts as verified afterwards, as on AWS.
     */
    private Map<String, Object> handleMessageMfaChallenge(UserPool pool, UserPoolClient client, String challengeName,
                                                          String session, Map<String, String> responses,
                                                          Map<String, String> clientMetadata, boolean managed) {
        MfaSession state = requireMfaSession(pool, client, session, challengeName, responses, managed);
        boolean sms = "SMS_MFA".equals(challengeName);
        String code = sms ? responses.get("SMS_MFA_CODE")
                : responses.getOrDefault("EMAIL_OTP_CODE", responses.get("EMAIL_MFA_CODE"));
        if (code == null) {
            throw new AwsException("InvalidParameterException",
                    "USERNAME and " + (sms ? "SMS_MFA_CODE" : "EMAIL_OTP_CODE") + " are required", 400);
        }
        CognitoUser user = service.adminGetUser(pool.getId(), state.username());
        requireSignInEligible(user);
        String destination = service.consumeSignInOtp(pool.getId(), user.getUsername(),
                sms ? VerificationCode.Purpose.SMS_MFA : VerificationCode.Purpose.EMAIL_MFA, code);
        if (!mfaSessions.remove(session, state)) {
            throw new AwsException("NotAuthorizedException", "Session not found", 400);
        }
        service.markAttributeVerified(pool.getId(), user.getUsername(), sms ? "phone_number" : "email",
                destination);
        user = service.adminGetUser(pool.getId(), user.getUsername());
        Map<String, String> metadata = clientMetadata != null && !clientMetadata.isEmpty()
                ? clientMetadata : state.clientMetadata();
        return authenticationResult(pool, client, user, state.triggerSource(), metadata, state.authEventId(), true);
    }

    /** Answers SELECT_MFA_TYPE: {@code ANSWER} names one of {@code MFAS_CAN_CHOOSE}, whose challenge follows. */
    private Map<String, Object> handleSelectMfaType(UserPool pool, UserPoolClient client, String session,
                                                    Map<String, String> responses,
                                                    Map<String, String> clientMetadata, boolean managed) {
        MfaSession state = requireMfaSession(pool, client, session, "SELECT_MFA_TYPE", responses, managed);
        String answer = responses.get("ANSWER");
        if ("EMAIL_MFA".equals(answer)) {
            answer = "EMAIL_OTP";
        }
        if (answer == null || !state.choices().contains(answer)) {
            throw new AwsException("InvalidParameterException",
                    "ANSWER must be one of " + state.choices(), 400);
        }
        if (!mfaSessions.remove(session, state)) {
            throw new AwsException("NotAuthorizedException", "Session not found", 400);
        }
        CognitoUser user = service.adminGetUser(pool.getId(), state.username());
        requireSignInEligible(user);
        Map<String, String> metadata = clientMetadata != null && !clientMetadata.isEmpty()
                ? Map.copyOf(clientMetadata) : state.clientMetadata();
        return startMfaChallenge(pool, client, user, answer, state.triggerSource(), metadata, state.authEventId());
    }

    private Map<String, Object> authenticationResult(UserPool pool, UserPoolClient client, CognitoUser user,
                                                      String triggerSource, Map<String, String> clientMetadata) {
        return authenticationResult(pool, client, user, triggerSource, clientMetadata, null, false);
    }

    /** Issues the tokens and finishes the sign-in event {@code authEventId}, if any, as Pass. */
    private Map<String, Object> authenticationResult(UserPool pool, UserPoolClient client, CognitoUser user,
                                                      String triggerSource, Map<String, String> clientMetadata,
                                                      String authEventId, boolean mfaVerified) {
        if (MANAGED_LOGIN.equals(triggerSource)) {
            firePostAuthentication(pool, client, user, clientMetadata, false);
            return Map.of("User", user);
        }
        Map<String, Object> result = new HashMap<>();
        result.put("AuthenticationResult", issueTokens(pool, client, user, triggerSource, clientMetadata));
        service.completeSignInEvent(pool.getId(), user, authEventId, mfaVerified);
        return result;
    }

    private Map<String, Object> issueTokens(UserPool pool, UserPoolClient client, CognitoUser user,
                                             String triggerSource, Map<String, String> clientMetadata) {
        firePostAuthentication(pool, client, user, clientMetadata, false);
        CognitoService.ClaimsOverride override = firePreTokenGeneration(pool, client, user, clientMetadata, triggerSource,
                List.of());
        return service.generateAuthResult(user, pool, client, override);
    }

    /** {@code scopes} are those of the grant being refreshed, or null for a sign-in through the API. */
    CognitoService.ClaimsOverride preTokenGenerationForRefresh(UserPool pool, UserPoolClient client, CognitoUser user,
                                                               List<String> scopes,
                                                               Map<String, String> clientMetadata) {
        return firePreTokenGeneration(pool, client, user, clientMetadata, "TokenGeneration_RefreshTokens", scopes);
    }

    /**
     * Fires PreTokenGeneration for a sign-in whose tokens the OAuth token endpoint mints when it
     * redeems an authorization code: managed login and federated sign-in both land here.
     *
     * <p>Separate from {@link #issueTokens} because the authorization-code flow splits authentication
     * from token issuance: the user authenticates at the authorize/login endpoints, and the tokens are
     * minted later, on a different request, by whoever presents the code. PostAuthentication has
     * already fired at sign-in, so only PreTokenGeneration is owed here.
     *
     * <p>AWS names this trigger source {@code TokenGeneration_HostedAuth}, which it uses for sign-in
     * through the hosted UI regardless of whether the user is native or federated. {@code scopes} are
     * the scopes the authorization request was granted, which a V2 lambda may branch on.
     */
    CognitoService.ClaimsOverride preTokenGenerationForHostedAuth(UserPool pool, UserPoolClient client,
                                                                  CognitoUser user, List<String> scopes) {
        return firePreTokenGeneration(pool, client, user, Map.of(), "TokenGeneration_HostedAuth", scopes);
    }

    /**
     * Fires PreTokenGeneration for a client-credentials grant, with triggerSource
     * {@code TokenGeneration_ClientCredentials}. AWS invokes the trigger for a machine identity only
     * when the pool's {@code PreTokenGenerationConfig.LambdaVersion} is {@code V3_0}; a V1 or V2
     * trigger is skipped and the token is issued unchanged. {@code clientMetadata} is the token
     * request's {@code aws_client_metadata}.
     */
    CognitoService.ClaimsOverride preTokenGenerationForClientCredentials(UserPool pool, UserPoolClient client,
                                                                         List<String> scopes,
                                                                         Map<String, String> clientMetadata) {
        if (!"V3_0".equals(preTokenGenerationLambdaVersion(pool))) {
            return null;
        }
        return firePreTokenGeneration(pool, client, null, clientMetadata,
                CLIENT_CREDENTIALS_TRIGGER_SOURCE, scopes);
    }

    private static String preTokenGenerationLambdaVersion(UserPool pool) {
        Map<String, Object> cfg = pool.getLambdaConfig();
        if (cfg != null && cfg.get("PreTokenGenerationConfig") instanceof Map<?, ?> m
                && m.get("LambdaVersion") instanceof String version) {
            return version;
        }
        return "V1_0";
    }

    private static String resolveTriggerArn(UserPool pool, String triggerKey) {
        Map<String, Object> cfg = pool.getLambdaConfig();
        if (cfg == null) return null;
        Object v = cfg.get(triggerKey);
        if (v instanceof String s && !s.isBlank()) return s;
        // Custom sender triggers are configured as { LambdaArn, LambdaVersion }.
        if (v instanceof Map<?, ?> m && m.get("LambdaArn") instanceof String arn && !arn.isBlank()) {
            return arn;
        }
        // V2 form: PreTokenGeneration is configured under "PreTokenGenerationConfig"
        // as { LambdaArn, LambdaVersion } (UpdateUserPool / UpdateUserPoolClient
        // API). Fall through so callers using the V1 key still work, and pick up
        // the V2 ARN when only the V2 key is set.
        if ("PreTokenGeneration".equals(triggerKey)) {
            Object v2 = cfg.get("PreTokenGenerationConfig");
            if (v2 instanceof Map<?, ?> m) {
                Object arn = m.get("LambdaArn");
                if (arn instanceof String s && !s.isBlank()) return s;
            }
        }
        return null;
    }

    private String regionForPool(UserPool pool) {
        return regionResolver.regionOf(pool.getArn());
    }
}
