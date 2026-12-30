package io.floci.aws.services.cognito;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateStatus;
import io.floci.aws.services.cognito.model.CognitoGroup;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.IdentityProvider;
import io.floci.aws.services.cognito.model.ResourceServer;
import io.floci.aws.services.cognito.model.ResourceServerScope;
import io.floci.aws.services.cognito.model.RevokedTokenInfo;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.model.UserPoolDomain;
import io.floci.aws.services.cognito.verification.CognitoMessageDispatcher;
import io.floci.aws.services.cognito.verification.SlowVerificationCodeStore;
import io.floci.aws.services.cognito.verification.VerificationCode;
import io.floci.aws.services.cognito.verification.VerificationCodeException;
import io.floci.aws.services.cognito.verification.VerificationCodeService;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static io.floci.aws.services.cognito.CognitoSecretHashTestHelper.secretHash;
import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

@Execution(ExecutionMode.CONCURRENT)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoServiceTest {

    @Test
    void adminListDevicesListsNoDevicesOnAPoolThatTracksThem() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "Devices", "DeviceConfiguration",
                Map.of("ChallengeRequiredOnNewDevice", false, "DeviceOnlyRememberedOnUserPrompt", false)),
                "us-east-1");
        service.adminCreateUser(pool.getId(), "alice", Map.of(), "TempPass1!");

        for (Integer limit : Arrays.asList(null, 0, 60)) {
            assertEquals(Map.of("Devices", List.of()), service.adminListDevices(pool.getId(), "alice", limit, null));
        }
        AwsException unknown = assertThrows(AwsException.class,
                () -> service.adminListDevices(pool.getId(), "nobody", null, null));
        assertEquals("UserNotFoundException", unknown.getErrorCode());
        assertEquals("User does not exist.", unknown.getMessage());
        // No page ever carries a token, so a token sent back cannot be decoded.
        AwsException token = assertThrows(AwsException.class,
                () -> service.adminListDevices(pool.getId(), "alice", 5, "x"));
        assertEquals("InvalidParameterException", token.getErrorCode());
        assertEquals("Pagination token exception in operation 'ListDevices': decoding error; possible tampering "
                + "detected", token.getMessage());
    }

    @Test
    void adminListDevicesRefusesAPoolThatDoesNotTrackDevices() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "NoDevices"), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice", Map.of(), "TempPass1!");

        AwsException error = assertThrows(AwsException.class,
                () -> service.adminListDevices(pool.getId(), "alice", 10, null));
        assertEquals("InvalidUserPoolConfigurationException", error.getErrorCode());
        assertEquals("Device tracking not currently enabled for this pool.", error.getMessage());
    }

    @Test
    void adminListDevicesValidatesLimitAndPaginationTokenBeforeThePool() {
        AwsException tooMany = assertThrows(AwsException.class,
                () -> service.adminListDevices("us-east-1_missing", "alice", 61, null));
        assertEquals("InvalidParameterException", tooMany.getErrorCode());
        assertEquals("1 validation error detected: Value '61' at 'limit' failed to satisfy constraint: Member must "
                + "have value less than or equal to 60", tooMany.getMessage());
        assertEquals("1 validation error detected: Value '-1' at 'limit' failed to satisfy constraint: Member must "
                + "have value greater than or equal to 0", assertThrows(AwsException.class,
                () -> service.adminListDevices("us-east-1_missing", "alice", -1, null)).getMessage());
        assertEquals("2 validation errors detected: Value '' at 'paginationToken' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: [\\S]+; Value '' at 'paginationToken' failed to "
                + "satisfy constraint: Member must have length greater than or equal to 1",
                assertThrows(AwsException.class,
                        () -> service.adminListDevices("us-east-1_missing", "alice", 5, "")).getMessage());
        assertEquals("1 validation error detected: Value 'a b' at 'paginationToken' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: [\\S]+", assertThrows(AwsException.class,
                () -> service.adminListDevices("us-east-1_missing", "alice", 1, "a b")).getMessage());
    }

    @Test
    void adminUpdateUserAttributesRejectsUndeclaredCustomAttribute() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "CustomAttributeValidation"), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice", Map.of(), "TempPass1!");

        AwsException error = assertThrows(AwsException.class, () -> service.adminUpdateUserAttributes(
                pool.getId(), "alice", Map.of("custom:undeclared", "x")));

        assertEquals("InvalidParameterException", error.getErrorCode());
        assertTrue(error.getMessage().contains("Attribute does not exist in the schema"));
        assertFalse(service.adminGetUser(pool.getId(), "alice").getAttributes().containsKey("custom:undeclared"));
    }

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** What AWS's DescribeUserPool reports for a pool created without a SignInPolicy. */
    private static final Map<String, Object> DEFAULT_SIGN_IN_POLICY =
            Map.of("AllowedFirstAuthFactors", List.of("PASSWORD"));

    @Test
    void authSessionValiditySurvivesSerializationAndDefaultsForLegacyClients() throws Exception {
        UserPoolClient client = new UserPoolClient();
        client.setAuthSessionValidity(10);
        UserPoolClient reloaded = MAPPER.readValue(MAPPER.writeValueAsBytes(client), UserPoolClient.class);
        assertEquals(10, reloaded.getAuthSessionValidity());

        UserPoolClient legacy = MAPPER.readValue("{\"clientId\":\"legacy\"}", UserPoolClient.class);
        assertEquals(3, legacy.getAuthSessionValidity());
    }

    private CognitoService service;
    private InMemoryStorage<String, UserPool> poolStore;
    private InMemoryStorage<String, CognitoUser> userStore;
    private InMemoryStorage<String, CognitoGroup> groupStore;
    private InMemoryStorage<String, RevokedTokenInfo> revokedTokenStore;
    private RegionResolver regionResolver;
    private AcmService acmService;

    @BeforeEach
    void setUp() {
        poolStore = new InMemoryStorage<>();
        userStore = new InMemoryStorage<>();
        groupStore = new InMemoryStorage<>();
        revokedTokenStore = new InMemoryStorage<>();
        regionResolver = new RegionResolver("us-east-1", "000000000000");
        acmService = mock(AcmService.class);
        CognitoCertificateStubs.everyCertificateIsIssued(acmService);
        service = new CognitoService(
                poolStore,
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                userStore,
                groupStore,
                revokedTokenStore,
                "http://localhost:4566",
                "cloudfront.net",
                regionResolver,
                null,
                acmService
        );
    }

    @Test
    void concurrentResourceServerCreatesPreserveTheWinningRequest() throws Exception {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ConcurrentResourceServers"), "us-east-1");
        String identifier = "https://resource-server.floci.test";
        String targetKey = pool.getId() + "::" + identifier;
        CountDownLatch firstEmptyLookup = new CountDownLatch(1);
        CountDownLatch secondEmptyLookup = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger emptyLookups = new AtomicInteger();
        AtomicReference<Thread> firstWorker = new AtomicReference<>();
        AtomicReference<Thread> secondWorker = new AtomicReference<>();
        InMemoryStorage<String, ResourceServer> resourceServers = new InMemoryStorage<>() {
            @Override
            public Optional<ResourceServer> get(String key) {
                Optional<ResourceServer> snapshot = super.get(key);
                if (!targetKey.equals(key) || snapshot.isPresent()) {
                    return snapshot;
                }
                int lookup = emptyLookups.incrementAndGet();
                if (lookup == 1) {
                    firstEmptyLookup.countDown();
                    try {
                        assertTrue(releaseFirst.await(10, TimeUnit.SECONDS), "first lookup was not released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("first lookup was interrupted", interrupted);
                    }
                } else if (lookup == 2) {
                    secondEmptyLookup.countDown();
                }
                return snapshot;
            }
        };
        CognitoService concurrentService = new CognitoService(poolStore, new InMemoryStorage<>(), resourceServers,
                userStore, groupStore, revokedTokenStore, "http://localhost:4566", "cloudfront.net",
                regionResolver, null, acmService);
        ResourceServerScope firstScope = new ResourceServerScope();
        firstScope.setScopeName("first-read");
        firstScope.setScopeDescription("First request scope");
        ResourceServerScope secondScope = new ResourceServerScope();
        secondScope.setScopeName("second-read");
        secondScope.setScopeDescription("Second request scope");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<ResourceServer> first = executor.submit(() -> {
                firstWorker.set(Thread.currentThread());
                return concurrentService.createResourceServer(pool.getId(), identifier, "First", List.of(firstScope));
            });
            assertTrue(firstEmptyLookup.await(5, TimeUnit.SECONDS), "first create did not capture an empty lookup");
            Future<ResourceServer> second = executor.submit(() -> {
                secondWorker.set(Thread.currentThread());
                return concurrentService.createResourceServer(pool.getId(), identifier, "Second", List.of(secondScope));
            });
            ThreadMXBean threads = ManagementFactory.getThreadMXBean();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            boolean overlappingCreatesObserved = false;
            while (System.nanoTime() < deadline) {
                if (secondEmptyLookup.getCount() == 0) {
                    overlappingCreatesObserved = true;
                    break;
                }
                Thread worker = secondWorker.get();
                ThreadInfo info = worker == null ? null : threads.getThreadInfo(worker.threadId(), 32);
                if (info != null && info.getThreadState() == Thread.State.BLOCKED
                        && info.getLockOwnerId() == firstWorker.get().threadId()) {
                    for (StackTraceElement frame : info.getStackTrace()) {
                        if (CognitoService.class.getName().equals(frame.getClassName())
                                && "createResourceServer".equals(frame.getMethodName())) {
                            overlappingCreatesObserved = true;
                            break;
                        }
                    }
                    if (overlappingCreatesObserved) {
                        break;
                    }
                }
                Thread.sleep(1L);
            }
            assertTrue(overlappingCreatesObserved, "second create neither captured empty nor blocked on the first create");
            releaseFirst.countDown();
            List<ResourceServer> created = new ArrayList<>();
            int conflicts = 0;
            for (Future<ResourceServer> result : List.of(first, second)) {
                try {
                    created.add(result.get(5, TimeUnit.SECONDS));
                } catch (ExecutionException failure) {
                    AwsException conflict = assertInstanceOf(AwsException.class, failure.getCause());
                    assertEquals("ResourceConflictException", conflict.getErrorCode());
                    assertEquals(400, conflict.getHttpStatus());
                    conflicts++;
                }
            }
            assertEquals(1, created.size(), "Concurrent empty lookup snapshots: " + emptyLookups.get());
            assertEquals(1, conflicts);
            ResourceServer winner = created.getFirst();
            assertEquals("First", winner.getName());
            assertEquals("first-read", winner.getScopes().getFirst().getScopeName());
            assertEquals("First request scope", winner.getScopes().getFirst().getScopeDescription());
            ResourceServer stored = concurrentService.describeResourceServer(pool.getId(), identifier);
            assertEquals(pool.getId(), stored.getUserPoolId());
            assertEquals(identifier, stored.getIdentifier());
            assertEquals(winner.getName(), stored.getName());
            assertEquals(1, stored.getScopes().size());
            assertEquals(winner.getScopes().getFirst().getScopeName(), stored.getScopes().getFirst().getScopeName());
            assertEquals(winner.getScopes().getFirst().getScopeDescription(),
                    stored.getScopes().getFirst().getScopeDescription());
            List<ResourceServer> listed = concurrentService.listResourceServers(pool.getId());
            assertEquals(1, listed.size());
            assertEquals(winner.getName(), listed.getFirst().getName());
            assertEquals(winner.getScopes().getFirst().getScopeName(), listed.getFirst().getScopes().getFirst().getScopeName());
        } finally {
            releaseFirst.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "create workers did not terminate");
        }
    }

    private UserPool createPoolAndUser() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.com"), "TempPass1!");
        service.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);
        return pool;
    }

    @ParameterizedTest
    @ValueSource(strings = {"alice smith@example.com", "alice", "alice@", "@example.com",
            "alice@@example.com", "alice@example.com\n", "alice@example.com\u0000", "alice@exa mple.com",
            "alice\\@example.com", "\"alice@example.com\""})
    @SuppressWarnings("unchecked")
    void malformedEmailsAreRejectedBeforeAnyUserOrAttributeIsStored(String email) {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "email-client", false);
        Map<String, Object> auth = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        String token = (String) ((Map<String, Object>) auth.get("AuthenticationResult")).get("AccessToken");
        Map<String, String> attributes = Map.of("email", email, "name", "must-not-be-saved");
        for (Runnable operation : List.<Runnable>of(
                () -> service.adminCreateUser(pool.getId(), "invalid-admin", attributes, "TempPass1!"),
                () -> service.signUp(client.getClientId(), "invalid-signup", "Pass1234!", attributes, Map.of(), Map.of()),
                () -> service.adminUpdateUserAttributes(pool.getId(), "alice", attributes),
                () -> service.updateUserAttributes(token, attributes))) {
            AwsException error = assertThrows(AwsException.class, operation::run);
            assertEquals("InvalidParameterException", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
        }
        assertEquals(1, userStore.keys().size());
        CognitoUser unchanged = service.adminGetUser(pool.getId(), "alice");
        assertEquals("alice@example.com", unchanged.getAttributes().get("email"));
        assertFalse(unchanged.getAttributes().containsKey("name"));
        assertTrue(unchanged.getPendingAttributes().isEmpty());
    }

    @Test
    void emailLengthUsesCognitoLimitAndBlankSelfServiceUpdateStillDeletes() {
        UserPool pool = createPoolAndUser();
        String validLongEmail = "a".repeat(2036) + "@example.com";
        assertEquals(2048, validLongEmail.length());
        service.adminUpdateUserAttributes(pool.getId(), "alice", Map.of("email", validLongEmail));
        assertEquals(validLongEmail, service.adminGetUser(pool.getId(), "alice").getAttributes().get("email"));
        assertEquals("InvalidParameterException", assertThrows(AwsException.class,
                () -> service.adminUpdateUserAttributes(pool.getId(), "alice", Map.of("email", "a" + validLongEmail)))
                .getErrorCode());
        UserPoolClient client = openClient(service, pool.getId(), "email-client", false);
        @SuppressWarnings("unchecked")
        Map<String, Object> auth = (Map<String, Object>) service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")).get("AuthenticationResult");
        service.updateUserAttributes((String) auth.get("AccessToken"), Map.of("email", ""));
        assertNull(service.adminGetUser(pool.getId(), "alice").getAttributes().get("email"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t\r\n", "\u2003"})
    @SuppressWarnings("unchecked")
    void blankSelfServiceEmailUpdateDeletesAttributeAndVerifiedFlag(String email) {
        UserPool pool = createPoolAndUser();
        service.adminUpdateUserAttributes(pool.getId(), "alice", Map.of("email_verified", "true"));
        UserPoolClient client = openClient(service, pool.getId(), "blank-email-client", false);
        Map<String, Object> auth = (Map<String, Object>) service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")).get("AuthenticationResult");

        assertTrue(service.updateUserAttributes((String) auth.get("AccessToken"), Map.of("email", email)).isEmpty());

        CognitoUser updated = service.adminGetUser(pool.getId(), "alice");
        assertFalse(updated.getAttributes().containsKey("email"));
        assertFalse(updated.getAttributes().containsKey("email_verified"));
    }

    @Test
    void emailSeparatorAfterAQuotedLocalPartOrEscapedBackslashRemainsValid() {
        UserPool pool = createPoolAndUser();
        for (String email : List.of("\"alice\\\\name\"@example.com", "alice\\\\@example.com")) {
            service.adminUpdateUserAttributes(pool.getId(), "alice", Map.of("email", email));
            assertEquals(email, service.adminGetUser(pool.getId(), "alice").getAttributes().get("email"));
        }
    }

    private UserPool createPoolWithStrictPasswordPolicy() {
        return service.createUserPool(Map.of(
                "PoolName", "StrictPasswordPool",
                "Policies", Map.of(
                        "PasswordPolicy", Map.of(
                                "MinimumLength", 12,
                                "RequireUppercase", true,
                                "RequireLowercase", true,
                                "RequireNumbers", true,
                                "RequireSymbols", true,
                                "PasswordHistorySize", 10,
                                "TemporaryPasswordValidityDays", 2
                        )
                )
        ), "us-east-1");
    }

    @Test
    void createUserPoolWithFullConfig() {
        List<Map<String, Object>> schema = List.of(
                Map.of("Name", "my-attr", "AttributeDataType", "String")
        );
        Map<String, Object> policies = Map.of(
                "PasswordPolicy", Map.of("MinimumLength", 12)
        );

        Map<String, Object> request = new HashMap<>();
        request.put("PoolName", "FullConfigPool");
        request.put("Schema", schema);
        request.put("Policies", policies);
        request.put("UsernameAttributes", List.of("email"));

        UserPool pool = service.createUserPool(request, "us-east-1");

        assertNotNull(pool.getId());
        assertEquals("FullConfigPool", pool.getName());
        assertEquals("arn:aws:cognito-idp:us-east-1:000000000000:userpool/" + pool.getId(), pool.getArn());
        assertEquals(
                List.of(Map.of("Name", "custom:my-attr", "AttributeDataType", "String")),
                pool.getSchemaAttributes(),
                "a non-standard Schema attribute is stored under the custom: namespace");
        // A supplied PasswordPolicy only picks up the two defaults the API reference documents,
        // TemporaryPasswordValidityDays 7 and MinimumLength (explicit here). The four Require*
        // members carry no documented default and must stay unset: they are unboxed booleans in
        // the Cognito model, so an SDK asked for false omits them from the wire entirely, and
        // filling them in with true is what made a pool created with require_symbols = false
        // read back as true.
        Map<String, Object> expectedPasswordPolicy = new HashMap<>();
        expectedPasswordPolicy.put("MinimumLength", 12);
        expectedPasswordPolicy.put("TemporaryPasswordValidityDays", 7);
        assertEquals(Map.of("PasswordPolicy", expectedPasswordPolicy, "SignInPolicy", DEFAULT_SIGN_IN_POLICY),
                pool.getPolicies());
        assertEquals(List.of("email"), pool.getUsernameAttributes());
    }

    @Test
    void restoreUserPoolSettingsPutsBackWhatAnUpdateChangedAndKeepsTheSigningKeys() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "before"), "us-east-1");
        String signingKeyId = service.describeUserPool(pool.getId()).getSigningKeyId();
        UserPool settings = service.userPoolSettings(pool.getId());
        assertNull(settings.getSigningPrivateKey(), "the settings copy carries no signing material");

        service.updateUserPool(Map.of("UserPoolId", pool.getId(), "PoolName", "after",
                "AutoVerifiedAttributes", List.of("email"), "MfaConfiguration", "OPTIONAL"), "us-east-1");
        service.restoreUserPoolSettings(settings);

        UserPool restored = service.describeUserPool(pool.getId());
        assertEquals("before", restored.getName());
        assertEquals(List.of(), restored.getAutoVerifiedAttributes(), "a setting the update added is cleared");
        assertEquals("OFF", restored.getMfaConfiguration());
        assertEquals(signingKeyId, restored.getSigningKeyId(), "the pool keeps the keys it signs with");
    }

    @Test
    @SuppressWarnings("unchecked")
    void signingKeyPairIsMadeOnFirstUseAndTheJwksVerifiesEveryLaterToken() throws Exception {
        UserPool pool = createPoolAndUser();
        long lastModified = pool.getLastModifiedDate();
        assertNull(poolStore.get(pool.getId()).orElseThrow().getSigningPrivateKey(),
                "CreateUserPool leaves the key pair to the first token or JWKS read");

        RSAPublicKey jwksKey = service.getSigningPublicKey(service.describeUserPool(pool.getId()));
        UserPoolClient client = openClient(service, pool.getId(), "lazy-key-client", false);
        Map<String, Object> auth = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        String token = (String) ((Map<String, Object>) auth.get("AuthenticationResult")).get("IdToken");

        UserPool described = service.describeUserPool(pool.getId());
        assertEquals(jwksKey, service.getSigningPublicKey(described), "the JWKS is stable across fetches");
        assertTrue(signatureVerifies(token, jwksKey), "the JWKS fetched before sign-in verifies the token");
        assertEquals(lastModified, described.getLastModifiedDate(), "making the key pair is not a pool update");
    }

    @Test
    void signingKeyPairSurvivesAPersistenceRoundTripAndAPersistedPoolWithoutOneGetsOne() throws Exception {
        UserPool pool = service.createUserPool(Map.of("PoolName", "persisted"), "us-east-1");
        RSAPublicKey original = service.getSigningPublicKey(service.describeUserPool(pool.getId()));

        UserPool reloaded = MAPPER.readValue(MAPPER.writeValueAsBytes(poolStore.get(pool.getId()).orElseThrow()),
                UserPool.class);
        poolStore.put(reloaded.getId(), reloaded);
        assertEquals(original, service.getSigningPublicKey(service.describeUserPool(pool.getId())),
                "a persisted pool keeps the key pair it already signs with");

        reloaded.setSigningPublicKey(null);
        reloaded.setSigningPrivateKey(null);
        UserPool legacy = MAPPER.readValue(MAPPER.writeValueAsBytes(reloaded), UserPool.class);
        poolStore.put(legacy.getId(), legacy);
        RSAPublicKey generated = service.getSigningPublicKey(service.describeUserPool(pool.getId()));
        assertNotNull(poolStore.get(pool.getId()).orElseThrow().getSigningPrivateKey(),
                "a pool persisted without a key pair gets one stored on first use");
        assertEquals(generated, service.getSigningPublicKey(service.describeUserPool(pool.getId())));
    }

    @Test
    void concurrentFirstUsesOfAPoolAgreeOnOneSigningKeyPair() throws Exception {
        UserPool pool = service.createUserPool(Map.of("PoolName", "racing"), "us-east-1");
        int threads = 8;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<RSAPublicKey>> keys = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int index = i;
                keys.add(executor.submit(() -> {
                    start.await();
                    if (index % 2 == 0) {
                        service.updateUserPool(Map.of("UserPoolId", pool.getId(), "PoolName", "racing-" + index),
                                "us-east-1");
                    }
                    UserPool copy = MAPPER.convertValue(service.describeUserPool(pool.getId()), UserPool.class);
                    return service.getSigningPublicKey(copy);
                }));
            }
            start.countDown();
            Set<RSAPublicKey> distinct = new HashSet<>();
            for (Future<RSAPublicKey> key : keys) {
                distinct.add(key.get(30, TimeUnit.SECONDS));
            }
            assertEquals(1, distinct.size(), "every caller signs with the key pair the JWKS serves");
            assertEquals(distinct.iterator().next(),
                    service.getSigningPublicKey(service.describeUserPool(pool.getId())));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aFirstUseRacingDeleteUserPoolNeverBringsThePoolBack() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 5; round++) {
                UserPool pool = service.createUserPool(Map.of("PoolName", "deleted-" + round), "us-east-1");
                CountDownLatch start = new CountDownLatch(1);
                Future<?> firstUse = executor.submit(() -> {
                    start.await();
                    return service.getSigningPublicKey(service.describeUserPool(pool.getId()));
                });
                Future<?> delete = executor.submit(() -> {
                    start.await();
                    service.deleteUserPool(pool.getId());
                    return null;
                });
                start.countDown();
                delete.get(30, TimeUnit.SECONDS);
                try {
                    firstUse.get(30, TimeUnit.SECONDS);
                } catch (ExecutionException expected) {
                    // The delete may land first, and the first use then finds no pool: that is fine.
                }
                AwsException gone = assertThrows(AwsException.class, () -> service.describeUserPool(pool.getId()));
                assertEquals("ResourceNotFoundException", gone.getErrorCode(), "round " + round);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static boolean signatureVerifies(String jwt, RSAPublicKey key) throws Exception {
        int lastDot = jwt.lastIndexOf('.');
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(key);
        verifier.update(jwt.substring(0, lastDot).getBytes(StandardCharsets.UTF_8));
        return verifier.verify(Base64.getUrlDecoder().decode(jwt.substring(lastDot + 1)));
    }

    @Test
    void restoreUserPoolClientSettingsPutsBackWhatAnUpdateChanged() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "pool"), "us-east-1");
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "web", false, false, List.of(), List.of());
        UserPoolClient settings = service.userPoolClientSettings(pool.getId(), client.getClientId());
        List<String> flowsBefore = List.copyOf(client.getExplicitAuthFlows());

        service.updateUserPoolClient(pool.getId(), client.getClientId(), "web-v2", null, null, null, null,
                null, null, List.of("ALLOW_USER_PASSWORD_AUTH"), null, null, null, null, null, null, null,
                null, null, null, null);
        service.restoreUserPoolClientSettings(settings);

        UserPoolClient restored = service.describeUserPoolClient(pool.getId(), client.getClientId());
        assertEquals("web", restored.getClientName());
        assertEquals(flowsBefore, restored.getExplicitAuthFlows());
        assertEquals(client.getClientId(), restored.getClientId());
    }

    @Test
    void clientChangesThatCannotBeSavedLeaveTheStoredClientAsItWas(@TempDir Path directory) throws Exception {
        StorageFactory factory = StorageFactories.open(directory, "persistent", "000000000000");
        Path obstruction = directory.resolve("cognito-clients.json.tmp");
        try {
            AccountAwareStorageBackend<UserPoolClient> clients = factory.create(
                    "cognito", "cognito-clients.json", new TypeReference<>() {});
            CognitoService persistent = new CognitoService(poolStore, clients, new InMemoryStorage<>(),
                    userStore, groupStore, revokedTokenStore, "http://localhost:4566", "cloudfront.net",
                    regionResolver, null, acmService);
            UserPool pool = persistent.createUserPool(Map.of("PoolName", "pool"), "us-east-1");
            String clientId = persistent.createUserPoolClient(pool.getId(), "web", false, false, List.of(),
                    List.of()).getClientId();
            String brandingId = persistent.createManagedLoginBranding(pool.getId(), clientId, true, null, null)
                    .getManagedLoginBrandingId();
            String unbrandedId = persistent.createUserPoolClient(pool.getId(), "cli", false, false, List.of(),
                    List.of()).getClientId();
            Files.createDirectory(obstruction);

            assertThrows(StorageException.class, () -> persistent.updateUserPoolClient(pool.getId(), clientId,
                    "web-v2", null, null, null, null, null, null, List.of("ALLOW_USER_PASSWORD_AUTH"), null,
                    null, null, null, null, null, null, null, null, null, null));
            assertThrows(StorageException.class, () -> persistent.updateManagedLoginBranding(pool.getId(),
                    brandingId, null, Map.of("categories", Map.of()), null));
            assertThrows(StorageException.class,
                    () -> persistent.deleteManagedLoginBranding(pool.getId(), brandingId));
            assertThrows(StorageException.class,
                    () -> persistent.createManagedLoginBranding(pool.getId(), unbrandedId, true, null, null));
            assertNull(persistent.describeUserPoolClient(pool.getId(), unbrandedId).getManagedLoginBranding());

            UserPoolClient stored = persistent.describeUserPoolClient(pool.getId(), clientId);
            assertEquals("web", stored.getClientName());
            assertFalse(stored.getExplicitAuthFlows().contains("ALLOW_USER_PASSWORD_AUTH"));
            assertNotNull(stored.getManagedLoginBranding());
            assertTrue(stored.getManagedLoginBranding().isUseCognitoProvidedValues());
            assertNull(stored.getManagedLoginBranding().getSettings());
        } finally {
            Files.deleteIfExists(obstruction);
            factory.shutdownAll();
        }
    }

    @Test
    void initiateAuthRejectsUnrecognizedAuthFlowWithoutIssuingTokens() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "client", false, false, List.of(), List.of());

        AwsException exception = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "UNKNOWN_FLOW", Map.of("USERNAME", "alice")));

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void adminInitiateAuthRejectsUnrecognizedAuthFlowWithoutIssuingTokens() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "client", false, false, List.of(), List.of());

        AwsException exception = assertThrows(AwsException.class, () ->
                service.adminInitiateAuth(pool.getId(), client.getClientId(), "UNKNOWN_FLOW",
                        Map.of("USERNAME", "alice")));

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void adminInitiateAuthNoSrpFlowRequiresTheCorrectPassword() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "client", false);

        AwsException exception = assertThrows(AwsException.class, () ->
                service.adminInitiateAuth(pool.getId(), client.getClientId(), "ADMIN_NO_SRP_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "wrong")));
        assertEquals("NotAuthorizedException", exception.getErrorCode());

        Map<String, Object> result = service.adminInitiateAuth(pool.getId(), client.getClientId(),
                "ADMIN_NO_SRP_AUTH", Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        assertTrue(result.containsKey("AuthenticationResult"));
    }

    @Test
    void adminInitiateAuthAcceptsTheSdkSpellingOfSrpAuth() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "client", false, false, List.of(), List.of());

        AwsException exception = assertThrows(AwsException.class, () ->
                service.adminInitiateAuth(pool.getId(), client.getClientId(), "USER_SRP_AUTH",
                        Map.of("USERNAME", "alice")));

        assertEquals("USERNAME and SRP_A are required", exception.getMessage());
    }

    @Test
    void initiateAuthRejectsFlowsTheClientDoesNotAllow() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = clientWithFlows(pool, "ALLOW_USER_SRP_AUTH", "ALLOW_REFRESH_TOKEN_AUTH");
        Map<String, String> passwordParams = Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!");

        AwsException exception = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH", passwordParams));
        assertEquals("InvalidParameterException", exception.getErrorCode());
        assertEquals("USER_PASSWORD_AUTH flow not enabled for this client", exception.getMessage());

        assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "CUSTOM_AUTH", Map.of("USERNAME", "alice")));
    }

    @Test
    void initiateAuthAllowsFlowsTheClientEnables() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = clientWithFlows(pool, "ALLOW_USER_PASSWORD_AUTH");

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));

        assertTrue(result.containsKey("AuthenticationResult"));
    }

    @Test
    void initiateAuthHonorsLegacyExplicitAuthFlowValues() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = clientWithFlows(pool, "USER_PASSWORD_AUTH");

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));

        assertTrue(result.containsKey("AuthenticationResult"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void refreshTokenAuthIsNotGatedOnClientsWithOnlyLegacyValues() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = clientWithFlows(pool, "USER_PASSWORD_AUTH");
        Map<String, Object> login = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        String refreshToken = (String) ((Map<String, Object>) login.get("AuthenticationResult")).get("RefreshToken");
        Map<String, String> params = Map.of("REFRESH_TOKEN", refreshToken);

        assertTrue(service.initiateAuth(client.getClientId(), "REFRESH_TOKEN_AUTH", params)
                .containsKey("AuthenticationResult"));
        assertTrue(service.adminInitiateAuth(pool.getId(), client.getClientId(), "REFRESH_TOKEN_AUTH", params)
                .containsKey("AuthenticationResult"));
    }

    @Test
    void refreshTokenAuthRequiresAllowRefreshTokenAuthWhenClientUsesAllowValues() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = clientWithFlows(pool, "ALLOW_USER_PASSWORD_AUTH");

        AwsException exception = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "REFRESH_TOKEN_AUTH",
                        Map.of("REFRESH_TOKEN", "irrelevant")));

        assertEquals("REFRESH_TOKEN_AUTH flow not enabled for this client", exception.getMessage());
    }

    @Test
    void adminRefreshTokenAuthRequiresAllowRefreshTokenAuthWhenClientUsesAllowValues() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = clientWithFlows(pool, "ALLOW_USER_PASSWORD_AUTH");

        for (String flow : List.of("REFRESH_TOKEN_AUTH", "REFRESH_TOKEN")) {
            AwsException exception = assertThrows(AwsException.class, () ->
                    service.adminInitiateAuth(pool.getId(), client.getClientId(), flow,
                            Map.of("REFRESH_TOKEN", "irrelevant")));
            assertEquals("InvalidParameterException", exception.getErrorCode());
            assertEquals("Auth flow not enabled for this client", exception.getMessage());
        }
    }

    @Test
    void adminInitiateAuthRejectsFlowsTheClientDoesNotAllow() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = clientWithFlows(pool, "ALLOW_USER_SRP_AUTH");
        Map<String, String> passwordParams = Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!");

        for (String flow : List.of("ADMIN_USER_PASSWORD_AUTH", "ADMIN_NO_SRP_AUTH", "USER_PASSWORD_AUTH")) {
            AwsException exception = assertThrows(AwsException.class, () ->
                    service.adminInitiateAuth(pool.getId(), client.getClientId(), flow, passwordParams));
            assertEquals("InvalidParameterException", exception.getErrorCode());
            assertEquals("Auth flow not enabled for this client", exception.getMessage());
        }
    }

    @Test
    void adminInitiateAuthAllowsAdminPasswordFlowWhenEnabled() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = clientWithFlows(pool, "ALLOW_ADMIN_USER_PASSWORD_AUTH");
        Map<String, String> passwordParams = Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!");

        for (String flow : List.of("ADMIN_USER_PASSWORD_AUTH", "ADMIN_NO_SRP_AUTH")) {
            Map<String, Object> result = service.adminInitiateAuth(pool.getId(), client.getClientId(), flow,
                    passwordParams);
            assertTrue(result.containsKey("AuthenticationResult"));
        }
    }

    @Test
    void userAuthRequiresAllowUserAuthWhenClientListsFlows() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = clientWithFlows(pool, "ALLOW_USER_PASSWORD_AUTH", "ALLOW_USER_SRP_AUTH");
        Map<String, String> params = Map.of("USERNAME", "alice");

        AwsException initiate = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_AUTH", params));
        assertEquals("InvalidParameterException", initiate.getErrorCode());
        assertEquals("USER_AUTH flow not enabled for this client", initiate.getMessage());

        AwsException admin = assertThrows(AwsException.class, () ->
                service.adminInitiateAuth(pool.getId(), client.getClientId(), "USER_AUTH", params));
        assertEquals("InvalidParameterException", admin.getErrorCode());
        assertEquals("Auth flow not enabled for this client", admin.getMessage());
    }

    @Test
    void userAuthAllowedWhenClientEnablesAllowUserAuth() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = clientWithFlows(pool, "ALLOW_USER_AUTH");
        Map<String, String> params = Map.of("USERNAME", "alice");

        Map<String, Object> initiate = service.initiateAuth(client.getClientId(), "USER_AUTH", params);
        assertEquals("SELECT_CHALLENGE", initiate.get("ChallengeName"));

        Map<String, Object> admin = service.adminInitiateAuth(pool.getId(), client.getClientId(), "USER_AUTH",
                params);
        assertEquals("SELECT_CHALLENGE", admin.get("ChallengeName"));
    }

    @Test
    void clientWithoutExplicitAuthFlowsIsStoredAndDescribedAsEmptyLikeAws() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "client", false, false, List.of(), List.of());

        assertEquals(List.of(), client.getExplicitAuthFlows());
        assertEquals(List.of(), service.describeUserPoolClient(client.getClientId()).getExplicitAuthFlows());
    }

    @Test
    void clientWithoutExplicitAuthFlowsRejectsPasswordFlowsAndAllowsTheDefaultOnes() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "client", false, false, List.of(), List.of());
        Map<String, String> passwordParams = Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!");

        assertEquals("USER_PASSWORD_AUTH flow not enabled for this client", assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH", passwordParams)).getMessage());
        assertEquals("Auth flow not enabled for this client", assertThrows(AwsException.class,
                () -> service.adminInitiateAuth(pool.getId(), client.getClientId(), "ADMIN_USER_PASSWORD_AUTH",
                        passwordParams)).getMessage());

        assertEquals("USERNAME and SRP_A are required", assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_SRP_AUTH", Map.of("USERNAME", "alice")))
                .getMessage());
        assertEquals("REFRESH_TOKEN is required", assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "REFRESH_TOKEN_AUTH", Map.of())).getMessage());
        assertEquals("USER_AUTH flow not enabled for this client", assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_AUTH", Map.of("USERNAME", "alice"))).getMessage());
    }

    @Test
    void clientStoredWithAnEmptyListIsTreatedAsTheDefault() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "client", false, false, List.of(), List.of());
        service.describeUserPoolClient(client.getClientId()).setExplicitAuthFlows(List.of());

        AwsException exception = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));

        assertEquals("USER_PASSWORD_AUTH flow not enabled for this client", exception.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"USER_PASSWORD_AUTH", "ADMIN_USER_PASSWORD_AUTH", "ADMIN_NO_SRP_AUTH"})
    void passwordAuthHidesUnknownUsersWhenPreventUserExistenceErrorsIsEnabled(String flow) {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "hidden-password-client", false);
        client.setPreventUserExistenceErrors("ENABLED");

        AwsException wrongPassword = assertThrows(AwsException.class, () -> passwordAuth(
                pool, client, flow, "alice", "wrong"));
        AwsException unknownUser = assertThrows(AwsException.class, () -> passwordAuth(
                pool, client, flow, "nobody", "wrong"));

        assertEquals("NotAuthorizedException", wrongPassword.getErrorCode());
        assertEquals("Incorrect username or password.", wrongPassword.getMessage());
        assertEquals(wrongPassword.getErrorCode(), unknownUser.getErrorCode());
        assertEquals(wrongPassword.getMessage(), unknownUser.getMessage());
        assertEquals(wrongPassword.getHttpStatus(), unknownUser.getHttpStatus());
        assertNotNull(passwordAuth(pool, client, flow, "alice", "Perm1234!").get("AuthenticationResult"));
    }

    @ParameterizedTest
    @CsvSource({
            "USER_PASSWORD_AUTH, LEGACY", "USER_PASSWORD_AUTH,",
            "ADMIN_USER_PASSWORD_AUTH, LEGACY", "ADMIN_USER_PASSWORD_AUTH,",
            "ADMIN_NO_SRP_AUTH, LEGACY", "ADMIN_NO_SRP_AUTH,"
    })
    void passwordAuthPreservesUnknownUserErrorsForLegacyClients(String flow, String prevention) {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "legacy-password-client", false);
        client.setPreventUserExistenceErrors(prevention);

        AwsException unknownUser = assertThrows(AwsException.class, () -> passwordAuth(
                pool, client, flow, "nobody", "wrong"));

        assertEquals("UserNotFoundException", unknownUser.getErrorCode());
        assertEquals("User does not exist.", unknownUser.getMessage());
    }

    private Map<String, Object> passwordAuth(UserPool pool, UserPoolClient client, String flow,
                                            String username, String password) {
        Map<String, String> parameters = Map.of("USERNAME", username, "PASSWORD", password);
        return "USER_PASSWORD_AUTH".equals(flow)
                ? service.initiateAuth(client.getClientId(), flow, parameters)
                : service.adminInitiateAuth(pool.getId(), client.getClientId(), flow, parameters);
    }

    private static final List<String> ALL_AUTH_FLOWS = List.of("ALLOW_USER_PASSWORD_AUTH",
            "ALLOW_ADMIN_USER_PASSWORD_AUTH", "ALLOW_USER_AUTH", "ALLOW_USER_SRP_AUTH", "ALLOW_CUSTOM_AUTH",
            "ALLOW_REFRESH_TOKEN_AUTH");

    private static UserPoolClient openClient(CognitoService service, String poolId, String clientName,
                                             boolean generateSecret) {
        return service.createUserPoolClient(poolId, clientName, generateSecret, false, List.of(), List.of(),
                null, List.of(), null, ALL_AUTH_FLOWS, null, null, List.of(), null, List.of(), null,
                null, null, List.of(), null, null);
    }

    private UserPoolClient clientWithFlows(UserPool pool, String... explicitAuthFlows) {
        return service.createUserPoolClient(pool.getId(), "flows-client", false, false, List.of(), List.of(),
                null, List.of(), null, List.of(explicitAuthFlows), null, null, List.of(), null, List.of(), null,
                null, null, List.of(), null, null);
    }

    /** A client of the authorization code grant, with the default explicit auth flows. */
    private UserPoolClient codeGrantClient(UserPool pool) {
        return service.createUserPoolClient(pool.getId(), "c", false, true, List.of("code"),
                List.of("openid", "email", "aws.cognito.signin.user.admin"), null, List.of("https://app.example.test/cb"),
                null, List.of(), null, null, List.of(), null, List.of(), null, null, null, List.of(), null, null);
    }

    @ParameterizedTest
    @CsvSource({
            "Short1!a",
            "lowercase123!",
            "UPPERCASE123!",
            "NoNumbersHere!",
            "NoSymbols1234",
            "NoSymbols 123"
    })
    void signUpRejectsPasswordsThatDoNotMatchTheUserPoolPolicy(String password) {
        UserPool pool = createPoolWithStrictPasswordPolicy();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "strict-client", false, false, List.of(), List.of());

        AwsException exception = assertThrows(AwsException.class, () ->
                service.signUp(client.getClientId(), "alice@example.com", password, Map.of(
                        "email", "alice@example.com",
                        "phone_number", "+4915112345678"
                ), Map.of(), Map.of()));

        assertEquals("InvalidPasswordException", exception.getErrorCode());
    }

    @Test
    void signUpAcceptsAPasswordThatMatchesTheUserPoolPolicy() {
        UserPool pool = createPoolWithStrictPasswordPolicy();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "strict-client", false, false, List.of(), List.of());

        CognitoUser user = service.signUp(
                client.getClientId(),
                "alice@example.com",
                "ValidPassword1!",
                Map.of("email", "alice@example.com", "phone_number", "+4915112345678")
        , Map.of(), Map.of());

        assertEquals("alice@example.com", user.getUsername());
    }

    @Test
    void passwordHistoryRejectsARecentlyUsedPassword() {
        UserPool pool = createPoolWithStrictPasswordPolicy();
        service.adminCreateUser(
                pool.getId(),
                "alice",
                Map.of("email", "alice@example.com"),
                "InitialPass1!"
        );
        service.adminSetUserPassword(pool.getId(), "alice", "Replacement2!", true);

        AwsException exception = assertThrows(AwsException.class, () ->
                service.adminSetUserPassword(pool.getId(), "alice", "InitialPass1!", true));

        // AWS declares PasswordHistoryPolicyViolationException specifically for password reuse,
        // distinct from InvalidPasswordException for a password that fails the complexity rules.
        assertEquals("PasswordHistoryPolicyViolationException", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
    }

    @Test
    void passwordHistoryCountsTheCurrentPasswordAsOneOfN() {
        // PasswordHistorySize: 1 blocks the current password and nothing else — AWS counts the
        // current password as one of the n, not an extra entry on top of n stored ones.
        UserPool pool = service.createUserPool(Map.of(
                "PoolName", "HistorySizeOnePool",
                "Policies", Map.of("PasswordPolicy", Map.of("PasswordHistorySize", 1, "MinimumLength", 8))
        ), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.com"), "PasswordA1!");
        service.adminSetUserPassword(pool.getId(), "alice", "PasswordB1!", true);

        AwsException reuseOfCurrent = assertThrows(AwsException.class, () ->
                service.adminSetUserPassword(pool.getId(), "alice", "PasswordB1!", true));
        assertEquals("PasswordHistoryPolicyViolationException", reuseOfCurrent.getErrorCode());

        // Two changes back, real Cognito allows this at PasswordHistorySize: 1.
        assertDoesNotThrow(() -> service.adminSetUserPassword(pool.getId(), "alice", "PasswordA1!", true));
    }

    private VerificationCodeService resetCodes;
    private CognitoMessageDispatcher resetMessages;

    private CognitoService serviceThatSendsCodes() {
        resetCodes = inlineMock(VerificationCodeService.class);
        resetMessages = inlineMock(CognitoMessageDispatcher.class);
        when(resetCodes.issueTracked(any(), any(), eq(VerificationCode.Purpose.PASSWORD_RESET), any()))
                .thenReturn(new VerificationCodeService.IssuedCode("123456", "hash"));
        return serviceWithVerification(resetCodes, resetMessages);
    }

    @Test
    void adminResetUserPasswordSendsTheCodeToTheContactItChecked() {
        service = serviceThatSendsCodes();
        UserPool pool = service.createUserPool(Map.of("PoolName", "ResetSendPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true"), "TempPass1!");
        service.adminSetUserPassword(pool.getId(), "alice", "PermPass1!", true);

        service.adminResetUserPassword(pool.getId(), "alice", Map.of("source", "admin"));

        ArgumentCaptor<CognitoUser> recipient = ArgumentCaptor.forClass(CognitoUser.class);
        verify(resetMessages).dispatch(any(), recipient.capture(), eq(VerificationCode.Purpose.PASSWORD_RESET),
                eq("123456"), eq(List.of("EMAIL")), any());
        assertEquals("alice@example.com", recipient.getValue().getAttributes().get("email"));
        assertEquals("RESET_REQUIRED", service.adminGetUser(pool.getId(), "alice").getUserStatus());
    }

    @Test
    void adminResetUserPasswordKeepsThePasswordWhenNoCodeCanBeIssued() {
        service = serviceThatSendsCodes();
        UserPool pool = service.createUserPool(Map.of("PoolName", "ResetRateLimitPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true"), "TempPass1!");
        service.adminSetUserPassword(pool.getId(), "alice", "PermPass1!", true);
        when(resetCodes.issueTracked(any(), any(), eq(VerificationCode.Purpose.PASSWORD_RESET), any()))
                .thenThrow(new VerificationCodeException(VerificationCodeException.Kind.RATE_LIMIT, "too soon"));

        AwsException refused = assertThrows(AwsException.class,
                () -> service.adminResetUserPassword(pool.getId(), "alice"));
        assertEquals("LimitExceededException", refused.getErrorCode());
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        assertEquals("CONFIRMED", user.getUserStatus());
        assertNotNull(user.getPasswordHash());
        verify(resetMessages, never()).dispatch(any(), any(), eq(VerificationCode.Purpose.PASSWORD_RESET),
                any(), any(), any());
    }

    @Test
    void adminResetUserPasswordWithdrawsACodeThatCannotBeSent() {
        service = serviceThatSendsCodes();
        UserPool pool = service.createUserPool(Map.of("PoolName", "ResetUndeliveredPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true"), "TempPass1!");
        service.adminSetUserPassword(pool.getId(), "alice", "PermPass1!", true);
        RuntimeException undelivered = new AwsException("CodeDeliveryFailureException", "not sent", 400);
        doThrow(undelivered).when(resetMessages).dispatch(any(), any(), eq(VerificationCode.Purpose.PASSWORD_RESET),
                any(), any(), any());

        assertSame(undelivered, assertThrows(AwsException.class,
                () -> service.adminResetUserPassword(pool.getId(), "alice")));
        verify(resetCodes).invalidateIfCurrent(eq(pool.getId()), eq("alice"),
                eq(VerificationCode.Purpose.PASSWORD_RESET), any());
    }

    @Test
    void adminResetUserPasswordDoesNotBypassPasswordHistory() {
        service = serviceThatSendsCodes();
        UserPool pool = createPoolWithStrictPasswordPolicy();
        service.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true"), "InitialPass1!");
        service.adminSetUserPassword(pool.getId(), "alice", "Replacement2!", true);

        // Resetting must archive the outgoing password into history rather than discarding it,
        // or an admin reset becomes a way around PasswordHistorySize.
        service.adminResetUserPassword(pool.getId(), "alice");

        AwsException exception = assertThrows(AwsException.class, () ->
                service.adminSetUserPassword(pool.getId(), "alice", "Replacement2!", true));
        assertEquals("PasswordHistoryPolicyViolationException", exception.getErrorCode());
    }

    @Test
    void adminResetUserPasswordDoesNotShortenTheHistoryWindow() {
        service = serviceThatSendsCodes();
        // A reset clears the current password without replacing it, so the freed slot must go
        // to history, not be dropped: with PasswordHistorySize 2, Pass1 -> Pass2 -> Pass3 already
        // ages Pass1 out (only Pass3 + Pass2 are within the window) -- a reset right after must
        // not additionally age Pass2 out just because the current slot is temporarily empty.
        UserPool pool = service.createUserPool(Map.of(
                "PoolName", "ResetHistoryWindowPool",
                "Policies", Map.of("PasswordPolicy", Map.of("PasswordHistorySize", 2, "MinimumLength", 8))
        ), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true"), "Pass1word!");
        service.adminSetUserPassword(pool.getId(), "alice", "Pass2word!", true);
        service.adminSetUserPassword(pool.getId(), "alice", "Pass3word!", true);

        service.adminResetUserPassword(pool.getId(), "alice");

        // Both passwords still within the window (Pass3 was current, Pass2 was the one prior)
        // must still be blocked immediately after the reset, before any new password is set.
        assertEquals("PasswordHistoryPolicyViolationException", assertThrows(AwsException.class, () ->
                service.adminSetUserPassword(pool.getId(), "alice", "Pass3word!", true)).getErrorCode());
        assertEquals("PasswordHistoryPolicyViolationException", assertThrows(AwsException.class, () ->
                service.adminSetUserPassword(pool.getId(), "alice", "Pass2word!", true)).getErrorCode());

        // Setting a new password re-occupies the current slot, so the window shrinks back to
        // n-1 in history and Pass2 (now two changes back) is free to reuse again.
        service.adminSetUserPassword(pool.getId(), "alice", "Pass4word!", true);
        assertDoesNotThrow(() -> service.adminSetUserPassword(pool.getId(), "alice", "Pass2word!", true));
    }

    @Test
    void adminResetUserPasswordRefusesAUserStillOnATemporaryPassword() {
        service = serviceThatSendsCodes();
        UserPool pool = service.createUserPool(Map.of("PoolName", "ResetTemporaryPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true"), "TempPass1!");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.adminResetUserPassword(pool.getId(), "alice"));
        assertEquals("NotAuthorizedException", refused.getErrorCode());
        assertEquals("User password cannot be reset in the current state.", refused.getMessage());
        assertEquals("FORCE_CHANGE_PASSWORD", service.adminGetUser(pool.getId(), "alice").getUserStatus());

        service.adminSetUserPassword(pool.getId(), "alice", "PermPass1!", true);
        service.adminResetUserPassword(pool.getId(), "alice");
        assertEquals("RESET_REQUIRED", service.adminGetUser(pool.getId(), "alice").getUserStatus());
    }

    @Test
    void adminResetUserPasswordRefusesAUserWithNoVerifiedContact() {
        UserPool pool = service.createUserPool(Map.of(
                "PoolName", "ResetUnverifiedPool",
                "AccountRecoverySetting", Map.of("RecoveryMechanisms",
                        List.of(Map.of("Priority", 1, "Name", "verified_email")))
        ), "us-east-1");
        service.adminCreateUser(pool.getId(), "bob",
                Map.of("email", "bob@example.com", "email_verified", "false"), "TempPass1!");
        service.adminSetUserPassword(pool.getId(), "bob", "PermPass1!", true);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.adminResetUserPassword(pool.getId(), "bob"));
        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals("Cannot reset password for the user as there is no registered/verified email or phone_number",
                refused.getMessage());
        assertEquals("CONFIRMED", service.adminGetUser(pool.getId(), "bob").getUserStatus());
    }

    @Test
    void createUserPoolRejectsPasswordPolicyWithUnsetMinimumLength() {
        // When a PasswordPolicy is supplied without MinimumLength, live Cognito evaluates
        // minimumLength as 0 and rejects it against the constraint MinimumLength >= 6.
        AwsException exception = assertThrows(AwsException.class, () ->
                service.createUserPool(Map.of(
                        "PoolName", "SymbolsOnlyPool",
                        "Policies", Map.of("PasswordPolicy", Map.of("RequireSymbols", true))
                ), "us-east-1"));
        assertEquals("InvalidParameterException", exception.getErrorCode());
        assertTrue(exception.getMessage().contains("policies.passwordPolicy.minimumLength"));
        assertTrue(exception.getMessage().contains("Member must have value greater than or equal to 6"));
    }

    @Test
    void createUserPoolRejectsMinimumLengthOutOfRange() {
        AwsException tooShort = assertThrows(AwsException.class, () ->
                service.createUserPool(Map.of(
                        "PoolName", "TooShortPool",
                        "Policies", Map.of("PasswordPolicy", Map.of("MinimumLength", 5))
                ), "us-east-1"));
        assertEquals("InvalidParameterException", tooShort.getErrorCode());
        assertTrue(tooShort.getMessage().contains("Member must have value greater than or equal to 6"));

        AwsException tooLong = assertThrows(AwsException.class, () ->
                service.createUserPool(Map.of(
                        "PoolName", "TooLongPool",
                        "Policies", Map.of("PasswordPolicy", Map.of("MinimumLength", 100))
                ), "us-east-1"));
        assertEquals("InvalidParameterException", tooLong.getErrorCode());
        assertTrue(tooLong.getMessage().contains("Member must have value less than or equal to 99"));
    }

    @Test
    void createUserPoolRejectsOversizedMinimumLengthBeforeIntNarrowing() {
        AwsException exception = assertThrows(AwsException.class, () ->
                service.createUserPool(Map.of(
                        "PoolName", "OversizedMinimumLengthPool",
                        "Policies", Map.of("PasswordPolicy", Map.of("MinimumLength", 4_294_967_302L))
                ), "us-east-1"));

        assertEquals("InvalidParameterException", exception.getErrorCode());
        assertTrue(exception.getMessage().contains("Member must have value less than or equal to 99"));
    }

    @Test
    void createUserPoolRejectsOversizedTemporaryPasswordValidityBeforeIntNarrowing() {
        AwsException exception = assertThrows(AwsException.class, () ->
                service.createUserPool(Map.of(
                        "PoolName", "OversizedTemporaryPasswordValidityPool",
                        "Policies", Map.of("PasswordPolicy", Map.of(
                                "MinimumLength", 8,
                                "TemporaryPasswordValidityDays", 4_294_967_302L))
                ), "us-east-1"));

        assertEquals("InvalidParameterException", exception.getErrorCode());
        assertTrue(exception.getMessage().contains("Member must have value less than or equal to 365"));
    }

    @Test
    void createUserPoolRejectsOversizedPasswordHistorySizeBeforeIntNarrowing() {
        AwsException exception = assertThrows(AwsException.class, () ->
                service.createUserPool(Map.of(
                        "PoolName", "OversizedPasswordHistoryPool",
                        "Policies", Map.of("PasswordPolicy", Map.of(
                                "MinimumLength", 8,
                                "PasswordHistorySize", 4_294_967_302L))
                ), "us-east-1"));

        assertEquals("InvalidParameterException", exception.getErrorCode());
        assertTrue(exception.getMessage().contains("Member must have value less than or equal to 24"));
    }

    @Test
    void createUserPoolRejectsUnparseableTemporaryPasswordValidity() {
        for (Object value : new Object[] {Double.POSITIVE_INFINITY, Double.NaN, "abc", true}) {
            AwsException exception = assertThrows(AwsException.class, () ->
                    service.createUserPool(Map.of(
                            "PoolName", "UnparseableTemporaryPasswordValidityPool",
                            "Policies", Map.of("PasswordPolicy", Map.of(
                                    "MinimumLength", 8,
                                    "TemporaryPasswordValidityDays", value))
                    ), "us-east-1"), "value: " + value);

            assertEquals("InvalidParameterException", exception.getErrorCode());
            assertTrue(exception.getMessage().contains("Member must be an integer"), "value: " + value);
        }
    }

    @Test
    void createUserPoolRejectsUnparseablePasswordHistorySize() {
        for (Object value : new Object[] {Double.POSITIVE_INFINITY, Double.NaN, "abc", true}) {
            AwsException exception = assertThrows(AwsException.class, () ->
                    service.createUserPool(Map.of(
                            "PoolName", "UnparseablePasswordHistoryPool",
                            "Policies", Map.of("PasswordPolicy", Map.of(
                                    "MinimumLength", 8,
                                    "PasswordHistorySize", value))
                    ), "us-east-1"), "value: " + value);

            assertEquals("InvalidParameterException", exception.getErrorCode());
            assertTrue(exception.getMessage().contains("Member must be an integer"), "value: " + value);
        }
    }

    @Test
    void updateUserPoolValidatesPasswordPolicy() {
        UserPool pool = service.createUserPool(Map.of(
                "PoolName", "ValidPool",
                "Policies", Map.of("PasswordPolicy", Map.of("MinimumLength", 8))
        ), "us-east-1");

        AwsException exception = assertThrows(AwsException.class, () ->
                service.updateUserPool(Map.of(
                        "UserPoolId", pool.getId(),
                        "Policies", Map.of("PasswordPolicy", Map.of("RequireSymbols", true))
                ), "us-east-1"));
        assertEquals("InvalidParameterException", exception.getErrorCode());
        assertTrue(exception.getMessage().contains("policies.passwordPolicy.minimumLength"));

        assertDoesNotThrow(() -> service.updateUserPool(Map.of(
                "UserPoolId", pool.getId(),
                "Policies", Map.of("PasswordPolicy", Map.of("MinimumLength", 6))
        ), "us-east-1"));
        UserPool updated = service.describeUserPool(pool.getId());
        @SuppressWarnings("unchecked")
        Map<String, Object> policy = (Map<String, Object>) updated.getPolicies().get("PasswordPolicy");
        assertEquals(6, policy.get("MinimumLength"));
        assertEquals(7, policy.get("TemporaryPasswordValidityDays"));
    }

    @Test
    void createUserPoolLeavesPasswordRequirementsTheRequestOmittedUnset() {
        // The four Require* members are unboxed booleans in the Cognito model, so an SDK told to
        // require nothing sends a PasswordPolicy carrying only the members it can express -
        // aws-sdk-go-v2 emits `if v.RequireLowercase != false`. Treating their absence as
        // "enabled" turned Terraform's require_lowercase = false into permanent drift on the
        // first plan after create, because UpdateUserPool (which does not normalize) reported
        // them absent while CreateUserPool reported them true.
        UserPool pool = service.createUserPool(Map.of(
                "PoolName", "NoRequirementsPool",
                "Policies", Map.of("PasswordPolicy", Map.of("MinimumLength", 7))
        ), "us-east-1");

        Map<String, Object> expectedPasswordPolicy = new HashMap<>();
        expectedPasswordPolicy.put("MinimumLength", 7);
        expectedPasswordPolicy.put("TemporaryPasswordValidityDays", 7);
        assertEquals(Map.of("PasswordPolicy", expectedPasswordPolicy, "SignInPolicy", DEFAULT_SIGN_IN_POLICY),
                pool.getPolicies());

        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "no-requirements-client", false, false, List.of(), List.of());
        assertDoesNotThrow(() -> service.signUp(
                client.getClientId(), "alice@example.com", "abcdefg", Map.of(
                        "email", "alice@example.com", "phone_number", "+4915112345678"), Map.of(), Map.of()));
    }

    @Test
    void createUserPoolKeepsPasswordRequirementsTheRequestDisabledExplicitly() {
        // A caller that can express false - the Java SDK boxes these members, and so does a
        // hand-written JSON 1.1 request - must have it stored as false, not overwritten.
        UserPool pool = service.createUserPool(Map.of(
                "PoolName", "ExplicitFalsePool",
                "Policies", Map.of("PasswordPolicy", Map.of(
                        "MinimumLength", 10,
                        "RequireUppercase", false,
                        "RequireLowercase", true,
                        "RequireNumbers", false,
                        "RequireSymbols", false))
        ), "us-east-1");

        Map<String, Object> expectedPasswordPolicy = new HashMap<>();
        expectedPasswordPolicy.put("MinimumLength", 10);
        expectedPasswordPolicy.put("RequireUppercase", false);
        expectedPasswordPolicy.put("RequireLowercase", true);
        expectedPasswordPolicy.put("RequireNumbers", false);
        expectedPasswordPolicy.put("RequireSymbols", false);
        expectedPasswordPolicy.put("TemporaryPasswordValidityDays", 7);
        assertEquals(Map.of("PasswordPolicy", expectedPasswordPolicy, "SignInPolicy", DEFAULT_SIGN_IN_POLICY),
                pool.getPolicies());
    }

    @Test
    void createUserPoolNamespacesNonStandardSchemaAttributes() {
        // The Schema property carries custom attributes unprefixed - it is what CloudFormation
        // and the SDKs send - and AWS files them under custom: on the way in. A pool that stored
        // the bare name answered DescribeUserPool with an attribute no client ever asks for.
        Map<String, Object> request = new HashMap<>();
        request.put("PoolName", "CustomAttrPool");
        request.put("Schema", List.of(
                Map.of("Name", "EmployeeId", "AttributeDataType", "String", "Mutable", true),
                Map.of("Name", "Seniority", "AttributeDataType", "Number")));

        UserPool pool = service.createUserPool(request, "us-east-1");

        assertEquals(List.of("custom:EmployeeId", "custom:Seniority"), schemaNames(pool));
        assertEquals(Boolean.TRUE, findSchemaAttribute(pool, "custom:EmployeeId").get("Mutable"),
                "the rest of the attribute definition is carried through unchanged");
    }

    @Test
    void createUserPoolLeavesStandardSchemaAttributesUnprefixed() {
        // A standard attribute travels in the same list to override its default, typically to make
        // email required. Namespacing it would file a second, custom attribute and leave the
        // non-required default in force.
        Map<String, Object> request = new HashMap<>();
        request.put("PoolName", "StandardOverridePool");
        request.put("Schema", List.of(
                Map.of("Name", "email", "AttributeDataType", "String", "Required", true),
                Map.of("Name", "Department", "AttributeDataType", "String")));

        UserPool pool = service.createUserPool(request, "us-east-1");

        assertEquals(List.of("email", "custom:Department"), schemaNames(pool));
        assertEquals(Boolean.TRUE, findSchemaAttribute(pool, "email").get("Required"));
    }

    @Test
    void createUserPoolLeavesAlreadyNamespacedSchemaAttributesAlone() {
        Map<String, Object> request = new HashMap<>();
        request.put("PoolName", "PrefixedAttrPool");
        request.put("Schema", List.of(
                Map.of("Name", "custom:tenant_id", "AttributeDataType", "String"),
                Map.of("Name", "internal", "AttributeDataType", "String",
                        "DeveloperOnlyAttribute", true)));

        UserPool pool = service.createUserPool(request, "us-east-1");

        assertEquals(List.of("custom:tenant_id", "dev:internal"), schemaNames(pool));
    }

    @Test
    void updateUserPoolResendingTheSameSchemaDoesNotPrefixTwice() {
        // CloudFormation re-sends the whole template on every UpdateStack, so the same Schema
        // arrives again through updateUserPool. A second pass must be a no-op, not custom:custom:.
        Map<String, Object> create = new HashMap<>();
        create.put("PoolName", "ReappliedSchemaPool");
        create.put("Schema", List.of(Map.of("Name", "EmployeeId", "AttributeDataType", "String")));
        UserPool pool = service.createUserPool(create, "us-east-1");

        Map<String, Object> update = new HashMap<>();
        update.put("UserPoolId", pool.getId());
        update.put("Schema", pool.getSchemaAttributes());
        UserPool updated = service.updateUserPool(update, "us-east-1");

        assertEquals(List.of("custom:EmployeeId"), schemaNames(updated));
    }

    private static List<String> schemaNames(UserPool pool) {
        return pool.getSchemaAttributes().stream().map(attr -> (String) attr.get("Name")).toList();
    }

    private static Map<String, Object> findSchemaAttribute(UserPool pool, String name) {
        return pool.getSchemaAttributes().stream()
                .filter(attr -> name.equals(attr.get("Name")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no schema attribute named " + name));
    }

    @Test
    void createUserPoolWithOverrideIdUsesProvidedId() {
        UserPool pool = service.createUserPool(
                Map.of(
                        "PoolName", "PinnedPool",
                        "UserPoolTags", Map.of(ReservedTags.OVERRIDE_ID_KEY, "us-east-1_testpool1")
                ),
                "us-east-1"
        );

        assertEquals("us-east-1_testpool1", pool.getId());
        assertEquals("arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_testpool1", pool.getArn());
    }

    @Test
    void createUserPoolWithOverrideIdStripsReservedTagOnCreate() {
        UserPool pool = service.createUserPool(
                Map.of(
                        "PoolName", "PinnedPool",
                        "UserPoolTags", Map.of(ReservedTags.OVERRIDE_ID_KEY, "us-east-1_testpool1", "env", "test")
                ),
                "us-east-1"
        );

        assertEquals(Map.of("env", "test"), pool.getUserPoolTags());
        assertFalse(pool.getUserPoolTags().containsKey(ReservedTags.OVERRIDE_ID_KEY));
    }

    @Test
    void createUserPoolWithDuplicateOverrideIdThrowsResourceConflict() {
        service.createUserPool(
                Map.of("PoolName", "PinnedPool", "UserPoolTags", Map.of(ReservedTags.OVERRIDE_ID_KEY, "us-east-1_testpool1")),
                "us-east-1"
        );

        AwsException exception = assertThrows(
                AwsException.class,
                () -> service.createUserPool(
                        Map.of("PoolName", "PinnedPool2", "UserPoolTags", Map.of(ReservedTags.OVERRIDE_ID_KEY, "us-east-1_testpool1")),
                        "us-east-1"
                )
        );

        assertEquals("ResourceConflictException", exception.getErrorCode());
    }

    // =========================================================================
    // Issue #1306 — CreateUserPoolClient extended configuration
    // =========================================================================

    @Test
    void createUserPoolClientPersistsExtendedConfiguration() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");

        Map<String, Object> analyticsConfiguration = Map.of(
                "ApplicationId", "d70b2ba36a8c4dc5a04a0451a31a1e12",
                "ExternalId", "my-external-id",
                "RoleArn", "arn:aws:iam::123456789012:role/test-cognitouserpool-role",
                "UserDataShared", true
        );
        Map<String, String> tokenValidityUnits = Map.of(
                "AccessToken", "hours",
                "IdToken", "minutes",
                "RefreshToken", "days"
        );
        Map<String, Object> refreshTokenRotation = Map.of(
                "Feature", "ENABLED",
                "RetryGracePeriodSeconds", 30
        );

        UserPoolClient client = service.createUserPoolClient(
                pool.getId(),
                "my-test-app-client",
                true,
                true,
                List.of(" code ", "code"),
                List.of("aws.cognito.signin.user.admin", "openid"),
                analyticsConfiguration,
                List.of("https://example.com", "http://localhost", "myapp://example"),
                "https://example.com",
                List.of("ALLOW_USER_AUTH", "ALLOW_ADMIN_USER_PASSWORD_AUTH", "ALLOW_USER_PASSWORD_AUTH",
                        "ALLOW_REFRESH_TOKEN_AUTH"),
                6,
                6,
                List.of("https://example.com/logout"),
                "ENABLED",
                List.of("email", "address", "preferred_username"),
                6,
                List.of("SignInWithApple", "MySSO"),
                tokenValidityUnits,
                List.of("family_name", "email"),
                refreshTokenRotation,
                true
        );

        assertNotNull(client.getClientId());
        assertEquals(pool.getId(), client.getUserPoolId());
        assertEquals("my-test-app-client", client.getClientName());
        assertTrue(client.isGenerateSecret());
        assertNotNull(client.getClientSecret());
        assertEquals(1, client.getUserPoolClientSecrets().size());
        assertTrue(client.isAllowedOAuthFlowsUserPoolClient());
        assertEquals(List.of("code"), client.getAllowedOAuthFlows());
        assertEquals(List.of("aws.cognito.signin.user.admin", "openid"), client.getAllowedOAuthScopes());
        assertEquals(analyticsConfiguration, client.getAnalyticsConfiguration());
        assertEquals(List.of("https://example.com", "http://localhost", "myapp://example"), client.getCallbackURLs());
        assertEquals("https://example.com", client.getDefaultRedirectURI());
        assertEquals(List.of("ALLOW_USER_AUTH", "ALLOW_ADMIN_USER_PASSWORD_AUTH", "ALLOW_USER_PASSWORD_AUTH",
                "ALLOW_REFRESH_TOKEN_AUTH"), client.getExplicitAuthFlows());
        assertEquals(6, client.getAccessTokenValidity());
        assertEquals(6, client.getIdTokenValidity());
        assertEquals(List.of("https://example.com/logout"), client.getLogoutURLs());
        assertEquals("ENABLED", client.getPreventUserExistenceErrors());
        assertEquals(List.of("email", "address", "preferred_username"), client.getReadAttributes());
        assertEquals(6, client.getRefreshTokenValidity());
        assertEquals(List.of("SignInWithApple", "MySSO"), client.getSupportedIdentityProviders());
        assertEquals(tokenValidityUnits, client.getTokenValidityUnits());
        assertEquals(List.of("family_name", "email"), client.getWriteAttributes());
        assertEquals(refreshTokenRotation, client.getRefreshTokenRotation());
        assertEquals(Boolean.TRUE, client.getEnableTokenRevocation());
    }

    @Test
    void createUserPoolClientGeneratesIdSecretTimestampsAndNormalizesLists() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");

        UserPoolClient client = service.createUserPoolClient(
                pool.getId(),
                "basic-client",
                true,
                true,
                List.of(" code ", "code", "implicit", "", "implicit"),
                new ArrayList<>(Arrays.asList(" openid ", "openid", "email", null, "email")),
                null,
                List.of("https://example.com/callback"),
                "https://example.com/callback",
                List.of(),
                null,
                null,
                List.of(),
                null,
                List.of(),
                null,
                List.of(),
                null,
                List.of(),
                null,
                null
        );

        assertNotNull(client.getClientId());
        assertEquals(26, client.getClientId().length());
        assertTrue(client.getClientId().chars().allMatch(Character::isLetterOrDigit));

        assertTrue(client.isGenerateSecret());
        assertNotNull(client.getClientSecret());
        assertFalse(client.getClientSecret().isBlank());
        assertEquals(1, client.getUserPoolClientSecrets().size());
        assertEquals(client.getClientSecret(), client.getUserPoolClientSecrets().get(0).getClientSecretValue());

        assertTrue(client.getCreationDate() > 0);
        assertTrue(client.getLastModifiedDate() > 0);
        assertEquals(client.getCreationDate(), client.getLastModifiedDate());

        assertEquals(List.of("code", "implicit"), client.getAllowedOAuthFlows());
        assertEquals(List.of("openid", "email"), client.getAllowedOAuthScopes());
    }

    @Test
    void createUserPoolClientAppliesAwsLikeDefaultsForSupportedIdentityProvidersAndTokenRevocation() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");

        UserPoolClient client = service.createUserPoolClient(
                pool.getId(),
                "defaulted-client",
                false,
                false,
                List.of(),
                List.of()
        );

        assertEquals(List.of("COGNITO"), client.getSupportedIdentityProviders());
        assertEquals(Boolean.TRUE, client.getEnableTokenRevocation());
    }

    @Test
    void createUserPoolClientRejectsInvalidTokenValidityConfiguration() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");

        AwsException exception = assertThrows(
                AwsException.class,
                () -> service.createUserPoolClient(
                        pool.getId(),
                        "invalid-token-validity-client",
                        false,
                        false,
                        List.of(),
                        List.of(),
                        null,
                        List.of(),
                        null,
                        List.of(),
                        -1,
                        0,
                        List.of(),
                        null,
                        List.of(),
                        -7,
                        List.of(),
                        Map.of(
                                "AccessToken", "weeks",
                                "IdToken", "minutes",
                                "RefreshToken", "days"
                        ),
                        List.of(),
                        null,
                        null
                )
        );

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void createUserPoolClientAcceptsRefreshTokenValidityZeroAndCoercesToDefault() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");

        UserPoolClient client = service.createUserPoolClient(
                pool.getId(),
                "refresh-default-client",
                false,
                false,
                List.of(),
                List.of(),
                null,
                List.of(),
                null,
                List.of(),
                null,
                null,
                List.of(),
                null,
                List.of(),
                0,
                List.of(),
                null,
                List.of(),
                null,
                null
        );

        assertEquals(30, client.getRefreshTokenValidity());
    }

    // =========================================================================
    // Issue #5147: token validity within AWS's limits
    // =========================================================================

    /**
     * AWS: access and ID tokens "Must be set to a value between 5 minutes and 1 day", refresh tokens
     * "between 60 minutes and 3,650 days", in hours for access and ID tokens and days for refresh tokens
     * when TokenValidityUnits names no unit.
     */
    @ParameterizedTest
    @CsvSource({
            "AccessToken, 1, minutes",
            "AccessToken, 299, seconds",
            "AccessToken, 25, ",
            "IdToken, 4, minutes",
            "IdToken, 1441, minutes",
            "IdToken, 2, days",
            "RefreshToken, 20, minutes",
            "RefreshToken, 3599, seconds",
            "RefreshToken, 3651, ",
            "RefreshToken, 87601, hours",
    })
    void createUserPoolClientRejectsTokenValidityOutsideAwsLimits(String token, int validity, String unit) {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");

        AwsException exception = assertThrows(AwsException.class,
                () -> clientWithTokenValidity(pool, token, validity, unit));

        assertEquals("InvalidParameterException", exception.getErrorCode());
        assertEquals("Invalid range for token validity.", exception.getMessage());
    }

    /** The limits are inclusive, and a refresh token validity of 0 is AWS's 30-day default in any unit. */
    @ParameterizedTest
    @CsvSource({
            "AccessToken, 5, minutes",
            "AccessToken, 300, seconds",
            "AccessToken, 24, ",
            "IdToken, 1440, minutes",
            "IdToken, 1, days",
            "RefreshToken, 60, minutes",
            "RefreshToken, 1, hours",
            "RefreshToken, 3650, ",
            "RefreshToken, 0, minutes",
    })
    void createUserPoolClientAcceptsTokenValidityAtAwsLimits(String token, int validity, String unit) {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");

        assertNotNull(clientWithTokenValidity(pool, token, validity, unit).getClientId());
    }

    /**
     * An update is checked as it is sent: a token validity or unit it omits is reset to its default rather
     * than kept, so a units-only change no longer stretches the stored validity.
     */
    @Test
    void updateUserPoolClientChecksTokenValidityAsSent() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");
        UserPoolClient client = clientWithTokenValidity(pool, "AccessToken", 60, "minutes");

        AwsException shorter = assertThrows(AwsException.class, () -> service.updateUserPoolClient(
                pool.getId(), client.getClientId(), null, null, null, null, null, null, null, null,
                4, null, null, null, null, null, null, Map.of("AccessToken", "minutes"), null, null, null));
        assertEquals("Invalid range for token validity.", shorter.getMessage());
        assertEquals(60, service.describeUserPoolClient(pool.getId(), client.getClientId()).getAccessTokenValidity());

        UserPoolClient unitsOnly = service.updateUserPoolClient(
                pool.getId(), client.getClientId(), null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, Map.of("AccessToken", "hours"), null, null, null);
        assertNull(unitsOnly.getAccessTokenValidity());
        assertEquals(Map.of("AccessToken", "hours"), unitsOnly.getTokenValidityUnits());
    }

    /**
     * AWS: "If you don't provide a value for an attribute, Amazon Cognito sets it to its default value."
     * The API documents no default name, so the name stays; the id and the secret are not settings.
     */
    @Test
    void updateUserPoolClientResetsEveryOmittedSettingToItsDefault() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "configured", true, true,
                List.of("code"), List.of("openid"), Map.of("ApplicationId", "app"), List.of("https://example.com"),
                "https://example.com", List.of("ALLOW_USER_AUTH"), 15, 20, List.of("https://example.com/logout"),
                "ENABLED", List.of("email"), 7, List.of("COGNITO", "Google"),
                Map.of("AccessToken", "minutes", "IdToken", "minutes", "RefreshToken", "days"),
                List.of("family_name"), Map.of("Feature", "ENABLED"), false, 10, true);
        String secret = client.getClientSecret();

        UserPoolClient updated = service.updateUserPoolClient(pool.getId(), client.getClientId(), null, null,
                null, null, null, null, null, null, 2, null, null, null, null, null, null, null, null, null, null);

        assertEquals("configured", updated.getClientName());
        assertEquals(client.getClientId(), updated.getClientId());
        assertEquals(secret, updated.getClientSecret());
        assertEquals(2, updated.getAccessTokenValidity());
        assertFalse(updated.isAllowedOAuthFlowsUserPoolClient());
        assertEquals(List.of(), updated.getAllowedOAuthFlows());
        assertEquals(List.of(), updated.getAllowedOAuthScopes());
        assertNull(updated.getAnalyticsConfiguration());
        assertEquals(List.of(), updated.getCallbackURLs());
        assertNull(updated.getDefaultRedirectURI());
        assertEquals(List.of(), updated.getExplicitAuthFlows());
        assertNull(updated.getIdTokenValidity());
        assertEquals(3, updated.getAuthSessionValidity());
        assertEquals(List.of(), updated.getLogoutURLs());
        assertNull(updated.getPreventUserExistenceErrors());
        assertEquals(List.of(), updated.getReadAttributes());
        assertNull(updated.getRefreshTokenValidity());
        assertEquals(List.of("COGNITO"), updated.getSupportedIdentityProviders());
        assertNull(updated.getTokenValidityUnits());
        assertEquals(List.of(), updated.getWriteAttributes());
        assertNull(updated.getRefreshTokenRotation());
        assertTrue(updated.getEnableTokenRevocation());
    }

    /**
     * AWS replaces a RefreshTokenValidity of 0 with "the default value of 30 days" whatever the refresh token
     * unit, so the client issues 30-day refresh tokens, whether the 0 came on create or on update.
     */
    @ParameterizedTest
    @CsvSource({"seconds, 2592000", "minutes, 43200", "hours, 720", "days, 30"})
    void refreshTokenValidityZeroBecomesThirtyDaysInTheRefreshTokenUnit(String unit, int expected) {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");
        UserPoolClient client = clientWithTokenValidity(pool, "RefreshToken", 0, unit);
        assertEquals(expected, client.getRefreshTokenValidity());
        String issuedTwentyNineDaysAgo = String.valueOf(System.currentTimeMillis() - Duration.ofDays(29).toMillis());

        assertFalse(service.isRefreshTokenExpired(client,
                new String[] {pool.getId(), "alice", client.getClientId(), issuedTwentyNineDaysAgo, "token"}));
        assertEquals(expected, service.updateUserPoolClient(pool.getId(), client.getClientId(), null, null, null,
                null, null, null, null, null, null, null, null, null, null, 0, null, Map.of("RefreshToken", unit),
                null, null, null).getRefreshTokenValidity());
    }

    /** A client whose {@code token} validity is {@code validity}, in {@code unit} or its default unit when null. */
    private UserPoolClient clientWithTokenValidity(UserPool pool, String token, int validity, String unit) {
        return service.createUserPoolClient(pool.getId(), "validity-client", false, false, List.of(), List.of(),
                null, List.of(), null, List.of(),
                "AccessToken".equals(token) ? validity : null,
                "IdToken".equals(token) ? validity : null,
                List.of(), null, List.of(),
                "RefreshToken".equals(token) ? validity : null,
                List.of(), unit == null ? null : Map.of(token, unit), List.of(), null, null);
    }

    @Test
    void createUserPoolClientRejectsLogoutUrlsWhenOAuthFlowsUserPoolClientIsFalse() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");

        AwsException exception = assertThrows(
                AwsException.class,
                () -> service.createUserPoolClient(
                        pool.getId(),
                        "invalid-logout-client",
                        false,
                        false,
                        List.of(),
                        List.of(),
                        null,
                        List.of(),
                        null,
                        List.of(),
                        null,
                        null,
                        List.of("https://example.com/logout"),
                        null,
                        List.of(),
                        null,
                        List.of(),
                        null,
                        List.of(),
                        null,
                        null
                )
        );

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void createUserPoolClientRejectsMixedCaseTokenValidityUnits() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");

        AwsException exception = assertThrows(
                AwsException.class,
                () -> service.createUserPoolClient(
                        pool.getId(),
                        "invalid-token-unit-client",
                        false,
                        false,
                        List.of(),
                        List.of(),
                        null,
                        List.of(),
                        null,
                        List.of(),
                        1,
                        1,
                        List.of(),
                        null,
                        List.of(),
                        7,
                        List.of(),
                        Map.of(
                                "AccessToken", "Hours",
                                "IdToken", "minutes",
                                "RefreshToken", "days"
                        ),
                        List.of(),
                        null,
                        null
                )
        );

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void createUserPoolClientRejectsInconsistentOAuthFlowConfiguration() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");

        AwsException exception = assertThrows(
                AwsException.class,
                () -> service.createUserPoolClient(
                        pool.getId(),
                        "invalid-oauth-client",
                        false,
                        false,
                        List.of("code"),
                        List.of("openid"),
                        null,
                        List.of("https://example.com/callback"),
                        "https://example.com/callback",
                        List.of(),
                        null,
                        null,
                        List.of(),
                        null,
                        List.of(),
                        null,
                        List.of(),
                        null,
                        List.of(),
                        null,
                        null
                )
        );

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void createUserPoolClientRejectsDefaultRedirectUriNotInCallbackUrls() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");

        AwsException exception = assertThrows(
                AwsException.class,
                () -> service.createUserPoolClient(
                        pool.getId(),
                        "invalid-redirect-client",
                        false,
                        true,
                        List.of("code"),
                        List.of("openid"),
                        null,
                        List.of("https://example.com/callback"),
                        "https://different.example.com/callback",
                        List.of(),
                        null,
                        null,
                        List.of(),
                        null,
                        List.of(),
                        null,
                        List.of(),
                        null,
                        List.of(),
                        null,
                        null
                )
        );

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    // Issue #1505: CreateUserPoolClient must not set optional block fields when they were not provided
    @Test
    void createUserPoolClientWithNoOptionalBlocksLeavesThemNull() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "MinimalPool"), "us-east-1");

        UserPoolClient client = service.createUserPoolClient(
                pool.getId(),
                "minimal-client",
                false,
                false,
                List.of(),
                List.of()
        );

        assertNull(client.getAnalyticsConfiguration(), "analyticsConfiguration must be null when not provided");
        assertNull(client.getTokenValidityUnits(), "tokenValidityUnits must be null when not provided");
        assertNull(client.getRefreshTokenRotation(), "refreshTokenRotation must be null when not provided");
    }

    @Test
    void updateUserPoolClientAllowsClearingListFieldsWithEmptyArrays() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");

        UserPoolClient client = service.createUserPoolClient(
                pool.getId(),
                "client",
                false,
                true,
                List.of("code"),
                List.of("openid"),
                null,
                List.of("https://example.com"),
                "https://example.com",
                List.of("ALLOW_USER_AUTH"),
                null,
                null,
                List.of("https://example.com/logout"),
                null,
                List.of("email"),
                null,
                List.of("COGNITO", "Google"),
                null,
                List.of("family_name"),
                null,
                null
        );

        service.updateUserPoolClient(
                pool.getId(),
                client.getClientId(),
                null,
                false,
                List.of(),
                List.of(),
                null,
                List.of(),
                "",
                List.of(),
                null,
                null,
                List.of(),
                null,
                List.of(),
                null,
                List.of(),
                null,
                List.of(),
                null,
                null
        );

        UserPoolClient updated = service.describeUserPoolClient(pool.getId(), client.getClientId());
        assertEquals(List.of(), updated.getCallbackURLs());
        assertEquals(List.of(), updated.getExplicitAuthFlows());
        assertEquals(List.of(), updated.getLogoutURLs());
        assertEquals(List.of(), updated.getReadAttributes());
        assertEquals(List.of(), updated.getSupportedIdentityProviders());
        assertEquals(List.of(), updated.getWriteAttributes());
    }

    @Test
    void updateUserPoolClientAcceptsRefreshTokenValidityZeroAndCoercesToDefault() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClientPool"), "us-east-1");

        UserPoolClient client = service.createUserPoolClient(
                pool.getId(),
                "client",
                false,
                false,
                List.of(),
                List.of(),
                null,
                List.of(),
                null,
                List.of(),
                null,
                null,
                List.of(),
                null,
                List.of(),
                7,
                List.of(),
                null,
                List.of(),
                null,
                null
        );

        UserPoolClient updated = service.updateUserPoolClient(
                pool.getId(),
                client.getClientId(),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                null,
                null,
                null
        );

        assertEquals(30, updated.getRefreshTokenValidity());
    }

    @Test
    void createUserPoolWithBlankOverrideIdThrowsValidation() {
        AwsException exception = assertThrows(
                AwsException.class,
                () -> service.createUserPool(
                        Map.of("PoolName", "PinnedPool", "UserPoolTags", Map.of(ReservedTags.OVERRIDE_ID_KEY, "   ")),
                        "us-east-1"
                )
        );

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void createUserPoolWithSlashInOverrideThrowsValidation() {
        AwsException exception = assertThrows(
                AwsException.class,
                () -> service.createUserPool(
                        Map.of("PoolName", "PinnedPool", "UserPoolTags", Map.of(ReservedTags.OVERRIDE_ID_KEY, "bad/pool")),
                        "us-east-1"
                )
        );

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void createUserPoolWithQuestionMarkOrHashInOverrideThrowsValidation() {
        AwsException questionMarkException = assertThrows(
                AwsException.class,
                () -> service.createUserPool(
                        Map.of("PoolName", "PinnedPool", "UserPoolTags", Map.of(ReservedTags.OVERRIDE_ID_KEY, "bad?pool")),
                        "us-east-1"
                )
        );
        assertEquals("InvalidParameterException", questionMarkException.getErrorCode());

        AwsException hashException = assertThrows(
                AwsException.class,
                () -> service.createUserPool(
                        Map.of("PoolName", "PinnedPool", "UserPoolTags", Map.of(ReservedTags.OVERRIDE_ID_KEY, "bad#pool")),
                        "us-east-1"
                )
        );
        assertEquals("InvalidParameterException", hashException.getErrorCode());
    }

    @Test
    void deterministicClientIdFollowsThePoolOverrideAndIsNullWithoutOne() {
        UserPool plain = service.createUserPool(Map.of("PoolName", "plain"), "us-east-1");
        assertNull(service.deterministicClientIdFor(plain.getId(), "web"));

        UserPool useName = service.createUserPool(Map.of("PoolName", "use-name",
                "UserPoolTags", Map.of(ReservedTags.OVERRIDE_COGNITO_CLIENT_ID_KEY, "use-name")), "us-east-1");
        assertEquals("web", service.deterministicClientIdFor(useName.getId(), "web"));

        UserPool append = service.createUserPool(Map.of("PoolName", "append",
                "UserPoolTags", Map.of(ReservedTags.OVERRIDE_COGNITO_CLIENT_ID_KEY, "append-to-name:-id")), "us-east-1");
        assertEquals("web-id", service.deterministicClientIdFor(append.getId(), "web"));

        UserPool prepend = service.createUserPool(Map.of("PoolName", "prepend",
                "UserPoolTags", Map.of(ReservedTags.OVERRIDE_COGNITO_CLIENT_ID_KEY, "prepend-to-name:app-")), "us-east-1");
        assertEquals("app-web", service.deterministicClientIdFor(prepend.getId(), "web"));
        assertEquals("app-web", service.createUserPoolClient(prepend.getId(), "web", false, false,
                List.of(), List.of()).getClientId());
    }

    @Test
    void updateUserPoolRenamesThePoolWhenPoolNameIsGiven() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "before"), "us-east-1");

        service.updateUserPool(Map.of("UserPoolId", pool.getId(), "PoolName", "after"), "us-east-1");
        assertEquals("after", service.describeUserPool(pool.getId()).getName());

        service.updateUserPool(Map.of("UserPoolId", pool.getId(), "MfaConfiguration", "OFF"), "us-east-1");
        assertEquals("after", service.describeUserPool(pool.getId()).getName());
    }

    @Test
    void updateUserPoolWithReservedTagStripsIt() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "PinnedPool"), "us-east-1");

        service.updateUserPool(
                Map.of(
                        "UserPoolId", pool.getId(),
                        "UserPoolTags", Map.of(ReservedTags.OVERRIDE_ID_KEY, "late-id", "env", "test")
                ),
                "us-east-1"
        );

        UserPool updated = service.describeUserPool(pool.getId());
        assertEquals(Map.of("env", "test"), updated.getUserPoolTags());
    }

    @Test
    void tagResourceAddsAndOverwritesTags() {
        UserPool pool = service.createUserPool(
                Map.of("PoolName", "TaggedPool", "UserPoolTags", Map.of("env", "dev")),
                "us-east-1"
        );

        service.tagResource(pool.getArn(), Map.of("team", "platform", "env", "test"));

        assertEquals(Map.of("env", "test", "team", "platform"), service.listTagsForResource(pool.getArn()));
    }

    /**
     * IAM's tag lookup reads the tags of the user pool whose ARN it is given, as tag calls leave them; nothing for an
     * ARN of another account or Region, or of no pool.
     */
    @Test
    void storedTagsAreTheTagsOfTheUserPoolTheArnNames() {
        UserPool pool = service.createUserPool(
                Map.of("PoolName", "TaggedPool", "UserPoolTags", Map.of("env", "dev")),
                "us-east-1"
        );
        service.tagResource(pool.getArn(), Map.of("team", "data"));
        service.untagResource(pool.getArn(), List.of("env"));

        assertEquals(Map.of("team", "data"), service.storedTags(pool.getArn()));
        assertEquals(Map.of(), service.storedTags(pool.getArn().replace(":000000000000:", ":111122223333:")));
        assertEquals(Map.of(), service.storedTags(pool.getArn().replace(":us-east-1:", ":eu-west-1:")));
        assertEquals(Map.of(), service.storedTags(pool.getArn() + "x"));
        assertEquals(Map.of(), service.storedTags("arn:aws:s3:::pool"));
    }

    @Test
    void tagResourceRejectsReservedKey() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TaggedPool"), "us-east-1");

        AwsException exception = assertThrows(
                AwsException.class,
                () -> service.tagResource(pool.getArn(), Map.of(ReservedTags.OVERRIDE_ID_KEY, "late-id"))
        );

        assertEquals("ValidationException", exception.getErrorCode());
    }

    @Test
    void tagResourceRejectsEmptyTags() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TaggedPool"), "us-east-1");

        AwsException exception = assertThrows(
                AwsException.class,
                () -> service.tagResource(pool.getArn(), Map.of())
        );

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void tagResourceWithUnknownArnThrowsNotFound() {
        AwsException exception = assertThrows(
                AwsException.class,
                () -> service.tagResource("arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_missing", Map.of("env", "test"))
        );

        assertEquals("ResourceNotFoundException", exception.getErrorCode());
    }

    @Test
    void untagResourceRemovesRequestedKeysAndAllowsReservedRemoval() {
        UserPool pool = service.createUserPool(
                Map.of("PoolName", "TaggedPool", "UserPoolTags", Map.of("env", "test", "team", "platform")),
                "us-east-1"
        );

        service.untagResource(pool.getArn(), List.of("team", ReservedTags.OVERRIDE_ID_KEY));

        assertEquals(Map.of("env", "test"), service.listTagsForResource(pool.getArn()));
    }

    @Test
    void listTagsForResourceReturnsCurrentTags() {
        UserPool pool = service.createUserPool(
                Map.of("PoolName", "TaggedPool", "UserPoolTags", Map.of("env", "test")),
                "us-east-1"
        );

        assertEquals(Map.of("env", "test"), service.listTagsForResource(pool.getArn()));
    }

    @Test
    void updateUserPoolAndTagResourceShareConsistentVisibleTagBehavior() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TaggedPool"), "us-east-1");

        service.updateUserPool(
                Map.of(
                        "UserPoolId", pool.getId(),
                        "UserPoolTags", Map.of(ReservedTags.OVERRIDE_ID_KEY, "late-id", "env", "test")
                ),
                "us-east-1"
        );
        service.tagResource(pool.getArn(), Map.of("team", "platform"));

        assertEquals(Map.of("env", "test", "team", "platform"), service.listTagsForResource(pool.getArn()));
    }

    @Test
    void issuerUrlForPinnedPoolResolvesAsBaseUrlSlashPoolId() {
        UserPool pool = service.createUserPool(
                Map.of("PoolName", "PinnedPool", "UserPoolTags", Map.of(ReservedTags.OVERRIDE_ID_KEY, "custompool")),
                "us-east-1"
        );

        assertEquals("http://localhost:4566/custompool", service.getIssuer(pool.getId()));
    }

    // =========================================================================
    // Groups
    // =========================================================================

    @Test
    void createGroup() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        CognitoGroup group = service.createGroup(pool.getId(), "admins", "Admin group", 1, null);

        assertEquals("admins", group.getGroupName());
        assertEquals(pool.getId(), group.getUserPoolId());
        assertEquals("Admin group", group.getDescription());
        assertEquals(1, group.getPrecedence());
        assertNull(group.getRoleArn());
        assertTrue(group.getCreationDate() > 0);
        assertTrue(group.getLastModifiedDate() > 0);
    }

    @Test
    void createGroupDuplicateThrows() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.createGroup(pool.getId(), "admins", "Admin group", 1, null);

        assertThrows(AwsException.class, () ->
                service.createGroup(pool.getId(), "admins", "Another desc", 2, null));
    }

    @Test
    void getGroup() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.createGroup(pool.getId(), "admins", "Admin group", 1, null);

        CognitoGroup fetched = service.getGroup(pool.getId(), "admins");
        assertEquals("admins", fetched.getGroupName());
        assertEquals(pool.getId(), fetched.getUserPoolId());
        assertEquals("Admin group", fetched.getDescription());
        assertEquals(1, fetched.getPrecedence());
    }

    @Test
    void getGroupNotFoundThrows() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");

        assertThrows(AwsException.class, () ->
                service.getGroup(pool.getId(), "nonexistent"));
    }

    @Test
    void listGroups() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.createGroup(pool.getId(), "admins", "Admin group", 1, null);
        service.createGroup(pool.getId(), "editors", "Editor group", 2, null);

        List<CognitoGroup> groups = service.listGroups(pool.getId());
        assertEquals(2, groups.size());
    }

    @Test
    void deleteGroup() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.createGroup(pool.getId(), "admins", "Admin group", 1, null);

        service.deleteGroup(pool.getId(), "admins");

        assertThrows(AwsException.class, () ->
                service.getGroup(pool.getId(), "admins"));
    }

    @Test
    void deleteGroupCleansUpUserMembership() {
        UserPool pool = createPoolAndUser();
        service.createGroup(pool.getId(), "admins", "Admin group", 1, null);
        service.adminAddUserToGroup(pool.getId(), "admins", "alice");

        service.deleteGroup(pool.getId(), "admins");

        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        assertTrue(user.getGroupNames().isEmpty());
    }

    @Test
    void adminDeleteUserCleansUpGroupMembership() {
        UserPool pool = createPoolAndUser();
        service.createGroup(pool.getId(), "admins", "Admin group", 1, null);
        service.adminAddUserToGroup(pool.getId(), "admins", "alice");

        service.adminDeleteUser(pool.getId(), "alice");

        CognitoGroup group = service.getGroup(pool.getId(), "admins");
        assertFalse(group.getUserNames().contains("alice"));
    }

    // =========================================================================
    // Group membership
    // =========================================================================

    @Test
    void adminAddUserToGroup() {
        UserPool pool = createPoolAndUser();
        service.createGroup(pool.getId(), "admins", "Admin group", 1, null);

        service.adminAddUserToGroup(pool.getId(), "admins", "alice");

        CognitoGroup group = service.getGroup(pool.getId(), "admins");
        assertTrue(group.getUserNames().contains("alice"));

        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        assertTrue(user.getGroupNames().contains("admins"));
    }

    @Test
    void adminAddUserToGroupIdempotent() {
        UserPool pool = createPoolAndUser();
        service.createGroup(pool.getId(), "admins", "Admin group", 1, null);

        service.adminAddUserToGroup(pool.getId(), "admins", "alice");
        service.adminAddUserToGroup(pool.getId(), "admins", "alice");

        CognitoGroup group = service.getGroup(pool.getId(), "admins");
        assertEquals(1, group.getUserNames().size());
    }

    @Test
    void adminRemoveUserFromGroup() {
        UserPool pool = createPoolAndUser();
        service.createGroup(pool.getId(), "admins", "Admin group", 1, null);
        service.adminAddUserToGroup(pool.getId(), "admins", "alice");

        service.adminRemoveUserFromGroup(pool.getId(), "admins", "alice");

        CognitoGroup group = service.getGroup(pool.getId(), "admins");
        assertFalse(group.getUserNames().contains("alice"));

        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        assertFalse(user.getGroupNames().contains("admins"));
    }

    @Test
    void adminListGroupsForUser() {
        UserPool pool = createPoolAndUser();
        service.createGroup(pool.getId(), "admins", "Admin group", 1, null);
        service.createGroup(pool.getId(), "editors", "Editor group", 2, null);
        service.adminAddUserToGroup(pool.getId(), "admins", "alice");
        service.adminAddUserToGroup(pool.getId(), "editors", "alice");

        List<CognitoGroup> groups = service.adminListGroupsForUser(pool.getId(), "alice");
        assertEquals(2, groups.size());
    }

    @Test
    void adminAddUserToGroupNonexistentGroupThrows() {
        UserPool pool = createPoolAndUser();

        assertThrows(AwsException.class, () ->
                service.adminAddUserToGroup(pool.getId(), "nonexistent", "alice"));
    }

    @Test
    void adminAddUserToGroupNonexistentUserThrows() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.createGroup(pool.getId(), "admins", "Admin group", 1, null);

        assertThrows(AwsException.class, () ->
                service.adminAddUserToGroup(pool.getId(), "admins", "nonexistent"));
    }

    // =========================================================================
    // Issue #1563 — AdminLinkProviderForUser
    // =========================================================================

    @Test
    void adminLinkProviderForUserAppendsIdentity() {
        UserPool pool = createPoolAndUser();

        service.adminLinkProviderForUser(pool.getId(), "alice", "Google", "google-sub-123");

        JsonNode identities = identitiesOf(pool, "alice");
        assertEquals(1, identities.size());
        JsonNode identity = identities.get(0);
        assertEquals("google-sub-123", identity.get("userId").asString());
        assertEquals("Google", identity.get("providerName").asString());
        assertEquals("Google", identity.get("providerType").asString());
        assertTrue(identity.get("issuer").isNull());
        assertEquals("false", identity.get("primary").stringValue());
        assertTrue(Long.parseLong(identity.get("dateCreated").stringValue()) > 1_600_000_000_000L,
                "dateCreated must be epoch milliseconds, not seconds");
    }

    @Test
    void adminLinkProviderForUserRejectsMissingSourceFields() {
        UserPool pool = createPoolAndUser();

        AwsException noProvider = assertThrows(AwsException.class,
                () -> service.adminLinkProviderForUser(pool.getId(), "alice", "", "google-sub-123"));
        assertEquals("InvalidParameterException", noProvider.getErrorCode());

        AwsException noUserId = assertThrows(AwsException.class,
                () -> service.adminLinkProviderForUser(pool.getId(), "alice", "Google", ""));
        assertEquals("InvalidParameterException", noUserId.getErrorCode());

        AwsException noDestination = assertThrows(AwsException.class,
                () -> service.adminLinkProviderForUser(pool.getId(), "", "Google", "google-sub-123"));
        assertEquals("InvalidParameterException", noDestination.getErrorCode());

        assertNull(service.adminGetUser(pool.getId(), "alice").getAttributes().get("identities"));
    }

    @Test
    void adminLinkProviderForUserReplacesMalformedIdentities() {
        UserPool pool = createPoolAndUser();
        storeAttribute(pool, "alice", "identities", "not-json-at-all");

        service.adminLinkProviderForUser(pool.getId(), "alice", "Google", "google-sub-123");

        JsonNode identities = identitiesOf(pool, "alice");
        assertEquals(1, identities.size());
        assertEquals("google-sub-123", identities.get(0).get("userId").asString());
    }

    @Test
    void adminLinkProviderForUserSecondProviderAppends() {
        UserPool pool = createPoolAndUser();

        service.adminLinkProviderForUser(pool.getId(), "alice", "Google", "google-sub-123");
        service.adminLinkProviderForUser(pool.getId(), "alice", "MyOIDCProvider", "oidc-sub-456");

        JsonNode identities = identitiesOf(pool, "alice");
        assertEquals(2, identities.size());
        assertEquals("Google", identities.get(0).get("providerName").asString());
        assertEquals("MyOIDCProvider", identities.get(1).get("providerName").asString());
        assertTrue(identities.get(1).get("providerType").isNull(),
                "providerType is unknowable without a registered IdP");
    }

    @Test
    void adminLinkProviderForUserDuplicateIdentityThrows() {
        UserPool pool = createPoolAndUser();
        service.adminLinkProviderForUser(pool.getId(), "alice", "Google", "google-sub-123");

        AwsException ex = assertThrows(AwsException.class, () ->
                service.adminLinkProviderForUser(pool.getId(), "alice", "Google", "google-sub-123"));
        assertEquals("AliasExistsException", ex.getErrorCode());
    }

    @Test
    void adminLinkProviderForUserRelinkToDifferentUserThrows() {
        UserPool pool = createPoolAndUser();
        service.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), "TempPass1!");
        service.adminLinkProviderForUser(pool.getId(), "alice", "Google", "google-sub-123");

        AwsException ex = assertThrows(AwsException.class, () ->
                service.adminLinkProviderForUser(pool.getId(), "bob", "Google", "google-sub-123"));
        assertEquals("AliasExistsException", ex.getErrorCode());
        assertEquals(1, identitiesOf(pool, "alice").size(), "the existing link must survive");
    }

    @Test
    void adminLinkProviderForUserUnknownUserThrows() {
        UserPool pool = createPoolAndUser();

        AwsException ex = assertThrows(AwsException.class, () ->
                service.adminLinkProviderForUser(pool.getId(), "ghost", "Google", "google-sub-123"));
        assertEquals("UserNotFoundException", ex.getErrorCode());
    }

    @Test
    void adminLinkProviderForUserUnknownPoolThrows() {
        AwsException ex = assertThrows(AwsException.class, () ->
                service.adminLinkProviderForUser("us-east-1_missing", "alice", "Google", "google-sub-123"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void idTokenIdentitiesClaimIsTheAttributeAsAnArray() throws Exception {
        UserPool pool = createPoolAndUser();
        service.adminLinkProviderForUser(pool.getId(), "alice", "Google", "google-sub-123");

        JsonNode claim = idTokenIdentities(pool, "alice");
        assertTrue(claim.isArray());
        assertEquals(identitiesOf(pool, "alice"), claim);
    }

    @Test
    void idTokenIdentitiesClaimHasStringFieldsForAnAttributeStoredWithBooleanAndNumber() throws Exception {
        UserPool pool = createPoolAndUser();
        storeAttribute(pool, "alice", "identities", """
                [{"userId":"google-sub-123","issuer":null,"primary":false,"dateCreated":1642699117273}]
                """);

        assertEquals(MAPPER.readTree("""
                [{"userId":"google-sub-123","issuer":null,"primary":"false","dateCreated":"1642699117273"}]
                """), idTokenIdentities(pool, "alice"));
    }

    @Test
    void idTokenHasNoIdentitiesClaimForAUserWithoutALinkedIdentity() throws Exception {
        assertTrue(idTokenIdentities(createPoolAndUser(), "alice").isMissingNode());
    }

    @Test
    void idTokenIdentitiesClaimDiscardsMalformedAttribute() throws Exception {
        UserPool pool = createPoolAndUser();

        for (String malformed : List.of("not-json-at-all", "{\"userId\":\"google-sub-123\"}")) {
            storeAttribute(pool, "alice", "identities", malformed);
            assertEquals(MAPPER.createArrayNode(), idTokenIdentities(pool, "alice"), malformed);
        }
    }

    private void storeAttribute(UserPool pool, String username, String name, String value) {
        CognitoUserFixtures.changeStoredUser(service, userStore, pool.getId(), username,
                user -> user.getAttributes().put(name, value));
    }

    private JsonNode idTokenIdentities(UserPool pool, String username) throws Exception {
        UserPoolClient client = openClient(service, pool.getId(), "identities-client", false);
        String idToken = service.generateSignedJwt(
                service.adminGetUser(pool.getId(), username), pool, "id", client, null);
        return CognitoCustomDomainFixtures.jwtPayload(idToken).path("identities");
    }

    private JsonNode identitiesOf(UserPool pool, String username) {
        String raw = service.adminGetUser(pool.getId(), username).getAttributes().get("identities");
        assertNotNull(raw, "identities attribute should be set");
        try {
            return MAPPER.readTree(raw);
        } catch (JacksonException e) {
            throw new AssertionError("identities is not valid JSON: " + raw, e);
        }
    }

    // =========================================================================
    // JWT groups claim
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void jwtContainsGroupsClaim() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "test-client", false);
        String clientId = client.getClientId();

        service.createGroup(pool.getId(), "admins", "Admin group", 1, null);
        service.adminAddUserToGroup(pool.getId(), "admins", "alice");

        Map<String, Object> authResult = service.initiateAuth(
                clientId, "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));

        Map<String, Object> authenticationResult = (Map<String, Object>) authResult.get("AuthenticationResult");
        String accessToken = (String) authenticationResult.get("AccessToken");

        // Decode the JWT payload (second segment)
        String[] parts = accessToken.split("\\.");
        String payloadJson = new String(
                Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);

        assertTrue(payloadJson.contains("\"cognito:groups\":[\"admins\"]"),
                "JWT payload should contain cognito:groups claim with the group name");
    }

    @Test
    @SuppressWarnings("unchecked")
    void jwtEscapesSpecialCharsInGroupName() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "test-client", false);

        String specialGroup = "group\"with\\special\nchars";
        service.createGroup(pool.getId(), specialGroup, null, null, null);
        service.adminAddUserToGroup(pool.getId(), specialGroup, "alice");

        Map<String, Object> authResult = service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));

        Map<String, Object> auth = (Map<String, Object>) authResult.get("AuthenticationResult");
        String token = (String) auth.get("AccessToken");
        String payloadJson = new String(
                Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);

        assertTrue(payloadJson.contains("cognito:groups"),
                "JWT should contain cognito:groups claim");
        assertTrue(payloadJson.contains("group\\\"with\\\\special\\nchars"),
                "Group name should be properly JSON-escaped in JWT payload");
    }

    // =========================================================================
    // Issue #68 — sub attribute and AdminUserGlobalSignOut
    // =========================================================================

    @Test
    void adminCreateUserAutoGeneratesSub() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        CognitoUser user = service.adminCreateUser(pool.getId(), "bob",
                Map.of("email", "bob@example.com"), null);

        assertTrue(user.getAttributes().containsKey("sub"),
                "adminCreateUser should auto-generate a sub attribute");
        assertFalse(user.getAttributes().get("sub").isBlank());
    }

    @Test
    void adminCreateUserPreservesExplicitSub() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        String explicitSub = "aaaaaaaa-1111-2222-3333-444444444444";
        CognitoUser user = service.adminCreateUser(pool.getId(), "bob",
                Map.of("email", "bob@example.com", "sub", explicitSub), null);

        assertEquals(explicitSub, user.getAttributes().get("sub"),
                "adminCreateUser should not overwrite an explicitly provided sub");
    }

    /** A sub names one user of the pool. */
    @Test
    void aNewUserCannotTakeTheSubOfAUserOfThePool() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "SubTaken"), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice", Map.of(), "TempPass1!");
        String sub = CognitoService.subjectOf(service.adminGetUser(pool.getId(), "alice"));

        assertRefused("sub", () -> service.adminCreateUser(pool.getId(), "bob", Map.of("sub", sub), "TempPass1!"));
        assertRefused("sub", () -> service.adminCreateMigratedUser(pool.getId(), "carol", "Passw0rd!",
                Map.of("sub", sub), null));
        assertEquals(1, service.listUsers(pool.getId(), null).size());

        UserPool other = service.createUserPool(Map.of("PoolName", "OtherPool"), "us-east-1");
        assertEquals(sub, CognitoService.subjectOf(
                service.adminCreateUser(other.getId(), "bob", Map.of("sub", sub), "TempPass1!")));
    }

    /** An identity is that of one user of the pool, as AdminLinkProviderForUser has it. */
    @Test
    void aNewUserCannotTakeAnIdentityOfAUserOfThePool() {
        UserPool pool = createPoolAndUser();
        service.adminLinkProviderForUser(pool.getId(), "alice", "Google", "alices-subject");
        Map<String, String> taken = Map.of("identities", """
                [{"providerName":"Google","userId":"bobs-subject"},{"providerName":"Google","userId":"alices-subject"}]
                """);

        assertRefused("identities", () -> service.adminCreateUser(pool.getId(), "bob", taken, "TempPass1!"));
        assertRefused("identities", () -> service.adminCreateMigratedUser(pool.getId(), "carol", "Passw0rd!",
                taken, null));
        assertEquals(1, service.listUsers(pool.getId(), null).size());

        service.adminCreateUser(pool.getId(), "bob", Map.of("identities", """
                [{"providerName":"Google","userId":"bobs-subject"},{"providerName":"Facebook","userId":"alices-subject"}]
                """), "TempPass1!");
        UserPool other = service.createUserPool(Map.of("PoolName", "OtherPool"), "us-east-1");
        service.adminCreateUser(other.getId(), "bob", taken, "TempPass1!");
        assertEquals("bob", service.findFederatedUser(other.getId(), "Google", "alices-subject")
                .orElseThrow().getUsername());
    }

    /** A value that names no identity, as a provider and a subject together do, may be that of several users. */
    @ParameterizedTest
    @ValueSource(strings = {"[{\"providerName\":\"Google\"}]", "[{\"providerName\":null,\"userId\":null}]", "[{}]",
            "[\"Google\"]", "[]", "{}", "", "not-json"})
    void newUsersMayHaveTheSameIdentitiesWhenTheyNameNone(String identities) {
        UserPool pool = createPoolAndUser();

        for (String username : List.of("bob", "carol")) {
            service.adminCreateUser(pool.getId(), username, Map.of("identities", identities), "TempPass1!");
            assertEquals(identities,
                    service.adminGetUser(pool.getId(), username).getAttributes().get("identities"));
        }
    }

    /** A migration trigger that answers for a user the pool has may name the identity that user has. */
    @Test
    void aMigratedUserThatExistsMayNameItsOwnIdentity() {
        UserPool pool = createPoolAndUser();
        service.adminLinkProviderForUser(pool.getId(), "alice", "Google", "alices-subject");
        String identities = service.adminGetUser(pool.getId(), "alice").getAttributes().get("identities");

        service.adminCreateMigratedUser(pool.getId(), "alice", "Passw0rd!",
                Map.of("identities", identities, "name", "Alice"), null);

        assertEquals("Alice", service.adminGetUser(pool.getId(), "alice").getAttributes().get("name"));
    }

    /** The user bar::alice of the pool foo is stored under the same prefix as the users of the pool foo::bar. */
    @Test
    void theSubAndIdentityOfAUserOfAPoolWhoseIdStartsTheSameAreUnused() {
        UserPool foo = service.createUserPool(Map.of("PoolName", "Foo",
                "UserPoolTags", new HashMap<>(Map.of("floci:override-id", "foo"))), "us-east-1");
        UserPool fooBar = service.createUserPool(Map.of("PoolName", "FooBar",
                "UserPoolTags", new HashMap<>(Map.of("floci:override-id", "foo::bar"))), "us-east-1");
        Map<String, String> attributes = Map.of("sub", "shared",
                "identities", "[{\"providerName\":\"Google\",\"userId\":\"shared\"}]");
        service.adminCreateUser(foo.getId(), "bar::alice", attributes, "TempPass1!");

        assertEquals("shared", CognitoService.subjectOf(
                service.adminCreateUser(fooBar.getId(), "bob", attributes, "TempPass1!")));
    }

    /** A migration trigger that answers for a user the pool has does not change the user's sub. */
    @Test
    void aMigratedUserThatExistsKeepsItsSub() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "MigratedSub"), "us-east-1");
        service.adminCreateUser(pool.getId(), "alice", Map.of(), "TempPass1!");
        String sub = CognitoService.subjectOf(service.adminGetUser(pool.getId(), "alice"));

        service.adminCreateMigratedUser(pool.getId(), "alice", "Passw0rd!",
                Map.of("sub", "another-sub", "name", "Alice"), null);

        CognitoUser migrated = service.adminGetUser(pool.getId(), "alice");
        assertEquals(sub, CognitoService.subjectOf(migrated));
        assertEquals("Alice", migrated.getAttributes().get("name"));
    }

    /** A write or delete of an attribute only Cognito sets is refused by every path, and its value stays as it was. */
    @ParameterizedTest
    @ValueSource(strings = {"sub", "identities"})
    void aWriteOrDeleteOfANonMutableAttributeIsRefusedOnEveryPathAndKeepsItsValue(String name) {
        UserPool pool = service.createUserPool(Map.of("PoolName", "NonMutable"), "us-east-1");
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());
        service.adminCreateUser(pool.getId(), "alice", Map.of(), "TempPass1!");
        service.adminLinkProviderForUser(pool.getId(), "alice", "Google", "google-sub-123");
        CognitoUser alice = service.adminGetUser(pool.getId(), "alice");
        String value = alice.getAttributes().get(name);
        assertNotNull(value);
        String token = service.generateSignedJwt(alice, pool, "access", client, null);

        assertRefused(name, () -> service.adminUpdateUserAttributes(pool.getId(), "alice", Map.of(name, "[]"),
                Map.of()));
        assertRefused(name, () -> service.adminDeleteUserAttributes(pool.getId(), "alice", List.of(name)));
        assertRefused(name, () -> service.updateUserAttributes(token, Map.of(name, "[]")));
        assertRefused(name, () -> service.deleteUserAttributes(token, List.of(name)));
        assertRefused(name, () -> service.signUp(client.getClientId(), "carol", "Pass1234!", Map.of(name, "[]"),
                Map.of(), Map.of()));
        assertEquals(value, service.adminGetUser(pool.getId(), "alice").getAttributes().get(name));
    }

    private static void assertRefused(String attribute, Runnable call) {
        AwsException refused = assertThrows(AwsException.class, call::run);
        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals("Cannot modify the non-mutable attribute " + attribute, refused.getMessage());
    }

    /** A provider's mapping that names such an attribute does not change it; its other attributes are written. */
    @ParameterizedTest
    @ValueSource(strings = {"sub", "identities"})
    void aFederatedMappingCannotSetANonMutableAttribute(String name) {
        CognitoUser user = new CognitoUser();
        user.getAttributes().put(name, "keep-me");
        CognitoService.putFederatedAttributes(user, Map.of(name, "other", "email", "dana@example.com"));

        assertEquals("keep-me", user.getAttributes().get(name));
        assertEquals("dana@example.com", user.getAttributes().get("email"));
    }

    @Test
    void adminCreateUserResendRefreshesExistingForceChangePasswordUser() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        CognitoUser created = service.adminCreateUser(pool.getId(),
                "alice",
                Map.of("email", "alice@example.com"),
                "TempPass1!");

        // Backdate lastModifiedDate so RESEND's refresh is unambiguously observable
        // without relying on wall-clock sleep (lastModifiedDate has 1s precision).
        long backdated = (System.currentTimeMillis() / 1000L) - 60;
        created.setLastModifiedDate(backdated);

        CognitoUser resent = service.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com"), null, "RESEND");

        assertEquals(created.getAttributes().get("sub"), resent.getAttributes().get("sub"),
                "RESEND must not recreate the user");
        assertEquals("FORCE_CHANGE_PASSWORD", resent.getUserStatus());
        assertTrue(resent.getLastModifiedDate() > backdated,
                "RESEND should refresh lastModifiedDate");
    }

    @Test
    void adminCreateUserResendThrowsUserNotFoundForMissingUser() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        AwsException ex = assertThrows(AwsException.class, () ->
                service.adminCreateUser(pool.getId(), "ghost",
                        Map.of("email", "g@example.com"), null, "RESEND"));
        assertEquals("UserNotFoundException", ex.getErrorCode());
    }

    @Test
    void adminCreateUserResendThrowsUnsupportedStateForConfirmedUser() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), "TempPass1!");
        service.adminSetUserPassword(pool.getId(), "bob", "Permanent1!", true);

        AwsException ex = assertThrows(AwsException.class, () ->
                service.adminCreateUser(pool.getId(), "bob",
                        Map.of("email", "bob@example.com"), null, "RESEND"));
        assertEquals("UnsupportedUserStateException", ex.getErrorCode());
    }

    @Test
    void signUpAutoGeneratesSub() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "test-client",
                false, false, List.of(), List.of());

        CognitoUser user = service.signUp(client.getClientId(),
                "carol", "Pass1234!", Map.of("email", "carol@example.com"), Map.of(), Map.of());

        assertTrue(user.getAttributes().containsKey("sub"),
                "signUp should auto-generate a sub attribute");
        assertFalse(user.getAttributes().get("sub").isBlank());
    }

    @Test
    void signUpWithoutDeliveryTargetFailsBeforePersistingUser() {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        CognitoMessageDispatcher messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
        CognitoService serviceWithVerification = new CognitoService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                "http://localhost:4566",
                "cloudfront.net",
                regionResolver,
                null,
                acmService,
                verificationCodeService,
                messageDispatcher,
                mock(TlsCertificateManager.class)
        );

        UserPool pool = serviceWithVerification.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        pool.setAutoVerifiedAttributes(List.of("email"));
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "test-client", false);

        AwsException ex = assertThrows(AwsException.class, () ->
                serviceWithVerification.signUp(client.getClientId(), "carol", "Pass1234!", Map.of(), Map.of(), Map.of()));
        assertEquals("InvalidParameterException", ex.getErrorCode());

        AwsException lookupEx = assertThrows(AwsException.class, () ->
                serviceWithVerification.adminGetUser(pool.getId(), "carol"));
        assertEquals("UserNotFoundException", lookupEx.getErrorCode());
    }

    @Test
    void signUpRollsBackUserWhenDispatchFails() {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        CognitoMessageDispatcher messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
        when(verificationCodeService.issueTo(any(), any(), eq(VerificationCode.Purpose.SIGNUP_CONFIRMATION),
                any(), any()))
                .thenReturn("123456");
        doThrow(new RuntimeException("SES unavailable")).when(messageDispatcher)
                .dispatch(any(), any(), eq(VerificationCode.Purpose.SIGNUP_CONFIRMATION), eq("123456"), any(), any(),
                        ArgumentMatchers.<Supplier<String>>any());

        CognitoService serviceWithVerification = new CognitoService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                "http://localhost:4566",
                "cloudfront.net",
                regionResolver,
                null,
                acmService,
                verificationCodeService,
                messageDispatcher,
                mock(TlsCertificateManager.class)
        );

        UserPool pool = serviceWithVerification.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        pool.setAutoVerifiedAttributes(List.of("email"));
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "test-client", false);

        AwsException ex = assertThrows(AwsException.class, () ->
                serviceWithVerification.signUp(client.getClientId(), "carol", "Pass1234!",
                        Map.of("email", "carol@example.com"), Map.of(), Map.of()));
        assertEquals("CodeDeliveryFailureException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("Failed to deliver the message.", ex.getMessage());

        AwsException lookupEx = assertThrows(AwsException.class, () ->
                serviceWithVerification.adminGetUser(pool.getId(), "carol"));
        assertEquals("UserNotFoundException", lookupEx.getErrorCode());
        verify(verificationCodeService).invalidatePrevious(pool.getId(), "carol",
                VerificationCode.Purpose.SIGNUP_CONFIRMATION);
    }

    @Test
    void signUpReturnsResourceNotFoundAsBadRequestWhenClientMissing() {
        AwsException ex = assertThrows(AwsException.class, () ->
                service.signUp("missing-client", "carol", "Pass1234!", Map.of("email", "carol@example.com"), Map.of(), Map.of()));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void confirmSignUpReturnsResourceNotFoundAsBadRequestWhenClientMissing() {
        AwsException ex = assertThrows(AwsException.class, () ->
                service.confirmSignUp("missing-client", "carol", "123456"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void confirmSignUpNamesMissingUserPoolInResourceNotFoundMessage() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "test-client", false, false, List.of(), List.of());
        // DeleteUserPool takes the pool's clients with it, so an orphaned client cannot be
        // produced through the API. Drop the pool record alone to reach the defensive path.
        poolStore.delete(pool.getId());

        AwsException ex = assertThrows(AwsException.class, () ->
                service.confirmSignUp(client.getClientId(), "carol", "123456"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
        assertEquals("User pool " + pool.getId() + " does not exist.", ex.getMessage());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void confirmSignUpRejectsAClientIdBelongingToADeletedUserPool() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "test-client", false, false, List.of(), List.of());
        service.deleteUserPool(pool.getId());

        AwsException ex = assertThrows(AwsException.class, () ->
                service.confirmSignUp(client.getClientId(), "carol", "123456"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
        assertEquals("User pool client " + client.getClientId() + " does not exist.", ex.getMessage());
        assertEquals(400, ex.getHttpStatus());
    }

    @ParameterizedTest
    @CsvSource({"email_verified", "phone_number_verified"})
    @SuppressWarnings("unchecked")
    void updateUserAttributesRejectsSelfManagedVerificationStatusWithoutPartialPersistence(
            String verificationStatusAttribute) {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "verification-status-client", false);
        Map<String, Object> authResult = service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        String accessToken = (String) ((Map<String, Object>) authResult.get("AuthenticationResult"))
                .get("AccessToken");

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateUserAttributes(accessToken, Map.of(
                        verificationStatusAttribute, "true",
                        "name", "must-not-be-persisted")));

        assertEquals("InvalidParameterException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        CognitoUser unchanged = service.adminGetUser(pool.getId(), "alice");
        assertFalse(unchanged.getAttributes().containsKey(verificationStatusAttribute));
        assertFalse(unchanged.getAttributes().containsKey("name"));

        service.adminUpdateUserAttributes(
                pool.getId(), "alice", Map.of(verificationStatusAttribute, "true"));
        assertEquals("true", service.adminGetUser(pool.getId(), "alice")
                .getAttributes().get(verificationStatusAttribute));
    }

    @Test
    @SuppressWarnings("unchecked")
    void expiredPendingEmailCodeLeavesActiveAttributeAndVerifiedFlagUnchanged() {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        CognitoMessageDispatcher messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
        when(verificationCodeService.issueTracked(any(), any(),
                eq(VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION), any()))
                .thenReturn(new VerificationCodeService.IssuedCode("123456", "test-hash"));

        CognitoService serviceWithVerification = new CognitoService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                "http://localhost:4566",
                "cloudfront.net",
                regionResolver,
                null,
                acmService,
                verificationCodeService,
                messageDispatcher,
                mock(TlsCertificateManager.class));
        UserPool pool = serviceWithVerification.createUserPool(Map.of(
                "PoolName", "PendingEmailExpiryPool",
                "AutoVerifiedAttributes", List.of("email"),
                "UserAttributeUpdateSettings", Map.of(
                        "AttributesRequireVerificationBeforeUpdate", List.of("email"))),
                "us-east-1");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "pending-email-expiry-client", false);
        serviceWithVerification.adminCreateUser(pool.getId(), "alice", Map.of(
                "email", "old@example.com",
                "email_verified", "true"), "TempPass1!");
        serviceWithVerification.adminSetUserPassword(
                pool.getId(), "alice", "Permanent1!", true);

        Map<String, Object> authResult = serviceWithVerification.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Permanent1!"));
        String accessToken = (String) ((Map<String, Object>) authResult.get("AuthenticationResult"))
                .get("AccessToken");

        serviceWithVerification.updateUserAttributes(
                accessToken, Map.of("email", "new@example.com"));
        doThrow(new VerificationCodeException(
                VerificationCodeException.Kind.EXPIRED,
                "Invalid code provided, please request code again"))
                .when(verificationCodeService)
                .consume(pool.getId(), "alice",
                        VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION, "123456");

        AwsException error = assertThrows(AwsException.class,
                () -> serviceWithVerification.verifyUserAttribute(accessToken, "email", "123456"));

        assertEquals("ExpiredCodeException", error.getErrorCode());
        CognitoUser unchanged = serviceWithVerification.adminGetUser(pool.getId(), "alice");
        assertEquals("old@example.com", unchanged.getAttributes().get("email"));
        assertEquals("true", unchanged.getAttributes().get("email_verified"));
        assertEquals("new@example.com", unchanged.getPendingAttributes().get("email"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void verificationCodeForRequiredEmailUpdateUsesPendingDestination() {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        CognitoMessageDispatcher messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
        when(verificationCodeService.issueTracked(any(), any(),
                eq(VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION), any()))
                .thenReturn(new VerificationCodeService.IssuedCode("123456", "test-hash"));

        CognitoService serviceWithVerification = new CognitoService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                "http://localhost:4566",
                "cloudfront.net",
                regionResolver,
                null,
                acmService,
                verificationCodeService,
                messageDispatcher,
                mock(TlsCertificateManager.class));
        UserPool pool = serviceWithVerification.createUserPool(Map.of(
                "PoolName", "PendingEmailDeliveryPool",
                "AutoVerifiedAttributes", List.of("email"),
                "UserAttributeUpdateSettings", Map.of(
                        "AttributesRequireVerificationBeforeUpdate", List.of("email"))),
                "us-east-1");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "pending-email-delivery-client", false);
        serviceWithVerification.adminCreateUser(pool.getId(), "alice", Map.of(
                "email", "old@example.com",
                "email_verified", "true"), "TempPass1!");
        serviceWithVerification.adminSetUserPassword(
                pool.getId(), "alice", "Permanent1!", true);

        Map<String, Object> authResult = serviceWithVerification.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Permanent1!"));
        String accessToken = (String) ((Map<String, Object>) authResult.get("AuthenticationResult"))
                .get("AccessToken");
        serviceWithVerification.updateUserAttributes(
                accessToken, Map.of("email", "new@example.com"));
        clearInvocations(messageDispatcher);

        Map<String, Object> delivery = serviceWithVerification
                .getUserAttributeVerificationCode(accessToken, "email");

        assertEquals("n***@e***", delivery.get("Destination"));
        ArgumentCaptor<CognitoUser> deliveryUser = ArgumentCaptor.forClass(CognitoUser.class);
        verify(messageDispatcher).dispatch(
                eq(pool), deliveryUser.capture(),
                eq(VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION),
                eq("123456"), eq(List.of("EMAIL")), isNull());
        assertEquals("new@example.com", deliveryUser.getValue().getAttributes().get("email"));
        assertEquals("old@example.com",
                serviceWithVerification.adminGetUser(pool.getId(), "alice").getAttributes().get("email"));
    }

    @Test
    void adminContactUpdateClearsOnlyMatchingPendingValueAndVerificationCode() {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        CognitoMessageDispatcher messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
        PendingContactFixture fixture = createPendingContactFixture(
                verificationCodeService, messageDispatcher);
        clearInvocations(verificationCodeService);

        fixture.service().adminUpdateUserAttributes(fixture.pool().getId(), "alice", Map.of(
                "email", "admin@example.com",
                "custom:note", "updated"));
        fixture.service().adminUpdateUserAttributes(fixture.pool().getId(), "alice", Map.of(
                "email", "admin@example.com"));

        CognitoUser updated = fixture.service().adminGetUser(fixture.pool().getId(), "alice");
        assertEquals("old@example.com", updated.getAttributes().get("email"));
        assertEquals("admin@example.com", updated.getPendingAttributes().get("email"));
        assertEquals("updated", updated.getAttributes().get("custom:note"));
        assertEquals("+12025550101", updated.getPendingAttributes().get("phone_number"));
        verify(verificationCodeService).invalidatePrevious(
                fixture.pool().getId(), "alice",
                VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION);
        verify(verificationCodeService, never()).invalidatePrevious(
                fixture.pool().getId(), "alice",
                VerificationCode.Purpose.PHONE_ATTRIBUTE_VERIFICATION);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t\r\n", "\u2003"})
    void blankAdminEmailUpdateDeletesAttributesAndClearsOnlyMatchingVerification(String email) {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        CognitoMessageDispatcher messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
        PendingContactFixture fixture = createPendingContactFixture(verificationCodeService, messageDispatcher);
        clearInvocations(verificationCodeService, messageDispatcher);

        fixture.service().adminUpdateUserAttributes(fixture.pool().getId(), "alice", Map.of(
                "email", email, "custom:note", email, "name", "updated"));

        CognitoUser updated = fixture.service().adminGetUser(fixture.pool().getId(), "alice");
        assertFalse(updated.getAttributes().containsKey("email"));
        assertFalse(updated.getAttributes().containsKey("email_verified"));
        assertFalse(updated.getAttributes().containsKey("custom:note"));
        assertEquals("updated", updated.getAttributes().get("name"));
        assertFalse(updated.getPendingAttributes().containsKey("email"));
        assertEquals("+12025550100", updated.getAttributes().get("phone_number"));
        assertEquals("true", updated.getAttributes().get("phone_number_verified"));
        assertEquals("+12025550101", updated.getPendingAttributes().get("phone_number"));
        verify(verificationCodeService).invalidatePrevious(fixture.pool().getId(), "alice",
                VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION);
        verify(verificationCodeService, never()).invalidatePrevious(any(), any(),
                eq(VerificationCode.Purpose.PHONE_ATTRIBUTE_VERIFICATION));
        verifyNoInteractions(messageDispatcher);
    }

    @Test
    void adminContactDeleteClearsOnlyMatchingPendingValueAndVerificationCode() {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        CognitoMessageDispatcher messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
        PendingContactFixture fixture = createPendingContactFixture(
                verificationCodeService, messageDispatcher);
        clearInvocations(verificationCodeService);

        fixture.service().adminDeleteUserAttributes(
                fixture.pool().getId(), "alice", List.of("phone_number", "custom:note"));
        fixture.service().adminDeleteUserAttributes(
                fixture.pool().getId(), "alice", List.of("phone_number"));

        CognitoUser updated = fixture.service().adminGetUser(fixture.pool().getId(), "alice");
        assertFalse(updated.getAttributes().containsKey("phone_number"));
        assertFalse(updated.getAttributes().containsKey("custom:note"));
        assertFalse(updated.getPendingAttributes().containsKey("phone_number"));
        assertEquals("new@example.com", updated.getPendingAttributes().get("email"));
        verify(verificationCodeService, times(2)).invalidatePrevious(
                fixture.pool().getId(), "alice",
                VerificationCode.Purpose.PHONE_ATTRIBUTE_VERIFICATION);
        verify(verificationCodeService, never()).invalidatePrevious(
                fixture.pool().getId(), "alice",
                VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION);
    }

    @SuppressWarnings("unchecked")
    private PendingContactFixture createPendingContactFixture(
            VerificationCodeService verificationCodeService,
            CognitoMessageDispatcher messageDispatcher) {
        when(verificationCodeService.issue(any(), any(), any(), any())).thenReturn("123456");
        when(verificationCodeService.issueTracked(any(), any(), any(), any()))
                .thenReturn(new VerificationCodeService.IssuedCode("123456", "test-hash"));
        when(verificationCodeService.hasUsableCode(any(), any(), any())).thenReturn(true);
        CognitoService serviceWithVerification = new CognitoService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                "http://localhost:4566",
                "cloudfront.net",
                regionResolver,
                null,
                acmService,
                verificationCodeService,
                messageDispatcher,
                mock(TlsCertificateManager.class));
        UserPool pool = serviceWithVerification.createUserPool(Map.of(
                "PoolName", "AdminPendingContactPool",
                "Schema", List.of(Map.of("Name", "note", "AttributeDataType", "String", "Mutable", true)),
                "AutoVerifiedAttributes", List.of("email", "phone_number"),
                "UserAttributeUpdateSettings", Map.of(
                        "AttributesRequireVerificationBeforeUpdate", List.of("email", "phone_number"))),
                "us-east-1");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "admin-pending-contact-client", false);
        serviceWithVerification.adminCreateUser(pool.getId(), "alice", Map.of(
                "email", "old@example.com",
                "email_verified", "true",
                "phone_number", "+12025550100",
                "phone_number_verified", "true",
                "custom:note", "original"), "TempPass1!");
        serviceWithVerification.adminSetUserPassword(
                pool.getId(), "alice", "Permanent1!", true);
        Map<String, Object> authResult = serviceWithVerification.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Permanent1!"));
        String accessToken = (String) ((Map<String, Object>) authResult.get("AuthenticationResult"))
                .get("AccessToken");
        serviceWithVerification.updateUserAttributes(accessToken, Map.of(
                "email", "new@example.com",
                "phone_number", "+12025550101"));
        return new PendingContactFixture(serviceWithVerification, pool);
    }

    private record PendingContactFixture(CognitoService service, UserPool pool) {
    }

    @Test
    @SuppressWarnings("unchecked")
    void jwtSubMatchesStoredSubAttribute() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "test-client", false);

        String storedSub = service.adminGetUser(pool.getId(), "alice")
                .getAttributes().get("sub");
        assertNotNull(storedSub, "user should have a sub attribute after creation");

        Map<String, Object> authResult = service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));

        Map<String, Object> auth = (Map<String, Object>) authResult.get("AuthenticationResult");
        String token = (String) auth.get("AccessToken");
        String payloadJson = new String(
                Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);

        assertTrue(payloadJson.contains("\"sub\":\"" + storedSub + "\""),
                "JWT sub claim must match the stored sub attribute, not be randomly generated");
    }

    @Test
    @SuppressWarnings("unchecked")
    void jwtSubIsConsistentAcrossMultipleLogins() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "test-client", false);

        Function<String, String> extractSub = token -> {
            String payload = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
            int start = payload.indexOf("\"sub\":\"") + 7;
            int end = payload.indexOf("\"", start);
            return payload.substring(start, end);
        };

        Map<String, Object> auth1 = (Map<String, Object>)
                ((Map<String, Object>) service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"))).get("AuthenticationResult");
        Map<String, Object> auth2 = (Map<String, Object>)
                ((Map<String, Object>) service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"))).get("AuthenticationResult");

        String sub1 = extractSub.apply((String) auth1.get("AccessToken"));
        String sub2 = extractSub.apply((String) auth2.get("AccessToken"));

        assertEquals(sub1, sub2, "JWT sub claim must be identical across multiple logins");
    }

    @Test
    void adminUserGlobalSignOutSucceedsForExistingUser() {
        UserPool pool = createPoolAndUser();
        assertDoesNotThrow(() -> service.adminUserGlobalSignOut(pool.getId(), "alice"));
    }

    @Test
    void adminUserGlobalSignOutThrowsForNonexistentUser() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        assertThrows(AwsException.class,
                () -> service.adminUserGlobalSignOut(pool.getId(), "ghost"));
    }

    // =========================================================================
    // Issue #229 — password verification
    // =========================================================================

    @Test
    void initiateAuthRejectsAnyPasswordWhenNoHashSet() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), null);
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        AwsException ex = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "bob", "PASSWORD", "anything")));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void initiateAuthWorksAfterPasswordIsSet() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), null);
        service.adminSetUserPassword(pool.getId(), "bob", "Perm1!", true);
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "bob", "PASSWORD", "Perm1!"));
        assertNotNull(((Map<String, Object>) result.get("AuthenticationResult")).get("AccessToken"));
    }

    // =========================================================================
    // Issue #235 — AdminSetUserPassword(Permanent=false) changes the password
    // =========================================================================

    @Test
    void adminSetUserPasswordPermanentFalseChangesPassword() {
        UserPool pool = createPoolAndUser(); // alice has permanent "Perm1234!"
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        service.adminSetUserPassword(pool.getId(), "alice", "NewTemp1!", false);

        // Old password now rejected
        assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));

        // New temp password triggers NEW_PASSWORD_REQUIRED challenge
        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "NewTemp1!"));
        assertEquals("NEW_PASSWORD_REQUIRED", result.get("ChallengeName"));
    }

    // =========================================================================
    // USER_SRP_AUTH flow
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void initiateAuthWithUserSrpAuthFlow() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        String password = "Password123!";
        service.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), null);
        service.adminSetUserPassword(pool.getId(), "bob", password, true);
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        Map<String, Object> initResult = service.initiateAuth(client.getClientId(), "USER_SRP_AUTH",
                Map.of("USERNAME", "bob", "SRP_A", "ABCDEF1234567890"));

        assertEquals("PASSWORD_VERIFIER", initResult.get("ChallengeName"));
        assertNotNull(initResult.get("Session"));
        Map<String, String> params = (Map<String, String>) initResult.get("ChallengeParameters");
        assertNotNull(params.get("SALT"));
        assertNotNull(params.get("SRP_B"));
        assertNotNull(params.get("SECRET_BLOCK"));
        assertEquals("bob", params.get("USER_ID_FOR_SRP"));
        // Real AWS Cognito returns USERNAME alongside USER_ID_FOR_SRP; the .NET
        // Amazon.Extensions.CognitoAuthentication SRP client requires it (issue #1305).
        assertEquals("bob", params.get("USERNAME"));
    }

    @Test
    void initiateAuthWithUserSrpAuthRejectsUnconfirmedUser() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());
        service.signUp(client.getClientId(), "bob", "Password123!", Map.of("email", "bob@example.com"), Map.of(), Map.of());

        AwsException ex = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_SRP_AUTH",
                        Map.of("USERNAME", "bob", "SRP_A", "ABCDEF1234567890")));

        assertEquals("UserNotConfirmedException", ex.getErrorCode());
    }

    @Test
    void respondToAuthChallengeWithUserSrpAuthRejectsNewlyUnconfirmedUser() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        String password = "Password123!";
        service.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), null);
        service.adminSetUserPassword(pool.getId(), "bob", password, true);
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        Map<String, Object> initResult = service.initiateAuth(client.getClientId(), "USER_SRP_AUTH",
                Map.of("USERNAME", "bob", "SRP_A", "ABCDEF1234567890"));
        String session = (String) initResult.get("Session");
        // Simulate the user becoming unconfirmed after the SRP session is created.
        CognitoUserFixtures.changeStoredUser(service, userStore, pool.getId(), "bob",
                user -> user.setUserStatus("UNCONFIRMED"));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.respondToAuthChallenge(client.getClientId(), "PASSWORD_VERIFIER", session,
                        Map.of(
                                "USERNAME", "bob",
                                "PASSWORD_CLAIM_SIGNATURE", "invalid-sig",
                                "TIMESTAMP", "Wed Apr 8 12:00:00 UTC 2026"
                        )));

        assertEquals("UserNotConfirmedException", ex.getErrorCode());
    }

    @Test
    void respondToAuthChallengeWithInvalidSrpSignatureRejects() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        String password = "Password123!";
        service.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), null);
        service.adminSetUserPassword(pool.getId(), "bob", password, true);
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        Map<String, Object> initResult = service.initiateAuth(client.getClientId(), "USER_SRP_AUTH",
                Map.of("USERNAME", "bob", "SRP_A", "ABCDEF1234567890"));
        String session = (String) initResult.get("Session");

        AwsException ex = assertThrows(AwsException.class, () ->
                service.respondToAuthChallenge(client.getClientId(), "PASSWORD_VERIFIER", session,
                        Map.of(
                                "USERNAME", "bob",
                                "PASSWORD_CLAIM_SIGNATURE", "invalid-sig",
                                "TIMESTAMP", "Wed Apr 8 12:00:00 UTC 2026"
                        )));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
    }

    @Test
    void passwordVerifierWithoutSessionReturnsNotAuthorized() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        AwsException userError = assertThrows(AwsException.class, () ->
                service.respondToAuthChallenge(client.getClientId(), "PASSWORD_VERIFIER", null, Map.of()));
        assertEquals("NotAuthorizedException", userError.getErrorCode());
        assertEquals("Session not found", userError.getMessage());
        assertEquals(400, userError.getHttpStatus());

        AwsException adminError = assertThrows(AwsException.class, () ->
                service.adminRespondToAuthChallenge(pool.getId(), client.getClientId(),
                        "PASSWORD_VERIFIER", null, Map.of()));
        assertEquals("NotAuthorizedException", adminError.getErrorCode());
        assertEquals("Session not found", adminError.getMessage());
        assertEquals(400, adminError.getHttpStatus());
    }

    // =========================================================================
    // Auth challenge session expiry
    // =========================================================================

    private CognitoService serviceWithClock(Clock clock) {
        return new CognitoService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                "http://localhost:4566",
                "cloudfront.net",
                regionResolver,
                null,
                acmService,
                null,
                null,
                null,
                clock
        );
    }

    @Test
    void respondToAuthChallengeAfterSrpSessionExpiryRejects() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        String password = "Password123!";
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        clockedService.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), null);
        clockedService.adminSetUserPassword(pool.getId(), "bob", password, true);
        UserPoolClient client =
                clockedService.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        Map<String, Object> initResult = clockedService.initiateAuth(client.getClientId(), "USER_SRP_AUTH",
                Map.of("USERNAME", "bob", "SRP_A", "ABCDEF1234567890"));
        String session = (String) initResult.get("Session");

        clock.advance(Duration.ofMinutes(client.getAuthSessionValidity()).plusSeconds(1));

        AwsException ex = assertThrows(AwsException.class, () ->
                clockedService.respondToAuthChallenge(client.getClientId(), "PASSWORD_VERIFIER", session,
                        Map.of(
                                "USERNAME", "bob",
                                "PASSWORD_CLAIM_SIGNATURE", "any-sig",
                                "TIMESTAMP", "Wed Apr 8 12:00:00 UTC 2026"
                        )));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertEquals("Invalid session for the user, session is expired.", ex.getMessage());
    }

    @Test
    void listUsersPaginationTokenExpiresAfterOneHour() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        for (String name : List.of("alice", "bob", "carol")) {
            clockedService.adminCreateUser(pool.getId(), name, Map.of(), null);
        }
        String token = clockedService.listUsers(pool.getId(), null, 1, null).nextToken();

        clock.advance(Duration.ofMinutes(59));
        PaginatedResult<CognitoUser> second = clockedService.listUsers(pool.getId(), null, 1, token);
        assertEquals("bob", second.items().get(0).getUsername());

        clock.advance(Duration.ofMinutes(2));
        AwsException ex = assertThrows(AwsException.class,
                () -> clockedService.listUsers(pool.getId(), null, 1, token));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals("Invalid PaginationToken", ex.getMessage());
    }

    @Test
    void respondToAuthChallengeBeforeSrpSessionExpiryStillWorks() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        String password = "Password123!";
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        clockedService.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), null);
        clockedService.adminSetUserPassword(pool.getId(), "bob", password, true);
        UserPoolClient client =
                clockedService.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        Map<String, Object> initResult = clockedService.initiateAuth(client.getClientId(), "USER_SRP_AUTH",
                Map.of("USERNAME", "bob", "SRP_A", "ABCDEF1234567890"));
        String session = (String) initResult.get("Session");

        clock.advance(Duration.ofMinutes(2));

        AwsException ex = assertThrows(AwsException.class, () ->
                clockedService.respondToAuthChallenge(client.getClientId(), "PASSWORD_VERIFIER", session,
                        Map.of(
                                "USERNAME", "bob",
                                "PASSWORD_CLAIM_SIGNATURE", "invalid-sig",
                                "TIMESTAMP", "Wed Apr 8 12:00:00 UTC 2026"
                        )));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertNotEquals("Invalid session for the user, session is expired.", ex.getMessage(),
                "a session still within AuthSessionValidity should fail signature checking, not expiry");
    }

    @Test
    void srpSessionUsesConfiguredClientValidity() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        clockedService.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), null);
        clockedService.adminSetUserPassword(pool.getId(), "bob", "Password123!", true);
        UserPoolClient client = clockedService.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());
        client.setAuthSessionValidity(15);

        String session = (String) clockedService.initiateAuth(client.getClientId(), "USER_SRP_AUTH",
                Map.of("USERNAME", "bob", "SRP_A", "ABCDEF1234567890")).get("Session");
        Map<String, String> invalidSignature = Map.of("USERNAME", "bob",
                "PASSWORD_CLAIM_SIGNATURE", "invalid-sig", "TIMESTAMP", "Wed Apr 8 12:00:00 UTC 2026");

        clock.advance(Duration.ofMinutes(4));
        AwsException beforeExpiry = assertThrows(AwsException.class, () -> clockedService.respondToAuthChallenge(
                client.getClientId(), "PASSWORD_VERIFIER", session, invalidSignature));
        assertEquals("NotAuthorizedException", beforeExpiry.getErrorCode());
        assertNotEquals("Invalid session for the user, session is expired.", beforeExpiry.getMessage());

        clock.advance(Duration.ofMinutes(client.getAuthSessionValidity() - 4).plusSeconds(1));
        AwsException afterExpiry = assertThrows(AwsException.class, () -> clockedService.respondToAuthChallenge(
                client.getClientId(), "PASSWORD_VERIFIER", session, invalidSignature));
        assertEquals("Invalid session for the user, session is expired.", afterExpiry.getMessage());
    }

    @Test
    void respondToAuthChallengeAfterUserAuthPasswordSessionExpiryRejects() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        clockedService.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.com"), "TempPass1!");
        clockedService.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);
        UserPoolClient client = openClient(clockedService, pool.getId(), "c", false);

        Map<String, Object> initResult = clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD"));
        String session = (String) initResult.get("Session");

        clock.advance(Duration.ofMinutes(client.getAuthSessionValidity()).plusSeconds(1));

        AwsException ex = assertThrows(AwsException.class, () ->
                clockedService.respondToAuthChallenge(client.getClientId(), "PASSWORD", session,
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertEquals("Invalid session for the user, session is expired.", ex.getMessage());
    }

    @Test
    void userAuthSessionKeepsItsOwnValidityWhenAnotherClientPurgesSessions() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        clockedService.adminCreateUser(pool.getId(), "alice", Map.of(), "Temp1234!");
        clockedService.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);
        UserPoolClient longClient = openClient(clockedService, pool.getId(), "long", false);
        longClient.setAuthSessionValidity(10);
        UserPoolClient shortClient = openClient(clockedService, pool.getId(), "short", false);

        String longSession = (String) clockedService.initiateAuth(longClient.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD")).get("Session");
        clock.advance(Duration.ofMinutes(4));
        clockedService.initiateAuth(shortClient.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD"));

        Map<String, Object> result = clockedService.respondToAuthChallenge(longClient.getClientId(),
                "PASSWORD", longSession, Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        assertNotNull(result.get("AuthenticationResult"));

        String expiringSession = (String) clockedService.initiateAuth(longClient.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD")).get("Session");
        clock.advance(Duration.ofMinutes(longClient.getAuthSessionValidity()).plusSeconds(1));
        AwsException expired = assertThrows(AwsException.class, () -> clockedService.respondToAuthChallenge(
                longClient.getClientId(), "PASSWORD", expiringSession,
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("Invalid session for the user, session is expired.", expired.getMessage());
    }

    @Test
    void simulatedUserAuthSessionUsesConfiguredClientValidity() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = openClient(clockedService, pool.getId(), "c", false);
        client.setAuthSessionValidity(10);
        client.setPreventUserExistenceErrors("ENABLED");

        String liveSession = (String) clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "missing-1")).get("Session");
        clock.advance(Duration.ofMinutes(4));
        AwsException live = assertThrows(AwsException.class, () -> clockedService.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", liveSession,
                Map.of("USERNAME", "missing-1", "PASSWORD", "anything")));
        assertEquals("Incorrect username or password.", live.getMessage());

        String expiredSession = (String) clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "missing-2")).get("Session");
        clock.advance(Duration.ofMinutes(client.getAuthSessionValidity()).plusSeconds(1));
        AwsException expired = assertThrows(AwsException.class, () -> clockedService.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", expiredSession,
                Map.of("USERNAME", "missing-2", "PASSWORD", "anything")));
        assertEquals("Invalid session for the user, session is expired.", expired.getMessage());
    }

    // =========================================================================
    // USER_AUTH (choice-based) flow
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void initiateAuthWithUserAuthNoPreferredChallengeReturnsSelectChallenge() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice"));

        assertEquals("SELECT_CHALLENGE", result.get("ChallengeName"));
        assertNotNull(result.get("Session"));
        List<String> available = (List<String>) result.get("AvailableChallenges");
        assertTrue(available.contains("PASSWORD"), "PASSWORD should be available: " + available);
        assertTrue(available.contains("PASSWORD_SRP"), "PASSWORD_SRP should be available: " + available);
        assertFalse(available.contains("EMAIL_OTP"),
                "EMAIL_OTP should not be offered when verification services are not configured");
    }

    @Test
    void initiateAuthWithUserAuthRejectsMissingUsername() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        AwsException ex = assertThrows(AwsException.class,
                () -> service.initiateAuth(client.getClientId(), "USER_AUTH", Map.of()));
        assertEquals("InvalidParameterException", ex.getErrorCode());
    }

    @Test
    void initiateAuthWithUserAuthRejectsLiteTier() {
        UserPool pool = createPoolAndUser();
        pool.setUserPoolTier("LITE");
        poolStore.put(pool.getId(), pool);
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        AwsException ex = assertThrows(AwsException.class, () -> service.initiateAuth(
                client.getClientId(), "USER_AUTH", Map.of("USERNAME", "alice")));
        assertEquals("InvalidParameterException", ex.getErrorCode());
    }

    /** A preferred challenge the user has not set up gets the choice of those they have, as AWS answers it. */
    @Test
    void initiateAuthWithUserAuthOffersTheChoiceForAPreferredChallengeTheUserHasNotSetUp() {
        // alice has a temporary password, and this service sends no codes, so EMAIL_OTP is not hers to take.
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = openClient(service, pool.getId(), "c", false);
        service.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.com"), "TempPass1!");

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "EMAIL_OTP"));

        assertEquals("SELECT_CHALLENGE", result.get("ChallengeName"));
        assertEquals(List.of("PASSWORD", "PASSWORD_SRP"), result.get("AvailableChallenges"));
    }

    /** A PREFERRED_CHALLENGE naming no challenge Cognito supports is refused with AWS's message, for any username. */
    @Test
    void initiateAuthWithUserAuthRefusesAPreferredChallengeCognitoDoesNotSupport() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);
        service.describeUserPoolClient(client.getClientId()).setPreventUserExistenceErrors("ENABLED");

        for (String username : List.of("alice", "nobody")) {
            AwsException ex = assertThrows(AwsException.class, () -> service.initiateAuth(client.getClientId(),
                    "USER_AUTH", Map.of("USERNAME", username, "PREFERRED_CHALLENGE", "BOGUS")));
            assertEquals("InvalidParameterException", ex.getErrorCode(), username);
            assertEquals("The preferred challenge must be one of the supported challenges. "
                    + "[PASSWORD, PASSWORD_SRP, SMS_OTP, EMAIL_OTP, WEB_AUTHN]", ex.getMessage(), username);
        }
    }

    /**
     * With user existence errors prevented, an unknown user's PREFERRED_CHALLENGE is answered as a known
     * user's would be: with that challenge when the sign-in policy allows it, and with the choice of the
     * policy's factors when it does not.
     */
    @Test
    void initiateAuthWithUserAuthAnswersAnUnknownUsersPreferredChallengeAsAKnownUsers() {
        UserPool pool = service.createUserPool(Map.of(
                "PoolName", "TestPool",
                "Policies", Map.of("SignInPolicy", Map.of(
                        "AllowedFirstAuthFactors", List.of("PASSWORD", "SMS_OTP")))), "us-east-1");
        UserPoolClient client = openClient(service, pool.getId(), "c", false);
        service.describeUserPoolClient(client.getClientId()).setPreventUserExistenceErrors("ENABLED");

        Map<String, Object> allowed = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "nobody", "PREFERRED_CHALLENGE", "SMS_OTP"));
        Map<String, Object> disallowed = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "nobody", "PREFERRED_CHALLENGE", "EMAIL_OTP"));

        assertEquals("SMS_OTP", allowed.get("ChallengeName"));
        assertEquals("SELECT_CHALLENGE", disallowed.get("ChallengeName"));
        assertEquals(List.of("PASSWORD", "SMS_OTP"), disallowed.get("AvailableChallenges"));
    }

    @Test
    void initiateAuthWithUserAuthHidesAnUnknownUserWhenPreventionIsEnabled() {
        UserPool pool = service.createUserPool(Map.of(
                "PoolName", "TestPool",
                "Policies", Map.of("SignInPolicy", Map.of(
                        "AllowedFirstAuthFactors", List.of("PASSWORD", "SMS_OTP")))), "us-east-1");
        UserPoolClient client = openClient(service, pool.getId(), "c", false);
        service.describeUserPoolClient(client.getClientId()).setPreventUserExistenceErrors("ENABLED");

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_AUTH", Map.of(
                "USERNAME", "+5511900000000",
                "PREFERRED_CHALLENGE", "SMS_OTP"));

        String challenge = (String) result.get("ChallengeName");
        assertTrue(List.of("PASSWORD", "SMS_OTP").contains(challenge),
                "the simulated challenge must come from the pool's allowed factors: " + challenge);
        assertEquals(List.of("PASSWORD", "SMS_OTP"), result.get("AvailableChallenges"));
        String session = (String) result.get("Session");
        assertNotNull(session);

        Map<String, String> response = "SMS_OTP".equals(challenge)
                ? Map.of("USERNAME", "+5511900000000", "SMS_OTP_CODE", "123456")
                : Map.of("USERNAME", "+5511900000000", "PASSWORD", "anything");
        AwsException exception = assertThrows(AwsException.class, () -> service.respondToAuthChallenge(
                client.getClientId(), challenge, session, response));
        assertEquals("NotAuthorizedException", exception.getErrorCode());
        assertEquals("Incorrect username or password.", exception.getMessage());
    }

    @Test
    void initiateAuthWithUserAuthDefaultsAnUnknownUserToPasswordWithoutASignInPolicy() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = openClient(service, pool.getId(), "c", false);
        service.describeUserPoolClient(client.getClientId()).setPreventUserExistenceErrors("ENABLED");

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "missing"));

        assertEquals("PASSWORD", result.get("ChallengeName"));
        assertEquals(List.of("PASSWORD"), result.get("AvailableChallenges"));
    }

    @Test
    void initiateAuthWithUserAuthKeepsUserNotFoundForLegacyClients() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = openClient(service, pool.getId(), "c", false);
        service.describeUserPoolClient(client.getClientId()).setPreventUserExistenceErrors("LEGACY");

        AwsException exception = assertThrows(AwsException.class, () -> service.initiateAuth(
                client.getClientId(), "USER_AUTH", Map.of("USERNAME", "missing")));

        assertEquals("UserNotFoundException", exception.getErrorCode());
    }

    @Test
    void respondToAuthChallengeRejectsASimulatedUserSessionAfterExpiry() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = openClient(clockedService, pool.getId(), "c", false);
        clockedService.describeUserPoolClient(client.getClientId()).setPreventUserExistenceErrors("ENABLED");

        Map<String, Object> initResult = clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "missing"));
        String session = (String) initResult.get("Session");
        clock.advance(Duration.ofMinutes(client.getAuthSessionValidity()).plusSeconds(1));

        AwsException exception = assertThrows(AwsException.class, () -> clockedService.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", session,
                Map.of("USERNAME", "missing", "PASSWORD", "anything")));

        assertEquals("NotAuthorizedException", exception.getErrorCode());
        assertEquals("Invalid session for the user, session is expired.", exception.getMessage());
    }

    @Test
    void initiateAuthWithUserAuthPurgesExpiredSimulatedSessions() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = openClient(clockedService, pool.getId(), "c", false);
        clockedService.describeUserPoolClient(client.getClientId()).setPreventUserExistenceErrors("ENABLED");

        Map<String, Object> oldResult = clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "missing-old"));
        String oldSession = (String) oldResult.get("Session");
        clock.advance(Duration.ofMinutes(client.getAuthSessionValidity()).plusSeconds(1));

        Map<String, Object> newResult = clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "missing-new"));

        AwsException oldException = assertThrows(AwsException.class, () -> clockedService.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", oldSession,
                Map.of("USERNAME", "missing-old", "PASSWORD", "anything")));
        assertEquals("Session not found", oldException.getMessage());

        String newSession = (String) newResult.get("Session");
        AwsException newException = assertThrows(AwsException.class, () -> clockedService.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", newSession,
                Map.of("USERNAME", "missing-new", "PASSWORD", "anything")));
        assertEquals("Incorrect username or password.", newException.getMessage());
    }

    @Test
    void initiateAuthWithUserAuthPurgesExpiredSessionsAfterClockRollback() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = openClient(clockedService, pool.getId(), "c", false);
        clockedService.adminCreateUser(pool.getId(), "alice", Map.of(), "Temp1234!");
        clockedService.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);

        Map<String, Object> firstResult = clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD"));
        String firstSession = (String) firstResult.get("Session");
        clock.advance(Duration.ofMinutes(-10));

        Map<String, Object> rolledBackResult = clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD"));
        String rolledBackSession = (String) rolledBackResult.get("Session");
        clock.advance(Duration.ofMinutes(7));

        clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD"));

        AwsException expiredException = assertThrows(AwsException.class, () ->
                clockedService.respondToAuthChallenge(client.getClientId(), "PASSWORD", rolledBackSession,
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("Session not found", expiredException.getMessage());

        Map<String, Object> authResult = clockedService.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", firstSession,
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        assertNotNull(authResult.get("AuthenticationResult"));
    }

    @Test
    void initiateAuthWithUserAuthCapsSimulatedSessionsWithoutEvictingRealSessions() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = openClient(clockedService, pool.getId(), "c", false);
        clockedService.describeUserPoolClient(client.getClientId()).setPreventUserExistenceErrors("ENABLED");
        clockedService.adminCreateUser(pool.getId(), "alice", Map.of(), "Temp1234!");
        clockedService.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);

        Map<String, Object> realResult = clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD"));
        String realSession = (String) realResult.get("Session");

        Map<String, Object> firstResult = clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "missing-0"));
        String firstSession = (String) firstResult.get("Session");
        for (int index = 1; index < CognitoAuthFlowHandler.MAX_USER_AUTH_SESSIONS_PER_PARTITION; index++) {
            clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                    Map.of("USERNAME", "missing-" + index));
        }

        Map<String, Object> newestResult = clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "missing-overflow"));

        AwsException firstException = assertThrows(AwsException.class, () -> clockedService.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", firstSession,
                Map.of("USERNAME", "missing-0", "PASSWORD", "anything")));
        assertEquals("Session not found", firstException.getMessage());

        String newestSession = (String) newestResult.get("Session");
        AwsException newestException = assertThrows(AwsException.class, () -> clockedService.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", newestSession,
                Map.of("USERNAME", "missing-overflow", "PASSWORD", "anything")));
        assertEquals("Incorrect username or password.", newestException.getMessage());

        Map<String, Object> authResult = clockedService.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", realSession,
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        assertNotNull(authResult.get("AuthenticationResult"));
    }

    @Test
    void initiateAuthWithSrpCapsSimulatedSessionsWithoutEvictingRealSessions() throws Exception {
        CognitoService clockedService = serviceWithClock(
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = openClient(clockedService, pool.getId(), "c", false);
        clockedService.describeUserPoolClient(client.getClientId()).setPreventUserExistenceErrors("ENABLED");
        clockedService.adminCreateUser(pool.getId(), "alice", Map.of(), "Temp1234!");
        clockedService.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);
        Function<String, Map<String, Object>> start = username -> clockedService.initiateAuth(client.getClientId(),
                "USER_SRP_AUTH", Map.of("USERNAME", username, "SRP_A", CognitoSrpTestClient.publicA()));

        Map<String, Object> realResult = start.apply("alice");
        Map<String, Object> firstResult = start.apply("missing-0");
        Map<String, Object> secondResult = start.apply("missing-1");
        IntStream.range(2, CognitoAuthFlowHandler.MAX_USER_AUTH_SESSIONS_PER_PARTITION).parallel()
                .forEach(index -> start.apply("missing-" + index));
        Map<String, Object> newestResult = start.apply("missing-overflow");

        AwsException firstException = assertThrows(AwsException.class, () -> proveSrp(clockedService, pool, client,
                "missing-0", firstResult));
        assertEquals("Session not found", firstException.getMessage());
        AwsException secondException = assertThrows(AwsException.class, () -> proveSrp(clockedService, pool, client,
                "missing-1", secondResult));
        assertEquals("Incorrect username or password.", secondException.getMessage());
        AwsException newestException = assertThrows(AwsException.class, () -> proveSrp(clockedService, pool, client,
                "missing-overflow", newestResult));
        assertEquals("Incorrect username or password.", newestException.getMessage());
        assertNotNull(proveSrp(clockedService, pool, client, "alice", realResult).get("AuthenticationResult"));
    }

    @Test
    void expiredSrpSessionsAnswerAlikeForKnownAndUnknownUsers() throws Exception {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = openClient(clockedService, pool.getId(), "c", false);
        clockedService.describeUserPoolClient(client.getClientId()).setPreventUserExistenceErrors("ENABLED");
        clockedService.adminCreateUser(pool.getId(), "alice", Map.of(), "Temp1234!");
        clockedService.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);

        List<List<String>> answers = new ArrayList<>();
        for (String username : List.of("alice", "nobody")) {
            Map<String, Object> challenge = clockedService.initiateAuth(client.getClientId(), "USER_SRP_AUTH",
                    Map.of("USERNAME", username, "SRP_A", CognitoSrpTestClient.publicA()));
            clock.advance(Duration.ofMinutes(20));
            List<String> answer = new ArrayList<>();
            for (int attempt = 0; attempt < 2; attempt++) {
                answer.add(assertThrows(AwsException.class, () -> proveSrp(clockedService, pool, client, username,
                        challenge)).getMessage());
            }
            answers.add(answer);
        }
        assertEquals(answers.get(0), answers.get(1));
        assertEquals("Session not found", answers.get(0).get(1));
    }

    @Test
    void initiateAuthWithSrpPurgesExpiredSessionsForKnownAndUnknownUsers() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = openClient(clockedService, pool.getId(), "c", false);
        clockedService.describeUserPoolClient(client.getClientId()).setPreventUserExistenceErrors("ENABLED");
        clockedService.adminCreateUser(pool.getId(), "alice", Map.of(), "Temp1234!");
        clockedService.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);

        for (String username : List.of("alice", "nobody")) {
            Map<String, String> parameters = Map.of("USERNAME", username, "SRP_A", CognitoSrpTestClient.publicA());
            Map<String, Object> expired =
                    clockedService.initiateAuth(client.getClientId(), "USER_SRP_AUTH", parameters);
            clock.advance(Duration.ofMinutes(20));
            clockedService.initiateAuth(client.getClientId(), "USER_SRP_AUTH", parameters);

            AwsException exception = assertThrows(AwsException.class,
                    () -> proveSrp(clockedService, pool, client, username, expired));
            assertEquals("Session not found", exception.getMessage(), username);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> proveSrp(CognitoService service, UserPool pool, UserPoolClient client,
                                                String username, Map<String, Object> challenge) throws Exception {
        return service.respondToAuthChallenge(client.getClientId(), "PASSWORD_VERIFIER",
                (String) challenge.get("Session"), CognitoSrpTestClient.proof(pool.getId(), username, "Perm1234!",
                        (Map<String, Object>) challenge.get("ChallengeParameters")));
    }

    @Test
    void initiateAuthWithUserAuthCapsRealSessionsWithinTheirPartition() {
        MutableClock clock = new MutableClock();
        CognitoService clockedService = serviceWithClock(clock);
        UserPool pool = clockedService.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = openClient(clockedService, pool.getId(), "c", false);
        clockedService.adminCreateUser(pool.getId(), "alice", Map.of(), "Temp1234!");
        clockedService.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);

        Map<String, Object> firstResult = clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD"));
        String firstSession = (String) firstResult.get("Session");
        for (int index = 1; index < CognitoAuthFlowHandler.MAX_USER_AUTH_SESSIONS_PER_PARTITION; index++) {
            clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                    Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD"));
        }

        Map<String, Object> newestResult = clockedService.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD"));

        AwsException firstException = assertThrows(AwsException.class, () -> clockedService.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", firstSession,
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("Session not found", firstException.getMessage());

        String newestSession = (String) newestResult.get("Session");
        Map<String, Object> authResult = clockedService.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", newestSession,
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        assertNotNull(authResult.get("AuthenticationResult"));
    }

    @Test
    void initiateAuthWithUserAuthPreferredChallengePasswordThenRespondCompletesAuth() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> initResult = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD"));
        assertEquals("PASSWORD", initResult.get("ChallengeName"));
        String session = (String) initResult.get("Session");
        assertNotNull(session);

        Map<String, Object> result = service.respondToAuthChallenge(client.getClientId(), "PASSWORD", session,
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));

        assertNotNull(result.get("AuthenticationResult"),
                "responding to the PASSWORD challenge with the right password should issue tokens");
    }

    @Test
    void initiateAuthWithUserAuthPreferredChallengePasswordSrpThenRespondReturnsPasswordVerifier() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> initResult = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD_SRP"));
        assertEquals("PASSWORD_SRP", initResult.get("ChallengeName"));
        String session = (String) initResult.get("Session");

        Map<String, Object> result = service.respondToAuthChallenge(client.getClientId(), "PASSWORD_SRP", session,
                Map.of("USERNAME", "alice", "SRP_A", "ABCDEF1234567890"));

        assertEquals("PASSWORD_VERIFIER", result.get("ChallengeName"),
                "responding to PASSWORD_SRP with SRP_A should hand off to the existing SRP flow");
    }

    @Test
    @SuppressWarnings("unchecked")
    void selectChallengeWithPasswordAnswerAndPasswordCompletesInOneRoundTrip() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> initResult = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice"));
        String session = (String) initResult.get("Session");

        Map<String, Object> result = service.respondToAuthChallenge(client.getClientId(), "SELECT_CHALLENGE",
                session, Map.of("USERNAME", "alice", "ANSWER", "PASSWORD", "PASSWORD", "Perm1234!"));

        assertNotNull(result.get("AuthenticationResult"),
                "selecting PASSWORD with the password already attached should complete sign-in immediately");
    }

    @ParameterizedTest
    @CsvSource({"SELECT_CHALLENGE,ANSWER,PASSWORD", "PASSWORD,PASSWORD,Perm1234!",
            "PASSWORD_SRP,SRP_A,ABCDEF1234567890"})
    void aChallengeAnswerRefusedForItsHashLeavesTheSessionForTheRightOne(String challenge, String name, String answer) {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", true);
        String clientId = client.getClientId();
        String hash = secretHash(clientId, client.getClientSecret(), "alice");
        Map<String, String> start = new HashMap<>(Map.of("USERNAME", "alice", "SECRET_HASH", hash));
        if (!"SELECT_CHALLENGE".equals(challenge)) {
            start.put("PREFERRED_CHALLENGE", challenge);
        }
        Map<String, Object> started = service.initiateAuth(clientId, "USER_AUTH", start);
        assertEquals(challenge, started.get("ChallengeName"));
        String session = (String) started.get("Session");

        AwsRefusals.assertRefused("NotAuthorizedException",
                "Client " + clientId + " is configured with secret but SECRET_HASH was not received",
                () -> service.respondToAuthChallenge(clientId, challenge, session,
                        Map.of("USERNAME", "alice", name, answer)));
        AwsRefusals.assertRefused("NotAuthorizedException", "Unable to verify secret hash for client " + clientId,
                () -> service.adminRespondToAuthChallenge(pool.getId(), clientId, challenge, session,
                        Map.of("USERNAME", "alice", name, answer,
                                "SECRET_HASH", secretHash(clientId, "wrong", "alice"))));

        Map<String, String> right = Map.of("USERNAME", "alice", name, answer, "SECRET_HASH", hash);
        assertNotNull(service.respondToAuthChallenge(clientId, challenge, session, right));
        AwsRefusals.assertRefused("NotAuthorizedException", "Session not found",
                () -> service.respondToAuthChallenge(clientId, challenge, session, right));
    }

    @Test
    void aChallengeAnswerForAnUnknownUserIsRefusedForItsHashFirst() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", true);
        client.setPreventUserExistenceErrors("ENABLED");
        String clientId = client.getClientId();
        String hash = secretHash(clientId, client.getClientSecret(), "missing");
        String session = (String) service.initiateAuth(clientId, "USER_AUTH", Map.of("USERNAME", "missing",
                "PREFERRED_CHALLENGE", "PASSWORD", "SECRET_HASH", hash)).get("Session");

        AwsRefusals.assertRefused("NotAuthorizedException", "Unable to verify secret hash for client " + clientId,
                () -> service.respondToAuthChallenge(clientId, "PASSWORD", session, Map.of("USERNAME", "missing",
                        "PASSWORD", "Perm1234!", "SECRET_HASH", secretHash(clientId, "wrong", "missing"))));
        AwsRefusals.assertRefused("NotAuthorizedException", "Incorrect username or password.",
                () -> service.respondToAuthChallenge(clientId, "PASSWORD", session, Map.of("USERNAME", "missing",
                        "PASSWORD", "Perm1234!", "SECRET_HASH", hash)));
    }

    @Test
    void selectChallengeResponseDoesNotCarryAvailableChallenges() {
        // Only InitiateAuthResponse and AdminInitiateAuthResponse declare AvailableChallenges;
        // RespondToAuthChallengeResponse is AuthenticationResult, ChallengeName,
        // ChallengeParameters and Session only.
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> initResult = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice"));
        assertNotNull(initResult.get("AvailableChallenges"),
                "InitiateAuth should still advertise AvailableChallenges on SELECT_CHALLENGE");
        String session = (String) initResult.get("Session");

        Map<String, Object> result = service.respondToAuthChallenge(client.getClientId(), "SELECT_CHALLENGE",
                session, Map.of("USERNAME", "alice", "ANSWER", "PASSWORD"));

        assertEquals("PASSWORD", result.get("ChallengeName"));
        assertFalse(result.containsKey("AvailableChallenges"),
                "RespondToAuthChallenge does not declare AvailableChallenges: " + result.keySet());
    }

    @Test
    void adminSelectChallengeResponseDoesNotCarryAvailableChallenges() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> initResult = service.adminInitiateAuth(pool.getId(), client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice"));
        assertNotNull(initResult.get("AvailableChallenges"),
                "AdminInitiateAuth should still advertise AvailableChallenges on SELECT_CHALLENGE");
        String session = (String) initResult.get("Session");

        Map<String, Object> result = service.adminRespondToAuthChallenge(pool.getId(), client.getClientId(),
                "SELECT_CHALLENGE", session, Map.of("USERNAME", "alice", "ANSWER", "PASSWORD_SRP"));

        assertEquals("PASSWORD_SRP", result.get("ChallengeName"));
        assertFalse(result.containsKey("AvailableChallenges"),
                "AdminRespondToAuthChallenge does not declare AvailableChallenges: " + result.keySet());
    }

    @Test
    void selectChallengeWithPasswordSrpAnswerAndSrpAReturnsPasswordVerifier() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> initResult = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice"));
        String session = (String) initResult.get("Session");

        Map<String, Object> result = service.respondToAuthChallenge(client.getClientId(), "SELECT_CHALLENGE",
                session, Map.of("USERNAME", "alice", "ANSWER", "PASSWORD_SRP", "SRP_A", "ABCDEF1234567890"));

        assertEquals("PASSWORD_VERIFIER", result.get("ChallengeName"));
    }

    @Test
    void respondToAuthChallengeRejectsPasswordWithNoSessionEverIssued() {
        // This is the bypass hectorvent flagged: without a tracked session, RespondToAuthChallenge
        // would accept any USERNAME/PASSWORD pair with ChallengeName=PASSWORD and never run
        // handleUserAuth's tier gate or availability check at all.
        UserPool pool = createPoolAndUser();
        pool.setUserPoolTier("LITE");
        poolStore.put(pool.getId(), pool);
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        AwsException ex = assertThrows(AwsException.class, () -> service.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", "made-up-session",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
    }

    @Test
    void respondToAuthChallengeRejectsPasswordWithNullSession() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        AwsException ex = assertThrows(AwsException.class, () -> service.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", null,
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
    }

    @Test
    void respondToAuthChallengeRejectsSelectChallengeWithNoSessionEverIssued() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        AwsException ex = assertThrows(AwsException.class, () -> service.respondToAuthChallenge(
                client.getClientId(), "SELECT_CHALLENGE", "made-up-session",
                Map.of("USERNAME", "alice", "ANSWER", "PASSWORD", "PASSWORD", "Perm1234!")));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
    }

    @Test
    void respondToAuthChallengeRejectsASessionIssuedForADifferentChallenge() {
        // A session minted for SELECT_CHALLENGE must not be redeemable against PASSWORD directly;
        // that would let a caller answer PASSWORD without ever going through SELECT_CHALLENGE's
        // requireSignInEligible/availableUserAuthChallenges checks.
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> initResult = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice"));
        assertEquals("SELECT_CHALLENGE", initResult.get("ChallengeName"));
        String session = (String) initResult.get("Session");

        AwsException ex = assertThrows(AwsException.class, () -> service.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", session,
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
    }

    @Test
    void respondToAuthChallengeRejectsASessionAlreadyConsumed() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> initResult = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD"));
        String session = (String) initResult.get("Session");

        Map<String, Object> first = service.respondToAuthChallenge(client.getClientId(), "PASSWORD", session,
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        assertNotNull(first.get("AuthenticationResult"));

        AwsException ex = assertThrows(AwsException.class, () -> service.respondToAuthChallenge(
                client.getClientId(), "PASSWORD", session,
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("NotAuthorizedException", ex.getErrorCode(), "a consumed session must not be replayable");
    }

    @Test
    void respondToAuthChallengeRejectsASessionRedeemedAgainstADifferentClient() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);
        UserPoolClient otherClient = openClient(service, pool.getId(), "other", false);

        Map<String, Object> initResult = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD"));
        String session = (String) initResult.get("Session");

        AwsException ex = assertThrows(AwsException.class, () -> service.respondToAuthChallenge(
                otherClient.getClientId(), "PASSWORD", session,
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
    }

    @Test
    void adminInitiateAuthWithUserAuthPreferredChallengePasswordWorks() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> initResult = service.adminInitiateAuth(pool.getId(), client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD"));
        assertEquals("PASSWORD", initResult.get("ChallengeName"));
        String session = (String) initResult.get("Session");

        Map<String, Object> result = service.adminRespondToAuthChallenge(pool.getId(), client.getClientId(),
                "PASSWORD", session, Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));

        assertNotNull(result.get("AuthenticationResult"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void initiateAuthWithUserAuthOffersEmailOtpWhenVerificationIsConfiguredAndEmailVerified() {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        CognitoMessageDispatcher messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
        when(verificationCodeService.issue(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any()))
                .thenReturn("654321");
        CognitoService serviceWithVerification = new CognitoService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                "http://localhost:4566",
                "cloudfront.net",
                regionResolver,
                null,
                acmService,
                verificationCodeService,
                messageDispatcher,
                mock(TlsCertificateManager.class)
        );

        UserPool pool = poolWithFirstFactors(serviceWithVerification, "PASSWORD", "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        serviceWithVerification.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true"), "TempPass1!");
        serviceWithVerification.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);

        Map<String, Object> initResult = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice"));
        List<String> available = (List<String>) initResult.get("AvailableChallenges");
        assertTrue(available.contains("EMAIL_OTP"), "EMAIL_OTP should be offered for a verified email: " + available);

        Map<String, Object> challenge = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "EMAIL_OTP"));
        assertEquals("EMAIL_OTP", challenge.get("ChallengeName"));
        Map<String, String> params = (Map<String, String>) challenge.get("ChallengeParameters");
        assertEquals("EMAIL", params.get("CODE_DELIVERY_DELIVERY_MEDIUM"));
        assertTrue(params.get("CODE_DELIVERY_DESTINATION").contains("***"),
                "the destination email should be masked: " + params.get("CODE_DELIVERY_DESTINATION"));
        verify(messageDispatcher).dispatch(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP),
                eq("654321"), eq(List.of("EMAIL")), any());
        String session = (String) challenge.get("Session");

        Map<String, Object> result = serviceWithVerification.respondToAuthChallenge(
                client.getClientId(), "EMAIL_OTP", session,
                Map.of("USERNAME", "alice", "EMAIL_OTP_CODE", "654321"));
        assertNotNull(result.get("AuthenticationResult"),
                "responding with the correct EMAIL_OTP_CODE should issue tokens");
        verify(verificationCodeService).consume(pool.getId(), "alice", VerificationCode.Purpose.EMAIL_OTP, "654321");
    }

    @Test
    @SuppressWarnings("unchecked")
    void initiateAuthWithUserAuthOffersSmsOtpWhenVerificationIsConfiguredAndPhoneVerified() {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        CognitoMessageDispatcher messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
        when(verificationCodeService.issue(any(), any(), eq(VerificationCode.Purpose.SMS_OTP), any()))
                .thenReturn("135790");
        CognitoService serviceWithVerification = new CognitoService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                "http://localhost:4566",
                "cloudfront.net",
                regionResolver,
                null,
                acmService,
                verificationCodeService,
                messageDispatcher,
                mock(TlsCertificateManager.class)
        );

        UserPool pool = poolWithFirstFactors(serviceWithVerification, "PASSWORD", "SMS_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        serviceWithVerification.adminCreateUser(pool.getId(), "alice",
                Map.of("phone_number", "+15551234567", "phone_number_verified", "true"), "TempPass1!");
        serviceWithVerification.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);

        Map<String, Object> initResult = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice"));
        List<String> available = (List<String>) initResult.get("AvailableChallenges");
        assertTrue(available.contains("SMS_OTP"), "SMS_OTP should be offered for a verified phone: " + available);

        Map<String, Object> challenge = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "SMS_OTP"));
        assertEquals("SMS_OTP", challenge.get("ChallengeName"));
        Map<String, String> params = (Map<String, String>) challenge.get("ChallengeParameters");
        assertEquals("SMS", params.get("CODE_DELIVERY_DELIVERY_MEDIUM"));
        assertTrue(params.get("CODE_DELIVERY_DESTINATION").contains("***"),
                "the destination phone number should be masked: " + params.get("CODE_DELIVERY_DESTINATION"));
        verify(messageDispatcher).dispatch(any(), any(), eq(VerificationCode.Purpose.SMS_OTP),
                eq("135790"), eq(List.of("SMS")), any());
        String session = (String) challenge.get("Session");

        Map<String, Object> result = serviceWithVerification.respondToAuthChallenge(
                client.getClientId(), "SMS_OTP", session,
                Map.of("USERNAME", "alice", "SMS_OTP_CODE", "135790"));
        assertNotNull(result.get("AuthenticationResult"),
                "responding with the correct SMS_OTP_CODE should issue tokens");
        verify(verificationCodeService).consume(pool.getId(), "alice", VerificationCode.Purpose.SMS_OTP, "135790");
    }

    @Test
    void respondToEmailOtpChallengeRejectsWrongCode() {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        CognitoMessageDispatcher messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
        when(verificationCodeService.issue(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any()))
                .thenReturn("654321");
        doThrow(new VerificationCodeException(VerificationCodeException.Kind.MISMATCH, "nope"))
                .when(verificationCodeService).consume(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP),
                        eq("000000"));
        CognitoService serviceWithVerification = new CognitoService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                "http://localhost:4566",
                "cloudfront.net",
                regionResolver,
                null,
                acmService,
                verificationCodeService,
                messageDispatcher,
                mock(TlsCertificateManager.class)
        );

        UserPool pool = poolWithFirstFactors(serviceWithVerification, "PASSWORD", "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        serviceWithVerification.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true"), "TempPass1!");
        serviceWithVerification.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);

        Map<String, Object> challenge = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "EMAIL_OTP"));
        String session = (String) challenge.get("Session");

        AwsException ex = assertThrows(AwsException.class, () -> serviceWithVerification.respondToAuthChallenge(
                client.getClientId(), "EMAIL_OTP", session,
                Map.of("USERNAME", "alice", "EMAIL_OTP_CODE", "000000")));
        assertEquals("CodeMismatchException", ex.getErrorCode());
    }

    /** AWS, pool policy [PASSWORD]: a user with a password and a verified email gets SELECT_CHALLENGE with PASSWORD_SRP and PASSWORD. */
    @Test
    @SuppressWarnings("unchecked")
    void initiateAuthWithUserAuthOffersOnlyTheFirstFactorsTheSignInPolicyAllows() {
        CognitoService serviceWithVerification = serviceWithEmailOtpCode("654321");
        UserPool pool = poolWithFirstFactors(serviceWithVerification, "PASSWORD");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        createUserWithVerifiedEmail(serviceWithVerification, pool, "Perm1234!");

        Map<String, Object> result = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice"));

        assertEquals("SELECT_CHALLENGE", result.get("ChallengeName"));
        assertEquals(Set.of("PASSWORD", "PASSWORD_SRP"), Set.copyOf((List<String>) result.get("AvailableChallenges")));
    }

    @Test
    void initiateAuthWithUserAuthOffersOnlyEmailOtpWhenThePolicyAllowsOnlyEmailOtp() {
        CognitoService serviceWithVerification = serviceWithEmailOtpCode("654321");
        UserPool pool = poolWithFirstFactors(serviceWithVerification, "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        createUserWithVerifiedEmail(serviceWithVerification, pool, "Perm1234!");

        Map<String, Object> result = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice"));

        assertEquals("SELECT_CHALLENGE", result.get("ChallengeName"));
        assertEquals(List.of("EMAIL_OTP"), result.get("AvailableChallenges"));
    }

    @Test
    void initiateAuthWithUserAuthOffersNoPasswordChallengeToAUserWithoutAPassword() {
        CognitoService serviceWithVerification = serviceWithEmailOtpCode("654321");
        UserPool pool = poolWithFirstFactors(serviceWithVerification, "PASSWORD", "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        createUserWithVerifiedEmail(serviceWithVerification, pool, null);

        Map<String, Object> result = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice"));

        assertEquals(List.of("EMAIL_OTP"), result.get("AvailableChallenges"));
    }

    /** Observed on AWS: a passwordless user with an unverified email is emailed a code, which verifies it. */
    @Test
    void userAuthEmailOtpReachesAnUnverifiedEmailAndVerifiesIt() {
        VerificationCodeService codes = inlineMock(VerificationCodeService.class);
        when(codes.issue(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any())).thenReturn("654321");
        when(codes.consume(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any()))
                .thenReturn("alice@example.com");
        CognitoService serviceWithVerification = serviceWithVerification(codes);
        UserPool pool = poolWithFirstFactors(serviceWithVerification, "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        serviceWithVerification.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.com"), null);

        Map<String, Object> challenge = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "EMAIL_OTP"));
        assertEquals("EMAIL_OTP", challenge.get("ChallengeName"));
        Map<String, Object> result = serviceWithVerification.respondToAuthChallenge(client.getClientId(),
                "EMAIL_OTP", (String) challenge.get("Session"),
                Map.of("USERNAME", "alice", "EMAIL_OTP_CODE", "654321"));

        assertNotNull(result.get("AuthenticationResult"));
        assertEquals("true", serviceWithVerification.adminGetUser(pool.getId(), "alice")
                .getAttributes().get("email_verified"));
    }

    @Test
    void userAuthEmailOtpConfirmsAnUnconfirmedUser() {
        VerificationCodeService codes = inlineMock(VerificationCodeService.class);
        when(codes.issue(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any())).thenReturn("654321");
        when(codes.consume(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any()))
                .thenReturn("alice@example.com");
        CognitoService serviceWithVerification = serviceWithVerification(codes);
        UserPool pool = poolWithFirstFactors(serviceWithVerification, "PASSWORD", "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        serviceWithVerification.signUp(client.getClientId(), "alice", "Password123!",
                Map.of("email", "alice@example.com"), Map.of(), Map.of());

        Map<String, Object> challenge = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "EMAIL_OTP"));
        Map<String, Object> result = serviceWithVerification.respondToAuthChallenge(client.getClientId(),
                "EMAIL_OTP", (String) challenge.get("Session"),
                Map.of("USERNAME", "alice", "EMAIL_OTP_CODE", "654321"));

        assertNotNull(result.get("AuthenticationResult"));
        CognitoUser user = serviceWithVerification.adminGetUser(pool.getId(), "alice");
        assertEquals("CONFIRMED", user.getUserStatus());
        assertEquals("true", user.getAttributes().get("email_verified"));
    }

    @Test
    void userAuthOffersAnUnconfirmedUserOnlyOneTimePasswords() {
        CognitoService serviceWithVerification = serviceWithEmailOtpCode("654321");
        UserPool pool = poolWithFirstFactors(serviceWithVerification, "PASSWORD", "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        serviceWithVerification.signUp(client.getClientId(), "alice", "Password123!",
                Map.of("email", "alice@example.com"), Map.of(), Map.of());

        Map<String, Object> result = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "PASSWORD"));

        assertEquals("SELECT_CHALLENGE", result.get("ChallengeName"));
        assertEquals(List.of("EMAIL_OTP"), result.get("AvailableChallenges"));
    }

    @Test
    void userAuthEmailOtpDoesNotVerifyAnAddressChangedAfterTheCodeWasSent() {
        VerificationCodeService codes = inlineMock(VerificationCodeService.class);
        when(codes.issue(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any())).thenReturn("654321");
        when(codes.consume(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any()))
                .thenReturn("alice@example.com");
        CognitoService serviceWithVerification = serviceWithVerification(codes);
        UserPool pool = poolWithFirstFactors(serviceWithVerification, "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        serviceWithVerification.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.com"), null);

        Map<String, Object> challenge = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "EMAIL_OTP"));
        serviceWithVerification.adminUpdateUserAttributes(pool.getId(), "alice", Map.of("email", "other@example.com"));
        serviceWithVerification.respondToAuthChallenge(client.getClientId(),
                "EMAIL_OTP", (String) challenge.get("Session"),
                Map.of("USERNAME", "alice", "EMAIL_OTP_CODE", "654321"));

        assertNotEquals("true", serviceWithVerification.adminGetUser(pool.getId(), "alice")
                .getAttributes().get("email_verified"));
    }

    @Test
    void userAuthEmailOtpLeavesAnAliasAnotherUserHoldsUnverified() {
        VerificationCodeService codes = inlineMock(VerificationCodeService.class);
        when(codes.issue(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any())).thenReturn("654321");
        when(codes.consume(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any()))
                .thenReturn("shared@example.com");
        CognitoService serviceWithVerification = serviceWithVerification(codes);
        UserPool pool = serviceWithVerification.createUserPool(Map.of("PoolName", "AliasPool",
                "AliasAttributes", List.of("email"),
                "Policies", Map.of("SignInPolicy",
                        Map.of("AllowedFirstAuthFactors", List.of("PASSWORD", "EMAIL_OTP")))), "us-east-1");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        serviceWithVerification.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "shared@example.com", "email_verified", "true"), null);
        serviceWithVerification.adminCreateUser(pool.getId(), "bob", Map.of("email", "shared@example.com"), null);

        Map<String, Object> challenge = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "bob", "PREFERRED_CHALLENGE", "EMAIL_OTP"));
        Map<String, Object> result = serviceWithVerification.respondToAuthChallenge(client.getClientId(),
                "EMAIL_OTP", (String) challenge.get("Session"),
                Map.of("USERNAME", "bob", "EMAIL_OTP_CODE", "654321"));

        assertNotNull(result.get("AuthenticationResult"));
        assertNotEquals("true", serviceWithVerification.adminGetUser(pool.getId(), "bob")
                .getAttributes().get("email_verified"));
    }

    @Test
    void userAuthOffersNoCodeForABlankPhoneNumber() {
        CognitoService serviceWithVerification = serviceWithEmailOtpCode("654321");
        UserPool pool = poolWithFirstFactors(serviceWithVerification, "PASSWORD", "EMAIL_OTP", "SMS_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        serviceWithVerification.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "phone_number", " "), null);

        Map<String, Object> challenge = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice"));

        assertTrue(String.valueOf(challenge.get("AvailableChallenges")).contains("EMAIL_OTP"));
        assertFalse(String.valueOf(challenge.get("AvailableChallenges")).contains("SMS_OTP"));
    }

    /** Observed on AWS: a pool created without a SignInPolicy, on any tier, describes it as PASSWORD alone. */
    @ParameterizedTest
    @CsvSource({"LITE", "ESSENTIALS", "PLUS"})
    void createUserPoolDefaultsTheSignInPolicyToPasswordAlone(String tier) {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool", "UserPoolTier", tier), "us-east-1");

        assertEquals(Map.of("SignInPolicy", DEFAULT_SIGN_IN_POLICY),
                service.describeUserPool(pool.getId()).getPolicies());
    }

    /**
     * UpdateUserPool keeps a pool's policies when the request names none, as it keeps every member it omits,
     * and a Policies without a SignInPolicy replaces them whole, so the sign-in policy is its default again.
     */
    @Test
    void updateUserPoolKeepsTheSignInPolicyOrPutsTheDefaultBack() {
        UserPool pool = poolWithFirstFactors(service, "PASSWORD", "EMAIL_OTP");

        service.updateUserPool(Map.of("UserPoolId", pool.getId()), "us-east-1");
        assertEquals(Map.of("AllowedFirstAuthFactors", List.of("PASSWORD", "EMAIL_OTP")),
                service.describeUserPool(pool.getId()).getPolicies().get("SignInPolicy"));

        service.updateUserPool(Map.of("UserPoolId", pool.getId(),
                "Policies", Map.of("PasswordPolicy", Map.of("MinimumLength", 8))), "us-east-1");
        assertEquals(DEFAULT_SIGN_IN_POLICY, service.describeUserPool(pool.getId()).getPolicies().get("SignInPolicy"));
    }

    /**
     * A pool without a SignInPolicy, created so or persisted by a Floci that did not store the default yet,
     * allows PASSWORD alone, as AWS's default does: a user with a verified email is offered no EMAIL_OTP.
     */
    @Test
    void initiateAuthWithUserAuthOffersOnlyPasswordChallengesWithoutASignInPolicy() {
        CognitoService serviceWithVerification = serviceWithEmailOtpCode("654321");
        UserPool pool = serviceWithVerification.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        createUserWithVerifiedEmail(serviceWithVerification, pool, "Perm1234!");

        Map<String, Object> created = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice"));
        serviceWithVerification.describeUserPool(pool.getId()).setPolicies(null);
        Map<String, Object> persisted = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice"));

        assertEquals(List.of("PASSWORD", "PASSWORD_SRP"), created.get("AvailableChallenges"));
        assertEquals(List.of("PASSWORD", "PASSWORD_SRP"), persisted.get("AvailableChallenges"));
    }

    /**
     * AWS answers a PREFERRED_CHALLENGE the user cannot take, because the sign-in policy leaves it out or the
     * user has not set it up, as it answers InitiateAuth without one: SELECT_CHALLENGE and the challenges
     * they can take. Nothing is sent meanwhile.
     */
    @ParameterizedTest
    @CsvSource({"PASSWORD", "SMS_OTP", "WEB_AUTHN"})
    void initiateAuthWithUserAuthOffersTheChoiceForAPreferredChallengeTheUserCannotTake(String preferred) {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        CognitoService serviceWithVerification = serviceWithVerification(verificationCodeService);
        UserPool pool = poolWithFirstFactors(serviceWithVerification, "EMAIL_OTP", "SMS_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        createUserWithVerifiedEmail(serviceWithVerification, pool, "Perm1234!");

        Map<String, Object> result = serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", preferred));

        assertEquals("SELECT_CHALLENGE", result.get("ChallengeName"));
        assertEquals(List.of("EMAIL_OTP"), result.get("AvailableChallenges"));
        assertNotNull(result.get("Session"));
        verify(verificationCodeService, never()).issue(any(), any(), any(), any());
    }

    /** Only PREFERRED_CHALLENGE falls back: an answer to SELECT_CHALLENGE outside the choice offered is refused. */
    @Test
    void respondToSelectChallengeRefusesAnAnswerThePolicyDisallows() {
        CognitoService serviceWithVerification = serviceWithEmailOtpCode("654321");
        UserPool pool = poolWithFirstFactors(serviceWithVerification, "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        createUserWithVerifiedEmail(serviceWithVerification, pool, "Perm1234!");
        String session = (String) serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice")).get("Session");

        AwsException answer = assertThrows(AwsException.class, () -> serviceWithVerification.respondToAuthChallenge(
                client.getClientId(), "SELECT_CHALLENGE", session,
                Map.of("USERNAME", "alice", "ANSWER", "PASSWORD_SRP", "SRP_A", "ABCDEF1234567890")));
        assertEquals("InvalidParameterException", answer.getErrorCode());
    }

    /** Managed login asks again after a wrong code, so the USER_AUTH session must outlive one. */
    @Test
    void managedLoginEmailOtpKeepsTheSessionForAnotherTryAfterAWrongCode() {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        when(verificationCodeService.issue(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any()))
                .thenReturn("654321");
        doThrow(new VerificationCodeException(VerificationCodeException.Kind.MISMATCH, "nope"))
                .when(verificationCodeService).consume(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP),
                        eq("000000"));
        CognitoService serviceWithVerification = serviceWithVerification(verificationCodeService);
        UserPool pool = poolWithFirstFactors(serviceWithVerification, "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        createUserWithVerifiedEmail(serviceWithVerification, pool, null);

        String session = serviceWithVerification.startManagedLoginEmailOtp(client, "alice");
        AwsException wrong = assertThrows(AwsException.class,
                () -> serviceWithVerification.completeManagedLoginEmailOtp(client, session, "000000"));
        assertEquals("CodeMismatchException", wrong.getErrorCode());

        assertEquals("alice", serviceWithVerification.completeManagedLoginEmailOtp(client, session, "654321")
                .getUsername());
        AwsException replayed = assertThrows(AwsException.class,
                () -> serviceWithVerification.completeManagedLoginEmailOtp(client, session, "654321"));
        assertEquals("NotAuthorizedException", replayed.getErrorCode(), "a session that signed in is spent");
    }

    @Test
    void managedLoginEmailOtpConfirmsAnUnconfirmedUserOnlyWithTheRightCode() {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        when(verificationCodeService.issue(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any()))
                .thenReturn("654321");
        when(verificationCodeService.consume(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), eq("654321")))
                .thenReturn("alice@example.com");
        doThrow(new VerificationCodeException(VerificationCodeException.Kind.MISMATCH, "nope"))
                .when(verificationCodeService).consume(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP),
                        eq("000000"));
        CognitoService serviceWithVerification = serviceWithVerification(verificationCodeService);
        UserPool pool = poolWithFirstFactors(serviceWithVerification, "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        serviceWithVerification.signUp(client.getClientId(), "alice", "Password123!",
                Map.of("email", "alice@example.com"), Map.of(), Map.of());

        String session = serviceWithVerification.startManagedLoginEmailOtp(client, "alice");
        assertThrows(AwsException.class,
                () -> serviceWithVerification.completeManagedLoginEmailOtp(client, session, "000000"));
        assertEquals("UNCONFIRMED", serviceWithVerification.adminGetUser(pool.getId(), "alice").getUserStatus());

        serviceWithVerification.completeManagedLoginEmailOtp(client, session, "654321");

        assertEquals("CONFIRMED", serviceWithVerification.adminGetUser(pool.getId(), "alice").getUserStatus());
    }

    /**
     * Requests answering one session with its code at the same moment, from the sign-in page or from
     * RespondToAuthChallenge, sign in once: the code store redeems the code once, and the others find it
     * used or the session spent. The store reads the code a moment late, so they would all find it unused
     * if redeeming it were not one step.
     */
    @Test
    void managedLoginEmailOtpSignsInOnceWhenTheSameCodeArrivesConcurrently() throws Exception {
        AtomicReference<String> sentCode = new AtomicReference<>();
        CognitoService serviceWithVerification = serviceWithSlowCodeStore(Clock.systemUTC(), sentCode);
        UserPool pool = poolWithFirstFactors(serviceWithVerification, "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        createUserWithVerifiedEmail(serviceWithVerification, pool, null);
        int callers = 8;
        ExecutorService executor = Executors.newFixedThreadPool(callers);
        try {
            for (int round = 0; round < 10; round++) {
                String session = serviceWithVerification.startManagedLoginEmailOtp(client, "alice");
                String code = sentCode.get();
                CountDownLatch ready = new CountDownLatch(callers);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Boolean>> outcomes = new ArrayList<>();
                for (int caller = 0; caller < callers; caller++) {
                    boolean throughTheApi = caller % 2 == 1;
                    outcomes.add(executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        try {
                            if (throughTheApi) {
                                serviceWithVerification.respondToAuthChallenge(client.getClientId(), "EMAIL_OTP",
                                        session, Map.of("USERNAME", "alice", "EMAIL_OTP_CODE", code));
                            } else {
                                serviceWithVerification.completeManagedLoginEmailOtp(client, session, code);
                            }
                            return true;
                        } catch (AwsException e) {
                            assertTrue(Set.of("CodeMismatchException", "NotAuthorizedException")
                                    .contains(e.getErrorCode()), e.getErrorCode() + ": " + e.getMessage());
                            return false;
                        }
                    }));
                }
                assertTrue(ready.await(10, TimeUnit.SECONDS));
                start.countDown();
                int signedIn = 0;
                for (Future<Boolean> outcome : outcomes) {
                    if (outcome.get(10, TimeUnit.SECONDS)) {
                        signedIn++;
                    }
                }
                assertEquals(1, signedIn, "round " + round);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Every live EMAIL_OTP or SMS_OTP session of a user takes the user's latest code, so two of them answered
     * with it at once through RespondToAuthChallenge sign in once: the code store redeems it once. The store
     * reads the code a moment late, so both would find it unused if redeeming it were not one step.
     */
    @ParameterizedTest
    @CsvSource({"EMAIL_OTP, EMAIL_OTP_CODE, email, alice@example.com",
            "SMS_OTP, SMS_OTP_CODE, phone_number, +15555550100"})
    void respondToAuthChallengeRedeemsASignInCodeOnceAcrossSessions(String challenge, String codeParameter,
                                                                    String attribute, String destination)
            throws Exception {
        MutableClock clock = new MutableClock();
        AtomicReference<String> sentCode = new AtomicReference<>();
        CognitoService serviceWithVerification = serviceWithSlowCodeStore(clock, sentCode);
        UserPool pool = poolWithFirstFactors(serviceWithVerification, challenge);
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        serviceWithVerification.adminCreateUser(pool.getId(), "alice",
                Map.of(attribute, destination, attribute + "_verified", "true"), null);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 10; round++) {
                List<String> sessions = new ArrayList<>();
                while (sessions.size() < 2) {
                    sessions.add((String) serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                            Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", challenge)).get("Session"));
                    // Past the resend limit, the next session's code replaces this one's, and both take it.
                    clock.advance(Duration.ofSeconds(31));
                }
                String code = sentCode.get();
                CountDownLatch ready = new CountDownLatch(sessions.size());
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Boolean>> outcomes = new ArrayList<>();
                for (String session : sessions) {
                    outcomes.add(executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        try {
                            serviceWithVerification.respondToAuthChallenge(client.getClientId(), challenge, session,
                                    Map.of("USERNAME", "alice", codeParameter, code));
                            return true;
                        } catch (AwsException e) {
                            assertEquals("CodeMismatchException", e.getErrorCode(), e.getMessage());
                            return false;
                        }
                    }));
                }
                assertTrue(ready.await(10, TimeUnit.SECONDS));
                start.countDown();
                int signedIn = 0;
                for (Future<Boolean> outcome : outcomes) {
                    if (outcome.get(10, TimeUnit.SECONDS)) {
                        signedIn++;
                    }
                }
                assertEquals(1, signedIn, "round " + round);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Redeeming a code holds up no other user: while one user's code is slow to redeem, from the sign-in page
     * or from RespondToAuthChallenge, another user starts a USER_AUTH sign-in and answers it with their code.
     */
    @ParameterizedTest
    @CsvSource({"page", "api"})
    void slowCodeRedemptionForOneUserDoesNotHoldUpAnotherUsersSignIn(String aliceAnswersThrough) throws Exception {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        when(verificationCodeService.issue(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any()))
                .thenReturn("654321");
        CountDownLatch aliceRedeeming = new CountDownLatch(1);
        CountDownLatch releaseAlice = new CountDownLatch(1);
        doAnswer(invocation -> {
            aliceRedeeming.countDown();
            assertTrue(releaseAlice.await(10, TimeUnit.SECONDS));
            return null;
        }).when(verificationCodeService).consume(any(), eq("alice"), eq(VerificationCode.Purpose.EMAIL_OTP), any());
        CognitoService serviceWithVerification = serviceWithVerification(verificationCodeService);
        UserPool pool = poolWithFirstFactors(serviceWithVerification, "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        for (String username : List.of("alice", "bob")) {
            serviceWithVerification.adminCreateUser(pool.getId(), username,
                    Map.of("email", username + "@example.com", "email_verified", "true"), null);
        }
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            String aliceSession = serviceWithVerification.startManagedLoginEmailOtp(client, "alice");
            Future<Object> alice = executor.submit(() -> "page".equals(aliceAnswersThrough)
                    ? serviceWithVerification.completeManagedLoginEmailOtp(client, aliceSession, "654321")
                    : serviceWithVerification.respondToAuthChallenge(client.getClientId(), "EMAIL_OTP",
                            aliceSession, Map.of("USERNAME", "alice", "EMAIL_OTP_CODE", "654321")));
            assertTrue(aliceRedeeming.await(10, TimeUnit.SECONDS));

            Future<Map<String, Object>> bob = executor.submit(() -> {
                String bobSession = (String) serviceWithVerification.initiateAuth(client.getClientId(), "USER_AUTH",
                        Map.of("USERNAME", "bob", "PREFERRED_CHALLENGE", "EMAIL_OTP")).get("Session");
                return serviceWithVerification.respondToAuthChallenge(client.getClientId(), "EMAIL_OTP", bobSession,
                        Map.of("USERNAME", "bob", "EMAIL_OTP_CODE", "654321"));
            });

            assertNotNull(bob.get(5, TimeUnit.SECONDS).get("AuthenticationResult"),
                    "bob signs in while alice's code is still being redeemed");
            releaseAlice.countDown();
            assertNotNull(alice.get(10, TimeUnit.SECONDS));
        } finally {
            releaseAlice.countDown();
            executor.shutdownNow();
        }
    }

    /** A service whose EMAIL_OTP code is always {@code code}, with delivery mocked out. */
    private CognitoService serviceWithEmailOtpCode(String code) {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        when(verificationCodeService.issue(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any()))
                .thenReturn(code);
        return serviceWithVerification(verificationCodeService);
    }

    private CognitoService serviceWithVerification(VerificationCodeService verificationCodeService) {
        return serviceWithVerification(verificationCodeService, inlineMock(CognitoMessageDispatcher.class));
    }

    private CognitoService serviceWithVerification(VerificationCodeService verificationCodeService,
                                                   CognitoMessageDispatcher messageDispatcher) {
        return new CognitoService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                "http://localhost:4566",
                "cloudfront.net",
                regionResolver,
                null,
                acmService,
                verificationCodeService,
                messageDispatcher,
                mock(TlsCertificateManager.class)
        );
    }

    /**
     * A service with the real code store over a {@link SlowVerificationCodeStore}, keeping its codes' time by
     * {@code clock}, that puts each code it sends in {@code sentCode}.
     */
    private CognitoService serviceWithSlowCodeStore(Clock clock, AtomicReference<String> sentCode) {
        CognitoMessageDispatcher dispatcher = inlineMock(CognitoMessageDispatcher.class);
        doAnswer(invocation -> {
            sentCode.set(invocation.getArgument(3));
            return null;
        }).when(dispatcher).dispatch(any(), any(), any(), anyString(), any(), any());
        return serviceWithVerification(new VerificationCodeService(SlowVerificationCodeStore.factory(), clock),
                dispatcher);
    }

    private static UserPool poolWithFirstFactors(CognitoService service, String... factors) {
        return service.createUserPool(Map.of(
                "PoolName", "TestPool",
                "Policies", Map.of("SignInPolicy", Map.of("AllowedFirstAuthFactors", List.of(factors)))), "us-east-1");
    }

    /** Creates alice with a verified email, and with {@code password} as her permanent password unless it is null. */
    private static void createUserWithVerifiedEmail(CognitoService service, UserPool pool, String password) {
        service.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true"), null);
        if (password != null) {
            service.adminSetUserPassword(pool.getId(), "alice", password, true);
        }
    }

    @Test
    void initiateAuthWithUserAuthRejectsMissingSecretHashWhenClientHasSecret() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", true);

        AwsException ex = assertThrows(AwsException.class, () -> service.initiateAuth(
                client.getClientId(), "USER_AUTH", Map.of("USERNAME", "alice")));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertEquals("Client " + client.getClientId() + " is configured with secret but SECRET_HASH was not received",
                ex.getMessage());
    }

    @Test
    void issueOtpChallengeSurfacesRateLimitInsteadOfAGenericDeliveryFailure() {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        CognitoMessageDispatcher messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
        when(verificationCodeService.issue(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any()))
                .thenThrow(new VerificationCodeException(
                        VerificationCodeException.Kind.RATE_LIMIT, "Attempt limit exceeded"));
        CognitoService serviceWithVerification = new CognitoService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                "http://localhost:4566",
                "cloudfront.net",
                regionResolver,
                null,
                acmService,
                verificationCodeService,
                messageDispatcher,
                mock(TlsCertificateManager.class)
        );

        UserPool pool = poolWithFirstFactors(serviceWithVerification, "PASSWORD", "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        serviceWithVerification.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true"), "TempPass1!");
        serviceWithVerification.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);

        AwsException ex = assertThrows(AwsException.class, () -> serviceWithVerification.initiateAuth(
                client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "EMAIL_OTP")));
        assertEquals("LimitExceededException", ex.getErrorCode(),
                "a rate-limited code issue must surface as LimitExceededException, not a generic "
                        + "InternalErrorException that hides the real cause");
        verify(messageDispatcher, never()).dispatch(any(), any(), any(), any(), any(), any());
    }

    @Test
    void issueOtpChallengeInvalidatesTheIssuedCodeWhenDispatchFails() {
        VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
        CognitoMessageDispatcher messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
        when(verificationCodeService.issue(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), any()))
                .thenReturn("777888");
        doThrow(new RuntimeException("SES unavailable")).when(messageDispatcher)
                .dispatch(any(), any(), eq(VerificationCode.Purpose.EMAIL_OTP), eq("777888"), any(), any());
        CognitoService serviceWithVerification = new CognitoService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                "http://localhost:4566",
                "cloudfront.net",
                regionResolver,
                null,
                acmService,
                verificationCodeService,
                messageDispatcher,
                mock(TlsCertificateManager.class)
        );

        UserPool pool = poolWithFirstFactors(serviceWithVerification, "PASSWORD", "EMAIL_OTP");
        UserPoolClient client = openClient(serviceWithVerification, pool.getId(), "c", false);
        serviceWithVerification.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "alice@example.com", "email_verified", "true"), "TempPass1!");
        serviceWithVerification.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);

        AwsException ex = assertThrows(AwsException.class, () -> serviceWithVerification.initiateAuth(
                client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", "alice", "PREFERRED_CHALLENGE", "EMAIL_OTP")));
        assertEquals("InternalErrorException", ex.getErrorCode());
        // The stored code must be invalidated, or the rate limiter would block a retry for a
        // code the user never actually received.
        verify(verificationCodeService).invalidatePrevious(pool.getId(), "alice", VerificationCode.Purpose.EMAIL_OTP);
    }

    // =========================================================================
    // Issue #228 — AccessToken contains client_id claim
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void accessTokenContainsClientId() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> authResult = service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        Map<String, Object> auth = (Map<String, Object>) authResult.get("AuthenticationResult");
        String accessToken = (String) auth.get("AccessToken");

        String payloadJson = new String(Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]),
                StandardCharsets.UTF_8);
        assertTrue(payloadJson.contains("\"client_id\":\"" + client.getClientId() + "\""),
                "AccessToken should contain client_id claim matching the requesting client");
    }

    @Test
    @SuppressWarnings("unchecked")
    void idTokenDoesNotContainClientId() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> authResult = service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        Map<String, Object> auth = (Map<String, Object>) authResult.get("AuthenticationResult");
        String idToken = (String) auth.get("IdToken");

        String payloadJson = new String(Base64.getUrlDecoder().decode(idToken.split("\\.")[1]),
                StandardCharsets.UTF_8);
        assertFalse(payloadJson.contains("\"client_id\""),
                "IdToken should not contain client_id claim");
    }

    @Test
    @SuppressWarnings("unchecked")
    void verifyApiGatewayTokenAcceptsAccessAndIdTokens() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);
        Map<String, Object> authResult = service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        Map<String, Object> auth = (Map<String, Object>) authResult.get("AuthenticationResult");

        CognitoService.VerifiedApiGatewayToken access =
                service.verifyApiGatewayToken((String) auth.get("AccessToken"));
        CognitoService.VerifiedApiGatewayToken id =
                service.verifyApiGatewayToken((String) auth.get("IdToken"));

        assertEquals(pool.getId(), access.poolId());
        assertEquals("access", access.tokenUse());
        assertEquals("id", id.tokenUse());
        assertEquals(client.getClientId(), access.claims().get("client_id"));
        assertEquals(client.getClientId(), id.claims().get("aud"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void verifyApiGatewayTokenRejectsTokensOfDeletedUser() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);
        Map<String, Object> auth = (Map<String, Object>) service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")).get("AuthenticationResult");
        String accessToken = (String) auth.get("AccessToken");
        String idToken = (String) auth.get("IdToken");

        service.deleteUser(accessToken);

        AwsException access = assertThrows(AwsException.class, () -> service.verifyApiGatewayToken(accessToken));
        AwsException id = assertThrows(AwsException.class, () -> service.verifyApiGatewayToken(idToken));
        assertEquals("NotAuthorizedException", access.getErrorCode());
        assertEquals("NotAuthorizedException", id.getErrorCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void verifyApiGatewayTokenRejectsOldTokenOfUserRecreatedUnderTheSameName() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);
        Map<String, String> credentials = Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!");
        Map<String, Object> before = (Map<String, Object>) service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH", credentials).get("AuthenticationResult");

        service.adminDeleteUser(pool.getId(), "alice");
        service.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.com"), "TempPass1!");
        service.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);
        Map<String, Object> after = (Map<String, Object>) service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH", credentials).get("AuthenticationResult");

        AwsException stale = assertThrows(AwsException.class,
                () -> service.verifyApiGatewayToken((String) before.get("AccessToken")));
        assertEquals("NotAuthorizedException", stale.getErrorCode());
        assertEquals("access", service.verifyApiGatewayToken((String) after.get("AccessToken")).tokenUse());
    }

    @Test
    void verifyApiGatewayTokenRejectsDeletedUserTokensWhoseTriggerSuppressedUsername() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        CognitoService.ClaimsOverride suppressUsername = new CognitoService.ClaimsOverride(
                null, List.of("cognito:username"), null, List.of("username"), null, null, null, null, null);
        String accessToken = service.generateSignedJwt(user, pool, "access", client, suppressUsername);
        String idToken = service.generateSignedJwt(user, pool, "id", client, suppressUsername);
        assertEquals("access", service.verifyApiGatewayToken(accessToken).tokenUse());
        assertEquals("id", service.verifyApiGatewayToken(idToken).tokenUse());

        service.adminDeleteUser(pool.getId(), "alice");

        AwsException access = assertThrows(AwsException.class, () -> service.verifyApiGatewayToken(accessToken));
        AwsException id = assertThrows(AwsException.class, () -> service.verifyApiGatewayToken(idToken));
        assertEquals("NotAuthorizedException", access.getErrorCode());
        assertEquals("NotAuthorizedException", id.getErrorCode());
    }

    @Test
    void preTokenGenerationOverrideCannotSuppressOrReplaceProtectedClaims() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        String sub = user.getAttributes().get("sub");
        CognitoService.ClaimsOverride suppress = new CognitoService.ClaimsOverride(
                null, List.of("sub", "cognito:username", "auth_time"),
                null, List.of("sub", "username", "auth_time"),
                null, null, null, null, null);
        CognitoService.ClaimsOverride replace = new CognitoService.ClaimsOverride(
                Map.<String, Object>of("sub", "other", "cognito:username", "bob", "auth_time", 1L), null,
                Map.<String, Object>of("sub", "other", "username", "bob", "auth_time", 1L), null,
                null, null, null, null, null);

        for (CognitoService.ClaimsOverride override : List.of(suppress, replace)) {
            Map<String, Object> access = service.verifyApiGatewayToken(
                    service.generateSignedJwt(user, pool, "access", client, override)).claims();
            Map<String, Object> id = service.verifyApiGatewayToken(
                    service.generateSignedJwt(user, pool, "id", client, override)).claims();

            assertEquals(sub, access.get("sub"));
            assertEquals("alice", access.get("username"));
            assertEquals(sub, id.get("sub"));
            assertEquals("alice", id.get("cognito:username"));
            assertEquals(access.get("iat"), access.get("auth_time"));
            assertEquals(id.get("iat"), id.get("auth_time"));
        }
    }

    @Test
    void verifyApiGatewayTokenAcceptsClientCredentialsToken() {
        String poolId = service.createUserPool(Map.of("PoolName", "m2m-pool"), "us-east-1").getId();
        ResourceServerScope read = new ResourceServerScope();
        read.setScopeName("read");
        service.createResourceServer(poolId, "notes", "Notes", List.of(read));
        UserPoolClient client = service.createUserPoolClient(poolId, "m2m", true, true,
                List.of("client_credentials"), List.of("notes/read"));
        String accessToken = (String) service.issueClientCredentialsToken(
                client.getClientId(), client.getClientSecret(), null, null).get("access_token");

        CognitoService.VerifiedApiGatewayToken verified = service.verifyApiGatewayToken(accessToken);

        assertEquals("access", verified.tokenUse());
        assertEquals(client.getClientId(), verified.claims().get("sub"));
    }

    // =========================================================================
    // AdminGetUser resolves configured identifiers
    // =========================================================================

    @Test
    void adminGetUserBySubUuid() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), null);

        String sub = service.adminGetUser(pool.getId(), "bob").getAttributes().get("sub");
        assertNotNull(sub);

        CognitoUser found = service.adminGetUser(pool.getId(), sub);
        assertEquals("bob", found.getUsername());
    }

    @Test
    void adminGetUserByEmailAlias() {
        UserPool pool = service.createUserPool(
                Map.of("PoolName", "TestPool", "AliasAttributes", List.of("email")),
                "us-east-1"
        );
        service.adminCreateUser(pool.getId(), "bob",
                Map.of("email", "bob@example.com", "email_verified", "true"), null);

        CognitoUser found = service.adminGetUser(pool.getId(), "bob@example.com");
        assertEquals("bob", found.getUsername());
    }

    @Test
    void adminGetUserByPhoneNumberAlias() {
        UserPool pool = service.createUserPool(
                Map.of("PoolName", "TestPool", "AliasAttributes", List.of("phone_number")),
                "us-east-1"
        );
        service.adminCreateUser(pool.getId(), "bob",
                Map.of("phone_number", "+15551234567", "phone_number_verified", "true"), null);

        CognitoUser found = service.adminGetUser(pool.getId(), "+15551234567");
        assertEquals("bob", found.getUsername());
    }

    @Test
    void adminGetUserByPreferredUsernameAlias() {
        UserPool pool = service.createUserPool(
                Map.of("PoolName", "TestPool", "AliasAttributes", List.of("preferred_username")),
                "us-east-1"
        );
        service.adminCreateUser(pool.getId(), "bob", Map.of("preferred_username", "bobby"), null);

        CognitoUser found = service.adminGetUser(pool.getId(), "bobby");
        assertEquals("bob", found.getUsername());
    }

    @Test
    void adminGetUserByEmailUsernameAttribute() {
        UserPool pool = service.createUserPool(
                Map.of("PoolName", "TestPool", "UsernameAttributes", List.of("email")),
                "us-east-1"
        );
        // UsernameAttributes=email pools mint a UUID username; the supplied email is the alias.
        CognitoUser created = service.adminCreateUser(pool.getId(), "bob@example.com",
                Map.of("email", "bob@example.com"), null);

        CognitoUser found = service.adminGetUser(pool.getId(), "bob@example.com");
        assertEquals(created.getUsername(), found.getUsername());
        assertEquals(found.getAttributes().get("sub"), found.getUsername());
    }

    @Test
    void adminGetUserByPhoneNumberUsernameAttribute() {
        UserPool pool = service.createUserPool(
                Map.of("PoolName", "TestPool", "UsernameAttributes", List.of("phone_number")),
                "us-east-1"
        );
        CognitoUser created = service.adminCreateUser(pool.getId(), "+15551234567",
                Map.of("phone_number", "+15551234567"), null);

        CognitoUser found = service.adminGetUser(pool.getId(), "+15551234567");
        assertEquals(created.getUsername(), found.getUsername());
        assertEquals(found.getAttributes().get("sub"), found.getUsername());
    }

    @Test
    void adminGetUserRejectsEmailWithoutConfiguredAlias() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), null);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.adminGetUser(pool.getId(), "bob@example.com"));
        assertEquals("UserNotFoundException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void adminGetUserRejectsUnverifiedEmailAlias() {
        UserPool pool = service.createUserPool(
                Map.of("PoolName", "TestPool", "AliasAttributes", List.of("email")),
                "us-east-1"
        );
        service.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), null);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.adminGetUser(pool.getId(), "bob@example.com"));
        assertEquals("UserNotFoundException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void adminGetUserRejectsUnknownPoolWithResourceNotFound() {
        String missingPoolId = "us-east-1_missing";

        AwsException ex = assertThrows(AwsException.class,
                () -> service.adminGetUser(missingPoolId, "bob"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
        assertEquals("User pool " + missingPoolId + " does not exist.", ex.getMessage());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void adminGetUserRejectsAmbiguousLookupValueCreatedViaAdminCreateUser() {
        UserPool pool = service.createUserPool(
                Map.of("PoolName", "TestPool", "AliasAttributes", List.of("email")),
                "us-east-1"
        );
        service.adminCreateUser(pool.getId(), "shared-lookup@example.com", Map.of("email", "owner@example.com"), null);
        service.adminCreateUser(pool.getId(), "alice",
                Map.of("email", "shared-lookup@example.com", "email_verified", "true"), null);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.adminGetUser(pool.getId(), "shared-lookup@example.com"));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void adminGetUserRejectsAmbiguousLookupValueCreatedViaAdminUpdateUserAttributes() {
        UserPool pool = service.createUserPool(
                Map.of("PoolName", "TestPool", "AliasAttributes", List.of("email")),
                "us-east-1"
        );
        service.adminCreateUser(pool.getId(), "shared-lookup@example.com", Map.of("email", "owner@example.com"), null);
        service.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.com"), null);
        service.adminUpdateUserAttributes(pool.getId(), "alice",
                Map.of("email", "shared-lookup@example.com", "email_verified", "true"));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.adminGetUser(pool.getId(), "shared-lookup@example.com"));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    // =========================================================================
    // Issue #233 — listUsers Filter
    // =========================================================================

    @Test
    void listUsersNoFilterReturnsAll() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "user1", Map.of("email", "user1@example.com"), null);
        service.adminCreateUser(pool.getId(), "user2", Map.of("email", "user2@example.com"), null);

        assertEquals(2, service.listUsers(pool.getId(), null).size());
    }

    @Test
    void listUsersFilterBySubExactMatch() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "user1", Map.of("email", "user1@example.com"), null);
        service.adminCreateUser(pool.getId(), "user2", Map.of("email", "user2@example.com"), null);

        String sub2 = service.adminGetUser(pool.getId(), "user2").getAttributes().get("sub");
        List<CognitoUser> result = service.listUsers(pool.getId(), "sub = \"" + sub2 + "\"");

        assertEquals(1, result.size());
        assertEquals("user2", result.get(0).getUsername());
    }

    @Test
    void listUsersFilterByEmailExactMatch() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "user1", Map.of("email", "user1@example.com"), null);
        service.adminCreateUser(pool.getId(), "user2", Map.of("email", "user2@example.com"), null);

        List<CognitoUser> result = service.listUsers(pool.getId(), "email = \"user1@example.com\"");
        assertEquals(1, result.size());
        assertEquals("user1", result.get(0).getUsername());
    }

    @Test
    void listUsersFilterByEmailPrefix() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "user1", Map.of("email", "alice@example.com"), null);
        service.adminCreateUser(pool.getId(), "user2", Map.of("email", "bob@example.com"), null);
        service.adminCreateUser(pool.getId(), "user3", Map.of("email", "alice2@example.com"), null);

        List<CognitoUser> result = service.listUsers(pool.getId(), "email ^= \"alice\"");
        assertEquals(2, result.size());
    }

    @Test
    void listUsersFilterNoMatchReturnsEmpty() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "user1", Map.of("email", "user1@example.com"), null);

        List<CognitoUser> result = service.listUsers(pool.getId(), "email = \"nobody@example.com\"");
        assertTrue(result.isEmpty());
    }

    // =========================================================================
    // Issue #2952 - listUsers/listUserPoolClients against an absent user pool
    // =========================================================================

    @Test
    void listUsersAgainstAnAbsentUserPoolFails() {
        // listUsers scanned by a "{poolId}::" prefix without ever touching poolStore, so an
        // absent pool was indistinguishable from an empty one. list-groups and
        // list-resource-servers already resolve the pool and are correct; this brought
        // list-users in line with them.
        AwsException ex = assertThrows(AwsException.class,
                () -> service.listUsers("us-east-1_nonexistent", null));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void listUserPoolClientsAgainstAnAbsentUserPoolFails() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.listUserPoolClients("us-east-1_nonexistent"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void listUsersAgainstAnExistingEmptyPoolStillReturnsEmpty() {
        // The existence check must not turn a real, merely-empty pool into an error.
        UserPool pool = service.createUserPool(Map.of("PoolName", "EmptyPool"), "us-east-1");

        assertTrue(service.listUsers(pool.getId(), null).isEmpty());
    }

    @Test
    void listUserPoolClientsAgainstAnExistingEmptyPoolStillReturnsEmpty() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "EmptyPool"), "us-east-1");

        assertTrue(service.listUserPoolClients(pool.getId()).isEmpty());
    }

    /** Signs a hand-crafted {@code poolId|username|clientId|issuedAt|nonce} payload the same way buildRefreshToken does. */
    private static String signRawRefreshToken(UserPool pool, String raw) {
        String signature = CognitoService.hmacSha256(CognitoService.refreshTokenSecretBytes(pool), raw);
        return Base64.getEncoder().withoutPadding()
                .encodeToString((raw + "|" + signature).getBytes(StandardCharsets.UTF_8));
    }

    // =========================================================================
    // Issue #234 — GetTokensFromRefreshToken
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void refreshTokenIsStructuredAndDecodable() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> authResult = service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        Map<String, Object> auth = (Map<String, Object>) authResult.get("AuthenticationResult");
        String refreshToken = (String) auth.get("RefreshToken");

        assertNotNull(refreshToken);
        // Should be parseable as base64 structured token: 6 payload fields + trailing HMAC signature
        String decoded = new String(Base64.getDecoder().decode(refreshToken), StandardCharsets.UTF_8);
        String[] parts = decoded.split("\\|", 7);
        assertEquals(7, parts.length, "Refresh token should encode 6 pipe-separated fields plus a signature");
        assertEquals(pool.getId(), parts[0]);
        assertEquals("alice", parts[1]);
        assertEquals(client.getClientId(), parts[2]);
        assertFalse(parts[3].isBlank(), "Refresh token should encode its issued-at timestamp");
        assertEquals("auth_time=" + Long.parseLong(parts[3]) / 1000L, parts[5],
                "Refresh token should encode the user's auth_time, the issued-at second of an API sign-in");
        assertFalse(parts[6].isBlank(), "Refresh token should encode a signature");
    }

    @Test
    @SuppressWarnings("unchecked")
    void getTokensFromRefreshTokenReturnsNewAccessAndIdTokens() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> authResult = service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        String refreshToken = (String) ((Map<String, Object>) authResult.get("AuthenticationResult")).get("RefreshToken");

        Map<String, Object> refreshResult = service.getTokensFromRefreshToken(client.getClientId(), refreshToken);
        Map<String, Object> refreshAuth = (Map<String, Object>) refreshResult.get("AuthenticationResult");

        assertNotNull(refreshAuth.get("AccessToken"), "Should return a new AccessToken");
        assertNotNull(refreshAuth.get("IdToken"), "Should return a new IdToken");
        assertNull(refreshAuth.get("RefreshToken"), "GetTokensFromRefreshToken should not return a new RefreshToken");
    }

    @Test
    void getTokensFromRefreshTokenInvalidTokenThrows() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        assertThrows(AwsException.class, () ->
                service.getTokensFromRefreshToken(client.getClientId(), "not-a-valid-refresh-token"));
    }

    // =========================================================================
    // Issue #5146: refreshed tokens keep the auth_time of the sign-in
    // =========================================================================

    /**
     * The tokens of an authorization code carry the time its user signed in, and AWS: "Refreshing a
     * token doesn't reset the auth_time claim." Neither refresh operation does.
     */
    @Test
    @SuppressWarnings("unchecked")
    void refreshedTokensKeepTheAuthTimeOfTheSignIn() throws Exception {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = codeGrantClient(pool);
        Instant signedIn = Instant.parse("2026-01-01T00:00:00Z");
        Map<String, Object> redeemed = service.generateAuthResultForHostedAuth(service.adminGetUser(pool.getId(), "alice"),
                pool, client, null, List.of("openid"), signedIn);
        String refreshToken = (String) redeemed.get("RefreshToken");

        Map<String, Object> viaInitiateAuth = (Map<String, Object>) service.initiateAuth(client.getClientId(),
                "REFRESH_TOKEN_AUTH", Map.of("REFRESH_TOKEN", refreshToken)).get("AuthenticationResult");
        Map<String, Object> viaGetTokens = (Map<String, Object>) service.getTokensFromRefreshToken(
                client.getClientId(), refreshToken).get("AuthenticationResult");

        for (Map<String, Object> tokens : List.of(redeemed, viaInitiateAuth, viaGetTokens)) {
            assertEquals(signedIn.getEpochSecond(), authTime(tokens.get("IdToken")));
            assertEquals(signedIn.getEpochSecond(), authTime(tokens.get("AccessToken")));
        }
    }

    /**
     * A code grant's refresh token minted before refresh tokens kept auth_time has the scope field
     * alone, and refreshes with the time it was issued, as one of an API sign-in does.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aCodeGrantRefreshTokenWithoutAuthTimeRefreshesWithTheTimeItWasIssued() throws Exception {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = codeGrantClient(pool);
        long issuedAtMillis = System.currentTimeMillis() - 120_000L;
        String scopeField = "scope=" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString("openid".getBytes(StandardCharsets.UTF_8));
        String refreshToken = signRawRefreshToken(pool, pool.getId() + "|alice|" + client.getClientId() + "|"
                + issuedAtMillis + "|" + UUID.randomUUID() + "|" + scopeField);

        for (Map<String, Object> response : List.of(
                service.getTokensFromRefreshToken(client.getClientId(), refreshToken),
                service.initiateAuth(client.getClientId(), "REFRESH_TOKEN_AUTH",
                        Map.of("REFRESH_TOKEN", refreshToken)))) {
            Map<String, Object> refreshed = (Map<String, Object>) response.get("AuthenticationResult");
            assertEquals(issuedAtMillis / 1000L, authTime(refreshed.get("IdToken")));
            assertEquals(issuedAtMillis / 1000L, authTime(refreshed.get("AccessToken")));
        }
    }

    /**
     * Only the fields after the family id are tagged, so a username holding the auth_time tag stays a
     * username, in a token with the field and in one minted before it.
     */
    @Test
    void aUsernameHoldingTheAuthTimeTagIsReadAsTheUsername() {
        UserPool pool = createPoolAndUser();
        String username = "alice|auth_time=1";

        String[] withField = service.parseRefreshToken(service.buildRefreshToken(pool, username, "client-id",
                1_790_000_000_123L, "family-id", null, 1_789_999_400L));
        String[] withoutField = service.parseRefreshToken(signRawRefreshToken(pool,
                pool.getId() + "|" + username + "|client-id|1790000000123|family-id"));

        assertEquals(List.of(pool.getId(), username, "client-id", "1790000000123", "family-id", "1789999400"),
                List.of(withField));
        assertEquals(List.of(pool.getId(), username, "client-id", "1790000000123", "family-id", ""),
                List.of(withoutField));
    }

    private static long authTime(Object token) throws Exception {
        return MAPPER.readTree(jwtPayload((String) token)).path("auth_time").asLong();
    }

    // =========================================================================
    // Issue #1306 — Refresh token expiry respects client token validity
    // =========================================================================

    @Test
    void getTokensFromRefreshTokenExpiredTokenThrows() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(),
                "c",
                false,
                false,
                List.of(),
                List.of(),
                null,
                List.of(),
                null,
                List.of(),
                null,
                null,
                List.of(),
                null,
                List.of(),
                60,
                List.of(),
                Map.of("RefreshToken", "minutes"),
                List.of(),
                null,
                null
        );

        long issuedAtMillis = System.currentTimeMillis() - Duration.ofMinutes(61).toMillis();
        String raw = pool.getId() + "|alice|" + client.getClientId() + "|" + issuedAtMillis + "|" + UUID.randomUUID();
        String expiredRefreshToken = signRawRefreshToken(pool, raw);

        AwsException exception = assertThrows(AwsException.class, () ->
                service.getTokensFromRefreshToken(client.getClientId(), expiredRefreshToken));
        assertEquals("NotAuthorizedException", exception.getErrorCode());
    }

    @Test
    void refreshTokenAuthFlowReturnsNewTokens() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        @SuppressWarnings("unchecked")
        Map<String, Object> firstAuth = (Map<String, Object>) service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")).get("AuthenticationResult");
        String refreshToken = (String) firstAuth.get("RefreshToken");

        @SuppressWarnings("unchecked")
        Map<String, Object> refreshed = (Map<String, Object>) service.initiateAuth(
                client.getClientId(), "REFRESH_TOKEN_AUTH",
                Map.of("REFRESH_TOKEN", refreshToken)).get("AuthenticationResult");

        assertNotNull(refreshed.get("AccessToken"));
        assertNotNull(refreshed.get("IdToken"));
    }

    @Test
    void refreshTokenAuthFlowExpiredTokenThrows() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(),
                "c",
                false,
                false,
                List.of(),
                List.of(),
                null,
                List.of(),
                null,
                List.of(),
                null,
                null,
                List.of(),
                null,
                List.of(),
                60,
                List.of(),
                Map.of("RefreshToken", "minutes"),
                List.of(),
                null,
                null
        );

        // issued-at is epoch MILLISECONDS, exactly as buildRefreshToken writes it. A token
        // issued 61 minutes ago against a 60-minute refresh lifetime is expired only if isRefreshTokenExpired
        // converts millis to seconds before comparing — before the fix the InitiateAuth
        // REFRESH_TOKEN_AUTH path never called the check at all, so this minted fresh tokens.
        long issuedAtMillis = System.currentTimeMillis() - Duration.ofMinutes(61).toMillis();
        String raw = pool.getId() + "|alice|" + client.getClientId() + "|" + issuedAtMillis + "|"
                + UUID.randomUUID();
        String expiredRefreshToken = signRawRefreshToken(pool, raw);

        AwsException exception = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "REFRESH_TOKEN_AUTH",
                        Map.of("REFRESH_TOKEN", expiredRefreshToken)));
        assertEquals("NotAuthorizedException", exception.getErrorCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void refreshTokenAuthFlowRejectsTokenFromAnotherPool() {
        // Two independent pools, each with an "alice". A refresh token minted for poolB is
        // validly HMAC-signed (by poolB) and its username resolves in poolA too, so the only
        // thing that can reject it against poolA's client is the embedded pool-id check.
        UserPool poolA = createPoolAndUser();
        UserPool poolB = createPoolAndUser();
        UserPoolClient clientA = openClient(service, poolA.getId(), "ca", false);
        UserPoolClient clientB = openClient(service, poolB.getId(), "cb", false);

        Map<String, Object> authB = (Map<String, Object>) service.initiateAuth(
                clientB.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")).get("AuthenticationResult");
        String foreignRefreshToken = (String) authB.get("RefreshToken");

        AwsException exception = assertThrows(AwsException.class, () ->
                service.initiateAuth(clientA.getClientId(), "REFRESH_TOKEN_AUTH",
                        Map.of("REFRESH_TOKEN", foreignRefreshToken)));
        assertEquals("NotAuthorizedException", exception.getErrorCode());
    }

    // =========================================================================
    // Issue #2137 — Refresh tokens must be unforgeable (HMAC-signed)
    // =========================================================================

    @Test
    void getTokensFromRefreshTokenRejectsUnsignedForgedToken() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        // Attacker who knows the pool id, client id, and a valid username, but not the pool's secret.
        String raw = pool.getId() + "|alice|" + client.getClientId() + "|"
                + System.currentTimeMillis() + "|" + UUID.randomUUID();
        String forgedToken = Base64.getEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));

        AwsException exception = assertThrows(AwsException.class, () ->
                service.getTokensFromRefreshToken(client.getClientId(), forgedToken));
        assertEquals("NotAuthorizedException", exception.getErrorCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void getTokensFromRefreshTokenRejectsTamperedUsername() {
        UserPool pool = createPoolAndUser();
        service.adminCreateUser(pool.getId(), "mallory", Map.of("email", "mallory@example.com"), "TempPass1!");
        service.adminSetUserPassword(pool.getId(), "mallory", "Perm1234!", true);
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> authResult = service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "mallory", "PASSWORD", "Perm1234!"));
        String refreshToken = (String) ((Map<String, Object>) authResult.get("AuthenticationResult")).get("RefreshToken");

        // Swap the username in the decoded payload post-signing; the HMAC no longer matches.
        String decoded = new String(Base64.getDecoder().decode(refreshToken), StandardCharsets.UTF_8);
        String tampered = decoded.replaceFirst("\\|mallory\\|", "|alice|");
        String tamperedToken = Base64.getEncoder().withoutPadding().encodeToString(tampered.getBytes(StandardCharsets.UTF_8));

        AwsException exception = assertThrows(AwsException.class, () ->
                service.getTokensFromRefreshToken(client.getClientId(), tamperedToken));
        assertEquals("NotAuthorizedException", exception.getErrorCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void getTokensFromRefreshTokenRejectsSwappedPoolId() {
        UserPool poolA = createPoolAndUser();
        UserPool poolB = service.createUserPool(Map.of("PoolName", "OtherPool"), "us-east-1");
        UserPoolClient client = openClient(service, poolA.getId(), "c", false);

        Map<String, Object> authResult = service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        String refreshToken = (String) ((Map<String, Object>) authResult.get("AuthenticationResult")).get("RefreshToken");

        // Swap the embedded pool id for a different real pool; the signature was computed over poolA's id.
        String decoded = new String(Base64.getDecoder().decode(refreshToken), StandardCharsets.UTF_8);
        String tampered = decoded.replaceFirst("^" + poolA.getId() + "\\|", poolB.getId() + "|");
        String tamperedToken = Base64.getEncoder().withoutPadding().encodeToString(tampered.getBytes(StandardCharsets.UTF_8));

        AwsException exception = assertThrows(AwsException.class, () ->
                service.getTokensFromRefreshToken(client.getClientId(), tamperedToken));
        assertEquals("NotAuthorizedException", exception.getErrorCode());
    }

    @Test
    void refreshTokenAuthRejectsForgedTokenInsteadOfIssuingUnknownUserTokens() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        // A garbage/forged REFRESH_TOKEN must not fall through to minting real, signed
        // tokens for a hardcoded "unknown" user via InitiateAuth REFRESH_TOKEN_AUTH.
        AwsException exception = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "REFRESH_TOKEN_AUTH",
                        Map.of("REFRESH_TOKEN", "not-a-valid-refresh-token")));
        assertEquals("NotAuthorizedException", exception.getErrorCode());
    }

    @Test
    void refreshTokenAuthRejectsNonNumericIssuedAt() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());

        // Validly signed, but with a non-numeric issued-at field, must not throw an
        // uncaught NumberFormatException — it should be rejected as an invalid token.
        String raw = pool.getId() + "|alice|" + client.getClientId() + "|not-a-number|" + UUID.randomUUID();
        String malformedToken = signRawRefreshToken(pool, raw);

        AwsException exception = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "REFRESH_TOKEN_AUTH",
                        Map.of("REFRESH_TOKEN", malformedToken)));
        assertEquals("NotAuthorizedException", exception.getErrorCode());
    }

    // =========================================================================
    // A refresh keeps the scopes of the OAuth grant
    // =========================================================================

    /** A scope may contain a pipe, the field separator, so the scopes travel base64url-encoded. */
    @Test
    void refreshTokenOfACodeGrantKeepsItsFieldsAndCarriesTheGrantedScopes() {
        UserPool pool = createPoolAndUser();

        String[] parts = service.parseRefreshToken(service.buildRefreshToken(pool, "alice", "client-id",
                1_790_000_000_123L, "family-id", List.of("openid", "notes/read|write"), 1_789_999_400L));

        assertEquals(List.of(pool.getId(), "alice", "client-id", "1790000000123", "family-id", "1789999400",
                "openid notes/read|write"), List.of(parts));
    }

    @Test
    void refreshTokenOfACodeGrantWithoutScopesHasAnEmptyScopeField() {
        UserPool pool = createPoolAndUser();

        String[] parts = service.parseRefreshToken(service.buildRefreshToken(pool, "alice", "client-id",
                1_790_000_000_123L, "family-id", List.of(), 1_789_999_400L));

        assertEquals(7, parts.length);
        assertEquals("", parts[6]);
    }

    @Test
    void refreshTokenOfAnApiSignInHasNoScopeField() {
        UserPool pool = createPoolAndUser();

        String[] parts = service.parseRefreshToken(service.buildRefreshToken(pool, "alice", "client-id",
                1_790_000_000_123L, "family-id", null, 1_790_000_000L));

        assertEquals(List.of(pool.getId(), "alice", "client-id", "1790000000123", "family-id", "1790000000"),
                List.of(parts));
    }

    /**
     * AWS accepts a username holding a pipe, the field separator, and refreshes its tokens. Only the
     * username can hold one, so a refresh token is read from both ends.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aUsernameHoldingAPipeRefreshesOnBothApis() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "pipe|user", Map.of("email", "pipe@example.com"), "TempPass1!");
        service.adminSetUserPassword(pool.getId(), "pipe|user", "Perm1234!", true);
        UserPoolClient client = openClient(service, pool.getId(), "c", false);
        String refreshToken = (String) ((Map<String, Object>) service.initiateAuth(client.getClientId(),
                "USER_PASSWORD_AUTH", Map.of("USERNAME", "pipe|user", "PASSWORD", "Perm1234!"))
                .get("AuthenticationResult")).get("RefreshToken");

        assertEquals("pipe|user", service.parseRefreshToken(refreshToken)[1]);
        assertNotNull(service.getTokensFromRefreshToken(client.getClientId(), refreshToken).get("AuthenticationResult"));
        assertNotNull(service.initiateAuth(client.getClientId(), "REFRESH_TOKEN_AUTH",
                Map.of("REFRESH_TOKEN", refreshToken)).get("AuthenticationResult"));
        assertEquals(List.of(pool.getId(), "pipe|user", "client-id", "1790000000123", "family-id", "1789999400",
                "openid"), List.of(service.parseRefreshToken(service.buildRefreshToken(pool, "pipe|user", "client-id",
                        1_790_000_000_123L, "family-id", List.of("openid"), 1_789_999_400L))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void getTokensFromRefreshTokenOfACodeGrantKeepsItsScopesAndIssuesAnIdTokenOnlyWithOpenid() throws Exception {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = codeGrantClient(pool);
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");

        for (List<String> granted : List.of(List.of("openid", "email"), List.of("email"))) {
            String refreshToken = (String) service.generateAuthResultForHostedAuth(user, pool, client, null, granted,
                    Instant.now()).get("RefreshToken");

            Map<String, Object> refreshed = (Map<String, Object>) service
                    .getTokensFromRefreshToken(client.getClientId(), refreshToken).get("AuthenticationResult");

            JsonNode accessClaims = MAPPER.readTree(jwtPayload((String) refreshed.get("AccessToken")));
            assertEquals(String.join(" ", granted), accessClaims.path("scope").asString(), "granted " + granted);
            assertEquals(granted.contains("openid"), refreshed.containsKey("IdToken"), "granted " + granted);
            assertNull(refreshed.get("RefreshToken"));
        }
    }

    /** A code grant of a client that allows no scopes has no scope claim and no ID token, nor does its refresh. */
    @Test
    @SuppressWarnings("unchecked")
    void getTokensFromRefreshTokenOfACodeGrantWithoutScopesDoesNotGainTheApiSignInScope() throws Exception {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        String refreshToken = (String) service.generateAuthResultForHostedAuth(user, pool, client, null, List.of(),
                Instant.now()).get("RefreshToken");

        Map<String, Object> refreshed = (Map<String, Object>) service
                .getTokensFromRefreshToken(client.getClientId(), refreshToken).get("AuthenticationResult");

        assertFalse(MAPPER.readTree(jwtPayload((String) refreshed.get("AccessToken"))).has("scope"));
        assertFalse(refreshed.containsKey("IdToken"));
    }

    /** A token minted before refresh tokens carried scopes refreshes as an API sign-in does. */
    @Test
    @SuppressWarnings("unchecked")
    void getTokensFromRefreshTokenWithoutTheScopeFieldIssuesTheApiSignInScopeAndAnIdToken() throws Exception {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);
        String raw = pool.getId() + "|alice|" + client.getClientId() + "|" + System.currentTimeMillis() + "|"
                + UUID.randomUUID();

        Map<String, Object> refreshed = (Map<String, Object>) service
                .getTokensFromRefreshToken(client.getClientId(), signRawRefreshToken(pool, raw))
                .get("AuthenticationResult");

        JsonNode accessClaims = MAPPER.readTree(jwtPayload((String) refreshed.get("AccessToken")));
        assertEquals("aws.cognito.signin.user.admin", accessClaims.path("scope").asString());
        assertNotNull(refreshed.get("IdToken"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void getTokensFromRefreshTokenRefusesATokenIssuedToAnotherClient() {
        UserPool pool = createPoolAndUser();
        UserPoolClient issuedTo = openClient(service, pool.getId(), "issued-to", false);
        UserPoolClient other = openClient(service, pool.getId(), "other", false);
        String refreshToken = (String) ((Map<String, Object>) service.initiateAuth(issuedTo.getClientId(),
                "USER_PASSWORD_AUTH", Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"))
                .get("AuthenticationResult")).get("RefreshToken");

        AwsException exception = assertThrows(AwsException.class, () ->
                service.getTokensFromRefreshToken(other.getClientId(), refreshToken));

        assertEquals("NotAuthorizedException", exception.getErrorCode());
        assertEquals("Refresh Token has different Client", exception.getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void refreshTokenAuthFlowRefusesATokenIssuedToAnotherClient() {
        UserPool pool = createPoolAndUser();
        UserPoolClient issuedTo = openClient(service, pool.getId(), "issued-to", false);
        UserPoolClient other = openClient(service, pool.getId(), "other", false);
        String refreshToken = (String) ((Map<String, Object>) service.initiateAuth(issuedTo.getClientId(),
                "USER_PASSWORD_AUTH", Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"))
                .get("AuthenticationResult")).get("RefreshToken");

        AwsException exception = assertThrows(AwsException.class, () -> service.initiateAuth(other.getClientId(),
                "REFRESH_TOKEN_AUTH", Map.of("REFRESH_TOKEN", refreshToken)));

        assertEquals("NotAuthorizedException", exception.getErrorCode());
        assertEquals("Refresh Token has different Client", exception.getMessage());
    }

    /** A sign-in's tokens are authenticated at the moment its refresh token is issued. */
    @Test
    @SuppressWarnings("unchecked")
    void signInAuthTimeIsTheIssuedAtOfItsRefreshToken() throws Exception {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> auth = (Map<String, Object>) service.initiateAuth(client.getClientId(),
                "USER_PASSWORD_AUTH", Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")).get("AuthenticationResult");

        long issuedAtSeconds = Long.parseLong(service.parseRefreshToken((String) auth.get("RefreshToken"))[3]) / 1000L;
        assertEquals(issuedAtSeconds, MAPPER.readTree(jwtPayload((String) auth.get("AccessToken"))).path("auth_time").asLong());
        assertEquals(issuedAtSeconds, MAPPER.readTree(jwtPayload((String) auth.get("IdToken"))).path("auth_time").asLong());
    }

    /** AWS: a refresh does not authenticate the user again, so the new tokens keep the sign-in's auth_time. */
    @Test
    @SuppressWarnings("unchecked")
    void refreshKeepsTheAuthTimeOfTheSignInOnBothApis() throws Exception {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);
        long issuedAtMillis = System.currentTimeMillis() - 120_000L;
        String refreshToken = signRawRefreshToken(pool,
                pool.getId() + "|alice|" + client.getClientId() + "|" + issuedAtMillis + "|" + UUID.randomUUID());

        for (Map<String, Object> response : List.of(
                service.getTokensFromRefreshToken(client.getClientId(), refreshToken),
                service.initiateAuth(client.getClientId(), "REFRESH_TOKEN_AUTH",
                        Map.of("REFRESH_TOKEN", refreshToken)))) {
            Map<String, Object> refreshed = (Map<String, Object>) response.get("AuthenticationResult");
            for (String token : List.of((String) refreshed.get("AccessToken"), (String) refreshed.get("IdToken"))) {
                JsonNode claims = MAPPER.readTree(jwtPayload(token));
                assertEquals(issuedAtMillis / 1000L, claims.path("auth_time").asLong());
                assertTrue(claims.path("iat").asLong() > claims.path("auth_time").asLong());
            }
        }
    }

    // =========================================================================
    // deleteUserPool cascades groups
    // =========================================================================

    @Test
    void deleteUserPoolCascadesGroups() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.createGroup(pool.getId(), "admins", "Admin group", 1, null);
        service.createGroup(pool.getId(), "editors", "Editor group", 2, null);

        String prefix = pool.getId() + "::";
        assertEquals(2, groupStore.scan(k -> k.startsWith(prefix)).size());

        service.deleteUserPool(pool.getId());

        assertEquals(0, groupStore.scan(k -> k.startsWith(prefix)).size());
    }

    // =========================================================================
    // Issue #433 — AdminEnableUser / AdminDisableUser
    // =========================================================================

    @Test
    void adminDisableUserSetsEnabledFalse() {
        UserPool pool = createPoolAndUser();

        CognitoUser before = service.adminGetUser(pool.getId(), "alice");
        assertTrue(before.isEnabled(), "User should be enabled by default");

        service.adminDisableUser(pool.getId(), "alice");

        CognitoUser after = service.adminGetUser(pool.getId(), "alice");
        assertFalse(after.isEnabled(), "User should be disabled after adminDisableUser");
    }

    @Test
    void adminEnableUserSetsEnabledTrue() {
        UserPool pool = createPoolAndUser();
        service.adminDisableUser(pool.getId(), "alice");

        service.adminEnableUser(pool.getId(), "alice");

        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        assertTrue(user.isEnabled(), "User should be enabled after adminEnableUser");
    }

    @Test
    void disabledUserCannotAuthenticate() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        service.adminDisableUser(pool.getId(), "alice");

        AwsException ex = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertEquals("User is disabled.", ex.getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void reEnabledUserCanAuthenticate() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        service.adminDisableUser(pool.getId(), "alice");
        service.adminEnableUser(pool.getId(), "alice");

        Map<String, Object> result = service.initiateAuth(
                client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!"));
        assertNotNull(((Map<String, Object>) result.get("AuthenticationResult")).get("AccessToken"));
    }

    @Test
    void adminDisableUserNonexistentThrows() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");

        assertThrows(AwsException.class, () ->
                service.adminDisableUser(pool.getId(), "ghost"));
    }

    @Test
    void adminEnableUserNonexistentThrows() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");

        assertThrows(AwsException.class, () ->
                service.adminEnableUser(pool.getId(), "ghost"));
    }

    // =========================================================================
    // CUSTOM_AUTH flow (requires Lambda triggers)
    // =========================================================================

    @Test
    void customAuthInitiateFailsWhenDefineTriggerIsMissing() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());

        AwsException ex = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "CUSTOM_AUTH",
                        Map.of("USERNAME", "alice", "CHALLENGE_NAME", "SRP_A", "SRP_A", "ABCDEF1234567890")));
        assertEquals("InvalidUserPoolConfigurationException", ex.getErrorCode());
    }

    @Test
    void customAuthRejectsWhenNoLambdaTriggersAreConfigured() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());

        AwsException ex = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "CUSTOM_AUTH",
                        Map.of("USERNAME", "alice")));
        assertEquals("InvalidUserPoolConfigurationException", ex.getErrorCode());
    }

    @Test
    void customChallengeWithUnknownSessionThrows() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());

        AwsException ex = assertThrows(AwsException.class, () ->
                service.respondToAuthChallenge(client.getClientId(), "CUSTOM_CHALLENGE",
                        "not-a-real-session", Map.of("USERNAME", "alice", "ANSWER", "x")));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
    }

    // =========================================================================
    // NEW_PASSWORD_REQUIRED — challenge response shape + userAttributes updates
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void newPasswordRequiredChallengeReturnsUserAttributesJson() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "carol",
                Map.of("email", "carol@example.com", "given_name", "Carol"), "TempPass1!");
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "carol", "PASSWORD", "TempPass1!"));

        assertEquals("NEW_PASSWORD_REQUIRED", result.get("ChallengeName"));
        Map<String, String> params = (Map<String, String>) result.get("ChallengeParameters");
        String userAttrsJson = params.get("userAttributes");
        assertNotNull(userAttrsJson);
        assertTrue(userAttrsJson.contains("\"email\":\"carol@example.com\""),
                "userAttributes JSON should include user's email; was: " + userAttrsJson);
        assertTrue(userAttrsJson.contains("\"given_name\":\"Carol\""),
                "userAttributes JSON should include given_name; was: " + userAttrsJson);
    }

    @Test
    @SuppressWarnings("unchecked")
    void newPasswordRequiredAppliesUserAttributeUpdates() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "carol", Map.of("email", "carol@example.com"), "TempPass1!");
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> challengeResp = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "carol", "PASSWORD", "TempPass1!"));
        String session = (String) challengeResp.get("Session");

        Map<String, String> responses = new HashMap<>();
        responses.put("USERNAME", "carol");
        responses.put("NEW_PASSWORD", "Permanent99!");
        responses.put("userAttributes.given_name", "Carolyn");
        responses.put("userAttributes.family_name", "Smith");

        Map<String, Object> tokens = service.respondToAuthChallenge(
                client.getClientId(), "NEW_PASSWORD_REQUIRED", session, responses);
        assertNotNull(((Map<String, Object>) tokens.get("AuthenticationResult")).get("AccessToken"));

        CognitoUser user = service.adminGetUser(pool.getId(), "carol");
        assertEquals("Carolyn", user.getAttributes().get("given_name"));
        assertEquals("Smith", user.getAttributes().get("family_name"));
        assertEquals("CONFIRMED", user.getUserStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"sub", "identities"})
    void newPasswordAnswerWithANonMutableAttributeIsRefusedBeforeThePasswordIsSet(String name) {
        UserPool pool = service.createUserPool(Map.of("PoolName", "NonMutableNewPassword"), "us-east-1");
        service.adminCreateUser(pool.getId(), "heidi", Map.of("email", "heidi@example.com"), "TempPass1!");
        UserPoolClient client = openClient(service, pool.getId(), "sub-answer-client", false);
        Map<String, Object> challenge = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "heidi", "PASSWORD", "TempPass1!"));
        String session = (String) challenge.get("Session");
        Map<String, String> responses = new HashMap<>();
        responses.put("USERNAME", "heidi");
        responses.put("NEW_PASSWORD", "Permanent99!");
        responses.put("userAttributes." + name, "someone-else");

        AwsException error = assertThrows(AwsException.class, () -> service.respondToAuthChallenge(
                client.getClientId(), "NEW_PASSWORD_REQUIRED", session, responses));

        assertEquals("Cannot modify the non-mutable attribute " + name, error.getMessage());
        assertEquals("FORCE_CHANGE_PASSWORD", service.adminGetUser(pool.getId(), "heidi").getUserStatus());

        responses.remove("userAttributes." + name);
        Map<String, Object> tokens = service.respondToAuthChallenge(
                client.getClientId(), "NEW_PASSWORD_REQUIRED", session, responses);
        assertNotNull(((Map<String, Object>) tokens.get("AuthenticationResult")).get("AccessToken"));
    }

    // =========================================================================
    // SECRET_HASH validation
    // =========================================================================

    @Test
    void initiateAuthRejectsMissingSecretHashWhenClientHasSecret() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", true);

        AwsException ex = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice", "PASSWORD", "Perm1234!")));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertEquals("Client " + client.getClientId() + " is configured with secret but SECRET_HASH was not received",
                ex.getMessage());
    }

    @Test
    void initiateAuthRejectsWrongSecretHash() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", true);

        AwsException ex = assertThrows(AwsException.class, () ->
                service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                        Map.of("USERNAME", "alice",
                                "PASSWORD", "Perm1234!",
                                "SECRET_HASH", "wrong-hash")));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertEquals("Unable to verify secret hash for client " + client.getClientId(), ex.getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void initiateAuthAcceptsCorrectSecretHash() throws Exception {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = openClient(service, pool.getId(), "c", true);

        String secretHash = secretHash(client.getClientId(), client.getClientSecret(), "alice");

        Map<String, Object> result = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "alice",
                        "PASSWORD", "Perm1234!",
                        "SECRET_HASH", secretHash));
        Map<String, Object> auth = (Map<String, Object>) result.get("AuthenticationResult");
        assertNotNull(auth);
        assertNotNull(auth.get("AccessToken"));
    }

    /** A user of an identity provider has a username that is not the {@code sub}, whatever the pool signs in with. */
    @ParameterizedTest
    @CsvSource({"UsernameAttributes, true", "AliasAttributes, false"})
    void aFederatedUsersRefreshTakesTheHashOfTheSubWhereNobodySignsInWithAUsername(String emailIn, boolean ofTheSub) {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool", emailIn, List.of("email")), "us-east-1");
        UserPoolClient client = openClient(service, pool.getId(), "c", true);
        IdentityProvider google = service.createIdentityProvider(pool.getId(), "Google", "Google",
                Map.of("client_id", "google-client"), Map.of(), List.of());
        CognitoUser user = service.provisionFederatedUser(pool.getId(), client.getClientId(), google, "subject", null,
                Map.of("email", "dana@example.com"));
        String sub = user.getAttributes().get("sub");
        assertNotEquals(sub, user.getUsername());
        long now = System.currentTimeMillis();
        String token = service.buildRefreshToken(pool, user.getUsername(), client.getClientId(), now, null, null,
                now / 1000);

        AwsRefusals.assertRefused("NotAuthorizedException",
                "Unable to verify secret hash for client " + client.getClientId(),
                () -> refresh(client, token, ofTheSub ? user.getUsername() : sub));
        assertNotNull(refresh(client, token, ofTheSub ? sub : user.getUsername()).get("AuthenticationResult"));
    }

    private Map<String, Object> refresh(UserPoolClient client, String token, String hashedName) {
        return service.initiateAuth(client.getClientId(), "REFRESH_TOKEN_AUTH", Map.of("REFRESH_TOKEN", token,
                "SECRET_HASH", secretHash(client.getClientId(), client.getClientSecret(), hashedName)));
    }

    // =========================================================================
    // AdminRespondToAuthChallenge
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void adminRespondToAuthChallengeNewPasswordRequired() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "bob", Map.of("email", "bob@example.com"), "TempPass1!");
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> challengeResp = service.adminInitiateAuth(
                pool.getId(), client.getClientId(), "ADMIN_USER_PASSWORD_AUTH",
                Map.of("USERNAME", "bob", "PASSWORD", "TempPass1!"), Map.of());
        assertEquals("NEW_PASSWORD_REQUIRED", challengeResp.get("ChallengeName"));
        String session = (String) challengeResp.get("Session");

        Map<String, Object> result = service.adminRespondToAuthChallenge(
                pool.getId(), client.getClientId(), "NEW_PASSWORD_REQUIRED", session,
                Map.of("USERNAME", "bob", "NEW_PASSWORD", "Permanent99!"));
        Map<String, Object> auth = (Map<String, Object>) result.get("AuthenticationResult");
        assertNotNull(auth, "AuthenticationResult should be present");
        assertNotNull(auth.get("AccessToken"));
        assertNotNull(auth.get("IdToken"));
        assertNotNull(auth.get("RefreshToken"));

        CognitoUser user = service.adminGetUser(pool.getId(), "bob");
        assertEquals("CONFIRMED", user.getUserStatus());
    }

    @Test
    void adminRespondToAuthChallengeInvalidPool() {
        UserPool pool1 = service.createUserPool(Map.of("PoolName", "Pool1"), "us-east-1");
        UserPool pool2 = service.createUserPool(Map.of("PoolName", "Pool2"), "us-east-1");
        service.adminCreateUser(pool1.getId(), "alice", Map.of("email", "a@example.com"), "TempPass1!");
        UserPoolClient client = service.createUserPoolClient(
                pool1.getId(), "c", false, false, List.of(), List.of());

        AwsException ex = assertThrows(AwsException.class, () ->
                service.adminRespondToAuthChallenge(
                        pool2.getId(), client.getClientId(), "NEW_PASSWORD_REQUIRED", null,
                        Map.of("USERNAME", "alice", "NEW_PASSWORD", "NewPass1!")));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void adminRespondToAuthChallengeWithUserAttributes() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "TestPool"), "us-east-1");
        service.adminCreateUser(pool.getId(), "carol", Map.of("email", "carol@example.com"), "TempPass1!");
        UserPoolClient client = openClient(service, pool.getId(), "c", false);

        Map<String, Object> challengeResp = service.adminInitiateAuth(
                pool.getId(), client.getClientId(), "ADMIN_USER_PASSWORD_AUTH",
                Map.of("USERNAME", "carol", "PASSWORD", "TempPass1!"), Map.of());
        String session = (String) challengeResp.get("Session");

        Map<String, String> responses = new HashMap<>();
        responses.put("USERNAME", "carol");
        responses.put("NEW_PASSWORD", "Permanent99!");
        responses.put("userAttributes.given_name", "Carolyn");

        Map<String, Object> result = service.adminRespondToAuthChallenge(
                pool.getId(), client.getClientId(), "NEW_PASSWORD_REQUIRED", session, responses);
        assertNotNull(((Map<String, Object>) result.get("AuthenticationResult")).get("AccessToken"));

        CognitoUser user = service.adminGetUser(pool.getId(), "carol");
        assertEquals("Carolyn", user.getAttributes().get("given_name"));
    }

    // =========================================================================
    // Cognito ClientId And Secret overrides
    // =========================================================================

    @ParameterizedTest
    @CsvSource({
            "use-name,basic-client",
            "prepend-to-name:prepended-,prepended-basic-client",
            "append-to-name:-appended,basic-client-appended",
    })
    void createUserPoolWithOverrideForClientIdAndClientSecret(String overrideClientId, String expectedClientId) {
        UserPool pool = service.createUserPool(
                Map.of(
                        "PoolName", "ClientOverridesPool",
                        "UserPoolTags", Map.of(
                                "env", "test",
                                ReservedTags.OVERRIDE_COGNITO_CLIENT_ID_KEY, overrideClientId,
                                ReservedTags.OVERRIDE_COGNITO_CLIENT_SECRET_KEY, "secret")
                ),
                "us-east-1"
        );

        assertEquals("test", pool.getUserPoolTags().get("env"));
        assertFalse(pool.getUserPoolTags().containsKey(ReservedTags.OVERRIDE_COGNITO_CLIENT_ID_KEY));
        assertFalse(pool.getUserPoolTags().containsKey(ReservedTags.OVERRIDE_COGNITO_CLIENT_SECRET_KEY));

        UserPoolClient client = service.createUserPoolClient(
                pool.getId(),
                "basic-client",
                true,
                true,
                List.of(),
                List.of()
        );

        assertEquals("basic-client", client.getClientName());
        assertEquals(expectedClientId, client.getClientId());
        assertEquals("secret", client.getClientSecret());
    }

    @ParameterizedTest
    @CsvSource({
            "prepend-to-name: prepended- ,secret",
            "append-to-name: -appended ,secret",
            "append-to-name:-appended,",
            "something-else,secret"
    })
    void createUserPoolWithInvalidOverrideForClientIdAndClientSecret(String overrideClientId, String secret) {
        Map<String, Object> createUserPool = new HashMap<>();
        Map<String, String> userPoolTags = new HashMap<>();
        userPoolTags.put(ReservedTags.OVERRIDE_COGNITO_CLIENT_ID_KEY, overrideClientId);
        userPoolTags.put(ReservedTags.OVERRIDE_COGNITO_CLIENT_SECRET_KEY, secret);
        createUserPool.put("PoolName", "InvalidOverridesPool");
        createUserPool.put("UserPoolTags", userPoolTags);

        AwsException ex = assertThrows(AwsException.class, () ->
                service.createUserPool(
                        createUserPool,
                        "us-east-1"
                ));
        assertEquals("InvalidParameterException", ex.getErrorCode());

    }

    @Test
    void updateIdentityProviderDoesNotMutateAlreadyReturnedInstances() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "IdpCopyPool"), "us-east-1");
        Map<String, String> details = Map.of(
                "client_id", "before",
                "client_secret", "secret",
                "attributes_request_method", "GET",
                "oidc_issuer", "https://issuer.example.com",
                "authorize_scopes", "openid");
        service.createIdentityProvider(pool.getId(), "CopyOidc", "OIDC", details, null, null);

        IdentityProvider held = service.describeIdentityProvider(pool.getId(), "CopyOidc");

        Map<String, String> updated = new LinkedHashMap<>(details);
        updated.put("client_id", "after");
        service.updateIdentityProvider(pool.getId(), "CopyOidc", updated, null, null);

        assertEquals("before", held.getProviderDetails().get("client_id"),
                "update must write a copy, not mutate the instance the store already handed out");
        assertEquals("after",
                service.describeIdentityProvider(pool.getId(), "CopyOidc").getProviderDetails().get("client_id"));
    }

    // Issue #1654: ConfirmSignUp updates verified attribute
    @Nested
    class ConfirmSignUpVerifiedAttributes {

        private CognitoService svc;

        @BeforeEach
        void setUpVerificationService() {
            svc = createVerificationEnabledService();
        }

        @Test
        void confirmSignUpSetsEmailVerifiedAndDoesNotWritePhoneVerifiedForEmailOnlyUser() {
            String poolName = "EmailVerifyPool";
            String username = "alice@example.com";
            String password = "Passw0rd!";

            UserPool pool = svc.createUserPool(Map.of(
                    "PoolName", poolName,
                    "AutoVerifiedAttributes", List.of("email")
            ), "us-east-1");
            UserPoolClient client = svc.createUserPoolClient(
                    pool.getId(), "c", false, false, List.of(), List.of());

            svc.signUp(client.getClientId(), username, password,
                    Map.of("email", username), Map.of(), Map.of());
            svc.confirmSignUp(client.getClientId(), username, "123456");

            CognitoUser user = svc.adminGetUser(pool.getId(), username);

            assertEquals("CONFIRMED", user.getUserStatus());
            assertEquals("true", user.getAttributes().get("email_verified"),
                    "ConfirmSignUp should set email_verified=true when email is the auto-verified attribute");
            assertFalse(user.getAttributes().containsKey("phone_number_verified"),
                    "ConfirmSignUp should not proactively write phone_number_verified when the user has no phone");
        }

        @Test
        void confirmSignUpSetsPhoneNumberVerifiedAndDoesNotWriteEmailVerifiedForPhoneOnlyUser() {
            String poolName = "PhoneVerifyPool";
            String username = "phone-user";
            String password = "Passw0rd!";
            String phoneNumber = "+491701234567";

            UserPool pool = svc.createUserPool(Map.of(
                    "PoolName", poolName,
                    "AutoVerifiedAttributes", List.of("phone_number")
            ), "us-east-1");
            UserPoolClient client = svc.createUserPoolClient(
                    pool.getId(), "c", false, false, List.of(), List.of());

            svc.signUp(client.getClientId(), username, password,
                    Map.of("phone_number", phoneNumber), Map.of(), Map.of());
            svc.confirmSignUp(client.getClientId(), username, "123456");

            CognitoUser user = svc.adminGetUser(pool.getId(), username);

            assertEquals("CONFIRMED", user.getUserStatus());
            assertEquals("true", user.getAttributes().get("phone_number_verified"),
                    "ConfirmSignUp should set phone_number_verified=true when phone_number is the auto-verified attribute");
            assertFalse(user.getAttributes().containsKey("email_verified"),
                    "ConfirmSignUp should not proactively write email_verified when the user has no email");
        }

        @Test
        void confirmSignUpMarksOnlyPhoneNumberVerifiedWhenBothAutoVerifiedEvenWhenEmailListedFirst() {
            String poolName = "BothVerifyEmailFirstPool";
            String email = "dual-user@example.com";
            String password = "Passw0rd!";
            String phoneNumber = "+491701234567";

            UserPool pool = svc.createUserPool(Map.of(
                    "PoolName", poolName,
                    "AutoVerifiedAttributes", List.of("email", "phone_number")
            ), "us-east-1");
            UserPoolClient client = svc.createUserPoolClient(
                    pool.getId(), "c", false, false, List.of(), List.of());

            svc.signUp(client.getClientId(), email, password,
                    Map.of("email", email, "phone_number", phoneNumber), Map.of(), Map.of());
            svc.confirmSignUp(client.getClientId(), email, "123456");

            CognitoUser user = svc.adminGetUser(pool.getId(), email);

            assertEquals("CONFIRMED", user.getUserStatus());
            assertEquals("true", user.getAttributes().get("phone_number_verified"),
                    "ConfirmSignUp should set phone_number_verified=true when both contacts are auto-verified, regardless of list order");
            assertFalse(user.getAttributes().containsKey("email_verified"),
                    "ConfirmSignUp should not set email_verified when the code was delivered to phone, not email");
        }

        @Test
        void confirmSignUpMarksOnlyPhoneNumberVerifiedWhenBothAutoVerifiedAndPhoneIsFirstDeliveryTarget() {
            String poolName = "BothVerifyPhoneFirstPool";
            String email = "dual-user2@example.com";
            String password = "Passw0rd!";
            String phoneNumber = "+491701234567";

            UserPool pool = svc.createUserPool(Map.of(
                    "PoolName", poolName,
                    "AutoVerifiedAttributes", List.of("phone_number", "email")
            ), "us-east-1");
            UserPoolClient client = svc.createUserPoolClient(
                    pool.getId(), "c", false, false, List.of(), List.of());

            svc.signUp(client.getClientId(), email, password,
                    Map.of("email", email, "phone_number", phoneNumber), Map.of(), Map.of());
            svc.confirmSignUp(client.getClientId(), email, "123456");

            CognitoUser user = svc.adminGetUser(pool.getId(), email);

            assertEquals("CONFIRMED", user.getUserStatus());
            assertEquals("true", user.getAttributes().get("phone_number_verified"),
                    "ConfirmSignUp should set phone_number_verified=true when phone_number is the first auto-verified delivery target");
            assertFalse(user.getAttributes().containsKey("email_verified"),
                    "ConfirmSignUp should not set email_verified when the code was delivered to phone, not email");
        }

        @Test
        void confirmSignUpDoesNotSetVerifiedFlagsWhenPoolHasNoAutoVerifiedAttributes() {
            String poolName = "NoAutoVerifyPool";
            String username = "no-auto-verify@example.com";
            String password = "Passw0rd!";

            UserPool pool = svc.createUserPool(Map.of("PoolName", poolName), "us-east-1");
            UserPoolClient client = svc.createUserPoolClient(
                    pool.getId(), "c", false, false, List.of(), List.of());

            svc.signUp(client.getClientId(), username, password,
                    Map.of("email", username), Map.of(), Map.of());
            svc.confirmSignUp(client.getClientId(), username, "123456");

            CognitoUser user = svc.adminGetUser(pool.getId(), username);

            assertEquals("CONFIRMED", user.getUserStatus());
            assertFalse(user.getAttributes().containsKey("email_verified"),
                    "ConfirmSignUp should not set email_verified when the pool has no auto-verified attributes");
            assertFalse(user.getAttributes().containsKey("phone_number_verified"),
                    "ConfirmSignUp should not set phone_number_verified when the pool has no auto-verified attributes");
        }

        @Test
        void confirmSignUpDoesNotSetVerifiedFlagsWhenVerificationServiceIsAbsent() {
            String poolName = "NoVerificationServicePool";
            String username = "no-verification@example.com";
            String password = "Passw0rd!";

            // The default service from setUp() has verificationCodeService == null.
            UserPool pool = service.createUserPool(Map.of(
                    "PoolName", poolName,
                    "AutoVerifiedAttributes", List.of("email")
            ), "us-east-1");
            UserPoolClient client = service.createUserPoolClient(
                    pool.getId(), "c", false, false, List.of(), List.of());

            service.signUp(client.getClientId(), username, password,
                    Map.of("email", username), Map.of(), Map.of());

            service.confirmSignUp(client.getClientId(), username);

            CognitoUser user = service.adminGetUser(pool.getId(), username);

            assertEquals("CONFIRMED", user.getUserStatus());
            assertFalse(user.getAttributes().containsKey("email_verified"),
                    "ConfirmSignUp should not set email_verified when no verification service is configured");
            assertFalse(user.getAttributes().containsKey("phone_number_verified"),
                    "ConfirmSignUp should not set phone_number_verified when no verification service is configured");
        }

        @Test
        void confirmSignUpDoesNotSetVerifiedFlagsWhenDeliveryTargetIsNull() {
            String poolName = "NullDeliveryTargetPool";
            String username = "email-only@example.com";
            String password = "Passw0rd!";

            UserPool pool = svc.createUserPool(Map.of(
                    "PoolName", poolName,
                    "AutoVerifiedAttributes", List.of("email")
            ), "us-east-1");
            UserPoolClient client = svc.createUserPoolClient(
                    pool.getId(), "c", false, false, List.of(), List.of());

            svc.signUp(client.getClientId(), username, password,
                    Map.of("email", username), Map.of(), Map.of());
            svc.updateUserPool(Map.of(
                    "UserPoolId", pool.getId(),
                    "AutoVerifiedAttributes", List.of("phone_number")
            ), "us-east-1");

            svc.confirmSignUp(client.getClientId(), username, "123456");

            CognitoUser user = svc.adminGetUser(pool.getId(), username);

            assertEquals("CONFIRMED", user.getUserStatus());
            assertFalse(user.getAttributes().containsKey("email_verified"),
                    "ConfirmSignUp should not set email_verified when the user has no matching attribute for the updated auto verified attribute");
            assertFalse(user.getAttributes().containsKey("phone_number_verified"),
                    "ConfirmSignUp should not set phone_number_verified when the delivery target is null");
        }

        private CognitoService createVerificationEnabledService() {
            VerificationCodeService verificationCodeService = inlineMock(VerificationCodeService.class);
            CognitoMessageDispatcher messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
            when(verificationCodeService.issueTo(any(), any(), eq(VerificationCode.Purpose.SIGNUP_CONFIRMATION),
                    any(), any()))
                    .thenReturn("123456");
            return new CognitoService(
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    "http://localhost:4566",
                    regionResolver,
                    null,
                    acmService,
                    verificationCodeService,
                    messageDispatcher,
                    mock(TlsCertificateManager.class)
            );
        }
    }

    // KenkoGeek review, PR #2018: VerifyUserAttribute must require an access token (not an
    // ID token) carrying the aws.cognito.signin.user.admin scope.
    @Nested
    class VerifyUserAttributeAuthorization {

        private CognitoService svc;
        private VerificationCodeService verificationCodeService;
        private UserPool pool;
        private UserPoolClient client;
        private CognitoUser user;

        @BeforeEach
        void setUpVerification() {
            verificationCodeService = inlineMock(VerificationCodeService.class);
            CognitoMessageDispatcher messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
            svc = new CognitoService(
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    "http://localhost:4566",
                    regionResolver,
                    null,
                    acmService,
                    verificationCodeService,
                    messageDispatcher,
                    mock(TlsCertificateManager.class)
            );
            pool = svc.createUserPool(Map.of("PoolName", "ScopeTestPool"), "us-east-1");
            client = svc.createUserPoolClient(pool.getId(), "c", false, false, List.of(), List.of());
            svc.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.com"), "TempPass1!");
            svc.adminSetUserPassword(pool.getId(), "alice", "Perm1234!", true);
            user = svc.adminGetUser(pool.getId(), "alice");
        }

        @Test
        void rejectsIdTokenEvenThoughItSharesTheSameClaims() {
            // ID tokens never carry a scope claim (matching real Cognito), so this must be
            // rejected on token_use alone, before the scope check ever runs.
            String idToken = svc.generateSignedJwt(user, pool, "id", client, null);

            AwsException ex = assertThrows(AwsException.class,
                    () -> svc.verifyUserAttribute(idToken, "email", "123456"));

            assertEquals("NotAuthorizedException", ex.getErrorCode());
            verify(verificationCodeService, never()).consume(any(), any(), any(), any());
        }

        @Test
        void rejectsAccessTokenMissingTheRequiredScope() {
            // Access tokens carry aws.cognito.signin.user.admin by default (generateSignedJwt),
            // so building one that lacks it means explicitly suppressing the default and
            // substituting something else, the way a Pre-Token-Generation V2 Lambda trigger would.
            String accessToken = svc.generateSignedJwt(user, pool, "access", client,
                    new CognitoService.ClaimsOverride(null, null, null, null,
                            List.of("openid"), List.of("aws.cognito.signin.user.admin"),
                            null, null, null));

            AwsException ex = assertThrows(AwsException.class,
                    () -> svc.verifyUserAttribute(accessToken, "email", "123456"));

            assertEquals("NotAuthorizedException", ex.getErrorCode());
            verify(verificationCodeService, never()).consume(any(), any(), any(), any());
        }

        @Test
        void acceptsDefaultAccessTokenSinceItAlreadyCarriesTheRequiredScope() {
            String accessToken = svc.generateSignedJwt(user, pool, "access", client, null);

            svc.verifyUserAttribute(accessToken, "email", "123456");

            verify(verificationCodeService).consume(pool.getId(), user.getUsername(),
                    VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION, "123456");
        }
    }

    // ──────── UsernameAttributes=email: immutable UUID username + mutable email alias ────────

    private UserPool createEmailAliasPool() {
        Map<String, Object> req = new HashMap<>();
        req.put("PoolName", "EmailAliasPool");
        req.put("UsernameAttributes", List.of("email"));
        return service.createUserPool(req, "us-east-1");
    }

    @Nested
    class CaseInsensitiveSignIn {
        private UserPool pool() {
            return service.createUserPool(Map.of("PoolName", "case-insensitive",
                    "UsernameAttributes", List.of("email"),
                    "UsernameConfiguration", Map.of("CaseSensitive", false)), "us-east-1");
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void emailLookupRespectsExplicitCaseSensitivity(boolean caseSensitive) {
            UserPool pool = pool();
            pool.setUsernameConfiguration(Map.of("CaseSensitive", caseSensitive));
            CognitoUser user = service.adminCreateUser(pool.getId(), "Fixture@Example.com", Map.of(), null);
            assertEquals(user.getUsername(), service.adminGetUser(pool.getId(), "Fixture@Example.com").getUsername());
            if (caseSensitive) {
                AwsException error = assertThrows(AwsException.class,
                        () -> service.adminGetUser(pool.getId(), "fixture@example.com"));
                assertEquals("UserNotFoundException", error.getErrorCode());
            } else {
                assertEquals(user.getUsername(), service.adminGetUser(pool.getId(), "fixture@example.com").getUsername());
            }
        }

        @Test
        void omittedCaseSensitivityKeepsExactEmailMatching() {
            UserPool pool = createEmailAliasPool();
            service.adminCreateUser(pool.getId(), "fixture@example.com", Map.of(), null);
            AwsException error = assertThrows(AwsException.class,
                    () -> service.adminGetUser(pool.getId(), "Fixture@Example.com"));
            assertEquals("UserNotFoundException", error.getErrorCode());
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void passwordAndSrpAuthKeepCanonicalIdentity(boolean admin) throws Exception {
            UserPool pool = pool();
            String password = "Valid-password123!";
            CognitoUser user = service.adminCreateUser(pool.getId(), "fixture@example.com", Map.of(), null);
            service.adminSetUserPassword(pool.getId(), user.getUsername(), password, true);
            UserPoolClient client = service.createUserPoolClient(pool.getId(), "client", true, false, List.of(), List.of());
            client.setExplicitAuthFlows(List.of("ALLOW_USER_PASSWORD_AUTH", "ALLOW_ADMIN_USER_PASSWORD_AUTH",
                    "ALLOW_USER_SRP_AUTH"));
            String supplied = "Fixture@Example.com";
            String secretHash = secretHash(client.getClientId(), client.getClientSecret(), supplied);
            Map<String, String> params = Map.of("USERNAME", supplied, "PASSWORD", password, "SECRET_HASH", secretHash);
            Map<String, Object> authenticated = initiateAuth(admin, pool, client, "USER_PASSWORD_AUTH", params);
            Map<?, ?> tokens = (Map<?, ?>) authenticated.get("AuthenticationResult");
            String accessToken = (String) tokens.get("AccessToken");
            JsonNode claims = JacksonConfig.jsonMapper().readTree(Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]));
            assertEquals(user.getUsername(), claims.path("sub").asString());
            assertEquals(user.getUsername(), claims.path("username").asString());

            Map<String, String> srpParams = Map.of("USERNAME", supplied,
                    "SRP_A", CognitoSrpTestClient.publicA(), "SECRET_HASH", secretHash);
            Map<String, Object> started = initiateAuth(admin, pool, client, "USER_SRP_AUTH", srpParams);
            Map<?, ?> challenge = (Map<?, ?>) started.get("ChallengeParameters");
            assertEquals(user.getUsername(), challenge.get("USER_ID_FOR_SRP"));
            Map<String, String> proof = new HashMap<>(CognitoSrpTestClient.proof(
                    pool.getId(), user.getUsername(), password, challenge));
            proof.put("SECRET_HASH", secretHash(client.getClientId(), client.getClientSecret(), user.getUsername()));
            Map<String, Object> completed = respondToChallenge(admin, pool, client, "PASSWORD_VERIFIER", (String) started.get("Session"), proof);
            assertNotNull(completed.get("AuthenticationResult"));
        }

        private Map<String, Object> initiateAuth(boolean admin, UserPool pool, UserPoolClient client,
                                                 String flow, Map<String, String> params) {
            return admin ? service.adminInitiateAuth(pool.getId(), client.getClientId(),
                    "USER_PASSWORD_AUTH".equals(flow) ? "ADMIN_USER_PASSWORD_AUTH" : flow, params)
                    : service.initiateAuth(client.getClientId(), flow, params);
        }

        private Map<String, Object> respondToChallenge(boolean admin, UserPool pool, UserPoolClient client,
                                                      String challenge, String session, Map<String, String> responses) {
            return admin ? service.adminRespondToAuthChallenge(pool.getId(), client.getClientId(),
                    challenge, session, responses)
                    : service.respondToAuthChallenge(client.getClientId(), challenge, session, responses);
        }

        @ParameterizedTest
        @CsvSource({"false,false", "true,false", "false,true", "true,true", "false,default", "true,default"})
        void srpChallengeRespectsUsernameCaseSensitivity(boolean admin, String setting) throws Exception {
            UserPool pool = service.createUserPool(Map.of("PoolName", "classic-srp-case"), "us-east-1");
            if (!"default".equals(setting)) {
                pool.setUsernameConfiguration(Map.of("CaseSensitive", Boolean.parseBoolean(setting)));
            }
            String password = "Valid-password123!";
            CognitoUser user = service.adminCreateUser(pool.getId(), "Fixture", Map.of(), null);
            service.adminSetUserPassword(pool.getId(), user.getUsername(), password, true);
            UserPoolClient client = service.createUserPoolClient(pool.getId(), "client", true, false, List.of(), List.of());
            client.setExplicitAuthFlows(List.of("ALLOW_USER_SRP_AUTH"));
            String supplied = "false".equals(setting) ? "fixture" : user.getUsername();
            Map<String, Object> started = initiateAuth(admin, pool, client, "USER_SRP_AUTH",
                    Map.of("USERNAME", supplied, "SRP_A", CognitoSrpTestClient.publicA(),
                            "SECRET_HASH", secretHash(client.getClientId(), client.getClientSecret(), supplied)));
            Map<?, ?> challenge = (Map<?, ?>) started.get("ChallengeParameters");
            assertEquals("Fixture", challenge.get("USER_ID_FOR_SRP"));
            String session = (String) started.get("Session");
            Map<String, String> proof = new HashMap<>(CognitoSrpTestClient.proof(
                    pool.getId(), user.getUsername(), password, challenge));
            proof.remove("USERNAME");
            assertEquals("InvalidParameterException", assertThrows(AwsException.class,
                    () -> respondToChallenge(admin, pool, client, "PASSWORD_VERIFIER", session, proof)).getErrorCode());
            proof.put("USERNAME", "other");
            proof.put("SECRET_HASH", secretHash(client.getClientId(), client.getClientSecret(), "other"));
            assertEquals("NotAuthorizedException", assertThrows(AwsException.class,
                    () -> respondToChallenge(admin, pool, client, "PASSWORD_VERIFIER", session, proof)).getErrorCode());
            proof.put("USERNAME", "fixture");
            proof.put("SECRET_HASH", secretHash(client.getClientId(), client.getClientSecret(), "fixture"));
            if (!"false".equals(setting)) {
                assertEquals("NotAuthorizedException", assertThrows(AwsException.class,
                        () -> respondToChallenge(admin, pool, client, "PASSWORD_VERIFIER", session, proof)).getErrorCode());
                proof.put("USERNAME", user.getUsername());
                proof.put("SECRET_HASH", secretHash(client.getClientId(), client.getClientSecret(), user.getUsername()));
            }
            Map<?, ?> tokens = (Map<?, ?>) respondToChallenge(admin, pool, client, "PASSWORD_VERIFIER", session, proof).get("AuthenticationResult");
            String accessToken = (String) tokens.get("AccessToken");
            JsonNode claims = JacksonConfig.jsonMapper().readTree(Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]));
            assertEquals("Fixture", claims.path("username").asString());
            assertEquals(user.getAttributes().get("sub"), claims.path("sub").asString());
        }

        @ParameterizedTest
        @CsvSource({"false,false", "true,false", "false,true", "true,true", "false,default", "true,default"})
        void newPasswordChallengeRespectsUsernameCaseSensitivity(boolean admin, String setting) throws Exception {
            UserPool pool = service.createUserPool(Map.of("PoolName", "classic-password-case"), "us-east-1");
            if (!"default".equals(setting)) {
                pool.setUsernameConfiguration(Map.of("CaseSensitive", Boolean.parseBoolean(setting)));
            }
            String temporaryPassword = "Temporary-password123!";
            CognitoUser user = service.adminCreateUser(pool.getId(), "Fixture", Map.of(), temporaryPassword);
            UserPoolClient client = service.createUserPoolClient(pool.getId(), "client", true, false, List.of(), List.of());
            client.setExplicitAuthFlows(List.of("ALLOW_USER_PASSWORD_AUTH", "ALLOW_ADMIN_USER_PASSWORD_AUTH"));
            String supplied = "false".equals(setting) ? "fixture" : user.getUsername();
            Map<String, Object> started = initiateAuth(admin, pool, client, "USER_PASSWORD_AUTH",
                    Map.of("USERNAME", supplied, "PASSWORD", temporaryPassword,
                            "SECRET_HASH", secretHash(client.getClientId(), client.getClientSecret(), supplied)));
            assertEquals("NEW_PASSWORD_REQUIRED", started.get("ChallengeName"));
            String session = (String) started.get("Session");
            String newPassword = "Permanent-password123!";
            Map<String, String> responses = new HashMap<>(Map.of("NEW_PASSWORD", newPassword));
            assertEquals("NotAuthorizedException", assertThrows(AwsException.class,
                    () -> respondToChallenge(admin, pool, client, "NEW_PASSWORD_REQUIRED", session, responses))
                    .getErrorCode());
            responses.put("USERNAME", "other");
            responses.put("SECRET_HASH", secretHash(client.getClientId(), client.getClientSecret(), "other"));
            assertEquals("NotAuthorizedException", assertThrows(AwsException.class,
                    () -> respondToChallenge(admin, pool, client, "NEW_PASSWORD_REQUIRED", session, responses))
                    .getErrorCode());
            responses.put("USERNAME", "fixture");
            responses.put("SECRET_HASH", secretHash(client.getClientId(), client.getClientSecret(), "fixture"));
            if (!"false".equals(setting)) {
                assertEquals("NotAuthorizedException", assertThrows(AwsException.class,
                        () -> respondToChallenge(admin, pool, client, "NEW_PASSWORD_REQUIRED", session, responses))
                        .getErrorCode());
                responses.put("USERNAME", user.getUsername());
                responses.put("SECRET_HASH", secretHash(client.getClientId(), client.getClientSecret(), user.getUsername()));
            }
            Map<?, ?> tokens = (Map<?, ?>) respondToChallenge(admin, pool, client, "NEW_PASSWORD_REQUIRED",
                    session, responses).get("AuthenticationResult");
            assertNotNull(tokens.get("AccessToken"));
            assertEquals("Fixture", service.adminGetUser(pool.getId(), supplied).getUsername());
            assertNotNull(initiateAuth(admin, pool, client, "USER_PASSWORD_AUTH",
                    Map.of("USERNAME", supplied, "PASSWORD", newPassword, "SECRET_HASH",
                            secretHash(client.getClientId(), client.getClientSecret(), supplied)))
                    .get("AuthenticationResult"));
        }

        @Test
        void duplicateEmailCreationAndUpdatesUseTheSameComparison() {
            UserPool pool = pool();
            CognitoUser user = service.adminCreateUser(pool.getId(), "fixture@example.com",
                    Map.of("email_verified", "true"), null);
            AwsException duplicate = assertThrows(AwsException.class,
                    () -> service.adminCreateUser(pool.getId(), "Fixture@Example.com", Map.of(), null));
            assertEquals("UsernameExistsException", duplicate.getErrorCode());
            UserPoolClient client = service.createUserPoolClient(pool.getId(), "client", false, false, List.of(), List.of());
            AwsException signup = assertThrows(AwsException.class, () -> service.signUp(client.getClientId(),
                    "Fixture@Example.com", "Valid-password123!", Map.of(), Map.of(), Map.of()));
            assertEquals("UsernameExistsException", signup.getErrorCode());

            CognitoUser other = service.adminCreateUser(pool.getId(), "other@example.com", Map.of(), null);
            AwsException update = assertThrows(AwsException.class, () -> service.adminUpdateUserAttributes(
                    pool.getId(), other.getUsername(), Map.of("email", "Fixture@Example.com")));
            assertEquals("AliasExistsException", update.getErrorCode());
            service.adminSetUserPassword(pool.getId(), other.getUsername(), "Valid-password123!", true);
            client.setExplicitAuthFlows(List.of("ALLOW_USER_PASSWORD_AUTH"));
            Map<?, ?> tokens = (Map<?, ?>) service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                    Map.of("USERNAME", other.getUsername(), "PASSWORD", "Valid-password123!"))
                    .get("AuthenticationResult");
            AwsException selfUpdate = assertThrows(AwsException.class, () -> service.updateUserAttributes(
                    (String) tokens.get("AccessToken"), Map.of("email", "Fixture@Example.com")));
            assertEquals("AliasExistsException", selfUpdate.getErrorCode());
            service.adminUpdateUserAttributes(pool.getId(), user.getUsername(), Map.of("email", "Changed@Example.com"));
            assertEquals(user.getUsername(), service.adminGetUser(pool.getId(), "changed@example.com").getUsername());
            assertThrows(AwsException.class, () -> service.adminGetUser(pool.getId(), "fixture@example.com"));
            assertEquals(user.getUsername(), service.adminGetUser(pool.getId(), user.getUsername()).getAttributes().get("sub"));
        }

        @Test
        void classicUsernameAndPreferredUsernameAliasRespectTheSetting() {
            UserPool pool = service.createUserPool(Map.of("PoolName", "classic-case-insensitive",
                    "AliasAttributes", List.of("preferred_username"),
                    "UsernameConfiguration", Map.of("CaseSensitive", false)), "us-east-1");
            CognitoUser user = service.adminCreateUser(pool.getId(), "Fixture",
                    Map.of("preferred_username", "Nickname"), null);
            assertEquals(user.getUsername(), service.adminGetUser(pool.getId(), "fixture").getUsername());
            assertEquals(user.getUsername(), service.adminGetUser(pool.getId(), "NICKNAME").getUsername());
            AwsException duplicate = assertThrows(AwsException.class,
                    () -> service.adminCreateUser(pool.getId(), "FIXTURE", Map.of(), null));
            assertEquals("UsernameExistsException", duplicate.getErrorCode());
            UserPoolClient client = service.createUserPoolClient(pool.getId(), "client", false, false, List.of(), List.of());
            AwsException signup = assertThrows(AwsException.class, () -> service.signUp(client.getClientId(),
                    "FIXTURE", "Valid-password123!", Map.of(), Map.of(), Map.of()));
            assertEquals("UsernameExistsException", signup.getErrorCode());
        }
    }

    private static boolean isUuid(String value) {
        try {
            UUID.fromString(value);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Test
    void emailAliasPoolMintsUuidUsernameEqualToSub() {
        UserPool pool = createEmailAliasPool();
        CognitoUser user = service.adminCreateUser(pool.getId(), "ew@gmail.com",
                new HashMap<>(Map.of("email", "ew@gmail.com")), null);

        assertTrue(isUuid(user.getUsername()), "canonical username must be a generated UUID");
        assertEquals(user.getAttributes().get("sub"), user.getUsername(), "username must equal sub");
        assertNotEquals("ew@gmail.com", user.getUsername());
        assertEquals("ew@gmail.com", user.getAttributes().get("email"));
    }

    @Test
    void emailAliasPoolResolvesByUuidAndByEmail() {
        UserPool pool = createEmailAliasPool();
        CognitoUser created = service.adminCreateUser(pool.getId(), "a@b.com",
                new HashMap<>(Map.of("email", "a@b.com")), null);
        String uuid = created.getUsername();

        assertEquals(uuid, service.adminGetUser(pool.getId(), uuid).getUsername());
        assertEquals(uuid, service.adminGetUser(pool.getId(), "a@b.com").getUsername());
    }

    @Test
    void emailAliasPoolListUsersReturnsUuidUsername() {
        UserPool pool = createEmailAliasPool();
        CognitoUser created = service.adminCreateUser(pool.getId(), "list@b.com",
                new HashMap<>(Map.of("email", "list@b.com")), null);

        List<CognitoUser> users = service.listUsers(pool.getId(), null);
        assertEquals(1, users.size());
        assertEquals(created.getUsername(), users.get(0).getUsername());
        assertTrue(isUuid(users.get(0).getUsername()));
    }

    @Test
    void emailAliasPoolRejectsDuplicateEmail() {
        UserPool pool = createEmailAliasPool();
        service.adminCreateUser(pool.getId(), "dup@b.com",
                new HashMap<>(Map.of("email", "dup@b.com")), null);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.adminCreateUser(pool.getId(), "dup@b.com",
                        new HashMap<>(Map.of("email", "dup@b.com")), null));
        assertEquals("UsernameExistsException", ex.getErrorCode());
    }

    @Test
    void emailAliasPoolRejectsNonEmailUsername() {
        UserPool pool = createEmailAliasPool();
        AwsException ex = assertThrows(AwsException.class,
                () -> service.adminCreateUser(pool.getId(), "not-an-email", new HashMap<>(), null));
        assertEquals("InvalidParameterException", ex.getErrorCode());
    }

    @Test
    void emailAliasPoolEmailChangeRebindsSignInAndKeepsSub() {
        UserPool pool = createEmailAliasPool();
        CognitoUser created = service.adminCreateUser(pool.getId(), "old@b.com",
                new HashMap<>(Map.of("email", "old@b.com")), null);
        String uuid = created.getUsername();
        String sub = created.getAttributes().get("sub");

        service.adminUpdateUserAttributes(pool.getId(), uuid, Map.of("email", "new@b.com"));

        assertEquals(uuid, service.adminGetUser(pool.getId(), "new@b.com").getUsername());
        AwsException ex = assertThrows(AwsException.class,
                () -> service.adminGetUser(pool.getId(), "old@b.com"));
        assertEquals("UserNotFoundException", ex.getErrorCode());

        CognitoUser after = service.adminGetUser(pool.getId(), uuid);
        assertEquals(uuid, after.getUsername());
        assertEquals(sub, after.getAttributes().get("sub"));
        assertEquals("new@b.com", after.getAttributes().get("email"));
    }

    @Test
    void emailAliasPoolRejectsEmailChangeToTakenEmail() {
        UserPool pool = createEmailAliasPool();
        service.adminCreateUser(pool.getId(), "taken@b.com",
                new HashMap<>(Map.of("email", "taken@b.com")), null);
        CognitoUser second = service.adminCreateUser(pool.getId(), "mover@b.com",
                new HashMap<>(Map.of("email", "mover@b.com")), null);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.adminUpdateUserAttributes(pool.getId(), second.getUsername(),
                        Map.of("email", "taken@b.com")));
        assertEquals("AliasExistsException", ex.getErrorCode());
    }

    @Test
    void classicPoolKeepsLiteralUsername() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClassicPool"), "us-east-1");
        CognitoUser user = service.adminCreateUser(pool.getId(), "bob",
                new HashMap<>(Map.of("email", "bob@example.com")), null);

        assertEquals("bob", user.getUsername());
        assertNotEquals(user.getAttributes().get("sub"), user.getUsername());
        assertEquals("bob", service.adminGetUser(pool.getId(), "bob").getUsername());
    }

    @Test
    void emailAliasPoolIgnoresCallerSuppliedSub() {
        UserPool pool = createEmailAliasPool();
        CognitoUser user = service.adminCreateUser(pool.getId(), "hijack@b.com",
                new HashMap<>(Map.of("email", "hijack@b.com", "sub", "attacker-controlled")), null);

        assertNotEquals("attacker-controlled", user.getUsername());
        assertNotEquals("attacker-controlled", user.getAttributes().get("sub"));
        assertTrue(isUuid(user.getUsername()));
        assertEquals(user.getUsername(), user.getAttributes().get("sub"));
    }

    @Test
    void emailAliasPoolResendByUuidRefreshesUser() {
        UserPool pool = createEmailAliasPool();
        CognitoUser created = service.adminCreateUser(pool.getId(), "resend@example.com",
                new HashMap<>(Map.of("email", "resend@example.com")), "Temp123!", null);
        String uuid = created.getUsername();
        assertEquals("FORCE_CHANGE_PASSWORD", created.getUserStatus());

        // RESEND addressed by the minted canonical UUID (not a valid email alias) must
        // refresh the invitation, not throw InvalidParameterException.
        CognitoUser resentByUuid = service.adminCreateUser(pool.getId(), uuid,
                new HashMap<>(), null, "RESEND");
        assertEquals(uuid, resentByUuid.getUsername(), "RESEND by UUID must return the same user");

        // RESEND addressed by the email alias must keep working too.
        CognitoUser resentByAlias = service.adminCreateUser(pool.getId(), "resend@example.com",
                new HashMap<>(), null, "RESEND");
        assertEquals(uuid, resentByAlias.getUsername(), "RESEND by alias must return the same user");
    }

    @Test
    void emailAliasPoolRejectsMalformedEmail() {
        UserPool pool = createEmailAliasPool();
        for (String bad : List.of("@", "a@", "notvalid@", "@domain.com")) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> service.adminCreateUser(pool.getId(), bad, new HashMap<>(), null),
                    "malformed email must be rejected: " + bad);
            assertEquals("InvalidParameterException", ex.getErrorCode(),
                    "malformed email must be rejected: " + bad);
        }
    }

    @Test
    void emailAliasPoolMigrationIgnoresLambdaSuppliedSub() {
        UserPool pool = createEmailAliasPool();
        Map<String, String> lambdaAttributes = new HashMap<>(Map.of(
                "email", "migrated@example.com", "sub", "attacker-controlled"));
        service.adminCreateMigratedUser(pool.getId(), "migrated@example.com", "Passw0rd!",
                lambdaAttributes, "CONFIRMED");

        CognitoUser user = service.adminGetUser(pool.getId(), "migrated@example.com");
        assertNotEquals("attacker-controlled", user.getUsername());
        assertNotEquals("attacker-controlled", user.getAttributes().get("sub"));
        assertTrue(isUuid(user.getUsername()), "migrated canonical username must be a generated UUID");
        assertEquals(user.getUsername(), user.getAttributes().get("sub"), "username must equal sub");
        assertEquals("migrated@example.com", user.getAttributes().get("email"));
    }

    @Test
    void selfServiceRejectsForgedAccessTokenClaims() throws Exception {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "self-service-client", false, false, List.of(), List.of());
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        String valid = service.generateSignedJwt(user, pool, "access", client, null, null);
        UserPool otherPool = service.createUserPool(Map.of("PoolName", "OtherPool"), "us-east-1");
        CognitoUser otherUser = service.adminCreateUser(otherPool.getId(), "alice", Map.of(), null);
        UserPoolClient otherClient = service.createUserPoolClient(
                otherPool.getId(), "other-client", false, false, List.of(), List.of());

        String[] parts = valid.split("\\.");
        String unsigned = Base64Url.encode("{\"alg\":\"none\",\"typ\":\"JWT\"}")
                + "." + parts[1] + ".";
        assertInvalidAccessToken(unsigned, "alg=none");
        assertInvalidAccessToken(withClaim(valid, "username", "mallory"), "modified payload");
        assertInvalidAccessToken(withClaim(valid, "iss", service.getIssuer(otherPool.getId())), "wrong user pool");
        String wrongKey = withClaim(service.generateSignedJwt(otherUser, otherPool, "access", otherClient, null, null),
                "iss", service.getIssuer(pool.getId()));
        wrongKey = withClaim(wrongKey, "client_id", client.getClientId());
        assertInvalidAccessToken(wrongKey, "wrong signing key");
        assertInvalidAccessToken(withClaim(valid, "iss", "https://attacker.example/issuer"), "wrong issuer");
        assertInvalidAccessToken(withClaim(valid, "client_id", "not-a-client"), "wrong client");
        assertInvalidAccessToken(withClaim(valid, "token_use", "id"), "wrong token_use");
        assertInvalidAccessToken(withClaim(valid, "exp", 1), "expired token");

        Map<String, Object> claims = MAPPER.readValue(jwtPayload(valid), new TypeReference<>() {});
        String jti = (String) claims.get("jti");
        long now = System.currentTimeMillis();
        revokedTokenStore.put("revoked:" + pool.getId() + ":" + jti,
                new RevokedTokenInfo(jti, "access", user.getUsername(), pool.getId(), now, now / 1000L + 3600));
        assertInvalidAccessToken(valid, "revoked jti");
    }

    @Test
    void everySelfServiceEntryPointRejectsInvalidAccessToken() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "self-service-client", false, false, List.of(), List.of());
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        String signed = service.generateSignedJwt(user, pool, "access", client, null, null);
        String[] parts = signed.split("\\.");
        String invalid = parts[0] + "." + parts[1] + ".tampered";

        assertThrows(AwsException.class, () -> service.getUser(invalid));
        assertThrows(AwsException.class, () -> service.changePassword(invalid, "Perm1234!", "NewPass123!"));
        assertThrows(AwsException.class, () -> service.updateUserAttributes(invalid, Map.of("email", "x@example.com")));
        assertThrows(AwsException.class, () -> service.deleteUserAttributes(invalid, List.of("email")));
        assertThrows(AwsException.class, () -> service.getUserAttributeVerificationCode(invalid, "email"));
        assertThrows(AwsException.class, () -> service.globalSignOut(invalid));
        assertThrows(AwsException.class, () -> service.setUserMFAPreference(invalid,
                new CognitoService.MfaSettingsUpdate(true, false), CognitoService.MfaSettingsUpdate.NONE));
        assertThrows(AwsException.class, () -> service.getUserAuthFactors(invalid));
    }

    @Test
    void getUserAuthFactors_userWithoutPassword_omitsPasswordFactor() {
        // AdminCreateUser leaves a user without a password only where passwordless sign-in is offered.
        UserPool pool = service.createUserPool(Map.of("PoolName", "PasswordlessPool",
                "Policies", Map.of("SignInPolicy", Map.of("AllowedFirstAuthFactors", List.of("PASSWORD", "EMAIL_OTP")))),
                "us-east-1");
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());
        CognitoUser user = service.adminCreateUser(pool.getId(), "bob",
                Map.of("email", "bob@example.com", "email_verified", "true"), null);
        String accessToken = service.generateSignedJwt(user, pool, "access", client, null, null);

        Map<String, Object> result = service.getUserAuthFactors(accessToken);

        assertEquals("bob", result.get("Username"));
        assertEquals(List.of("EMAIL_OTP"), result.get("ConfiguredUserAuthFactors"),
                "a verified email is a factor whether or not Floci's code delivery is wired");
    }

    @Test
    void getUserAuthFactors_userWithNoFactors_returnsOnlyUsername() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "NoFactorPool",
                "Policies", Map.of("SignInPolicy", Map.of("AllowedFirstAuthFactors", List.of("PASSWORD", "EMAIL_OTP")))),
                "us-east-1");
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());
        CognitoUser user = service.adminCreateUser(pool.getId(), "carol",
                Map.of("email", "carol@example.com"), null);
        String accessToken = service.generateSignedJwt(user, pool, "access", client, null, null);

        assertEquals(Map.of("Username", "carol"), service.getUserAuthFactors(accessToken));
    }

    @Test
    void getUserAuthFactors_accessTokenWithoutAdminScope_isRejected() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        String accessToken = service.generateSignedJwt(user, pool, "access", client,
                new CognitoService.ClaimsOverride(null, null, null, null,
                        List.of("openid", "email"), List.of("aws.cognito.signin.user.admin"),
                        null, null, null));

        AwsException ex = assertThrows(AwsException.class, () -> service.getUserAuthFactors(accessToken));

        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertEquals("Access Token does not have required scopes", ex.getMessage());
    }

    @Test
    void getUserAuthFactors_accessTokenWithNoScopeClaim_isRejected() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        String accessToken = service.generateSignedJwt(user, pool, "access", client,
                new CognitoService.ClaimsOverride(null, null, null, List.of("scope"),
                        null, null, null, null, null));

        AwsException ex = assertThrows(AwsException.class, () -> service.getUserAuthFactors(accessToken));

        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertEquals("Access Token does not have required scopes", ex.getMessage());
    }

    @Test
    void deleteUser_accessTokenWithoutAdminScope_isRejectedAndKeepsTheUser() {
        UserPool pool = createPoolAndUser();
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());
        CognitoUser user = service.adminGetUser(pool.getId(), "alice");
        String accessToken = service.generateSignedJwt(user, pool, "access", client,
                new CognitoService.ClaimsOverride(null, null, null, null,
                        List.of("openid", "email"), List.of("aws.cognito.signin.user.admin"),
                        null, null, null));

        AwsException ex = assertThrows(AwsException.class, () -> service.deleteUser(accessToken));

        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertEquals("Access Token does not have required scopes", ex.getMessage());
        assertEquals("alice", service.adminGetUser(pool.getId(), "alice").getUsername());
    }

    private void assertInvalidAccessToken(String token, String reason) {
        AwsException failure = assertThrows(AwsException.class, () -> service.getUser(token), reason);
        assertEquals("NotAuthorizedException", failure.getErrorCode(), reason);
    }

    private static String withClaim(String token, String name, Object value) throws Exception {
        String[] parts = token.split("\\.");
        Map<String, Object> claims = MAPPER.readValue(jwtPayload(token), new TypeReference<>() {});
        claims.put(name, value);
        String payload = Base64Url.encode(MAPPER.writeValueAsBytes(claims));
        return parts[0] + "." + payload + "." + parts[2];
    }

    @Test
    void phoneAliasPoolTokenDoesNotLeakUuidAsEmailClaim() {
        UserPool pool = service.createUserPool(
                Map.of("PoolName", "PhonePool", "UsernameAttributes", List.of("phone_number")),
                "us-east-1");
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());
        CognitoUser user = service.adminCreateUser(pool.getId(), "+15551234567",
                new HashMap<>(Map.of("phone_number", "+15551234567")), null);

        String idToken = service.generateSignedJwt(user, pool, "id", client, null, null);
        String segment = idToken.split("\\.")[1];
        int pad = (4 - segment.length() % 4) % 4;
        segment += "=".repeat(pad);
        String payload = new String(Base64.getUrlDecoder().decode(segment), StandardCharsets.UTF_8);

        assertTrue(payload.contains("\"sub\":\"" + user.getUsername() + "\""));
        assertFalse(payload.contains("\"email\""),
                "no email claim must be emitted for a user without an email attribute: " + payload);
    }

    @Test
    void accessAndIdTokensSplitClaimsLikeAws() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ClaimsPool"), "us-east-1");
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());
        CognitoUser user = service.adminCreateUser(pool.getId(), "claims@example.com",
                new HashMap<>(Map.of("email", "claims@example.com", "email_verified", "true")), null);

        String access = jwtPayload(service.generateSignedJwt(user, pool, "access", client, null, null));
        String id = jwtPayload(service.generateSignedJwt(user, pool, "id", client, null, null));

        // Access token: `username` + reserved scope; no user attributes, no cognito:username.
        assertTrue(access.contains("\"username\":\"" + user.getUsername() + "\""));
        assertTrue(access.contains("\"scope\":\"aws.cognito.signin.user.admin\""));
        assertFalse(access.contains("\"email\""), "access token must not carry email: " + access);
        assertFalse(access.contains("\"cognito:username\""),
                "access token must not carry cognito:username: " + access);

        // ID token: `cognito:username` + email; no bare `username`.
        assertTrue(id.contains("\"cognito:username\":\"" + user.getUsername() + "\""));
        assertTrue(id.contains("\"email\":\"claims@example.com\""));
        assertFalse(id.contains("\"username\""), "id token must not carry a bare username claim: " + id);
    }

    @Test
    void emailAliasPoolVerifiedDuplicateWithVerifiedFlagThrowsUsernameExists() {
        UserPool pool = createEmailAliasPool();
        service.adminCreateUser(pool.getId(), "dupe@b.com",
                new HashMap<>(Map.of("email", "dupe@b.com", "email_verified", "true")), null);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.adminCreateUser(pool.getId(), "dupe@b.com",
                        new HashMap<>(Map.of("email", "dupe@b.com", "email_verified", "true")), null));
        assertEquals("UsernameExistsException", ex.getErrorCode());
        assertEquals("User account already exists", ex.getMessage());
    }

    @Test
    void emailAliasPoolVerifiedDuplicateWithoutVerifiedFlagThrowsUsernameExists() {
        UserPool pool = createEmailAliasPool();
        service.adminCreateUser(pool.getId(), "owner@b.com",
                new HashMap<>(Map.of("email", "owner@b.com", "email_verified", "true")), null);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.adminCreateUser(pool.getId(), "owner@b.com",
                        new HashMap<>(Map.of("email", "owner@b.com")), null));
        assertEquals("UsernameExistsException", ex.getErrorCode());
    }

    @Test
    void emailAliasPoolForceAliasCreationDoesNotTakeAVerifiedUsername() {
        UserPool pool = createEmailAliasPool();
        CognitoUser first = service.adminCreateUser(pool.getId(), "move@b.com",
                new HashMap<>(Map.of("email", "move@b.com", "email_verified", "true")), null);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.adminCreateUser(pool.getId(), "move@b.com",
                        new HashMap<>(Map.of("email", "move@b.com", "email_verified", "true")), null, null, true));
        assertEquals("UsernameExistsException", ex.getErrorCode());

        List<CognitoUser> users = service.listUsers(pool.getId(), null);
        assertEquals(1, users.size());
        assertEquals(first.getUsername(), users.get(0).getUsername());
        assertEquals("move@b.com", users.get(0).getAttributes().get("email"));
        assertEquals("true", users.get(0).getAttributes().get("email_verified"));
    }

    @Test
    void emailAliasPoolUnverifiedDuplicateWithVerifiedFlagThrowsUsernameExists() {
        UserPool pool = createEmailAliasPool();
        service.adminCreateUser(pool.getId(), "unv@b.com",
                new HashMap<>(Map.of("email", "unv@b.com")), null);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.adminCreateUser(pool.getId(), "unv@b.com",
                        new HashMap<>(Map.of("email", "unv@b.com", "email_verified", "true")), null));
        assertEquals("UsernameExistsException", ex.getErrorCode());
    }

    @Test
    void emailAliasPoolUnverifiedDuplicateWithoutVerifiedFlagThrowsUsernameExists() {
        UserPool pool = createEmailAliasPool();
        service.adminCreateUser(pool.getId(), "unv@b.com",
                new HashMap<>(Map.of("email", "unv@b.com")), null);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.adminCreateUser(pool.getId(), "unv@b.com",
                        new HashMap<>(Map.of("email", "unv@b.com")), null));
        assertEquals("UsernameExistsException", ex.getErrorCode());
    }

    @Test
    void idTokenFiltersAttributesByReadAttributes() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "ReadAttrPool"), "us-east-1");
        UserPoolClient client = service.createUserPoolClient(
                pool.getId(), "c", false, false, List.of(), List.of());
        client.setReadAttributes(List.of("email")); // readable: email only, not name
        CognitoUser user = service.adminCreateUser(pool.getId(), "reader@example.com",
                new HashMap<>(Map.of("email", "reader@example.com", "name", "Ada Lovelace")), null);

        String id = jwtPayload(service.generateSignedJwt(user, pool, "id", client, null, null));
        assertTrue(id.contains("\"email\":\"reader@example.com\""), "readable attribute present: " + id);
        assertFalse(id.contains("\"name\""), "non-readable attribute must be filtered out: " + id);
    }
    @Test
    void adminSetUserMFAPreferenceUpdatesEmailMfaSettings() {
        UserPool pool = createPoolAndUser();

        service.adminSetUserMFAPreference(pool.getId(), "alice",
                new CognitoService.MfaSettingsUpdate(true, true), CognitoService.MfaSettingsUpdate.NONE);

        CognitoUser user = service.adminGetUser(pool.getId(), "alice");

        assertNotNull(user.getEmailMfaSettings());
        assertTrue(user.getEmailMfaSettings().isEnabled());
        assertTrue(user.getEmailMfaSettings().isPreferredMfa());
    }

    @Test
    void adminSetUserMFAPreferenceDoesNotMutateOnInvalidUpdate() {
        UserPool pool = createPoolAndUser();

        service.adminSetUserMFAPreference(pool.getId(), "alice",
                new CognitoService.MfaSettingsUpdate(true, true), CognitoService.MfaSettingsUpdate.NONE);

        assertThrows(AwsException.class, () ->
                service.adminSetUserMFAPreference(pool.getId(), "alice",
                        new CognitoService.MfaSettingsUpdate(false, true), CognitoService.MfaSettingsUpdate.NONE));

        CognitoUser user = service.adminGetUser(pool.getId(), "alice");

        assertTrue(user.getEmailMfaSettings().isEnabled());
        assertTrue(user.getEmailMfaSettings().isPreferredMfa());
    }
    @Test
    void adminSetUserMFAPreferenceDisablingEmailMfaClearsPreferredMfa() {
        UserPool pool = createPoolAndUser();

        service.adminSetUserMFAPreference(pool.getId(), "alice",
                new CognitoService.MfaSettingsUpdate(true, true), CognitoService.MfaSettingsUpdate.NONE);

        service.adminSetUserMFAPreference(pool.getId(), "alice",
                new CognitoService.MfaSettingsUpdate(false, null), CognitoService.MfaSettingsUpdate.NONE);

        CognitoUser user = service.adminGetUser(pool.getId(), "alice");

        assertFalse(user.getEmailMfaSettings().isEnabled());
        assertFalse(user.getEmailMfaSettings().isPreferredMfa());
   }
    // ──────────────────────────── User Pool Domains ────────────────────────────

    private static final String CERTIFICATE_ARN =
            "arn:aws:acm:us-east-1:000000000000:certificate/11111111-2222-3333-4444-555555555555";
    private static final String RENEWED_CERTIFICATE_ARN =
            "arn:aws:acm:us-east-1:000000000000:certificate/99999999-2222-3333-4444-555555555555";

    private UserPool createPoolWithCustomDomain(String domain) {
        UserPool pool = service.createUserPool(Map.of("PoolName", "DomainPool"), "us-east-1");
        service.createUserPoolDomain(domain, pool.getId(), Map.of("CertificateArn", CERTIFICATE_ARN), 1);
        return pool;
    }

    @Test
    void findDomainNamesForPoolIncludesOwnedLegacyDomainRecords() {
        InMemoryStorage<String, UserPoolDomain> legacyStore = new InMemoryStorage<>();
        UserPoolDomain legacyDomain = new UserPoolDomain();
        legacyDomain.setDomain("legacy-prefix");
        legacyDomain.setUserPoolId("pool-id");
        legacyDomain.setAwsAccountId("000000000000");
        legacyStore.put("legacy-prefix", legacyDomain);
        UserPoolDomain otherAccountDomain = new UserPoolDomain();
        otherAccountDomain.setDomain("other-prefix");
        otherAccountDomain.setUserPoolId("pool-id");
        otherAccountDomain.setAwsAccountId("111111111111");
        legacyStore.put("other-prefix", otherAccountDomain);

        CognitoService legacyService = new CognitoService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new AccountAwareStorageBackend<>(legacyStore, null, "000000000000"), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                "http://localhost:4566", "cloudfront.net", regionResolver, null, acmService,
                null, null, null);

        CognitoService.UserPoolDomainNames domainNames = legacyService.findDomainNamesForPool("pool-id");

        assertEquals("legacy-prefix", domainNames.domain());
        assertNull(domainNames.customDomain());
    }

    private static final String AWS_CERTIFICATE_MESSAGE = "The specified SSL certificate doesn't exist, "
            + "isn't in us-east-1 region, isn't valid, or doesn't include a valid certificate chain.";

    /** The ARN a domain registers on its certificate: the CloudFront distribution serving it. */
    private String consumerArn(String domain) {
        String distribution = service.describeUserPoolDomain(domain).getCloudFrontDistribution();
        return "arn:aws:cloudfront::000000000000:distribution/"
                + distribution.substring(0, distribution.indexOf('.')).toUpperCase(Locale.ROOT);
    }

    @Test
    void createUserPoolDomainRejectsACertificateAcmDoesNotKnow() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "DomainPool"), "us-east-1");
        when(acmService.describeCertificate(CERTIFICATE_ARN, "us-east-1")).thenThrow(
                new AwsException("ResourceNotFoundException", "The certificate " + CERTIFICATE_ARN + " does not exist.", 404));

        AwsException failure = assertThrows(AwsException.class, () -> service.createUserPoolDomain(
                "auth.example.com", pool.getId(), Map.of("CertificateArn", CERTIFICATE_ARN), null));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        assertEquals(AWS_CERTIFICATE_MESSAGE, failure.getMessage());
        assertThrows(AwsException.class, () -> service.describeUserPoolDomain("auth.example.com"));
        verify(acmService, never()).addInUseBy(any(), any(), any());
    }

    @Test
    void createUserPoolDomainRejectsACertificateOutsideUsEast1() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "DomainPool"), "us-east-1");
        String elsewhere = "arn:aws:acm:eu-west-1:000000000000:certificate/11111111-2222-3333-4444-555555555555";

        AwsException failure = assertThrows(AwsException.class, () -> service.createUserPoolDomain(
                "auth.example.com", pool.getId(), Map.of("CertificateArn", elsewhere), null));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        assertEquals(AWS_CERTIFICATE_MESSAGE, failure.getMessage());
        verify(acmService, never()).describeCertificate(any(), any());
    }

    @Test
    void createUserPoolDomainRejectsACertificateThatIsNotIssued() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "DomainPool"), "us-east-1");
        Certificate pending = CognitoCertificateStubs.issuedCertificate(CERTIFICATE_ARN);
        pending.setStatus(CertificateStatus.PENDING_VALIDATION);
        when(acmService.describeCertificate(CERTIFICATE_ARN, "us-east-1")).thenReturn(pending);

        AwsException failure = assertThrows(AwsException.class, () -> service.createUserPoolDomain(
                "auth.example.com", pool.getId(), Map.of("CertificateArn", CERTIFICATE_ARN), null));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        assertEquals(AWS_CERTIFICATE_MESSAGE, failure.getMessage());
    }

    @Test
    void createUserPoolDomainRejectsAnAcmArnThatIsNotACertificate() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "DomainPool"), "us-east-1");
        String notACertificate = "arn:aws:acm:us-east-1:000000000000:certificate-authority/11111111-2222-3333-4444-555555555555";

        AwsException failure = assertThrows(AwsException.class, () -> service.createUserPoolDomain(
                "auth.example.com", pool.getId(), Map.of("CertificateArn", notACertificate), null));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        assertEquals(AWS_CERTIFICATE_MESSAGE, failure.getMessage());
        verify(acmService, never()).describeCertificate(any(), any());
    }

    @Test
    void createUserPoolDomainRejectsAMalformedCertificateArn() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "DomainPool"), "us-east-1");

        AwsException failure = assertThrows(AwsException.class, () -> service.createUserPoolDomain(
                "auth.example.com", pool.getId(), Map.of("CertificateArn", "not-an-arn"), null));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        verify(acmService, never()).describeCertificate(any(), any());
    }

    @Test
    void createUserPoolDomainStoresNothingWhenTheCertificateVanishesBeforeRegistration() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "DomainPool"), "us-east-1");
        doThrow(new AwsException("ResourceNotFoundException", "gone", 404))
                .when(acmService).addInUseBy(eq(CERTIFICATE_ARN), any(), eq("us-east-1"));

        AwsException failure = assertThrows(AwsException.class, () -> service.createUserPoolDomain(
                "auth.example.com", pool.getId(), Map.of("CertificateArn", CERTIFICATE_ARN), null));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        assertEquals(AWS_CERTIFICATE_MESSAGE, failure.getMessage());
        assertThrows(AwsException.class, () -> service.describeUserPoolDomain("auth.example.com"));
    }

    @Test
    void updateUserPoolDomainKeepsTheCurrentCertificateWhenTheNewOneVanishesBeforeRegistration() {
        UserPool pool = createPoolWithCustomDomain("auth.example.com");
        doThrow(new AwsException("ResourceNotFoundException", "gone", 404))
                .when(acmService).addInUseBy(eq(RENEWED_CERTIFICATE_ARN), any(), eq("us-east-1"));

        AwsException failure = assertThrows(AwsException.class, () -> service.updateUserPoolDomain(
                "auth.example.com", pool.getId(), Map.of("CertificateArn", RENEWED_CERTIFICATE_ARN), 2));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        UserPoolDomain stored = service.describeUserPoolDomain("auth.example.com");
        assertEquals(CERTIFICATE_ARN, stored.getCertificateArn());
        assertEquals(1, stored.getManagedLoginVersion());
        verify(acmService, never()).removeInUseBy(any(), any(), any());
    }

    @Test
    void createUserPoolDomainRegistersTheDomainAsACertificateConsumer() {
        createPoolWithCustomDomain("auth.example.com");

        verify(acmService).addInUseBy(CERTIFICATE_ARN, consumerArn("auth.example.com"), "us-east-1");
    }

    @Test
    void updateUserPoolDomainMovesTheRegistrationToTheNewCertificate() {
        UserPool pool = createPoolWithCustomDomain("auth.example.com");
        String consumer = consumerArn("auth.example.com");

        service.updateUserPoolDomain("auth.example.com", pool.getId(),
                Map.of("CertificateArn", RENEWED_CERTIFICATE_ARN), null);

        verify(acmService).removeInUseBy(CERTIFICATE_ARN, consumer, "us-east-1");
        verify(acmService).addInUseBy(RENEWED_CERTIFICATE_ARN, consumer, "us-east-1");
    }

    @Test
    void updateUserPoolDomainWithTheSameCertificateKeepsTheRegistration() {
        UserPool pool = createPoolWithCustomDomain("auth.example.com");

        service.updateUserPoolDomain("auth.example.com", pool.getId(),
                Map.of("CertificateArn", CERTIFICATE_ARN), 2);

        verify(acmService, never()).removeInUseBy(any(), any(), any());
        verify(acmService, times(1)).addInUseBy(any(), any(), any());
    }

    @Test
    void updateUserPoolDomainRejectsAnUnknownCertificateAndKeepsTheCurrentOne() {
        UserPool pool = createPoolWithCustomDomain("auth.example.com");
        when(acmService.describeCertificate(RENEWED_CERTIFICATE_ARN, "us-east-1")).thenThrow(
                new AwsException("ResourceNotFoundException", "does not exist", 404));

        AwsException failure = assertThrows(AwsException.class, () -> service.updateUserPoolDomain(
                "auth.example.com", pool.getId(), Map.of("CertificateArn", RENEWED_CERTIFICATE_ARN), null));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        assertEquals(CERTIFICATE_ARN, service.describeUserPoolDomain("auth.example.com").getCertificateArn());
        verify(acmService, never()).removeInUseBy(any(), any(), any());
    }

    @Test
    void findCustomDomainMatchesOnlyCustomDomains() {
        String poolId = createPoolWithCustomDomain("auth.teos.localhost.floci.io").getId();
        service.createUserPoolDomain("teos-prefix", poolId, null, null);

        assertEquals(poolId, service.findCustomDomain("auth.teos.localhost.floci.io").orElseThrow().getUserPoolId());
        assertEquals(poolId, service.findCustomDomain("AUTH.teos.localhost.floci.io").orElseThrow().getUserPoolId());
        assertTrue(service.findCustomDomain("teos-prefix").isEmpty());
        assertTrue(service.findCustomDomain("nobody.localhost.floci.io").isEmpty());
        assertTrue(service.findCustomDomain(null).isEmpty());
        assertEquals("auth.teos.localhost.floci.io",
                service.findCustomDomainForPool(poolId).orElseThrow().getDomain());
    }

    /** The uniqueness check and the write are one step, so a burst of creates leaves one owner. */
    @Test
    void concurrentCreatesOfTheSameDomainLetExactlyOneWin() throws Exception {
        int threads = 16;
        List<String> pools = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            pools.add(service.createUserPool(Map.of("PoolName", "race-" + i), "us-east-1").getId());
        }
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> outcomes = new ArrayList<>();
            for (String poolId : pools) {
                outcomes.add(executor.submit(() -> {
                    start.await();
                    try {
                        service.createUserPoolDomain("auth.race.localhost.floci.io", poolId,
                                Map.of("CertificateArn", CERTIFICATE_ARN), null);
                        return true;
                    } catch (AwsException e) {
                        assertEquals("InvalidParameterException", e.getErrorCode());
                        return false;
                    }
                }));
            }
            start.countDown();
            int winners = 0;
            for (Future<Boolean> outcome : outcomes) {
                if (outcome.get(10, TimeUnit.SECONDS)) {
                    winners++;
                }
            }
            assertEquals(1, winners);
            verify(acmService, times(1)).addInUseBy(eq(CERTIFICATE_ARN), any(), eq("us-east-1"));
        } finally {
            executor.shutdownNow();
        }
    }

    /** Two accounts holding the same name can only come from data persisted before names were global. */
    @Test
    void ambiguousCustomDomainIsNotRouted() {
        InMemoryStorage<String, UserPoolDomain> domains = new InMemoryStorage<>();
        domains.put("111111111111/auth.dup.localhost.floci.io", customDomain("auth.dup.localhost.floci.io", "us-east-1_a"));
        domains.put("222222222222/auth.dup.localhost.floci.io", customDomain("auth.dup.localhost.floci.io", "us-east-1_b"));
        CognitoService ambiguous = new CognitoService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), domains, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), "http://localhost:4566", regionResolver, null,
                acmService, null, null, mock(TlsCertificateManager.class));

        assertTrue(ambiguous.findCustomDomain("auth.dup.localhost.floci.io").isEmpty());
    }

    private static UserPoolDomain customDomain(String name, String poolId) {
        UserPoolDomain domain = new UserPoolDomain();
        domain.setDomain(name);
        domain.setUserPoolId(poolId);
        domain.setCertificateArn(CERTIFICATE_ARN);
        return domain;
    }

    @Test
    void findCustomDomainForPoolIgnoresPrefixDomainsAndOtherPools() {
        String prefixOnly = service.createUserPool(Map.of("PoolName", "prefix-only"), "us-east-1").getId();
        service.createUserPoolDomain("prefix-only", prefixOnly, null, null);
        createPoolWithCustomDomain("auth.other.localhost.floci.io");

        assertTrue(service.findCustomDomainForPool(prefixOnly).isEmpty());
    }

    @Test
    void clientCredentialsTokenIsRefusedWhenTheClientBelongsToAnotherPool() {
        String poolA = service.createUserPool(Map.of("PoolName", "pool-a"), "us-east-1").getId();
        String poolB = service.createUserPool(Map.of("PoolName", "pool-b"), "us-east-1").getId();
        ResourceServerScope read = new ResourceServerScope();
        read.setScopeName("read");
        service.createResourceServer(poolB, "notes", "Notes", List.of(read));
        UserPoolClient clientB = service.createUserPoolClient(poolB, "b", true, true,
                List.of("client_credentials"), List.of("notes/read"));

        AwsException failure = assertThrows(AwsException.class, () -> service.issueClientCredentialsToken(
                clientB.getClientId(), clientB.getClientSecret(), null, poolA));
        assertEquals("ResourceNotFoundException", failure.getErrorCode());

        assertNotNull(service.issueClientCredentialsToken(clientB.getClientId(), clientB.getClientSecret(), null, poolB)
                .get("access_token"));
        assertNotNull(service.issueClientCredentialsToken(clientB.getClientId(), clientB.getClientSecret(), null, null)
                .get("access_token"));
    }

    /** The pool check precedes the secret check, so a wrong domain never reveals whether a secret is right. */
    @Test
    void poolScopeIsCheckedBeforeTheClientSecret() {
        String poolA = service.createUserPool(Map.of("PoolName", "pool-a"), "us-east-1").getId();
        String poolB = service.createUserPool(Map.of("PoolName", "pool-b"), "us-east-1").getId();
        UserPoolClient clientB = service.createUserPoolClient(poolB, "b", true, true,
                List.of("client_credentials"), List.of("openid"));

        AwsException wrongPool = assertThrows(AwsException.class, () -> service.issueClientCredentialsToken(
                clientB.getClientId(), "wrong-secret", null, poolA));
        assertEquals("ResourceNotFoundException", wrongPool.getErrorCode());

        AwsException rightPool = assertThrows(AwsException.class, () -> service.issueClientCredentialsToken(
                clientB.getClientId(), "wrong-secret", null, poolB));
        assertNotEquals("ResourceNotFoundException", rightPool.getErrorCode());
    }

    @Test
    void endpointsUseTheCustomDomainWhenThePoolHasOne() {
        String withDomain = createPoolWithCustomDomain("auth2.teos.localhost.floci.io").getId();
        String without = service.createUserPool(Map.of("PoolName", "without-domain"), "us-east-1").getId();
        service.createUserPoolDomain("prefix-only", without, null, null);

        assertEquals("https://auth2.teos.localhost.floci.io/oauth2/token", service.getTokenEndpoint(withDomain));
        assertEquals("https://auth2.teos.localhost.floci.io/oauth2/userInfo", service.getUserInfoEndpoint(withDomain));
        assertEquals("http://localhost:4566/cognito-idp/oauth2/token", service.getTokenEndpoint(without));
        assertEquals("http://localhost:4566/cognito-idp/oauth2/userInfo", service.getUserInfoEndpoint(without));
    }

    @Test
    void deleteUserPoolDomainReleasesTheCertificate() {
        UserPool pool = createPoolWithCustomDomain("auth.example.com");
        String consumer = consumerArn("auth.example.com");

        service.deleteUserPoolDomain("auth.example.com", pool.getId());

        verify(acmService).removeInUseBy(CERTIFICATE_ARN, consumer, "us-east-1");
    }

    @Test
    void updateUserPoolDomainReplacesTheCertificateAndKeepsTheCloudFrontDistribution() {
        UserPool pool = createPoolWithCustomDomain("auth.example.com");
        String cloudFront = service.describeUserPoolDomain("auth.example.com").getCloudFrontDistribution();

        UserPoolDomain updated = service.updateUserPoolDomain("auth.example.com", pool.getId(),
                Map.of("CertificateArn", RENEWED_CERTIFICATE_ARN), 2);

        assertEquals(RENEWED_CERTIFICATE_ARN, updated.getCertificateArn());
        assertEquals(cloudFront, updated.getCloudFrontDistribution());
        assertEquals(2, updated.getManagedLoginVersion());
        UserPoolDomain stored = service.describeUserPoolDomain("auth.example.com");
        assertEquals(RENEWED_CERTIFICATE_ARN, stored.getCertificateArn());
        assertEquals(2, stored.getManagedLoginVersion());
    }

    @Test
    void updateUserPoolDomainLeavesOmittedSettingsUnchanged() {
        UserPool pool = createPoolWithCustomDomain("auth.example.com");

        service.updateUserPoolDomain("auth.example.com", pool.getId(), null, null);

        UserPoolDomain stored = service.describeUserPoolDomain("auth.example.com");
        assertEquals(CERTIFICATE_ARN, stored.getCertificateArn());
        assertEquals(1, stored.getManagedLoginVersion());
    }

    @Test
    void updateUserPoolDomainSetsTheManagedLoginVersionOfAPrefixDomain() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "DomainPool"), "us-east-1");
        service.createUserPoolDomain("my-prefix", pool.getId(), null, null);

        UserPoolDomain updated = service.updateUserPoolDomain("my-prefix", pool.getId(), null, 2);

        assertEquals(2, updated.getManagedLoginVersion());
        assertFalse(updated.isCustomDomain());
        assertNull(updated.getCloudFrontDistribution());
    }

    @Test
    void updateUserPoolDomainRejectsACustomDomainConfigOnAPrefixDomain() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "DomainPool"), "us-east-1");
        service.createUserPoolDomain("my-prefix", pool.getId(), null, null);

        AwsException failure = assertThrows(AwsException.class, () -> service.updateUserPoolDomain(
                "my-prefix", pool.getId(), Map.of("CertificateArn", CERTIFICATE_ARN), null));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        assertFalse(service.describeUserPoolDomain("my-prefix").isCustomDomain());
    }

    @Test
    void updateUserPoolDomainRequiresACertificateArnInTheCustomDomainConfig() {
        UserPool pool = createPoolWithCustomDomain("auth.example.com");

        AwsException failure = assertThrows(AwsException.class, () -> service.updateUserPoolDomain(
                "auth.example.com", pool.getId(), Map.of(), 2));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        assertEquals(CERTIFICATE_ARN, service.describeUserPoolDomain("auth.example.com").getCertificateArn());
    }

    @Test
    void updateUserPoolDomainOfAnotherPoolsDomainIsNotFound() {
        createPoolWithCustomDomain("auth.example.com");
        UserPool otherPool = service.createUserPool(Map.of("PoolName", "OtherPool"), "us-east-1");

        AwsException failure = assertThrows(AwsException.class, () -> service.updateUserPoolDomain(
                "auth.example.com", otherPool.getId(), Map.of("CertificateArn", RENEWED_CERTIFICATE_ARN), null));

        assertEquals("ResourceNotFoundException", failure.getErrorCode());
        assertEquals(CERTIFICATE_ARN, service.describeUserPoolDomain("auth.example.com").getCertificateArn());
    }

    @Test
    void updateUserPoolDomainOfAnUnknownDomainIsNotFound() {
        UserPool pool = service.createUserPool(Map.of("PoolName", "DomainPool"), "us-east-1");

        AwsException failure = assertThrows(AwsException.class, () -> service.updateUserPoolDomain(
                "nobody.example.com", pool.getId(), Map.of("CertificateArn", CERTIFICATE_ARN), null));

        assertEquals("ResourceNotFoundException", failure.getErrorCode());
    }

    @Test
    void updateUserPoolDomainReplacesTheSecurityPolicyAndKeepsItWhenOmitted() {
        UserPool pool = createPoolWithCustomDomain("auth.example.com");
        assertEquals("TLS_V1_2_2021", service.describeUserPoolDomain("auth.example.com").getSecurityPolicy());

        service.updateUserPoolDomain("auth.example.com", pool.getId(),
                Map.of("CertificateArn", RENEWED_CERTIFICATE_ARN, "SecurityPolicy", "TLS_V1_2_2019"), null);
        assertEquals("TLS_V1_2_2019", service.describeUserPoolDomain("auth.example.com").getSecurityPolicy());

        service.updateUserPoolDomain("auth.example.com", pool.getId(), Map.of("CertificateArn", CERTIFICATE_ARN), null);

        UserPoolDomain stored = service.describeUserPoolDomain("auth.example.com");
        assertEquals("TLS_V1_2_2019", stored.getSecurityPolicy());
        assertEquals(CERTIFICATE_ARN, stored.getCertificateArn());
    }

    @Test
    void updateUserPoolDomainOfAnUnknownPoolIsNotFound() {
        createPoolWithCustomDomain("auth.example.com");

        AwsException failure = assertThrows(AwsException.class, () -> service.updateUserPoolDomain(
                "auth.example.com", "us-east-1_missing", Map.of("CertificateArn", CERTIFICATE_ARN), null));

        assertEquals("ResourceNotFoundException", failure.getErrorCode());
    }

    private static String jwtPayload(String token) {
        String segment = token.split("\\.")[1];
        int pad = (4 - segment.length() % 4) % 4;
        segment += "=".repeat(pad);
        return new String(Base64.getUrlDecoder().decode(segment), StandardCharsets.UTF_8);
    }

    @Nested
    class AdminCreateUserInvitation {

        private CognitoService svc;
        private CognitoMessageDispatcher messageDispatcher;

        @BeforeEach
        void setUpMessaging() {
            messageDispatcher = inlineMock(CognitoMessageDispatcher.class);
            svc = new CognitoService(
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    new InMemoryStorage<>(),
                    "http://localhost:4566",
                    regionResolver,
                    null,
                    acmService,
                    inlineMock(VerificationCodeService.class),
                    messageDispatcher,
                    mock(TlsCertificateManager.class)
            );
        }

        private CognitoUser create(UserPool pool, String username, Map<String, String> attributes,
                                   String temporaryPassword, String messageAction, List<String> mediums) {
            return svc.adminCreateUser(pool.getId(), username, attributes, temporaryPassword, messageAction,
                    false, mediums, Map.of(), Map.of());
        }

        private String sentPassword() {
            ArgumentCaptor<String> password = ArgumentCaptor.forClass(String.class);
            verify(messageDispatcher).dispatchInvitation(any(), any(), password.capture(), any(), any());
            return password.getValue();
        }

        private UserPool passwordlessPool(List<String> firstAuthFactors) {
            return svc.createUserPool(Map.of(
                    "PoolName", "PasswordlessInvitePool",
                    "Policies", Map.of("SignInPolicy", Map.of("AllowedFirstAuthFactors", firstAuthFactors))),
                    "us-east-1");
        }

        private void failDelivery() {
            doThrow(new RuntimeException("SES down"))
                    .when(messageDispatcher).dispatchInvitation(any(), any(), any(), any(), any());
        }

        @Test
        void withoutTemporaryPassword_generatesOneThatMeetsThePasswordPolicy() {
            UserPool pool = svc.createUserPool(Map.of(
                    "PoolName", "GeneratedPasswordPool",
                    "Policies", Map.of("PasswordPolicy", Map.of(
                            "MinimumLength", 14,
                            "RequireUppercase", true,
                            "RequireLowercase", true,
                            "RequireNumbers", true,
                            "RequireSymbols", true))), "us-east-1");

            CognitoUser user = create(pool, "alice", Map.of("email", "alice@example.com"), null, null,
                    List.of("EMAIL"));

            assertEquals("FORCE_CHANGE_PASSWORD", user.getUserStatus());
            assertNotNull(user.getPasswordHash());
            String password = sentPassword();
            assertTrue(password.length() >= 14, password);
            assertTrue(password.chars().anyMatch(Character::isUpperCase), password);
            assertTrue(password.chars().anyMatch(Character::isLowerCase), password);
            assertTrue(password.chars().anyMatch(Character::isDigit), password);
            assertTrue(password.chars().anyMatch(c -> !Character.isLetterOrDigit(c)), password);
            // The pool's own policy check accepts the generated password.
            assertDoesNotThrow(() -> svc.adminSetUserPassword(pool.getId(), "alice", password, false));
        }

        @Test
        void withoutMessageAction_sendsTheInvitationThroughTheRequestedMediums() {
            UserPool pool = svc.createUserPool(Map.of("PoolName", "InvitePool"), "us-east-1");

            CognitoUser user = create(pool, "alice", Map.of("email", "alice@example.com"), "Temp1234!", null,
                    List.of("EMAIL"));

            verify(messageDispatcher).dispatchInvitation(any(), eq(user), eq("Temp1234!"), eq(List.of("EMAIL")),
                    isNull());
        }

        @Test
        void withoutDesiredDeliveryMediums_sendsBySms() {
            UserPool pool = svc.createUserPool(Map.of("PoolName", "SmsDefaultPool"), "us-east-1");

            create(pool, "alice", Map.of("phone_number", "+5215551234567"), "Temp1234!", null, List.of());

            verify(messageDispatcher).dispatchInvitation(any(), any(), eq("Temp1234!"), eq(List.of("SMS")), isNull());
        }

        @Test
        void unknownDeliveryMedium_isRefusedAndCreatesNoUser() {
            UserPool pool = svc.createUserPool(Map.of("PoolName", "BadMediumPool"), "us-east-1");

            AwsException failure = assertThrows(AwsException.class, () -> create(pool, "alice",
                    Map.of("email", "alice@example.com"), "Temp1234!", null, List.of("EMAIL", "VOICE")));

            assertEquals("InvalidParameterException", failure.getErrorCode());
            assertEquals("1 validation error detected: Value '[EMAIL, VOICE]' at 'desiredDeliveryMediums' failed "
                    + "to satisfy constraint: Member must satisfy constraint: [Member must satisfy enum value set: "
                    + "[SMS, EMAIL]]", failure.getMessage());
            assertEquals("UserNotFoundException",
                    assertThrows(AwsException.class, () -> svc.adminGetUser(pool.getId(), "alice")).getErrorCode());
            verifyNoInteractions(messageDispatcher);
        }

        @Test
        void unknownMessageAction_isRefused() {
            UserPool pool = svc.createUserPool(Map.of("PoolName", "BadActionPool"), "us-east-1");

            AwsException failure = assertThrows(AwsException.class, () -> create(pool, "alice",
                    Map.of("email", "alice@example.com"), "Temp1234!", "suppress", List.of("EMAIL")));

            assertEquals("InvalidParameterException", failure.getErrorCode());
            assertEquals("1 validation error detected: Value 'suppress' at 'messageAction' failed to satisfy "
                    + "constraint: Member must satisfy enum value set: [RESEND, SUPPRESS]", failure.getMessage());
            verifyNoInteractions(messageDispatcher);
        }

        @Test
        void suppress_sendsNoInvitationButStillGeneratesAPassword() {
            UserPool pool = svc.createUserPool(Map.of("PoolName", "SuppressPool"), "us-east-1");

            CognitoUser user = create(pool, "alice", Map.of("email", "alice@example.com"), null, "SUPPRESS",
                    List.of("EMAIL"));

            assertEquals("FORCE_CHANGE_PASSWORD", user.getUserStatus());
            assertNotNull(user.getPasswordHash());
            verify(messageDispatcher, never()).dispatchInvitation(any(), any(), any(), any(), any());
        }

        @Test
        void passwordlessPool_withoutTemporaryPassword_createsAConfirmedUserWithoutAPassword() {
            UserPool pool = passwordlessPool(List.of("PASSWORD", "EMAIL_OTP"));

            CognitoUser user = create(pool, "alice", Map.of("email", "alice@example.com"), null, null,
                    List.of("EMAIL"));

            assertEquals("CONFIRMED", user.getUserStatus());
            assertNull(user.getPasswordHash());
            assertNull(sentPassword());
        }

        @Test
        void passwordlessPool_withoutAnAttributeForAPasswordlessFactor_isRefused() {
            UserPool pool = passwordlessPool(List.of("PASSWORD", "EMAIL_OTP"));

            AwsException failure = assertThrows(AwsException.class, () -> create(pool, "alice",
                    Map.of("phone_number", "+5215551234567"), null, null, List.of("SMS")));

            assertEquals("InvalidParameterException", failure.getErrorCode());
            assertEquals("UserNotFoundException",
                    assertThrows(AwsException.class, () -> svc.adminGetUser(pool.getId(), "alice")).getErrorCode());
        }

        @Test
        void passwordlessPool_withoutARequiredAttribute_isRefused() {
            UserPool pool = svc.createUserPool(Map.of(
                    "PoolName", "RequiredAttributePool",
                    "Schema", List.of(Map.of("Name", "name", "AttributeDataType", "String",
                            "Mutable", true, "Required", true)),
                    "Policies", Map.of("SignInPolicy", Map.of("AllowedFirstAuthFactors",
                            List.of("PASSWORD", "EMAIL_OTP")))), "us-east-1");

            AwsException failure = assertThrows(AwsException.class, () -> create(pool, "alice",
                    Map.of("email", "alice@example.com"), null, null, List.of("EMAIL")));

            assertEquals("InvalidParameterException", failure.getErrorCode());
            assertEquals("Attributes did not conform to the schema: name: The attribute is required",
                    failure.getMessage());
            // "Administrators can omit values for required attributes when they create users with
            // temporary passwords."
            assertEquals("FORCE_CHANGE_PASSWORD", create(pool, "bob", Map.of("email", "bob@example.com"),
                    "Temp1234!", null, List.of("EMAIL")).getUserStatus());
        }

        @Test
        void passkeyPool_withoutTemporaryPassword_stillGeneratesOne() {
            // "If the only authentication flows available to new users require a password, for example
            // passkey or username-password, you must create or generate a temporary password".
            UserPool pool = passwordlessPool(List.of("PASSWORD", "WEB_AUTHN"));

            CognitoUser user = create(pool, "alice", Map.of("email", "alice@example.com"), null, null,
                    List.of("EMAIL"));

            assertEquals("FORCE_CHANGE_PASSWORD", user.getUserStatus());
            assertNotNull(sentPassword());
        }

        @Test
        void resend_givesANewTemporaryPasswordAndSendsTheInvitationAgain() {
            UserPool pool = svc.createUserPool(Map.of("PoolName", "ResendPool"), "us-east-1");
            String firstHash = create(pool, "alice", Map.of("email", "alice@example.com"), "Temp1234!",
                    "SUPPRESS", List.of("EMAIL")).getPasswordHash();

            CognitoUser resent = create(pool, "alice", Map.of(), null, "RESEND", List.of("EMAIL"));

            String password = sentPassword();
            assertNotEquals("Temp1234!", password);
            assertNotEquals(firstHash, resent.getPasswordHash());
            assertEquals("FORCE_CHANGE_PASSWORD", resent.getUserStatus());
        }

        @Test
        void resend_failedDelivery_keepsThePreviousTemporaryPassword() {
            UserPool pool = svc.createUserPool(Map.of("PoolName", "FailedResendPool"), "us-east-1");
            String firstHash = create(pool, "alice", Map.of("email", "alice@example.com"), "Temp1234!",
                    "SUPPRESS", List.of("EMAIL")).getPasswordHash();
            failDelivery();

            AwsException failure = assertThrows(AwsException.class, () -> create(pool, "alice", Map.of(),
                    "Other1234!", "RESEND", List.of("EMAIL")));

            assertEquals("CodeDeliveryFailureException", failure.getErrorCode());
            assertEquals(firstHash, svc.adminGetUser(pool.getId(), "alice").getPasswordHash());
        }

        @Test
        void resend_passwordOutsideThePolicy_isRefusedBeforeAnythingIsSent() {
            UserPool pool = svc.createUserPool(Map.of(
                    "PoolName", "ResendPolicyPool",
                    "Policies", Map.of("PasswordPolicy", Map.of("MinimumLength", 12))), "us-east-1");
            create(pool, "alice", Map.of("email", "alice@example.com"), "LongEnough1234!", "SUPPRESS",
                    List.of("EMAIL"));

            AwsException failure = assertThrows(AwsException.class, () -> create(pool, "alice", Map.of(),
                    "Short1!", "RESEND", List.of("EMAIL")));

            assertEquals("InvalidPasswordException", failure.getErrorCode());
            verify(messageDispatcher, never()).dispatchInvitation(any(), any(), any(), any(), any());
        }

        @Test
        void failedInvitationDelivery_isCodeDeliveryFailureAndCreatesNoUser() {
            UserPool pool = svc.createUserPool(Map.of("PoolName", "FailedDeliveryPool"), "us-east-1");
            failDelivery();

            AwsException failure = assertThrows(AwsException.class, () -> create(pool, "alice",
                    Map.of("email", "alice@example.com"), null, null, List.of("EMAIL")));

            assertEquals("CodeDeliveryFailureException", failure.getErrorCode());
            AwsException lookup = assertThrows(AwsException.class, () -> svc.adminGetUser(pool.getId(), "alice"));
            assertEquals("UserNotFoundException", lookup.getErrorCode());
        }
    }

    // --- replaceGroupDescription: a service method that does not exist on main ---

    private UserPool poolWithGroup(String groupName, String description) {
        UserPool pool = service.createUserPool(Map.of("PoolName", "replace-pool-" + groupName), "us-east-1");
        service.createGroup(pool.getId(), groupName, description, 7, "arn:aws:iam::000000000000:role/admins");
        return pool;
    }

    @Test
    void replaceGroupDescriptionStoresTheGivenValueAndReturnsTheUpdatedGroup() {
        UserPool pool = poolWithGroup("set", "old");

        CognitoGroup returned = service.replaceGroupDescription(pool.getId(), "set", "new");

        assertEquals("new", returned.getDescription());
        assertEquals("new", service.getGroup(pool.getId(), "set").getDescription());
    }

    @Test
    void replaceGroupDescriptionWithNullClearsTheStoredValue() {
        UserPool pool = poolWithGroup("nulled", "old");

        CognitoGroup returned = service.replaceGroupDescription(pool.getId(), "nulled", null);

        assertNull(returned.getDescription());
        assertNull(service.getGroup(pool.getId(), "nulled").getDescription());
    }

    @Test
    void replaceGroupDescriptionStoresTheEmptyStringAsGiven() {
        UserPool pool = poolWithGroup("blank", "old");

        service.replaceGroupDescription(pool.getId(), "blank", "");

        assertEquals("", service.getGroup(pool.getId(), "blank").getDescription());
    }

    @Test
    void replaceGroupDescriptionLeavesPrecedenceAndRoleArnUntouched() {
        UserPool pool = poolWithGroup("others", "old");

        service.replaceGroupDescription(pool.getId(), "others", null);

        CognitoGroup stored = service.getGroup(pool.getId(), "others");
        assertEquals(Integer.valueOf(7), stored.getPrecedence());
        assertEquals("arn:aws:iam::000000000000:role/admins", stored.getRoleArn());
    }

    @Test
    void replaceGroupDescriptionOnAnUnknownGroupThrowsWhatUpdateGroupThrows() {
        UserPool pool = poolWithGroup("known", "old");
        AwsException fromUpdate = assertThrows(AwsException.class,
                () -> service.updateGroup(pool.getId(), "absent", "x", null, null));

        AwsException fromReplace = assertThrows(AwsException.class,
                () -> service.replaceGroupDescription(pool.getId(), "absent", "x"));

        assertEquals(fromUpdate.getErrorCode(), fromReplace.getErrorCode());
        assertEquals(fromUpdate.getHttpStatus(), fromReplace.getHttpStatus());
    }

    @Test
    void replaceGroupDescriptionKeepsTheBookkeepingOfUpdateGroup() {
        UserPool pool = poolWithGroup("books", "old");
        long longAgo = 1_000L;
        service.getGroup(pool.getId(), "books").setLastModifiedDate(longAgo);
        assertEquals(longAgo, service.getGroup(pool.getId(), "books").getLastModifiedDate());

        CognitoGroup returned = service.replaceGroupDescription(pool.getId(), "books", null);

        assertTrue(returned.getLastModifiedDate() > longAgo);
        assertTrue(service.getGroup(pool.getId(), "books").getLastModifiedDate() > longAgo);
    }

    // --- direct UpdateGroup without a description keeps it: unchanged from main ---

    @Test
    void updateGroupWithoutADescriptionKeepsTheStoredDescription() {
        UserPool pool = poolWithGroup("update-keeps", "kept");

        service.updateGroup(pool.getId(), "update-keeps", null, 3, null);

        CognitoGroup stored = service.getGroup(pool.getId(), "update-keeps");
        assertEquals("kept", stored.getDescription());
        assertEquals(Integer.valueOf(3), stored.getPrecedence());
    }
}
