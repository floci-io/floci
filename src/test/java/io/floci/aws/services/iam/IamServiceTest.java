package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.Totp;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.AccountPasswordPolicy;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.ContextProvider;
import io.floci.aws.services.iam.model.ContextProviderKeyDefinition;
import io.floci.aws.services.iam.model.CredentialReport;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.services.iam.model.LoginProfile;
import io.floci.aws.services.iam.model.OpenIDConnectProvider;
import io.floci.aws.services.iam.model.OrganizationRootFeatures;
import io.floci.aws.services.iam.model.PolicyVersion;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.iam.model.VirtualMfaDevice;
import io.floci.aws.testing.ManualClock;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static io.floci.aws.services.iam.InlinePolicyTestHelper.policyWithNonWhitespaceLength;
import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.IamTestPolicies.IDENTITY_POLICY;
import static io.floci.aws.testing.IamTestPolicies.policyDocument;
import static org.junit.jupiter.api.Assertions.*;

class IamServiceTest {

    /** Captured 2026-10-31: what a wrong old password is refused with, both causes named. */
    private static final String PASSWORD_CHANGE_REFUSAL = "Either the new password does not "
            + "conform to the account password policy or the old password was incorrect.";

    private IamService iamService;

    @BeforeEach
    void setUp() {
        iamService = iamService(false);
    }

    // A session's caller is the long-term principal it acts as plus aws:TokenIssueTime, which the
    // IAM User Guide includes "only when the principal uses temporary credentials".
    private static void assertSessionCaller(IamService.CallerArns expected, IamService.CallerArns actual) {
        assertNotNull(actual.tokenIssueTime());
        assertEquals(expected.withTokenIssueTime(actual.tokenIssueTime()), actual);
    }

    private static IamService iamService(boolean seedDeployerPrincipal) {
        return iamService(seedDeployerPrincipal, new InMemoryStorage<>());
    }

    private static IamService iamService(boolean seedDeployerPrincipal, StorageBackend<String, AccessKey> accessKeys) {
        return iamService(seedDeployerPrincipal, accessKeys, new InMemoryStorage<>());
    }

    private static IamService iamService(boolean seedDeployerPrincipal, StorageBackend<String, AccessKey> accessKeys,
                                         StorageBackend<String, SessionCredential> sessions) {
        return iamService(seedDeployerPrincipal, accessKeys, sessions, new RegionResolver("us-east-1", "000000000000"));
    }

    private static IamService iamService(boolean seedDeployerPrincipal, StorageBackend<String, AccessKey> accessKeys,
                                         StorageBackend<String, SessionCredential> sessions,
                                         RegionResolver regionResolver) {
        return new IamService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                accessKeys,
                new InMemoryStorage<>(),
                sessions,
                regionResolver,
                seedDeployerPrincipal
        );
    }

    private static IamService iamServiceOn(Clock clock) {
        return new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"), false, clock);
    }

    @Test
    void roleChainingRequiresALiveTokenMatchedRoleSession() {
        MutableClock clock = new MutableClock();
        IamService service = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("cn-north-1", "000000000000"), false, clock);
        IamRole role = service.createRole("ChainRole", "/teams/chain/", EMPTY_POLICY_DOCUMENT, null, 7200, null);
        service.registerSession("ASIACHAIN", "secret", "token", role.getArn(), clock.instant().plusSeconds(60),
                null, "000000000000");
        service.registerSession("ASIAUSER", "secret", "user-token", null, clock.instant().plusSeconds(60),
                null, "000000000000");
        service.registerSession("ASIAFEDERATED", "secret", "federated-token",
                "arn:aws-cn:sts::000000000000:federated-user/example", clock.instant().plusSeconds(60),
                null, "000000000000");
        assertTrue(service.isRoleSession("ASIACHAIN", "token"));
        assertFalse(service.isRoleSession("ASIACHAIN", "wrong"));
        assertFalse(service.isRoleSession("ASIACHAIN", null));
        assertFalse(service.isRoleSession("ASIAUSER", "user-token"));
        assertFalse(service.isRoleSession("ASIAFEDERATED", "federated-token"));
        assertFalse(service.isRoleSession("ASIAUNKNOWN", "token"));
        clock.advance(Duration.ofSeconds(60));
        assertFalse(service.isRoleSession("ASIACHAIN", "token"));
    }

    /** A policy keeps a role or user by the unique id IAM holds it under at the exact ARN it names, path included. */
    @Test
    void aPrincipalArnGivesTheUniqueIdOfTheRoleOrUserIamHoldsUnderIt() {
        AccountAwareStorageBackend<IamRole> roles =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000");
        IamService service = iamServiceOn(roles, new InMemoryStorage<>());
        IamRole role = service.createRole("reader", "/team/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        IamUser user = service.createUser("writer", "/");

        assertEquals(Optional.of(role.getRoleId()),
                service.heldPrincipalId("arn:aws:iam::000000000000:role/team/reader"));
        assertEquals(Optional.of(user.getUserId()), service.heldPrincipalId("arn:aws:iam::000000000000:user/writer"));
        assertEquals(Optional.empty(), service.heldPrincipalId("arn:aws:iam::000000000000:role/reader"));
        assertEquals(Optional.empty(), service.heldPrincipalId("arn:aws:iam::000000000000:root"));
        service.deleteUser("writer");
        assertEquals(Optional.empty(), service.heldPrincipalId("arn:aws:iam::000000000000:user/writer"));
        IamUser again = service.createUser("writer", "/");
        assertNotEquals(user.getUserId(), again.getUserId());
        assertEquals(Optional.of(again.getUserId()), service.heldPrincipalId("arn:aws:iam::000000000000:user/writer"));
    }

    /**
     * A kept id maps back to the ARN IAM holds its role or user under now: the kept ARN while it is held there, a
     * renamed user's new name and path, and none once it is deleted, whoever is created under its name.
     */
    @Test
    void aKeptIdMapsBackToTheArnIamHoldsItsPrincipalUnderNow() {
        AccountAwareStorageBackend<IamRole> roles =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000");
        IamService service = iamServiceOn(roles, new InMemoryStorage<>());
        IamRole role = service.createRole("reader", "/team/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        IamUser user = service.createUser("writer", "/");
        String kept = "arn:aws:iam::000000000000:user/writer";
        String renamed = "arn:aws:iam::000000000000:user/docs/author";

        assertEquals(Optional.of("arn:aws:iam::000000000000:role/team/reader"),
                service.heldPrincipalArnById("arn:aws:iam::000000000000:role/reader", role.getRoleId()));
        assertEquals(Optional.of(kept), service.heldPrincipalArnById(kept, user.getUserId()));
        service.updateUser("writer", "author", "/docs/");
        assertEquals(Optional.of(renamed), service.heldPrincipalArnById(kept, user.getUserId()));
        service.createUser("writer", "/");
        assertEquals(Optional.of(renamed), service.heldPrincipalArnById(kept, user.getUserId()));
        service.deleteUser("author");
        assertEquals(Optional.empty(), service.heldPrincipalArnById(kept, user.getUserId()));
        assertEquals(Optional.empty(), service.heldPrincipalArnById("arn:aws:iam::000000000000:root", "AIDAROOT"));
    }

    @Test
    void aPrincipalArnNamesTheRootOrTheRoleOrUserIamHoldsAtItsOwnPath() {
        AccountAwareStorageBackend<IamRole> roles =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000");
        IamService service = iamServiceOn(roles, new InMemoryStorage<>());
        service.createRole("reader", "/team/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        service.createUser("writer", "/team/");
        String role = "arn:aws:iam::000000000000:role/team/reader";
        String user = "arn:aws:iam::000000000000:user/team/writer";

        assertEquals(Optional.of(role), service.heldPrincipalArn(role));
        assertEquals(Optional.of(role), service.heldPrincipalArn("arn:aws:iam::000000000000:role/reader"));
        assertEquals(Optional.of(user), service.heldPrincipalArn("arn:aws:iam::000000000000:user/x/writer"));
        assertEquals(IamService.PrincipalArnMatch.EXACT, service.matchHeldPrincipalArn(role));
        assertEquals(IamService.PrincipalArnMatch.DIFFERENT_RESOURCE,
                service.matchHeldPrincipalArn("arn:aws:iam::000000000000:user/x/writer"));
        assertEquals(IamService.PrincipalArnMatch.MISSING,
                service.matchHeldPrincipalArn("arn:aws:iam::111122223333:role/team/reader"));
        assertEquals(Optional.of("arn:aws:iam::111122223333:root"),
                service.heldPrincipalArn("arn:aws:iam::111122223333:root"));
        assertEquals(Optional.of("arn:aws-cn:iam::000000000000:role/team/reader"),
                service.heldPrincipalArn("arn:aws-cn:iam::000000000000:role/reader"));
        for (String none : List.of("arn:aws:iam::000000000000:role/gone", "arn:aws:iam::000000000000:group/team",
                "arn:aws:sts::000000000000:assumed-role/reader/s", "AROAREADER")) {
            assertEquals(Optional.empty(), service.heldPrincipalArn(none), none);
        }
    }

    @Test
    void updateRoleDescriptionAnswersTheRoleAndMovesNothingElse() {
        // "This operation performs the same function as the Description parameter in the UpdateRole
        // operation", and UpdateRole answers no shape at all, so the role comes back from here.
        iamService.createRole("R", "/", EMPTY_POLICY_DOCUMENT, "before", 7200, null);

        IamRole updated = iamService.updateRoleDescription("R", "after");

        assertEquals("after", updated.getDescription());
        assertEquals(7200, updated.getMaxSessionDuration());
        assertEquals(EMPTY_POLICY_DOCUMENT, updated.getAssumeRolePolicyDocument());
        assertEquals("after", iamService.getRole("R").getDescription());
    }

    @Test
    void aRoleDescriptionIsHeldToItsShapeWhereverItIsTaken() {
        iamService.createRole("R", "/", EMPTY_POLICY_DOCUMENT, "fine", 3600, null);

        AwsException tooLong = assertThrows(AwsException.class,
                () -> iamService.updateRoleDescription("R", "d".repeat(1001)));
        assertEquals("ValidationError", tooLong.getErrorCode());
        assertEquals("1 validation error detected: Value at 'description' failed to satisfy "
                + "constraint: Member must have length less than or equal to 1000",
                tooLong.getMessage());

        AwsException outsideTheSet = assertThrows(AwsException.class,
                () -> iamService.updateRoleDescription("R", "a" + (char) 1 + "b"));
        assertEquals("ValidationError", outsideTheSet.getErrorCode());

        // Neither refusal wrote, and the create path answers the same way without storing a role.
        assertEquals("fine", iamService.getRole("R").getDescription());
        assertEquals("ValidationError", assertThrows(AwsException.class,
                () -> iamService.createRole("R2", "/", EMPTY_POLICY_DOCUMENT, "d".repeat(1001), 3600, null))
                .getErrorCode());
        assertThrows(AwsException.class, () -> iamService.getRole("R2"));

        // Tab, newline and carriage return are inside the set AWS publishes.
        iamService.updateRoleDescription("R", "one\ntwo\tthree\r");
        assertEquals("one\ntwo\tthree\r", iamService.getRole("R").getDescription());
    }

    @Test
    void updateRoleDescriptionReadsTheRoleNameBeforeTheLookup() {
        AwsException error = assertThrows(AwsException.class,
                () -> iamService.updateRoleDescription("role:with:colons", "whatever"));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void aServiceLinkedRoleTakesADescriptionEditAndRefusesADuration() {
        // "You can edit the description of any role from the IAM console, API, or CLI", by either
        // action, so the protection AWS publishes on both stands on the duration instead.
        String roleName = iamService.createServiceLinkedRole("es.amazonaws.com", null, "created with")
                .getRoleName();

        assertEquals("edited", iamService.updateRoleDescription(roleName, "edited").getDescription());
        assertEquals("edited again", iamService.updateRole(roleName, "edited again", 0).getDescription());

        AwsException refused = assertThrows(AwsException.class,
                () -> iamService.updateRole(roleName, "hijacked", 7200));
        assertEquals("UnmodifiableEntity", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());

        // Refused whole: the description that came with the duration was not written either.
        assertEquals("edited again", iamService.getRole(roleName).getDescription());
        assertEquals(3600, iamService.getRole(roleName).getMaxSessionDuration());
    }

    @Test
    void roleInlinePolicyQuotaIgnoresWhitespaceAndPreservesRejectedReplacement() {
        iamService.createRole("R", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        String exactLimit = policyWithNonWhitespaceLength(10_240);
        String padded = exactLimit.substring(0, 1) + " \n\t\r ".repeat(1_000) + exactLimit.substring(1);
        iamService.putRolePolicy("R", "inline-exec", padded);

        AwsException error = assertThrows(AwsException.class,
                () -> iamService.putRolePolicy("R", "inline-exec", policyWithNonWhitespaceLength(10_241)));

        assertEquals("LimitExceeded", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
        assertEquals(padded, iamService.getRolePolicy("R", "inline-exec"));
    }

    @Test
    void roleInlinePolicyQuotaCountsAllPolicies() {
        iamService.createRole("R", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        iamService.putRolePolicy("R", "first", policyWithNonWhitespaceLength(6_000));
        iamService.putRolePolicy("R", "second", policyWithNonWhitespaceLength(4_041));

        AwsException error = assertThrows(AwsException.class,
                () -> iamService.putRolePolicy("R", "third", policyWithNonWhitespaceLength(200)));

        assertEquals("LimitExceeded", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
        assertEquals(List.of("first", "second"), iamService.listRolePolicies("R").stream().sorted().toList());
    }

    @Test
    void roleInlinePolicyQuotaIsAtomicAcrossConcurrentWrites() throws Exception {
        iamService.createRole("R", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            for (String policyName : List.of("first", "second")) {
                executor.submit(() -> {
                    start.await();
                    try {
                        iamService.putRolePolicy("R", policyName, policyWithNonWhitespaceLength(6_000));
                        accepted.incrementAndGet();
                    } catch (AwsException error) {
                        assertEquals("LimitExceeded", error.getErrorCode());
                        rejected.incrementAndGet();
                    }
                    return null;
                });
            }
            start.countDown();
            executor.shutdown();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }

        assertEquals(1, accepted.get());
        assertEquals(1, rejected.get());
        assertEquals(1, iamService.listRolePolicies("R").size());
    }

    @Test
    void userInlinePolicyQuotaIgnoresWhitespaceAndPreservesRejectedReplacement() {
        iamService.createUser("R", "/");
        String exactLimit = policyWithNonWhitespaceLength(2_048);
        String padded = exactLimit.substring(0, 1) + " \n\t\r ".repeat(1_000) + exactLimit.substring(1);
        iamService.putUserPolicy("R", "inline-exec", padded);

        AwsException error = assertThrows(AwsException.class,
                () -> iamService.putUserPolicy("R", "inline-exec", policyWithNonWhitespaceLength(2_049)));

        assertEquals("LimitExceeded", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
        assertEquals(padded, iamService.getUserPolicy("R", "inline-exec"));
        iamService.putUserPolicy("R", "inline-exec", exactLimit);
        assertEquals(exactLimit, iamService.getUserPolicy("R", "inline-exec"));
    }

    @Test
    void userInlinePolicyQuotaCountsAllPolicies() {
        iamService.createUser("R", "/");
        iamService.putUserPolicy("R", "first", policyWithNonWhitespaceLength(1_200));
        iamService.putUserPolicy("R", "second", policyWithNonWhitespaceLength(649));

        AwsException error = assertThrows(AwsException.class,
                () -> iamService.putUserPolicy("R", "third", policyWithNonWhitespaceLength(200)));

        assertEquals("LimitExceeded", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
        assertEquals(List.of("first", "second"), iamService.listUserPolicies("R").stream().sorted().toList());
    }

    @Test
    void userInlinePolicyQuotaIsAtomicAcrossConcurrentWrites() throws Exception {
        iamService.createUser("R", "/");
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            for (String policyName : List.of("first", "second")) {
                executor.submit(() -> {
                    start.await();
                    try {
                        iamService.putUserPolicy("R", policyName, policyWithNonWhitespaceLength(1_200));
                        accepted.incrementAndGet();
                    } catch (AwsException error) {
                        assertEquals("LimitExceeded", error.getErrorCode());
                        rejected.incrementAndGet();
                    }
                    return null;
                });
            }
            start.countDown();
            executor.shutdown();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }

        assertEquals(1, accepted.get());
        assertEquals(1, rejected.get());
        assertEquals(1, iamService.listUserPolicies("R").size());
    }

    @Test
    void groupInlinePolicyQuotaIgnoresWhitespaceAndPreservesRejectedReplacement() {
        iamService.createGroup("R", "/");
        String exactLimit = policyWithNonWhitespaceLength(5_120);
        String padded = exactLimit.substring(0, 1) + " \n\t\r ".repeat(1_000) + exactLimit.substring(1);
        iamService.putGroupPolicy("R", "inline-exec", padded);

        AwsException error = assertThrows(AwsException.class,
                () -> iamService.putGroupPolicy("R", "inline-exec", policyWithNonWhitespaceLength(5_121)));

        assertEquals("LimitExceeded", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
        assertEquals(padded, iamService.getGroupPolicy("R", "inline-exec"));
        iamService.putGroupPolicy("R", "inline-exec", exactLimit);
        assertEquals(exactLimit, iamService.getGroupPolicy("R", "inline-exec"));
    }

    @Test
    void groupInlinePolicyQuotaCountsAllPolicies() {
        iamService.createGroup("R", "/");
        iamService.putGroupPolicy("R", "first", policyWithNonWhitespaceLength(3_000));
        iamService.putGroupPolicy("R", "second", policyWithNonWhitespaceLength(1_921));

        AwsException error = assertThrows(AwsException.class,
                () -> iamService.putGroupPolicy("R", "third", policyWithNonWhitespaceLength(200)));

        assertEquals("LimitExceeded", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
        assertEquals(List.of("first", "second"), iamService.listGroupPolicies("R").stream().sorted().toList());
    }

    @Test
    void groupInlinePolicyQuotaIsAtomicAcrossConcurrentWrites() throws Exception {
        iamService.createGroup("R", "/");
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            for (String policyName : List.of("first", "second")) {
                executor.submit(() -> {
                    start.await();
                    try {
                        iamService.putGroupPolicy("R", policyName, policyWithNonWhitespaceLength(3_000));
                        accepted.incrementAndGet();
                    } catch (AwsException error) {
                        assertEquals("LimitExceeded", error.getErrorCode());
                        rejected.incrementAndGet();
                    }
                    return null;
                });
            }
            start.countDown();
            executor.shutdown();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }

        assertEquals(1, accepted.get());
        assertEquals(1, rejected.get());
        assertEquals(1, iamService.listGroupPolicies("R").size());
    }

    /** The STS global endpoint, and so the token version it reports, exists only in the commercial partition. */
    @Test
    void accountSummaryReportsTheGlobalEndpointTokenVersionOnlyWhereStsHasAGlobalHost() {
        assertEquals(1L, iamService.getAccountSummary().get("GlobalEndpointTokenVersion"));

        IamService china = iamService(false, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("cn-north-1", "000000000000"));
        assertFalse(china.getAccountSummary().containsKey("GlobalEndpointTokenVersion"));
        assertEquals(0L, china.getAccountSummary().get("Users"));
    }

    @Test
    void credentialReportRootRowCarriesThePartition() {
        IamService china = iamService(false, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("cn-north-1", "000000000000"));
        china.generateCredentialReport();

        String report = new String(Base64.getDecoder().decode(china.getCredentialReport().base64Content()),
                StandardCharsets.UTF_8);
        assertTrue(report.contains("<root_account>,arn:aws-cn:iam::000000000000:root,"), report);
    }

    @Test
    void ec2SessionUsesInstanceIdentityTokenAndOwningAccount() {
        SessionCredential session = new SessionCredential("ASIAEC2SESSION", "secret", "token",
                "arn:aws:iam::123456789012:role/path/worker", Instant.now().plusSeconds(3600), null, "123456789012");
        session.setEc2InstanceId("i-worker");
        AccountAwareStorageBackend<SessionCredential> stored = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        iamService = iamService(false, new InMemoryStorage<>(), stored);
        iamService.registerEc2InstanceSession(session);
        assertTrue(stored.getForAccount("000000000000", session.getAccessKeyId()).isEmpty());
        assertEquals("i-worker", stored.getForAccount("123456789012", session.getAccessKeyId())
                .orElseThrow().getEc2InstanceId());
        assertEquals("123456789012", iamService.resolveAccountId(session.getAccessKeyId()).orElseThrow());
        assertEquals("arn:aws:sts::123456789012:assumed-role/worker/i-worker",
                iamService.resolveCallerArn(session.getAccessKeyId()).orElseThrow());
        assertEquals("secret", iamService.findSecretKey(session.getAccessKeyId(), "token").orElseThrow());
        assertTrue(iamService.findSecretKey(session.getAccessKeyId(), "wrong-token").isEmpty());
        assertTrue(iamService.findSecretKey(session.getAccessKeyId(), null).isEmpty());
        iamService.registerSession("ASIAOTHER", "other-secret", "other-token", session.getRoleArn(),
                Instant.now().plusSeconds(3600), null);
        assertEquals(1, iamService.sweepOrphanedEc2InstanceSessions());
        assertTrue(iamService.findSecretKey(session.getAccessKeyId(), "token").isEmpty());
        assertTrue(iamService.findSecretKey("ASIAOTHER", "other-token").isPresent());
    }

    @Test
    void assumedRoleSessionIdentitySurvivesPersistence() throws Exception {
        String accessKeyId = "ASIAASSUMEDROLESESSION";
        InMemoryStorage<String, SessionCredential> sessions = new InMemoryStorage<>();
        IamService service = iamService(false, new InMemoryStorage<>(), sessions);
        service.registerSession(accessKeyId, "secret", "token",
                "arn:aws:iam::123456789012:role/TestRole", Instant.now().plusSeconds(3600),
                null, "123456789012", "my-custom-session-name",
                "AROATESTROLEID:my-custom-session-name");

        SessionCredential stored = sessions.get(accessKeyId).orElseThrow();
        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        SessionCredential restored = mapper.readValue(mapper.writeValueAsBytes(stored), SessionCredential.class);
        assertEquals("my-custom-session-name", restored.getRoleSessionName());
        assertEquals("AROATESTROLEID:my-custom-session-name", restored.getAssumedRoleId());
        sessions.put(accessKeyId, restored);
        assertEquals("arn:aws:sts::123456789012:assumed-role/TestRole/my-custom-session-name",
                service.resolveCallerArn(accessKeyId).orElseThrow());
        assertEquals(restored.getAssumedRoleId(), service.resolveCallerUserId(accessKeyId, restored.getSessionToken()).orElseThrow());
    }

    @Test
    void resolveCallerArnPreservesPartitionFromRoleArn() {
        String accessKeyId = "ASIACHINASESSION";
        InMemoryStorage<String, SessionCredential> sessions = new InMemoryStorage<>();
        IamService service = iamService(false, new InMemoryStorage<>(), sessions);
        service.registerSession(accessKeyId, "secret", "token",
                "arn:aws-cn:iam::123456789012:role/ChinaRole", Instant.now().plusSeconds(3600),
                null, "123456789012", "china-session",
                "AROAEXAMPLE:china-session");

        assertEquals("arn:aws-cn:sts::123456789012:assumed-role/ChinaRole/china-session",
                service.resolveCallerArn(accessKeyId).orElseThrow());
    }

    @Test
    void aSessionsCallerAndPrincipalArnsComeFromOneLookup() {
        IamService service = iamService(false, new InMemoryStorage<>(), new InMemoryStorage<>());
        service.registerSession("ASIALIVESESSION", "secret", "token",
                "arn:aws:iam::123456789012:role/team/TestRole", Instant.now().plusSeconds(3600),
                null, "123456789012", "s", "AROATESTROLEID:s");
        service.registerSession("ASIAEXPIREDSESSION", "secret", "token",
                "arn:aws:iam::123456789012:role/team/TestRole", Instant.now().minusSeconds(1),
                null, "123456789012", "s", "AROATESTROLEID:s");

        // The session ARN carries only the role's name; aws:PrincipalArn is the role's own ARN.
        // The principal keys ride along from the same lookup: a role session is typed as an
        // assumed role, its aws:userid is the stored role-id:session-name, and it has no
        // aws:username, which the guide lists as not present for a role.
        // It carries what its credentials say about MFA as well, which for a session minted
        // without a device is the key present and false.
        assertSessionCaller(new IamService.CallerArns("arn:aws:sts::123456789012:assumed-role/TestRole/s",
                        "arn:aws:iam::123456789012:role/team/TestRole",
                        IamService.CallerArns.TYPE_ASSUMED_ROLE, "AROATESTROLEID:s", null)
                        .withSessionMfa(new IamService.CallerArns.SessionMfa(false, 0)),
                service.resolveCallerArns("ASIALIVESESSION").orElseThrow());
        // An expired session answers for neither, never for one and not the other.
        assertTrue(service.resolveCallerArns("ASIAEXPIREDSESSION").isEmpty());
    }

    @Test
    void anIamUsersCallerArnsCarryItsNameIdAndType() {
        IamService service = iamService(false, new InMemoryStorage<>(), new InMemoryStorage<>());
        IamUser user = service.createUser("alice", "/");
        AccessKey key = service.createAccessKey("alice");

        IamService.CallerArns arns = service.resolveCallerArns(key.getAccessKeyId()).orElseThrow();

        // The one principal the guide gives an aws:username, and its aws:userid is the user's own
        // id rather than anything the ARN carries.
        assertEquals(IamService.CallerArns.TYPE_USER, arns.principalType());
        assertEquals("alice", arns.userName());
        assertEquals(user.getUserId(), arns.userId());
        assertEquals(user.getArn(), arns.callerArn());
    }

    @Test
    void userPrincipalTagsAreSnapshottedAndRefreshedForEachRequest() {
        IamUser user = iamService.createUser("tagged", "/team/");
        user.setTags(new LinkedHashMap<>(Map.of("Team", "platform", "Empty", "")));
        String key = iamService.createAccessKey("tagged").getAccessKeyId();
        IamService.CallerArns caller = iamService.resolveCallerArns(key).orElseThrow();
        user.getTags().put("Team", "other");
        Map<String, List<String>> context = new LinkedHashMap<>();
        caller.putPrincipalKeys(context);
        assertEquals(List.of("platform"), context.get("aws:PrincipalTag/Team"));
        assertEquals(List.of(""), context.get("aws:PrincipalTag/Empty"));
        context.clear();
        iamService.resolveCallerArns(key).orElseThrow().putPrincipalKeys(context);
        assertEquals(List.of("other"), context.get("aws:PrincipalTag/Team"));
        user.getTags().clear();
        context.clear();
        iamService.resolveCallerArns(key).orElseThrow().putPrincipalKeys(context);
        assertTrue(context.keySet().stream().noneMatch(k -> k.startsWith("aws:PrincipalTag/")));
    }

    @Test
    void userAndFederatedSessionsCarryTheUsersTagsButRootSessionsDoNot() {
        IamUser user = iamService.createUser("tagged", "/");
        user.setTags(Map.of("Team", "platform"));
        String key = iamService.createAccessKey("tagged").getAccessKeyId();
        Instant expiration = Instant.now().plusSeconds(3600);
        iamService.registerIssuedSession("ASIAUSER", "secret", "token", null, expiration,
                null, "000000000000", key);
        iamService.registerIssuedSession("ASIAFEDERATED", "secret", "token",
                "arn:aws:sts::000000000000:federated-user/tagged", expiration, null, "000000000000", key);
        iamService.registerIssuedSession("ASIAROOT", "secret", "token", null, expiration,
                null, "000000000000", "test");
        Map<String, List<String>> context = new LinkedHashMap<>();
        // The federated user's own half of what the guide gives it: "the session principal tags
        // include the user tags and the passed session tags".
        for (String session : List.of("ASIAUSER", "ASIAFEDERATED")) {
            context.clear();
            iamService.resolveCallerArns(session).orElseThrow().putPrincipalKeys(context);
            assertEquals(List.of("platform"), context.get("aws:PrincipalTag/Team"));
        }
        context.clear();
        iamService.resolveCallerArns("ASIAROOT").orElseThrow().putPrincipalKeys(context);
        assertFalse(context.containsKey("aws:PrincipalTag/Team"));
    }

    /**
     * A session's own tags are principal tags of its requests, over the tags of the identity it
     * acts as: "when you request a session, you can specify principal tags as the session tags.
     * The tags apply to requests that you make using the session's credentials."
     */
    @Test
    void sessionTagsArePublishedOverTheTagsOfTheIdentityTheSessionActsAs() {
        IamRole role = iamService.createRole("Tagged", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        role.setTags(Map.of("Team", "role-team", "Owner", "platform"));
        iamService.registerSession("ASIASESSIONTAGS", "secret", "token", role.getArn(),
                Instant.now().plusSeconds(3600), null, "000000000000", "tagged", "AROATAGGED:tagged");
        iamService.recordSessionTags("ASIASESSIONTAGS", Map.of("Team", "session-team", "Project", "atlas"),
                List.of());

        Map<String, List<String>> context = new LinkedHashMap<>();
        iamService.resolveCallerArns("ASIASESSIONTAGS").orElseThrow().putPrincipalKeys(context);

        assertEquals(List.of("session-team"), context.get("aws:PrincipalTag/Team"));
        assertEquals(List.of("atlas"), context.get("aws:PrincipalTag/Project"));
        assertEquals(List.of("platform"), context.get("aws:PrincipalTag/Owner"));
    }

    /**
     * The key a session tag replaces is matched without case, as IAM matches a tag key on a user or
     * a role: a new session tag overrides an existing one "regardless of character case", and the
     * spelling published is the session's own.
     */
    @Test
    void aSessionTagReplacesTheIdentityTagOfThatKeyWhateverItsCase() {
        IamRole role = iamService.createRole("CaseTagged", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        role.setTags(Map.of("department", "finance"));
        iamService.registerSession("ASIACASETAGS", "secret", "token", role.getArn(),
                Instant.now().plusSeconds(3600), null, "000000000000", "cased", "AROACASED:cased");
        iamService.recordSessionTags("ASIACASETAGS", Map.of("Department", "engineering"), List.of());

        Map<String, List<String>> context = new LinkedHashMap<>();
        iamService.resolveCallerArns("ASIACASETAGS").orElseThrow().putPrincipalKeys(context);

        assertEquals(List.of("engineering"), context.get("aws:PrincipalTag/Department"));
        assertFalse(context.containsKey("aws:PrincipalTag/department"));
    }

    /**
     * Two session tags whose keys differ only in case are one tag, the later winning, as a tag key
     * on an identity is: "you cannot have separate Department and department tag keys". Kept as two
     * they would reach a policy as one key with the other's value dropped.
     */
    @Test
    void sessionTagsThatDifferOnlyInCaseAreOneTag() {
        IamRole role = iamService.createRole("OneTag", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        iamService.registerSession("ASIAONETAG", "secret", "token", role.getArn(),
                Instant.now().plusSeconds(3600), null, "000000000000", "one", "AROAONE:one");
        Map<String, String> sent = new LinkedHashMap<>();
        sent.put("Team", "first");
        sent.put("team", "second");
        iamService.recordSessionTags("ASIAONETAG", sent, List.of());

        Map<String, List<String>> context = new LinkedHashMap<>();
        iamService.resolveCallerArns("ASIAONETAG").orElseThrow().putPrincipalKeys(context);

        assertEquals(List.of("second"), context.get("aws:PrincipalTag/team"));
        assertFalse(context.containsKey("aws:PrincipalTag/Team"));
    }

    /**
     * Only the tags whose keys a session set as transitive pass down to a session assumed from it:
     * "if you set a tag key as transitive, the corresponding key and value passes to subsequent
     * sessions in a role chain", and by default none does. A key naming no tag of the session
     * selects nothing, there being no tag of that key to carry, and the keys are matched against
     * the tags without regard to case, as a tag key is everywhere else here.
     */
    @Test
    void onlyTheTagsNamedTransitivePassDownFromASession() {
        IamRole role = iamService.createRole("Chained", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        iamService.registerSession("ASIATRANSITIVE", "secret", "token", role.getArn(),
                Instant.now().plusSeconds(3600), null, "000000000000", "chain", "AROACHAIN:chain");
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("Team", "platform");
        tags.put("Scratch", "local");
        iamService.recordSessionTags("ASIATRANSITIVE", tags, List.of("team", "Absent"));

        assertEquals(Map.of("Team", "platform"),
                iamService.callerTransitiveSessionTags("ASIATRANSITIVE"));

        iamService.registerSession("ASIAUNTRANSITIVE", "secret", "token", role.getArn(),
                Instant.now().plusSeconds(3600), null, "000000000000", "none", "AROANONE:none");
        iamService.recordSessionTags("ASIAUNTRANSITIVE", tags, List.of());

        assertTrue(iamService.callerTransitiveSessionTags("ASIAUNTRANSITIVE").isEmpty(),
                "no transitive key named means nothing passes down");
        assertTrue(iamService.callerTransitiveSessionTags("AKIALONGTERMKEY").isEmpty(),
                "a long-term key has no session behind it to pass anything down");
    }

    /** A federated user's session tags join the tags of the user whose key minted the session. */
    @Test
    void federatedSessionTagsJoinTheIssuingUsersTags() {
        IamUser user = iamService.createUser("federated-tagged", "/");
        user.setTags(Map.of("Team", "platform"));
        String key = iamService.createAccessKey("federated-tagged").getAccessKeyId();
        iamService.registerIssuedSession("ASIAFEDTAGS", "secret", "token",
                "arn:aws:sts::000000000000:federated-user/federated-tagged",
                Instant.now().plusSeconds(3600), null, "000000000000", key);
        iamService.recordSessionTags("ASIAFEDTAGS", Map.of("Project", "atlas"), List.of());

        Map<String, List<String>> context = new LinkedHashMap<>();
        iamService.resolveCallerArns("ASIAFEDTAGS").orElseThrow().putPrincipalKeys(context);

        assertEquals(List.of("platform"), context.get("aws:PrincipalTag/Team"));
        assertEquals(List.of("atlas"), context.get("aws:PrincipalTag/Project"));
    }

    @Test
    void roleSessionPrincipalTagsComeFromTheStoredRoleWithItsPath() {
        IamRole role = iamService.createRole("Worker", "/teams/platform/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        role.setTags(Map.of("Team", "platform"));
        iamService.registerSession("ASIATAGGEDROLE", "secret", "token", role.getArn(),
                Instant.now().plusSeconds(3600), null, "000000000000", "worker", "AROAWORKER:worker");
        Map<String, List<String>> context = new LinkedHashMap<>();
        iamService.resolveCallerArns("ASIATAGGEDROLE").orElseThrow().putPrincipalKeys(context);
        assertEquals(List.of("platform"), context.get("aws:PrincipalTag/Team"));
        role.setTags(Map.of());
        context.clear();
        iamService.resolveCallerArns("ASIATAGGEDROLE").orElseThrow().putPrincipalKeys(context);
        assertFalse(context.containsKey("aws:PrincipalTag/Team"));
    }

    @Test
    void simulationStillRequiresCallerSuppliedPrincipalTags() {
        IamUser user = iamService.createUser("tagged", "/");
        user.setTags(Map.of("Team", "platform"));
        Map<String, List<String>> context = new LinkedHashMap<>();
        iamService.simulationPrincipalKeys(user.getArn()).orElseThrow().putPrincipalKeys(context);
        assertFalse(context.containsKey("aws:PrincipalTag/Team"));
        assertEquals(List.of("tagged"), context.get("aws:username"));
    }

    @Test
    void callerArnsSayWhetherAPermissionsBoundaryIsAttached() {
        IamService service = iamService(false);
        String boundaryArn = service.createPolicy("bound", "/", null, ALL_S3, null).getArn();
        service.createUser("alice", "/");
        String aliceKey = service.createAccessKey("alice").getAccessKeyId();
        service.createRole("Worker", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        service.registerSession("ASIABOUNDEDROLE", "secret", "token",
                "arn:aws:iam::000000000000:role/Worker", Instant.parse("2100-01-01T00:00:00Z"), null,
                "000000000000", "s", "AROAWORKER:s");

        assertFalse(service.resolveCallerArns(aliceKey).orElseThrow().permissionsBoundary());
        assertFalse(service.resolveCallerArns("ASIABOUNDEDROLE").orElseThrow().permissionsBoundary());

        service.putUserPermissionsBoundary("alice", boundaryArn);
        service.putRolePermissionsBoundary("Worker", boundaryArn);

        assertTrue(service.resolveCallerArns(aliceKey).orElseThrow().permissionsBoundary());
        assertTrue(service.resolveCallerArns("ASIABOUNDEDROLE").orElseThrow().permissionsBoundary());
    }

    @Test
    void sessionExpiryFollowsTheInjectedClock() {
        MutableClock clock = new MutableClock();
        IamService service = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"), false, clock);
        service.createRole("ClockRole", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        Map<String, Predicate<String>> lookups = new LinkedHashMap<>();
        lookups.put("secret key", key -> service.findSecretKey(key, "token").isPresent());
        lookups.put("account", key -> service.resolveAccountId(key).isPresent());
        lookups.put("caller context", key -> service.resolveCallerContext(key) != null);
        lookups.put("caller ARNs", key -> service.resolveCallerArns(key).isPresent());
        lookups.put("user ID", key -> service.resolveCallerUserId(key, "token").isPresent());

        int sessionNumber = 0;
        for (Map.Entry<String, Predicate<String>> lookup : lookups.entrySet()) {
            // A fresh session per lookup: some lookups delete a session they find expired.
            String accessKeyId = "ASIACLOCKSESSION" + sessionNumber++;
            service.registerSession(accessKeyId, "secret", "token", "arn:aws:iam::000000000000:role/ClockRole",
                    clock.instant().plusSeconds(60), null, "000000000000", "s", "AROACLOCKROLE:s");
            assertTrue(lookup.getValue().test(accessKeyId), lookup.getKey() + " before expiry");
            clock.advance(Duration.ofSeconds(61));
            assertFalse(lookup.getValue().test(accessKeyId), lookup.getKey() + " after expiry");
        }
    }

    @Test
    void aSessionIsExpiredFromTheInstantItsExpirationNames() {
        // Every lookup, the enforcement check and the sweep draw the same boundary, so none of them
        // accepts a session another one already treats as expired.
        Instant expiration = Instant.parse("2026-01-01T00:01:00Z");
        Map<String, BiPredicate<IamService, String>> expired = new LinkedHashMap<>();
        expired.put("secret key", (service, key) -> service.findSecretKey(key, "token").isEmpty());
        expired.put("account", (service, key) -> service.resolveAccountId(key).isEmpty());
        expired.put("caller context", (service, key) -> service.resolveCallerContext(key) == null);
        expired.put("caller ARNs", (service, key) -> service.resolveCallerArns(key).isEmpty());
        expired.put("user ID", (service, key) -> service.resolveCallerUserId(key, "token").isEmpty());
        expired.put("enforcement", (service, key) -> service.isExpiredSession(key, expiration));
        expired.put("expired token", (service, key) -> service.isExpiredSessionToken(key, "token"));
        expired.put("sweep", (service, key) -> service.sweepExpiredSessions() == 1);

        for (Map.Entry<String, BiPredicate<IamService, String>> check : expired.entrySet()) {
            // A fresh service per check: some checks delete a session they find expired.
            IamService service = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                    new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                    new InMemoryStorage<>(), new InMemoryStorage<>(),
                    new RegionResolver("us-east-1", "000000000000"), false, Clock.fixed(expiration, ZoneOffset.UTC));
            service.createRole("ClockRole", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
            service.registerSession("ASIABOUNDARYSESSION", "secret", "token",
                    "arn:aws:iam::000000000000:role/ClockRole", expiration, null, "000000000000", "s",
                    "AROACLOCKROLE:s");
            assertTrue(check.getValue().test(service, "ASIABOUNDARYSESSION"), check.getKey());
        }
    }

    @Test
    void theExpiredSessionSweepFollowsTheInjectedClock() {
        // The presigned URL generator sweeps every stored session on its first URL, so a session
        // live on the clock, as a Sign-In session is in tests, has to survive it.
        MutableClock clock = new MutableClock();
        IamService service = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"), false, clock);
        service.registerSession("ASIALIVESESSION", "secret", "token", "arn:aws:iam::000000000000:role/ClockRole",
                clock.instant().plusSeconds(60), null, "000000000000", "s", "AROACLOCKROLE:s");
        service.registerSession("ASIAPASTSESSION", "secret", "token", "arn:aws:iam::000000000000:role/ClockRole",
                clock.instant().minusSeconds(1), null, "000000000000", "s", "AROACLOCKROLE:s");

        assertEquals(1, service.sweepExpiredSessions());
        assertTrue(service.findSecretKey("ASIALIVESESSION", "token").isPresent());

        clock.advance(Duration.ofSeconds(61));
        assertEquals(1, service.sweepExpiredSessions());
    }

    @Test
    void anExpiredSessionIsToldApartOnlyWithItsOwnToken() {
        // Signature validation asks once the secret-key lookup has found nothing, to answer a session
        // past its expiry as expired rather than as a key that exists nowhere.
        MutableClock clock = new MutableClock();
        IamService service = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"), false, clock);
        service.registerSession("ASIACLOCKSESSION", "secret", "token", "arn:aws:iam::000000000000:role/ClockRole",
                clock.instant().plusSeconds(60), null, "000000000000", "s", "AROACLOCKROLE:s");

        assertFalse(service.isExpiredSessionToken("ASIACLOCKSESSION", "token"), "a live session");
        clock.advance(Duration.ofSeconds(61));
        assertTrue(service.findSecretKey("ASIACLOCKSESSION", "token").isEmpty());
        assertTrue(service.isExpiredSessionToken("ASIACLOCKSESSION", "token"), "an expired session");
        // Without its token the session stays as unknown as a key that exists nowhere.
        assertFalse(service.isExpiredSessionToken("ASIACLOCKSESSION", "another-token"), "another token");
        assertFalse(service.isExpiredSessionToken("ASIACLOCKSESSION", null), "no token");
        assertFalse(service.isExpiredSessionToken("ASIANOSUCHSESSION", "token"), "a key that exists nowhere");
    }

    private static final String READ_S3 = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"}]}""";
    private static final String ALL_S3 = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"}]}""";

    /**
     * The Deny every federated session carries: each IAM operation, and each STS operation but the three the reference
     * names, "You cannot call any AWS STS operations except GetCallerIdentity, GetScopedCredentials, or
     * GetDelegatedAccessToken." An action that is no operation, as iam:PassRole or sts:GetServiceBearerToken, is not
     * denied.
     */
    private static void assertFederatedUserLimits(String policy) throws Exception {
        JsonNode statement = JacksonConfig.jsonMapper().readTree(policy).path("Statement").get(0);
        assertEquals("Deny", statement.path("Effect").asString());
        Set<String> denied = new HashSet<>();
        statement.path("Action").forEach(action -> denied.add(action.asString()));
        assertTrue(denied.containsAll(Set.of("iam:ListUsers", "iam:CreateUser", "sts:GetSessionToken",
                "sts:AssumeRole", "sts:GetAccessKeyInfo")), denied.toString());
        for (String reached : List.of("sts:GetCallerIdentity", "sts:GetScopedCredentials",
                "sts:GetDelegatedAccessToken", "iam:PassRole", "sts:GetServiceBearerToken")) {
            assertFalse(denied.contains(reached), reached);
        }
        assertFalse(denied.stream().anyMatch(action -> action.endsWith("*")), denied.toString());
    }

    /** A session that is no credential at all: unknown to every lookup, so nothing can act on its behalf. */
    private static void assertNotACredential(IamService service, String accessKeyId) {
        assertFalse(service.isKnownAccessKey(accessKeyId));
        assertNull(service.resolveCallerContext(accessKeyId));
        assertTrue(service.resolveCallerArns(accessKeyId).isEmpty());
        assertTrue(service.findSecretKey(accessKeyId, "token").isEmpty());
    }

    @Test
    void aSessionTokenActsAsTheUserWhoseKeyMintedIt() {
        IamService service = iamService(false);
        IamUser alice = service.createUser("alice", "/team/");
        service.putUserPolicy("alice", "read", READ_S3);
        String aliceKey = service.createAccessKey("alice").getAccessKeyId();
        service.registerIssuedSession("ASIASESSIONTOKEN", "secret", "token", null,
                Instant.now().plusSeconds(3600), null, "000000000000", aliceKey);

        CallerContext context = service.resolveCallerContext("ASIASESSIONTOKEN");

        assertEquals(List.of(READ_S3), context.identityPolicies());
        assertNull(context.sessionPolicyDocument());
        // Acting as the user means carrying the user's principal keys, aws:username included:
        // the guide gives one to an IAM user and to no other principal.
        assertSessionCaller(new IamService.CallerArns(alice.getArn(), alice.getArn(),
                        IamService.CallerArns.TYPE_USER, alice.getUserId(), "alice")
                        .withSessionMfa(new IamService.CallerArns.SessionMfa(false, 0)),
                service.resolveCallerArns("ASIASESSIONTOKEN").orElseThrow());
        assertEquals(alice.getUserId(), service.resolveCallerUserId("ASIASESSIONTOKEN", "token").orElseThrow());
    }

    @Test
    void aSessionTokenTheAccountRootMintedActsAsTheRoot() {
        IamService service = iamService(false);
        service.registerIssuedSession("ASIAROOTSESSION", "secret", "token", null,
                Instant.now().plusSeconds(3600), null, "000000000000", "000000000000");

        // Allowed everything, as the root is, but through a context the filter bounds by the
        // account's SCPs, rather than the null that lets a credential through unevaluated.
        CallerContext context = service.resolveCallerContext("ASIAROOTSESSION");
        assertEquals(1, context.identityPolicies().size());
        // "aws:userid: AWS account ID" and no aws:username, which the guide lists as not
        // present for the account root.
        assertSessionCaller(new IamService.CallerArns("arn:aws:iam::000000000000:root",
                        "arn:aws:iam::000000000000:root", IamService.CallerArns.TYPE_ACCOUNT,
                        "000000000000", null)
                        .withSessionMfa(new IamService.CallerArns.SessionMfa(false, 0)),
                service.resolveCallerArns("ASIAROOTSESSION").orElseThrow());
    }

    @Test
    void aSessionTokenMintedWithAKeyIamDoesNotKnowActsAsTheRoot() {
        IamService service = iamService(false);
        service.registerIssuedSession("ASIAFROMUNKNOWNKEY", "secret", "token", null,
                Instant.now().plusSeconds(3600), null, "000000000000", "AKIAIOSFODNN7EXAMPLE");

        // Floci treats a key IAM does not know as the account root, and the session it mints the same.
        assertNull(service.resolveCallerContext("AKIAIOSFODNN7EXAMPLE"));
        assertEquals(1, service.resolveCallerContext("ASIAFROMUNKNOWNKEY").identityPolicies().size());
        assertEquals("arn:aws:iam::000000000000:root",
                service.resolveCallerArns("ASIAFROMUNKNOWNKEY").orElseThrow().callerArn());
    }

    @Test
    void aSessionTokenMintedWithAnotherSessionsKeyIsNoCredential() {
        IamService service = iamService(false);
        service.createRole("Worker", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        service.putRolePolicy("Worker", "all", ALL_S3);
        service.registerSession("ASIAROLESESSION", "secret", "token",
                "arn:aws:iam::000000000000:role/Worker", Instant.now().plusSeconds(3600), null,
                "000000000000", "s", "AROAWORKER:s");
        // GetSessionToken and GetFederationToken take long-term credentials only.
        service.registerIssuedSession("ASIAFROMSESSION", "secret", "token", null,
                Instant.now().plusSeconds(3600), null, "000000000000", "ASIAROLESESSION");

        assertNotACredential(service, "ASIAFROMSESSION");
    }

    @Test
    void aSessionTokenReachesIamOnlyWhereADeviceMintedIt() {
        IamService service = iamService(false);
        service.createUser("alice", "/");
        String aliceKey = service.createAccessKey("alice").getAccessKeyId();
        service.registerIssuedSession("ASIANODEVICE", "secret", "token", null,
                Instant.now().plusSeconds(3600), null, "000000000000", aliceKey);
        service.registerIssuedSession("ASIABEHINDDEVICE", "secret", "token", null,
                Instant.now().plusSeconds(3600), null, "000000000000", aliceKey);
        service.recordSessionMfa("ASIABEHINDDEVICE", Instant.now());

        // "You cannot call any IAM API operations unless MFA authentication information is
        // included in the request."
        assertEquals("Cannot call ListUsers with session credentials that include no MFA information",
                service.sessionTokenRefusal("ASIANODEVICE", "iam:ListUsers").orElseThrow());
        assertTrue(service.sessionTokenRefusal("ASIABEHINDDEVICE", "iam:ListUsers").isEmpty());
        // "You cannot call any AWS STS API except AssumeRole, GetCallerIdentity, GetScopedCredentials,
        // GetWebIdentityToken, or GetDelegatedAccessToken.", which is not conditioned on a device, so the
        // one minted behind it reaches no more of STS than the other.
        assertEquals("Cannot call GetAccessKeyInfo with session credentials",
                service.sessionTokenRefusal("ASIABEHINDDEVICE", "sts:GetAccessKeyInfo").orElseThrow());
        for (String reached : List.of("AssumeRole", "GetCallerIdentity", "GetScopedCredentials", "GetWebIdentityToken",
                "GetDelegatedAccessToken")) {
            assertTrue(service.sessionTokenRefusal("ASIANODEVICE", "sts:" + reached).isEmpty(), reached);
        }
        // Every other namespace is the policies' business rather than the credential's, and an
        // action that names none is nobody's to refuse.
        assertTrue(service.sessionTokenRefusal("ASIANODEVICE", "s3:GetObject").isEmpty());
        assertTrue(service.sessionTokenRefusal("ASIANODEVICE", "iam").isEmpty());
        assertTrue(service.sessionTokenRefusal("ASIANODEVICE", null).isEmpty());
    }

    @Test
    void onlyASessionTokenCarriesTheseLimits() {
        IamService service = iamService(false);
        service.createUser("alice", "/");
        String aliceKey = service.createAccessKey("alice").getAccessKeyId();
        service.createRole("Worker", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        service.registerSession("ASIAROLESESSION", "secret", "token",
                "arn:aws:iam::000000000000:role/Worker", Instant.now().plusSeconds(3600), null,
                "000000000000", "s", "AROAWORKER:s");
        service.registerIssuedSession("ASIAFEDERATED", "secret", "token",
                "arn:aws:sts::000000000000:federated-user/Bob", Instant.now().plusSeconds(3600),
                null, "000000000000", aliceKey);

        // An assumed-role session reaches whatever its role allows: AWS keeps GetFederationToken
        // and GetSessionToken from it, and both operations turn it away themselves.
        assertTrue(service.sessionTokenRefusal("ASIAROLESESSION", "iam:ListUsers").isEmpty());
        assertTrue(service.sessionTokenRefusal("ASIAROLESESSION", "sts:GetAccessKeyInfo").isEmpty());
        // An operation called with long-term credentials alone takes no session at all.
        for (String session : List.of("ASIAROLESESSION", "ASIAFEDERATED")) {
            assertEquals("Cannot call GetFederationToken with session credentials",
                    service.sessionTokenRefusal(session, "sts:GetFederationToken").orElseThrow());
        }
        assertTrue(service.sessionTokenRefusal(aliceKey, "sts:GetFederationToken").isEmpty());
        // A federated session carries limits of its own, as the Deny in the context it resolves to.
        assertTrue(service.sessionTokenRefusal("ASIAFEDERATED", "iam:ListUsers").isEmpty());
        // A long-term key carries none, and neither does a key no session matches.
        assertTrue(service.sessionTokenRefusal(aliceKey, "iam:ListUsers").isEmpty());
        assertTrue(service.sessionTokenRefusal("ASIANOSUCHSESSION", "iam:ListUsers").isEmpty());
    }

    @Test
    void aSessionTokenMintedWithADeactivatedKeyIsNoCredential() {
        IamService service = iamService(false);
        service.createUser("alice", "/");
        service.putUserPolicy("alice", "all", ALL_S3);
        String aliceKey = service.createAccessKey("alice").getAccessKeyId();
        service.updateAccessKey("alice", aliceKey, "Inactive");
        service.registerIssuedSession("ASIAFROMINACTIVEKEY", "secret", "token", null,
                Instant.now().plusSeconds(3600), null, "000000000000", aliceKey);

        assertNotACredential(service, "ASIAFROMINACTIVEKEY");
    }

    @Test
    void aSessionTokenMintedWithAnotherAccountsKeyIsNoCredential() {
        // A key IAM holds in another account is not one it does not know: it does not stand for this
        // account's root, the way a key no account holds does.
        AccountAwareStorageBackend<AccessKey> accessKeys = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        accessKeys.putForAccount("111122223333", "AKIAFOREIGNEXAMPLE",
                new AccessKey("AKIAFOREIGNEXAMPLE", "secret", "worker"));
        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());
        service.registerIssuedSession("ASIAFROMFOREIGNKEY", "secret", "token", null,
                Instant.now().plusSeconds(3600), null, "000000000000", "AKIAFOREIGNEXAMPLE");

        assertNotACredential(service, "ASIAFROMFOREIGNKEY");
    }

    @Test
    void aSessionsIssuerSurvivesPersistence() throws Exception {
        SessionCredential session = new SessionCredential("ASIAPERSISTED", "secret", "token", null,
                Instant.now().plusSeconds(3600), null, "000000000000");
        session.setIssuerArn("arn:aws:iam::000000000000:user/alice");
        session.setIssuerUserId("AIDAALICE");
        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();

        SessionCredential restored = mapper.readValue(mapper.writeValueAsBytes(session), SessionCredential.class);

        assertEquals("arn:aws:iam::000000000000:user/alice", restored.getIssuerArn());
        assertEquals("AIDAALICE", restored.getIssuerUserId());
    }

    @Test
    void aSessionTokenOfAUserRecreatedUnderTheSameNameIsNoCredential() {
        IamService service = iamService(false);
        service.createUser("alice", "/");
        String aliceKey = service.createAccessKey("alice").getAccessKeyId();
        service.registerIssuedSession("ASIASESSIONTOKEN", "secret", "token", null,
                Instant.now().plusSeconds(3600), null, "000000000000", aliceKey);
        service.deleteAccessKey("alice", aliceKey);
        service.deleteUser("alice");
        service.createUser("alice", "/");
        service.putUserPolicy("alice", "all", ALL_S3);

        assertNotACredential(service, "ASIASESSIONTOKEN");
    }

    @Test
    void aFederatedSessionGetsItsUsersPermissionsOnlyThroughItsSessionPolicyAndNeverARoles() throws Exception {
        IamService service = iamService(false);
        service.createUser("alice", "/");
        service.putUserPolicy("alice", "read", READ_S3);
        String aliceKey = service.createAccessKey("alice").getAccessKeyId();
        // A role with the federated user's name is not the federated user.
        service.createRole("Bob", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        service.putRolePolicy("Bob", "all", ALL_S3);
        String federatedArn = "arn:aws:sts::000000000000:federated-user/Bob";
        service.registerIssuedSession("ASIAWITHPOLICY", "secret", "token", federatedArn,
                Instant.now().plusSeconds(3600), ALL_S3, "000000000000", aliceKey);

        CallerContext withPolicy = service.resolveCallerContext("ASIAWITHPOLICY");
        assertEquals(2, withPolicy.identityPolicies().size());
        assertEquals(READ_S3, withPolicy.identityPolicies().getFirst());
        assertFederatedUserLimits(withPolicy.identityPolicies().getLast());
        assertEquals(ALL_S3, withPolicy.sessionPolicyDocument());
        // The same aws:userid both ways, since one derivation now serves both readers, and no
        // aws:username: the guide lists it as not present for a federated user. No MFA state
        // either, the same guide putting federated identities with the long-term keys, so this
        // session publishes neither MFA key where every other session publishes the first.
        assertSessionCaller(new IamService.CallerArns(federatedArn, federatedArn,
                        IamService.CallerArns.TYPE_FEDERATED_USER, "000000000000:Bob", null),
                service.resolveCallerArns("ASIAWITHPOLICY").orElseThrow());
        assertEquals("000000000000:Bob", service.resolveCallerUserId("ASIAWITHPOLICY", "token").orElseThrow());
    }

    @Test
    void aFederatedSessionWithoutASessionPolicyKeepsOnlyItsUsersExplicitDenies() throws Exception {
        IamService service = iamService(false);
        service.createUser("alice", "/");
        service.putUserPolicy("alice", "mixed", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:*","Resource":"*"},
                  {"Effect":"Deny","Action":"s3:DeleteObject","Resource":"*"}]}""");
        String boundaryArn = service.createPolicy("bound", "/", null, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:*","Resource":"*"},
                  {"Effect":"Deny","Action":"s3:PutObject","Resource":"*"}]}""", null).getArn();
        service.putUserPermissionsBoundary("alice", boundaryArn);
        String aliceKey = service.createAccessKey("alice").getAccessKeyId();
        service.registerIssuedSession("ASIAWITHOUTPOLICY", "secret", "token",
                "arn:aws:sts::000000000000:federated-user/Bob", Instant.now().plusSeconds(3600), null,
                "000000000000", aliceKey);

        // No permissions of its own (STS API Reference, GetFederationToken), but its user's explicit
        // denies, from its policies and its boundary, still apply to what a resource policy grants it.
        CallerContext context = service.resolveCallerContext("ASIAWITHOUTPOLICY");
        assertEquals(2, context.identityPolicies().size());
        assertFederatedUserLimits(context.identityPolicies().getLast());
        JsonNode statements = JacksonConfig.jsonMapper().readTree(context.identityPolicies().getFirst()).path("Statement");
        assertEquals(2, statements.size());
        for (JsonNode statement : statements) {
            assertEquals("Deny", statement.path("Effect").asString());
        }
        assertEquals("s3:DeleteObject", statements.get(0).path("Action").asString());
        assertEquals("s3:PutObject", statements.get(1).path("Action").asString());
        assertNull(context.sessionPolicyDocument());
        assertNull(context.boundaryPolicyDocument());
    }

    @Test
    void aFederatedSessionStoredWithoutItsIssuerIsNoCredential() {
        IamService service = iamService(false);
        service.createRole("Bob", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        service.putRolePolicy("Bob", "all", ALL_S3);
        // How sessions were stored before the issuer was recorded.
        service.registerSession("ASIALEGACYFEDERATED", "secret", "token",
                "arn:aws:sts::000000000000:federated-user/Bob", Instant.now().plusSeconds(3600), ALL_S3,
                "000000000000");

        assertNotACredential(service, "ASIALEGACYFEDERATED");
    }

    @Test
    void ec2SessionMarkerSurvivesPersistenceAndExpiredCredentialsCannotAuthenticate() throws Exception {
        SessionCredential expired = new SessionCredential("ASIAEXPIREDEC2", "secret", "token",
                "arn:aws:iam::123456789012:role/worker", Instant.now().minusSeconds(1), null, "123456789012");
        expired.setEc2InstanceId("i-expired");
        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        SessionCredential restored = mapper.readValue(mapper.writeValueAsBytes(expired), SessionCredential.class);
        assertEquals("i-expired", restored.getEc2InstanceId());
        AccountAwareStorageBackend<SessionCredential> stored = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        IamService service = iamService(false, new InMemoryStorage<>(), stored);
        service.registerEc2InstanceSession(restored);
        assertTrue(service.findSecretKey(restored.getAccessKeyId(), "token").isEmpty());
        IamService restarted = iamService(false, new InMemoryStorage<>(), stored);
        assertEquals(1, restarted.sweepOrphanedEc2InstanceSessions());
        assertTrue(stored.getForAccount("123456789012", restored.getAccessKeyId()).isEmpty());
    }

    @Test
    void ecsTaskRoleSessionUsesTaskIdentityTokenAndOwningAccount() {
        SessionCredential session = new SessionCredential("ASIAECSSESSION", "secret", "token",
                "arn:aws:iam::123456789012:role/path/worker", Instant.now().plusSeconds(3600), null, "123456789012");
        session.setEcsTaskArn("arn:aws:ecs:us-east-1:123456789012:task/cluster/abc123");
        AccountAwareStorageBackend<SessionCredential> stored = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        iamService = iamService(false, new InMemoryStorage<>(), stored);
        iamService.registerEcsTaskRoleSession(session);
        assertTrue(stored.getForAccount("000000000000", session.getAccessKeyId()).isEmpty());
        assertEquals("arn:aws:ecs:us-east-1:123456789012:task/cluster/abc123",
                stored.getForAccount("123456789012", session.getAccessKeyId()).orElseThrow().getEcsTaskArn());

        iamService.registerSession("ASIAOTHER", "other-secret", "other-token", session.getRoleArn(),
                Instant.now().plusSeconds(3600), null);
        assertEquals(1, iamService.sweepOrphanedEcsTaskRoleSessions());
        assertTrue(iamService.findSecretKey(session.getAccessKeyId(), "token").isEmpty());
        assertTrue(iamService.findSecretKey("ASIAOTHER", "other-token").isPresent());
    }

    @Test
    void ecsTaskRoleSessionMarkerSurvivesPersistenceAndExpiredCredentialsCannotAuthenticate() throws Exception {
        SessionCredential expired = new SessionCredential("ASIAEXPIREDECS", "secret", "token",
                "arn:aws:iam::123456789012:role/worker", Instant.now().minusSeconds(1), null, "123456789012");
        expired.setEcsTaskArn("arn:aws:ecs:us-east-1:123456789012:task/cluster/expired");
        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        SessionCredential restored = mapper.readValue(mapper.writeValueAsBytes(expired), SessionCredential.class);
        assertEquals("arn:aws:ecs:us-east-1:123456789012:task/cluster/expired", restored.getEcsTaskArn());
        AccountAwareStorageBackend<SessionCredential> stored = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        IamService service = iamService(false, new InMemoryStorage<>(), stored);
        service.registerEcsTaskRoleSession(restored);
        assertTrue(service.findSecretKey(restored.getAccessKeyId(), "token").isEmpty());
        IamService restarted = iamService(false, new InMemoryStorage<>(), stored);
        assertEquals(1, restarted.sweepOrphanedEcsTaskRoleSessions());
        assertTrue(stored.getForAccount("123456789012", restored.getAccessKeyId()).isEmpty());
    }

    // =========================================================================
    // Users
    // =========================================================================

    @Test
    void createAndGetUser() {
        IamUser user = iamService.createUser("alice", "/");

        assertEquals("alice", user.getUserName());
        assertEquals("/", user.getPath());
        assertNotNull(user.getUserId());
        assertTrue(user.getUserId().startsWith("AIDA"));
        assertEquals("arn:aws:iam::000000000000:user/alice", user.getArn());
        assertNotNull(user.getCreateDate());
    }

    @Test
    void accountSummaryUsesAwsDefaultQuotasAndTracksProviders() {
        Map<String, Long> empty = iamService.getAccountSummary();

        assertEquals(300L, empty.get("GroupsQuota"));
        assertEquals(1000L, empty.get("RolesQuota"));
        assertEquals(1500L, empty.get("PoliciesQuota"));
        assertEquals(1000L, empty.get("InstanceProfilesQuota"));
        assertEquals(10L, empty.get("AttachedPoliciesPerUserQuota"));
        assertEquals(10L, empty.get("AttachedPoliciesPerGroupQuota"));
        assertEquals(20L, empty.get("AttachedPoliciesPerRoleQuota"));
        assertEquals(6144L, empty.get("PolicySizeQuota"));
        assertEquals(2048L, empty.get("UserPolicySizeQuota"));
        assertEquals(5120L, empty.get("GroupPolicySizeQuota"));
        assertEquals(10240L, empty.get("RolePolicySizeQuota"));
        assertEquals(0L, empty.get("Providers"));
        assertEquals(0L, empty.get("AccountAccessKeysPresent"));

        iamService.createUser("summary-user", "/");
        iamService.createAccessKey("summary-user");
        iamService.createOpenIDConnectProvider(
                "https://oidc.example.com/id/SUMMARY", List.of(), List.of("thumbprint"), Map.of());

        assertEquals(1L, iamService.getAccountSummary().get("Providers"));
        assertEquals(0L, iamService.getAccountSummary().get("AccountAccessKeysPresent"));
    }

    @Test
    void createUserDuplicateFails() {
        iamService.createUser("alice", "/");
        assertThrows(AwsException.class, () -> iamService.createUser("alice", "/"));
    }

    @Test
    void createUserRejectsNameThatDiffersOnlyByCase() {
        iamService.createUser("CaseUser", "/");

        AwsException error = assertThrows(AwsException.class,
                () -> iamService.createUser("caseuser", "/"));

        assertEquals("EntityAlreadyExists", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
    }

    @Test
    void getUserNotFoundThrows() {
        assertThrows(AwsException.class, () -> iamService.getUser("nonexistent"));
    }

    @Test
    void deleteUser() {
        iamService.createUser("alice", "/");
        iamService.deleteUser("alice");
        assertThrows(AwsException.class, () -> iamService.getUser("alice"));
    }

    @Test
    void deleteUserWithAttachedPolicyFails() {
        iamService.createUser("alice", "/");
        String policyArn = iamService.createPolicy("MyPolicy", "/", null,
                IDENTITY_POLICY, null).getArn();
        iamService.attachUserPolicy("alice", policyArn);
        assertThrows(AwsException.class, () -> iamService.deleteUser("alice"));
    }

    @Test
    void listUsers() {
        iamService.createUser("alice", "/");
        iamService.createUser("bob", "/team/");
        iamService.createUser("carol", "/admin/");

        List<IamUser> all = iamService.listUsers("/");
        assertEquals(3, all.size());

        List<IamUser> teamOnly = iamService.listUsers("/team/");
        assertEquals(1, teamOnly.size());
        assertEquals("bob", teamOnly.getFirst().getUserName());
    }

    @Test
    void updateUser() {
        iamService.createUser("alice", "/");
        iamService.updateUser("alice", "alice-renamed", "/new/");

        assertThrows(AwsException.class, () -> iamService.getUser("alice"));
        IamUser renamed = iamService.getUser("alice-renamed");
        assertEquals("/new/", renamed.getPath());
    }

    @Test
    void updateUserRejectsAnotherUserNameThatDiffersOnlyByCase() {
        iamService.createUser("CaseUser", "/");
        iamService.createUser("Other", "/");

        AwsException error = assertThrows(AwsException.class,
                () -> iamService.updateUser("Other", "CASEUSER", null));

        assertEquals("EntityAlreadyExists", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
        assertEquals("Other", iamService.getUser("Other").getUserName());
    }

    @Test
    void updateUserAllowsChangingOnlyItsOwnNameCase() {
        iamService.createUser("CaseUser", "/");

        iamService.updateUser("CaseUser", "caseuser", null);

        assertEquals("caseuser", iamService.getUser("caseuser").getUserName());
        assertThrows(AwsException.class, () -> iamService.getUser("CaseUser"));
    }

    @Test
    void tagAndUntagUser() {
        iamService.createUser("alice", "/");
        iamService.tagUser("alice", Map.of("env", "prod", "team", "eng"));
        Map<String, String> tags = iamService.listUserTags("alice");
        assertEquals("prod", tags.get("env"));
        assertEquals("eng", tags.get("team"));

        iamService.untagUser("alice", List.of("team"));
        Map<String, String> tags2 = iamService.listUserTags("alice");
        assertFalse(tags2.containsKey("team"));
        assertTrue(tags2.containsKey("env"));
    }

    @Test
    void tagUserCleansUpPreExistingDuplicateCasedTags() {
        IamUser user = iamService.createUser("dup-tags-user", "/");
        user.getTags().put("Department", "finance");
        user.getTags().put("department", "old-hr");
        assertEquals(2, user.getTags().size());

        iamService.tagUser("dup-tags-user", Map.of("department", "new-hr"));
        Map<String, String> tags = iamService.listUserTags("dup-tags-user");
        assertEquals(1, tags.size());
        assertEquals("new-hr", tags.get("Department"));
    }

    // =========================================================================
    // Login Profiles
    // =========================================================================

    @Test
    void createGetUpdateAndDeleteLoginProfile() {
        iamService.createUser("alice", "/");

        LoginProfile created = iamService.createLoginProfile("alice", "Sup3r$ecret!", false);
        assertEquals("alice", created.getUserName());
        assertFalse(created.isPasswordResetRequired());

        LoginProfile fetched = iamService.getLoginProfile("alice");
        assertEquals("Sup3r$ecret!", fetched.getPassword());

        iamService.updateLoginProfile("alice", "NewP4ssword!", true);
        LoginProfile updated = iamService.getLoginProfile("alice");
        assertEquals("NewP4ssword!", updated.getPassword());
        assertTrue(updated.isPasswordResetRequired());

        iamService.deleteLoginProfile("alice");
        assertThrows(AwsException.class, () -> iamService.getLoginProfile("alice"));
    }

    @Test
    void createLoginProfileTwiceIsEntityAlreadyExists() {
        iamService.createUser("alice", "/");
        iamService.createLoginProfile("alice", "Sup3r$ecret!", false);

        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.createLoginProfile("alice", "AnotherP4ss!", false));
        assertEquals("EntityAlreadyExists", ex.getErrorCode());
    }

    @Test
    void createLoginProfileForUnknownUserIsNoSuchEntity() {
        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.createLoginProfile("ghost", "Sup3r$ecret!", false));
        assertEquals("NoSuchEntity", ex.getErrorCode());
    }

    @Test
    void getLoginProfileForUserWithNoneIsNoSuchEntity() {
        iamService.createUser("alice", "/");

        AwsException ex = assertThrows(AwsException.class, () -> iamService.getLoginProfile("alice"));
        assertEquals("NoSuchEntity", ex.getErrorCode());
    }

    @Test
    void deleteLoginProfileForUserWithNoneIsNoSuchEntity() {
        iamService.createUser("alice", "/");

        AwsException ex = assertThrows(AwsException.class, () -> iamService.deleteLoginProfile("alice"));
        assertEquals("NoSuchEntity", ex.getErrorCode());
    }

    @Test
    void updateLoginProfileLeavesAnOmittedFieldUnchanged() {
        iamService.createUser("alice", "/");
        iamService.createLoginProfile("alice", "Sup3r$ecret!", true);

        // Only PasswordResetRequired supplied: the stored password must survive untouched.
        iamService.updateLoginProfile("alice", null, false);
        LoginProfile afterFlagOnly = iamService.getLoginProfile("alice");
        assertEquals("Sup3r$ecret!", afterFlagOnly.getPassword());
        assertFalse(afterFlagOnly.isPasswordResetRequired());

        // Only Password supplied: the reset-required flag must survive untouched.
        iamService.updateLoginProfile("alice", "NewP4ssword!", null);
        LoginProfile afterPasswordOnly = iamService.getLoginProfile("alice");
        assertEquals("NewP4ssword!", afterPasswordOnly.getPassword());
        assertFalse(afterPasswordOnly.isPasswordResetRequired());
    }

    @Test
    void updateLoginProfileForUserWithNoneIsNoSuchEntity() {
        iamService.createUser("alice", "/");

        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.updateLoginProfile("alice", "NewP4ssword!", null));
        assertEquals("NoSuchEntity", ex.getErrorCode());
    }

    @Test
    void createLoginProfileRejectsPasswordViolatingAccountPolicy() {
        iamService.createUser("alice", "/");
        AccountPasswordPolicy policy = new AccountPasswordPolicy();
        policy.setMinimumPasswordLength(12);
        policy.setRequireSymbols(true);
        policy.setRequireNumbers(true);
        iamService.updateAccountPasswordPolicy(policy);

        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.createLoginProfile("alice", "short", false));
        assertEquals("PasswordPolicyViolation", ex.getErrorCode());
    }

    @Test
    void createLoginProfileAcceptsPasswordSatisfyingAccountPolicy() {
        iamService.createUser("alice", "/");
        AccountPasswordPolicy policy = new AccountPasswordPolicy();
        policy.setMinimumPasswordLength(12);
        policy.setRequireSymbols(true);
        policy.setRequireNumbers(true);
        iamService.updateAccountPasswordPolicy(policy);

        LoginProfile profile = iamService.createLoginProfile("alice", "Sup3r$ecret!", false);
        assertEquals("alice", profile.getUserName());
    }

    @Test
    void changePasswordReplacesThePasswordAndClearsTheResetFlag() {
        iamService.createUser("alice", "/");
        iamService.createLoginProfile("alice", "Sup3r$ecret!", true);

        iamService.changePassword("alice", "Sup3r$ecret!", "An0ther$ecret!");

        LoginProfile profile = iamService.getLoginProfile("alice");
        assertFalse(profile.isPasswordResetRequired(),
                "a self-service change is what clears the reset an administrator required");
        assertNotNull(profile.getPasswordLastChanged());
        // The proof the write took is behavioural rather than a read of the stored field: the
        // new password is now the current one and the old one is not.
        iamService.changePassword("alice", "An0ther$ecret!", "Th1rd$ecret!");
        assertEquals("AccessDenied", assertThrows(AwsException.class,
                () -> iamService.changePassword("alice", "An0ther$ecret!", "F0urth$ecret!"))
                .getErrorCode());
    }

    @Test
    void changePasswordWithTheWrongOldPasswordChangesNothing() {
        iamService.createUser("alice", "/");
        iamService.createLoginProfile("alice", "Sup3r$ecret!", false);

        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.changePassword("alice", "N0tTheOne!", "An0ther$ecret!"));

        assertEquals("AccessDenied", ex.getErrorCode());
        assertEquals(403, ex.getHttpStatus());
        assertEquals(PASSWORD_CHANGE_REFUSAL, ex.getMessage());
        // The refusal left the password alone, so the original still changes it.
        iamService.changePassword("alice", "Sup3r$ecret!", "An0ther$ecret!");
    }

    @Test
    void changePasswordChecksTheOldPasswordBeforeTheAccountPolicy() {
        iamService.createUser("alice", "/");
        iamService.createLoginProfile("alice", "Sup3r$ecret!", false);
        AccountPasswordPolicy policy = new AccountPasswordPolicy();
        policy.setMinimumPasswordLength(12);
        iamService.updateAccountPasswordPolicy(policy);

        // Both halves of the request are wrong. A caller who cannot prove the current password is
        // told that and nothing about what the policy would have required.
        AwsException both = assertThrows(AwsException.class,
                () -> iamService.changePassword("alice", "N0tTheOne!", "short"));
        assertEquals("AccessDenied", both.getErrorCode());
        assertEquals(403, both.getHttpStatus());
        assertEquals(PASSWORD_CHANGE_REFUSAL, both.getMessage());

        // The same new password on its own is refused by the policy and named the rule it
        // broke, so the answer above is the order the two checks run in rather than a policy
        // that had nothing to say.
        AwsException policyOnly = assertThrows(AwsException.class,
                () -> iamService.changePassword("alice", "Sup3r$ecret!", "short"));
        assertEquals("PasswordPolicyViolation", policyOnly.getErrorCode());
        assertEquals(400, policyOnly.getHttpStatus());
        assertTrue(policyOnly.getMessage().contains("a minimum length of 12"),
                policyOnly.getMessage());
        // The password is untouched by both, so the original still changes it.
        iamService.changePassword("alice", "Sup3r$ecret!", "An0ther$ecret!");
    }

    @Test
    void changePasswordHoldsTheNewPasswordToTheAccountPolicy() {
        iamService.createUser("alice", "/");
        iamService.createLoginProfile("alice", "Sup3r$ecret!", false);
        AccountPasswordPolicy policy = new AccountPasswordPolicy();
        policy.setMinimumPasswordLength(12);
        policy.setRequireSymbols(true);
        policy.setRequireNumbers(true);
        iamService.updateAccountPasswordPolicy(policy);

        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.changePassword("alice", "Sup3r$ecret!", "short"));

        assertEquals("PasswordPolicyViolation", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        // The rule the password broke is named, the same as it is to an administrator setting it.
        assertTrue(ex.getMessage().contains("a minimum length of 12"), ex.getMessage());
        assertTrue(assertThrows(AwsException.class,
                () -> iamService.updateLoginProfile("alice", "short", null))
                .getMessage().contains("a minimum length of 12"));
        iamService.changePassword("alice", "Sup3r$ecret!", "An0ther$ecret!");
    }

    @Test
    void changePasswordNamesTheMemberThatFailedItsConstraint() {
        iamService.createUser("alice", "/");
        iamService.createLoginProfile("alice", "Sup3r$ecret!", false);

        AwsException missing = assertThrows(AwsException.class,
                () -> iamService.changePassword("alice", null, "An0ther$ecret!"));
        assertEquals("ValidationError", missing.getErrorCode());
        assertTrue(missing.getMessage().contains("Value at 'oldPassword'"), missing.getMessage());

        // An empty member is a value that fails the pattern rather than a member never supplied,
        // and the message names the one that failed, there being two password members here.
        AwsException empty = assertThrows(AwsException.class,
                () -> iamService.changePassword("alice", "Sup3r$ecret!", ""));
        assertEquals("ValidationError", empty.getErrorCode());
        assertTrue(empty.getMessage().contains("Value at 'newPassword'"), empty.getMessage());
    }

    @Test
    void changePasswordRefusesAPasswordTheReuseWindowStillHolds() {
        iamService.createUser("alice", "/");
        iamService.createLoginProfile("alice", "Sup3r$ecret!", false);
        AccountPasswordPolicy policy = new AccountPasswordPolicy();
        policy.setPasswordReusePrevention(1);
        iamService.updateAccountPasswordPolicy(policy);

        iamService.changePassword("alice", "Sup3r$ecret!", "An0ther$ecret!");

        // The window is one superseded password, and the one in hand counts alongside it, so
        // neither going back nor standing still is allowed.
        assertEquals("PasswordPolicyViolation", assertThrows(AwsException.class,
                () -> iamService.changePassword("alice", "An0ther$ecret!", "Sup3r$ecret!"))
                .getErrorCode());
        assertEquals("PasswordPolicyViolation", assertThrows(AwsException.class,
                () -> iamService.changePassword("alice", "An0ther$ecret!", "An0ther$ecret!"))
                .getErrorCode());
    }

    @Test
    void changePasswordAllowsAPasswordThatHasLeftTheReuseWindow() {
        iamService.createUser("alice", "/");
        iamService.createLoginProfile("alice", "Sup3r$ecret!", false);
        AccountPasswordPolicy policy = new AccountPasswordPolicy();
        policy.setPasswordReusePrevention(1);
        iamService.updateAccountPasswordPolicy(policy);

        iamService.changePassword("alice", "Sup3r$ecret!", "An0ther$ecret!");
        iamService.changePassword("alice", "An0ther$ecret!", "Th1rd$ecret!");

        // A window of one reaches the current password and the one before it, and the first is
        // now two back, so it is reachable again.
        iamService.changePassword("alice", "Th1rd$ecret!", "Sup3r$ecret!");
        assertNotNull(iamService.getLoginProfile("alice").getPasswordLastChanged());
    }

    @Test
    void changePasswordWithNoReusePolicyTakesTheOldPasswordBack() {
        iamService.createUser("alice", "/");
        iamService.createLoginProfile("alice", "Sup3r$ecret!", false);
        AccountPasswordPolicy policy = new AccountPasswordPolicy();
        policy.setMinimumPasswordLength(8);
        iamService.updateAccountPasswordPolicy(policy);

        // A policy that sets no window prevents nothing: the reference's default is that users
        // "are not prevented from reusing previous passwords".
        iamService.changePassword("alice", "Sup3r$ecret!", "An0ther$ecret!");
        iamService.changePassword("alice", "An0ther$ecret!", "Sup3r$ecret!");
    }

    @Test
    void updateLoginProfileIsHeldToTheSameReuseWindow() {
        iamService.createUser("alice", "/");
        iamService.createLoginProfile("alice", "Sup3r$ecret!", false);
        AccountPasswordPolicy policy = new AccountPasswordPolicy();
        policy.setPasswordReusePrevention(2);
        iamService.updateAccountPasswordPolicy(policy);
        iamService.updateLoginProfile("alice", "An0ther$ecret!", null);

        // An administrator reset is a password the policy applies to as much as a self-service
        // change, and the two share one history.
        assertEquals("PasswordPolicyViolation", assertThrows(AwsException.class,
                () -> iamService.updateLoginProfile("alice", "Sup3r$ecret!", null)).getErrorCode());
        assertEquals("PasswordPolicyViolation", assertThrows(AwsException.class,
                () -> iamService.changePassword("alice", "An0ther$ecret!", "Sup3r$ecret!"))
                .getErrorCode());
    }

    @Test
    void loginProfileHistoryStopsAtTheWidestWindowThePolicyAccepts() {
        iamService.createUser("alice", "/");
        iamService.createLoginProfile("alice", "Passw0rd$0", false);
        for (int i = 1; i <= 30; i++) {
            iamService.updateLoginProfile("alice", "Passw0rd$" + i, null);
        }

        // Nothing can be asked about a password further back than the largest window, so the
        // history stops there rather than growing with every change.
        assertEquals(24, iamService.getLoginProfile("alice").getPreviousPasswords().size());
        assertEquals("Passw0rd$29",
                iamService.getLoginProfile("alice").getPreviousPasswords().get(0));
    }

    @Test
    void changePasswordForAUserWithoutAConsolePasswordIsNoSuchEntity() {
        iamService.createUser("alice", "/");

        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.changePassword("alice", "Sup3r$ecret!", "An0ther$ecret!"));

        assertEquals("NoSuchEntity", ex.getErrorCode());
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void changePasswordForAnUnknownUserIsNoSuchEntity() {
        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.changePassword("nobody", "Sup3r$ecret!", "An0ther$ecret!"));

        assertEquals("NoSuchEntity", ex.getErrorCode());
    }

    @Test
    void deleteUserWithLoginProfileIsDeleteConflict() {
        iamService.createUser("alice", "/");
        iamService.createLoginProfile("alice", "Sup3r$ecret!", false);

        AwsException ex = assertThrows(AwsException.class, () -> iamService.deleteUser("alice"));
        assertEquals("DeleteConflict", ex.getErrorCode());
        assertEquals("alice", iamService.getUser("alice").getUserName());

        iamService.deleteLoginProfile("alice");
        iamService.deleteUser("alice");
        iamService.createUser("alice", "/");
        assertThrows(AwsException.class, () -> iamService.getLoginProfile("alice"));
    }

    @Test
    void deleteUserWithInlinePolicyIsDeleteConflict() {
        iamService.createUser("alice", "/");
        iamService.putUserPolicy("alice", "inline-1", EMPTY_POLICY_DOCUMENT);

        AwsException ex = assertThrows(AwsException.class, () -> iamService.deleteUser("alice"));
        assertEquals("DeleteConflict", ex.getErrorCode());

        iamService.deleteUserPolicy("alice", "inline-1");
        iamService.deleteUser("alice");
    }

    @Test
    void deleteUserWithAccessKeyIsDeleteConflict() {
        iamService.createUser("alice", "/");
        String keyId = iamService.createAccessKey("alice").getAccessKeyId();

        AwsException ex = assertThrows(AwsException.class, () -> iamService.deleteUser("alice"));
        assertEquals("DeleteConflict", ex.getErrorCode());
        assertEquals("alice", iamService.getUser("alice").getUserName());

        iamService.deleteAccessKey("alice", keyId);
        iamService.deleteUser("alice");
    }

    @Test
    void renamingAUserMovesItsAccessKeys() {
        iamService.createUser("alice", "/");
        String keyId = iamService.createAccessKey("alice").getAccessKeyId();

        iamService.updateUser("alice", "alicia", null);

        assertEquals(1, iamService.listAccessKeys("alicia").size());
        assertEquals("alicia", iamService.listAccessKeys("alicia").get(0).getUserName());
        iamService.createUser("alice", "/");
        assertTrue(iamService.listAccessKeys("alice").isEmpty());
        assertEquals("alicia", iamService.findUserNameByAccessKeyId(keyId).orElseThrow());
    }

    @Test
    void anotherAccountCannotClaimALegacyAccessKeyThroughItsOwnerLookup() {
        assertLegacyKeyStaysWithTheDefaultAccount(false);
    }

    @Test
    void aSameNamedUserInAnotherAccountCannotClaimALegacyAccessKey() {
        assertLegacyKeyStaysWithTheDefaultAccount(true);
    }

    /** One shared key store, two accounts told apart by the request context, as in a real boot. */
    @SuppressWarnings("unchecked")
    private static void assertLegacyKeyStaysWithTheDefaultAccount(boolean strangerHasSameNamedUser) {
        AtomicReference<String> caller = new AtomicReference<>("000000000000");
        RequestContext context = Mockito.mock(RequestContext.class);
        Mockito.when(context.getAccountId()).thenAnswer(inv -> caller.get());
        Instance<RequestContext> contexts = Mockito.mock(Instance.class);
        Mockito.when(contexts.get()).thenReturn(context);
        InMemoryStorage<String, AccessKey> raw = new InMemoryStorage<>();
        raw.put("AKIALEGACYEXAMPLE", new AccessKey("AKIALEGACYEXAMPLE", "secret", "worker"));
        AccountAwareStorageBackend<AccessKey> keys = new AccountAwareStorageBackend<>(raw, contexts, "000000000000");
        IamService owner = iamService(false, keys);
        IamService stranger = iamService(false, keys);
        owner.createUser("worker", "/");

        caller.set("111122223333");
        if (strangerHasSameNamedUser) {
            stranger.createUser("worker", "/");
        }
        assertTrue(stranger.findAccessKeyOwnerInThisAccount("AKIALEGACYEXAMPLE").isEmpty());
        assertTrue(raw.get("AKIALEGACYEXAMPLE").isPresent(), "the stranger's lookup must leave the key unmoved");
        assertTrue(raw.get("111122223333/AKIALEGACYEXAMPLE").isEmpty(), "the stranger's lookup must not copy the key");

        caller.set("000000000000");
        assertEquals("worker", owner.findAccessKeyOwnerInThisAccount("AKIALEGACYEXAMPLE").orElseThrow());
        assertTrue(raw.get("AKIALEGACYEXAMPLE").isPresent(), "the owner's read must not migrate either");
    }

    @Test
    void renamingAUserUpdatesItsGroupMembership() {
        iamService.createUser("alice", "/");
        iamService.createGroup("devs", "/");
        iamService.addUserToGroup("devs", "alice");

        iamService.updateUser("alice", "alicia", null);

        assertEquals(List.of("alicia"), iamService.getGroup("devs").getUserNames());
        iamService.removeUserFromGroup("devs", "alicia");
        iamService.deleteGroup("devs");
        iamService.deleteUser("alicia");
    }

    @Test
    void renamingAUserMovesItsLoginProfile() {
        iamService.createUser("alice", "/");
        iamService.createLoginProfile("alice", "Sup3r$ecret!", true);

        iamService.updateUser("alice", "alicia", null);

        LoginProfile moved = iamService.getLoginProfile("alicia");
        assertEquals("alicia", moved.getUserName());
        assertEquals("Sup3r$ecret!", moved.getPassword());
        assertTrue(moved.isPasswordResetRequired());
        iamService.createUser("alice", "/");
        AwsException ex = assertThrows(AwsException.class, () -> iamService.getLoginProfile("alice"));
        assertEquals("NoSuchEntity", ex.getErrorCode());
    }

    @Test
    void createLoginProfileRejectsPasswordOutsideWireCharacterSet() {
        iamService.createUser("alice", "/");

        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.createLoginProfile("alice", "badpassword", false));
        assertEquals("ValidationError", ex.getErrorCode());
    }

    // =========================================================================
    // Groups
    // =========================================================================

    @Test
    void createAndGetGroup() {
        IamGroup group = iamService.createGroup("developers", "/");

        assertEquals("developers", group.getGroupName());
        assertEquals("/", group.getPath());
        assertTrue(group.getGroupId().startsWith("AGPA"));
        assertEquals("arn:aws:iam::000000000000:group/developers", group.getArn());
    }

    @Test
    void createGroupRejectsNameThatDiffersOnlyByCase() {
        iamService.createGroup("CaseGroup", "/");

        AwsException error = assertThrows(AwsException.class,
                () -> iamService.createGroup("casegroup", "/"));

        assertEquals("EntityAlreadyExists", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
    }

    @Test
    void addAndRemoveUserFromGroup() {
        iamService.createUser("alice", "/");
        iamService.createGroup("developers", "/");

        iamService.addUserToGroup("developers", "alice");

        IamGroup group = iamService.getGroup("developers");
        assertTrue(group.getUserNames().contains("alice"));

        IamUser user = iamService.getUser("alice");
        assertTrue(user.getGroupNames().contains("developers"));

        iamService.removeUserFromGroup("developers", "alice");

        assertFalse(iamService.getGroup("developers").getUserNames().contains("alice"));
        assertFalse(iamService.getUser("alice").getGroupNames().contains("developers"));
    }

    @Test
    void listGroupsForUser() {
        iamService.createUser("alice", "/");
        iamService.createGroup("dev", "/");
        iamService.createGroup("ops", "/");
        iamService.addUserToGroup("dev", "alice");
        iamService.addUserToGroup("ops", "alice");

        List<IamGroup> groups = iamService.listGroupsForUser("alice");
        assertEquals(2, groups.size());
    }

    @Test
    void deleteGroupWithUsersFails() {
        iamService.createUser("alice", "/");
        iamService.createGroup("dev", "/");
        iamService.addUserToGroup("dev", "alice");
        assertThrows(AwsException.class, () -> iamService.deleteGroup("dev"));
    }

    // =========================================================================
    // Roles
    // =========================================================================

    @Test
    void createServiceLinkedRoleForEc2AutoScalingUsesAwsCanonicalName() {
        IamRole role = iamService.createServiceLinkedRole(
                "autoscaling.amazonaws.com", null, "EC2 Auto Scaling SLR");

        assertEquals("AWSServiceRoleForAutoScaling", role.getRoleName());
        assertEquals(
                "arn:aws:iam::000000000000:role/aws-service-role/autoscaling.amazonaws.com/AWSServiceRoleForAutoScaling",
                role.getArn());
    }

    @Test
    void createServiceLinkedRoleAcceptsTheLegacyPartitionFormOfThePrincipal() {
        // AWS still honours the pre-universal China principal; the derived name, the path and the
        // trust policy are the universal ones either way.
        IamRole role = iamService.createServiceLinkedRole("autoscaling.amazonaws.com.cn", null, null);
        assertEquals("AWSServiceRoleForAutoScaling", role.getRoleName());
        assertEquals("/aws-service-role/autoscaling.amazonaws.com/", role.getPath());
        assertTrue(role.getAssumeRolePolicyDocument().contains("\"Service\":[\"autoscaling.amazonaws.com\"]"),
                role.getAssumeRolePolicyDocument());

        IamRole es = iamService.createServiceLinkedRole("es.amazonaws.com.cn", null, null);
        assertEquals("AWSServiceRoleForAmazonElasticsearchService", es.getRoleName());
    }

    @Test
    void createRoleRefusesThePathAndNamePrefixReservedForServiceLinkedRoles() {
        // The messages are the ones AWS's fidelity checks recorded it answering.
        AwsException path = assertThrows(AwsException.class, () -> iamService.createRole(
                "Parked", "/aws-service-role/es.amazonaws.com/", EMPTY_POLICY_DOCUMENT, null, 0, null));
        assertEquals("InvalidInput", path.getErrorCode());
        assertEquals(400, path.getHttpStatus());
        assertEquals("Paths beginning with '/aws-service-role' are reserved for AWS Service Linked Roles",
                path.getMessage());

        AwsException name = assertThrows(AwsException.class, () -> iamService.createRole(
                "AWSServiceRoleForImpostor", "/", EMPTY_POLICY_DOCUMENT, null, 0, null));
        assertEquals("InvalidInput", name.getErrorCode());
        assertEquals(400, name.getHttpStatus());
        assertEquals("Role name prefix AWSServiceRoleFor can only be used for AWS Service Linked Roles",
                name.getMessage());

        // A caller that gives no leading slash, as a CloudFormation template can, would still store it there.
        AwsException slashless = assertThrows(AwsException.class, () -> iamService.createRole(
                "Slashless", "aws-service-role/es.amazonaws.com/", EMPTY_POLICY_DOCUMENT, null, 0, null));
        assertEquals("InvalidInput", slashless.getErrorCode());

        assertThrows(AwsException.class, () -> iamService.getRole("Parked"));
        assertThrows(AwsException.class, () -> iamService.getRole("AWSServiceRoleForImpostor"));
        assertThrows(AwsException.class, () -> iamService.getRole("Slashless"));
        // The service makes its own role under both, through the same creation.
        IamRole linked = iamService.createServiceLinkedRole("es.amazonaws.com", null, null);
        assertEquals("/aws-service-role/es.amazonaws.com/", linked.getPath());
    }

    private static String trusting(String principal) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":" + principal
                + ",\"Action\":\"sts:AssumeRole\"}]}";
    }

    /**
     * A trust policy naming a role or user IAM does not hold, or a group, is refused by both writes with the message
     * AWS's evaluation suite records, naming the principal; one naming principals IAM holds is stored.
     */
    @Test
    void aTrustPolicyNamingAPrincipalIamDoesNotHoldIsRefusedNamingIt() {
        iamService.createUser("alice", "/team/");
        iamService.createGroup("builders", "/");
        String ghost = "arn:aws:iam::000000000000:role/ghost";
        String unpathed = "arn:aws:iam::000000000000:user/alice";
        String group = "arn:aws:iam::000000000000:group/builders";

        AwsException created = assertThrows(AwsException.class, () -> iamService.createRole("truster", "/",
                trusting("{\"AWS\":[\"arn:aws:iam::000000000000:root\",\"" + ghost + "\"]}"), null, 3600, null));
        assertEquals("MalformedPolicyDocument", created.getErrorCode());
        assertEquals(400, created.getHttpStatus());
        assertEquals("Invalid principal in policy: \"AWS\":\"" + ghost + "\"", created.getMessage());
        assertTrue(iamService.findRole("000000000000", "truster").isEmpty());

        iamService.createRole("truster", "/", trusting("{\"AWS\":\"arn:aws:iam::000000000000:user/team/alice\"}"),
                null, 3600, null);
        for (String refused : List.of(unpathed, group)) {
            AwsException updated = assertThrows(AwsException.class, () -> iamService.updateAssumeRolePolicy("truster",
                    trusting("{\"AWS\":\"" + refused + "\"}")));
            assertEquals("Invalid principal in policy: \"AWS\":\"" + refused + "\"", updated.getMessage());
        }
        assertTrue(iamService.getRole("truster").getAssumeRolePolicyDocument().contains("user/team/alice"));
    }

    /**
     * A trust policy keeps each role or user it names by unique id: a principal deleted is decided and shown as that
     * id, a role created again under its name is shown by the ARN again but still not trusted, and a user renamed is
     * decided and shown under its new ARN, as the IAM User Guide says and AWS's evaluation suite records.
     */
    @Test
    void aTrustPolicyKeepsItsPrincipalsByUniqueId() {
        IamRole trusted = iamService.createRole("trusted", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        IamUser alice = iamService.createUser("alice", "/");
        String trustedArn = "arn:aws:iam::000000000000:role/trusted";
        String aliceArn = "arn:aws:iam::000000000000:user/alice";
        String written = trusting("{\"AWS\":[\"" + trustedArn + "\",\"" + aliceArn + "\"]}");
        IamRole truster = iamService.createRole("truster", "/", written, null, 3600, null);

        assertEquals(written, iamService.decidedTrustPolicy(truster));
        assertEquals(written, iamService.shownTrustPolicy(truster));

        iamService.deleteRole("trusted");
        iamService.updateUser("alice", "alicia", "/team/");
        String renamed = "arn:aws:iam::000000000000:user/team/alicia";
        String gone = trusting("{\"AWS\":[\"" + trusted.getRoleId() + "\",\"" + renamed + "\"]}");
        assertEquals(gone, iamService.decidedTrustPolicy(truster));
        assertEquals(gone, iamService.shownTrustPolicy(truster));

        iamService.createRole("trusted", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        assertEquals(gone, iamService.decidedTrustPolicy(truster));
        assertEquals(trusting("{\"AWS\":[\"" + trustedArn + "\",\"" + renamed + "\"]}"),
                iamService.shownTrustPolicy(truster));
        assertEquals(alice.getUserId(), iamService.getUser("alicia").getUserId());

        // Saving the policy again keeps the role now held under the ARN.
        iamService.updateAssumeRolePolicy("truster", written.replace(aliceArn, renamed));
        assertEquals(written.replace(aliceArn, renamed), iamService.decidedTrustPolicy(truster));
    }

    /**
     * A role stored before trust policies kept their principals keeps, once IAM starts, each role or user its policy
     * names by the id IAM holds it under then, so a user deleted and created again under that ARN is not trusted.
     */
    @Test
    void aRoleStoredBeforeTrustPoliciesKeptPrincipalsKeepsThemAtStartup() {
        AccountAwareStorageBackend<IamRole> roles = new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null,
                "000000000000");
        IamService service = iamServiceOn(roles, new InMemoryStorage<>());
        IamUser alice = service.createUser("alice", "/");
        String aliceArn = "arn:aws:iam::000000000000:user/alice";
        String written = trusting("{\"AWS\":\"" + aliceArn + "\"}");
        IamRole stored = service.createRole("truster", "/", written, null, 3600, null);
        stored.setAssumeRolePolicyPrincipalIds(null);
        roles.put("truster", stored);

        service.keepStoredTrustPolicyPrincipals();

        assertEquals(Map.of(aliceArn, alice.getUserId()), service.getRole("truster").getAssumeRolePolicyPrincipalIds());
        service.deleteUser("alice");
        service.createUser("alice", "/");
        assertEquals(trusting("{\"AWS\":\"" + alice.getUserId() + "\"}"),
                service.decidedTrustPolicy(service.getRole("truster")));
    }

    @Test
    void aServiceLinkedRoleIsRefusedInTheRecordedSentenceWhereOneWasRecorded() {
        String roleName = iamService.createServiceLinkedRole("es.amazonaws.com", null, null).getRoleName();
        String recorded = "Cannot perform the operation on the protected role '" + roleName
                + "' - this role is only modifiable by AWS";

        AwsException delete = assertThrows(AwsException.class, () -> iamService.deleteRole(roleName));
        assertEquals("UnmodifiableEntity", delete.getErrorCode());
        assertEquals(400, delete.getHttpStatus());
        assertEquals(recorded, delete.getMessage());
        assertEquals(recorded, assertThrows(AwsException.class, () -> iamService.attachRolePolicy(roleName,
                "arn:aws:iam::aws:policy/ReadOnlyAccess")).getMessage());
        assertEquals(recorded, assertThrows(AwsException.class, () -> iamService.putRolePolicy(roleName,
                "inline", EMPTY_POLICY_DOCUMENT)).getMessage());
        assertEquals(recorded, assertThrows(AwsException.class, () -> iamService.updateAssumeRolePolicy(roleName,
                EMPTY_POLICY_DOCUMENT)).getMessage());
        assertEquals(recorded, assertThrows(AwsException.class,
                () -> iamService.deleteRolePermissionsBoundary(roleName)).getMessage());

        // Nothing recorded DetachRolePolicy's refusal, so it keeps this emulator's own sentence.
        AwsException detach = assertThrows(AwsException.class,
                () -> iamService.detachRolePolicy(roleName, "arn:aws:iam::aws:policy/ReadOnlyAccess"));
        assertEquals("UnmodifiableEntity", detach.getErrorCode());
        assertEquals("Role " + roleName + " is a service-linked role for es.amazonaws.com; "
                + "request the change through that service.", detach.getMessage());
    }

    /**
     * IAM Identity Center's guide gives the roles it makes by their path and name prefix and says a change to one "will
     * result in the following error": each operation botocore's IAM model answers its code from on a RoleName refuses
     * one with it, the description included, while Identity Center's own changes go through.
     */
    @Test
    void aRoleIdentityCenterMadeRefusesEachChangeTheGuidesErrorAnswers() {
        String roleName = "AWSReservedSSO_ReadOnly_0123456789abcdef";
        IamRole made = iamService.createIdentityCenterRole("ReadOnly_0123456789abcdef", "eu-west-1/",
                EMPTY_POLICY_DOCUMENT);
        assertEquals(roleName, made.getRoleName());
        assertEquals("/aws-reserved/sso.amazonaws.com/eu-west-1/", made.getPath());
        iamService.createInstanceProfile("profile", "/");
        String policy = "arn:aws:iam::aws:policy/ReadOnlyAccess";
        String refusal = "Cannot perform the operation on the protected role '" + roleName
                + "' - this role is only modifiable by AWS";
        List<Executable> changes = List.of(
                () -> iamService.attachRolePolicy(roleName, policy),
                () -> iamService.detachRolePolicy(roleName, policy),
                () -> iamService.putRolePolicy(roleName, "inline", IDENTITY_POLICY),
                () -> iamService.deleteRolePolicy(roleName, "inline"),
                () -> iamService.putRolePermissionsBoundary(roleName, policy),
                () -> iamService.deleteRolePermissionsBoundary(roleName),
                () -> iamService.updateAssumeRolePolicy(roleName, EMPTY_POLICY_DOCUMENT),
                () -> iamService.updateRole(roleName, "description", 0),
                () -> iamService.updateRoleDescription(roleName, "description"),
                () -> iamService.addRoleToInstanceProfile("profile", roleName),
                () -> iamService.removeRoleFromInstanceProfile("profile", roleName),
                () -> iamService.deleteRole(roleName));
        for (Executable change : changes) {
            AwsException refused = assertThrows(AwsException.class, change);
            assertEquals("UnmodifiableEntity", refused.getErrorCode());
            assertEquals(400, refused.getHttpStatus());
            assertEquals(refusal, refused.getMessage());
        }

        iamService.tagRole(roleName, Map.of("team", "a"));
        iamService.replaceRolePolicies(roleName, List.of(policy), Map.of(), null, 3600);
        assertEquals(List.of(policy), iamService.getRole(roleName).getAttachedPolicyArns());
        iamService.replaceRolePolicies(roleName, List.of(), Map.of(), null, 0);
        iamService.deleteIdentityCenterRole(roleName);
        assertThrows(AwsException.class, () -> iamService.getRole(roleName));
    }

    /**
     * A role Identity Center made before roles carried the mark is stored without it: marking it makes IAM refuse the
     * account changes to it as to one Identity Center makes now. A role off Identity Center's path or without its
     * prefix is left as it is, and a role already marked is not marked again.
     */
    @Test
    void markingARoleOnIdentityCentersPathMakesItOneIdentityCenterMade() {
        String roleName = "AWSReservedSSO_ReadOnly_0123456789abcdef";
        iamService.createRole(roleName, "/aws-reserved/sso.amazonaws.com/eu-west-1/", EMPTY_POLICY_DOCUMENT, null, 0,
                null);
        iamService.createRole("AWSReservedSSO_Elsewhere_0123456789abcdef", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        iamService.createRole("Unprefixed", "/aws-reserved/sso.amazonaws.com/", EMPTY_POLICY_DOCUMENT, null, 0, null);

        assertTrue(iamService.markIdentityCenterRole(roleName));

        assertTrue(iamService.getRole(roleName).isIdentityCenterRole());
        assertEquals("UnmodifiableEntity",
                assertThrows(AwsException.class, () -> iamService.deleteRole(roleName)).getErrorCode());
        assertFalse(iamService.markIdentityCenterRole(roleName));
        assertFalse(iamService.markIdentityCenterRole("AWSReservedSSO_Elsewhere_0123456789abcdef"));
        assertFalse(iamService.markIdentityCenterRole("Unprefixed"));
        assertFalse(iamService.markIdentityCenterRole("AWSReservedSSO_Missing_0123456789abcdef"));
        assertFalse(iamService.getRole("AWSReservedSSO_Elsewhere_0123456789abcdef").isIdentityCenterRole());
        assertFalse(iamService.getRole("Unprefixed").isIdentityCenterRole());
    }

    /**
     * A role the account made is no role Identity Center made, on its path with its prefix too: the guide's error is
     * for "the roles which the IAM Identity Center service has created in the account".
     */
    @Test
    void aRoleTheAccountMadeTakesChangesOnIdentityCentersPathWithItsPrefixToo() {
        for (List<String> role : List.of(List.of("AWSReservedSSO_ReadOnly_0123456789abcdef", "/"),
                List.of("ReadOnly", "/aws-reserved/sso.amazonaws.com/"),
                List.of("AWSReservedSSO_Mine_0123456789abcdef", "/aws-reserved/sso.amazonaws.com/"))) {
            String roleName = role.get(0);
            iamService.createRole(roleName, role.get(1), EMPTY_POLICY_DOCUMENT, null, 0, null);
            iamService.putRolePolicy(roleName, "inline", IDENTITY_POLICY);
            iamService.deleteRolePolicy(roleName, "inline");
            iamService.updateRoleDescription(roleName, "description");
            iamService.deleteRole(roleName);
            assertThrows(AwsException.class, () -> iamService.getRole(roleName));
        }
    }

    @Test
    void aServiceLinkedRoleEnsuredTwiceIsCreatedOnceAndThenFound() {
        IamRole created = iamService.ensureServiceLinkedRole("guardduty.amazonaws.com", null, null);
        assertEquals("AWSServiceRoleForAmazonGuardDuty", created.getRoleName());
        assertEquals("/aws-service-role/guardduty.amazonaws.com/", created.getPath());
        assertTrue(created.isServiceLinkedRole());

        IamRole found = iamService.ensureServiceLinkedRole("guardduty.amazonaws.com", null, null);
        assertEquals(created.getRoleId(), found.getRoleId());
        assertEquals(1, iamService.listRoles("/aws-service-role/").size());
    }

    /** The role a service's first use would create is named, and found, before it is: by its ARN, then itself. */
    @Test
    void aServiceLinkedRoleIsFoundByItsServiceAndNamedBeforeItIsCreated() {
        String arn = iamService.serviceLinkedRoleArn("guardduty.amazonaws.com");
        assertTrue(iamService.serviceLinkedRole("guardduty.amazonaws.com").isEmpty());

        IamRole created = iamService.ensureServiceLinkedRole("guardduty.amazonaws.com", null, null);

        assertEquals(created.getArn(), arn);
        assertEquals(created.getRoleId(), iamService.serviceLinkedRole("guardduty.amazonaws.com")
                .map(IamRole::getRoleId).orElseThrow());
        assertTrue(iamService.serviceLinkedRole("macie.amazonaws.com").isEmpty());
    }

    @Test
    void aServiceLinkedRoleTheAccountDeletedIsCreatedAgainOnTheNextUse() {
        IamRole first = iamService.ensureServiceLinkedRole("macie.amazonaws.com", null, null);
        iamService.deleteServiceLinkedRole(first.getRoleName());

        IamRole second = iamService.ensureServiceLinkedRole("macie.amazonaws.com", null, null);
        assertNotEquals(first.getRoleId(), second.getRoleId());
        assertEquals(List.of(second.getRoleName()),
                iamService.listRoles("/aws-service-role/").stream().map(IamRole::getRoleName).toList());
    }

    @Test
    void aServiceLinkedRoleIsDeletedIfPresentAndAnythingElseIsLeftAlone() {
        IamRole linked = iamService.ensureServiceLinkedRole("connect.amazonaws.com", "abc123", null);
        iamService.deleteServiceLinkedRoleIfPresent(linked.getRoleName());
        assertTrue(iamService.listRoles("/aws-service-role/").isEmpty());

        // A role the account deleted already is no error, and an ordinary one of that name stays.
        iamService.deleteServiceLinkedRoleIfPresent(linked.getRoleName());
        iamService.createRole("Ordinary", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        iamService.deleteServiceLinkedRoleIfPresent("Ordinary");
        assertEquals("Ordinary", iamService.getRole("Ordinary").getRoleName());
    }

    @Test
    void firstUsesAtOnceMakeOneServiceLinkedRoleBetweenThem() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> results = new ArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < 4; i++) {
                results.add(executor.submit(() -> {
                    start.await();
                    return iamService.ensureServiceLinkedRole("ram.amazonaws.com", null, null).getRoleId();
                }));
            }
            start.countDown();
        }

        Set<String> roleIds = new HashSet<>();
        for (Future<String> result : results) {
            roleIds.add(result.get());
        }
        assertEquals(1, roleIds.size());
        assertEquals(1, iamService.listRoles("/aws-service-role/").size());
    }

    @Test
    void createServiceLinkedRoleForCloud9UsesAwsCanonicalName() {
        IamRole role = iamService.createServiceLinkedRole(
                "cloud9.amazonaws.com", null, "Cloud9 SLR");

        assertEquals("AWSServiceRoleForAWSCloud9", role.getRoleName());
        assertEquals(
                "arn:aws:iam::000000000000:role/aws-service-role/cloud9.amazonaws.com/AWSServiceRoleForAWSCloud9",
                role.getArn());
    }

    @Test
    void aServiceLinkedRoleStartsWithThePolicyItsRecordedCreateFoundAttached() {
        IamRole role = iamService.createServiceLinkedRole("ecs.amazonaws.com", null, null);
        String policyArn = "arn:aws:iam::aws:policy/aws-service-role/AmazonECSServiceRolePolicy";

        assertEquals(List.of(policyArn), iamService.listAttachedRolePolicies(role.getRoleName(), null)
                .stream().map(IamPolicy::getArn).toList());
        assertEquals(1, iamService.getPolicy(policyArn).getAttachmentCount());

        iamService.deleteServiceLinkedRole(role.getRoleName());
        assertEquals(0, iamService.getPolicy(policyArn).getAttachmentCount());
    }

    @Test
    void aServiceLinkedRolesPolicyIsTheOneItsPartitionServes() {
        IamService china = iamService(false, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("cn-north-1", "000000000000"));
        IamRole role = china.createServiceLinkedRole("ecs.amazonaws.com", null, null);
        assertEquals(List.of("arn:aws-cn:iam::aws:policy/aws-service-role/AmazonECSServiceRolePolicy"),
                role.getAttachedPolicyArns());
    }

    /**
     * Every principal the table covers, held to the two generated sources it rests on: the role starts
     * with each policy the table names for it, from its recorded create or its page of AWS
     * documentation, that the managed policy catalog holds, in the table's order, and nothing else.
     * So a principal the table names no policy for starts with none, and a policy the catalog lacks
     * is left off rather than attached under an ARN that GetPolicy would answer NoSuchEntity for.
     */
    @Test
    void everyServiceLinkedRoleStartsWithThePoliciesOfItsRowTheCatalogHolds() {
        Set<String> catalog = AwsManagedPolicies.POLICIES.stream()
                .map(def -> def.path() + def.name()).collect(Collectors.toSet());
        String arnPrefix = AwsManagedPolicies.arnPrefix(new RegionResolver("us-east-1", "000000000000").getPartition());
        List<String> wrong = new ArrayList<>();
        for (ServiceLinkedRoles.Entry entry : ServiceLinkedRoles.all().values()) {
            List<String> expected = entry.policies().stream().filter(catalog::contains)
                    .map(policy -> arnPrefix + policy).toList();
            IamRole role = iamService.createServiceLinkedRole(entry.principal(), null, null);
            if (!expected.equals(role.getAttachedPolicyArns())) {
                wrong.add(entry.principal() + ": expected " + expected + ", got " + role.getAttachedPolicyArns());
            }
        }
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));
    }

    @Test
    void createAndGetRole() {
        String trustPolicy = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
        IamRole role = iamService.createRole("LambdaExec", "/", trustPolicy, "Lambda role", 3600, null);

        assertEquals("LambdaExec", role.getRoleName());
        assertEquals("/", role.getPath());
        assertTrue(role.getRoleId().startsWith("AROA"));
        assertEquals("arn:aws:iam::000000000000:role/LambdaExec", role.getArn());
        assertEquals(trustPolicy, role.getAssumeRolePolicyDocument());
        assertEquals("Lambda role", role.getDescription());
    }

    @Test
    void createRoleRejectsNameThatDiffersOnlyByCase() {
        iamService.createRole("CaseRole", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);

        AwsException error = assertThrows(AwsException.class,
                () -> iamService.createRole("caserole", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null));

        assertEquals("EntityAlreadyExists", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
    }

    @Test
    void provisionAccountAccessRoleCreatesTheRoleTrustedByTheManagementAccount() {
        IamRole role = iamService.provisionAccountAccessRole(
                "111111111111", "OrganizationAccountAccessRole", "000000000000");

        assertEquals("OrganizationAccountAccessRole", role.getRoleName());
        assertEquals("arn:aws:iam::000000000000:role/OrganizationAccountAccessRole", role.getArn());
        assertTrue(role.getAssumeRolePolicyDocument()
                .contains("\"Principal\":{\"AWS\":\"arn:aws:iam::000000000000:root\"}"));
        assertTrue(role.getAssumeRolePolicyDocument().contains("sts:AssumeRole"));
        assertEquals(List.of("arn:aws:iam::aws:policy/AdministratorAccess"),
                iamService.getRole("OrganizationAccountAccessRole").getAttachedPolicyArns());
    }

    @Test
    void provisionAccountAccessRoleReturnsTheRoleThatIsAlreadyThere() {
        IamRole existing = iamService.createRole("OrganizationAccountAccessRole", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);

        IamRole role = iamService.provisionAccountAccessRole(
                "000000000000", "OrganizationAccountAccessRole", "000000000000");

        assertEquals(existing.getRoleId(), role.getRoleId());
    }

    @Test
    void permissionsBoundaryWritesGoToTheRoleOrUserTheNameNamesNow() {
        // A stack acts on a role or user by its name, as AWS's handlers go by the schema's primaryIdentifier.
        String boundary = iamService.createPolicy("Bound", "/", null, IDENTITY_POLICY, null).getArn();
        iamService.createRole("Reused", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        iamService.deleteRole("Reused");
        iamService.createRole("Reused", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        iamService.createUser("reused", "/");
        iamService.deleteUser("reused");
        iamService.createUser("reused", "/");

        iamService.putRolePermissionsBoundary("Reused", boundary);
        iamService.putUserPermissionsBoundary("reused", boundary);

        assertEquals(boundary, iamService.getRole("Reused").getPermissionsBoundaryArn());
        assertEquals(boundary, iamService.getUser("reused").getPermissionsBoundaryArn());
    }

    @Test
    void createServiceLinkedRoleForAccessAnalyzer() {
        IamRole role = iamService.createServiceLinkedRole(
                "access-analyzer.amazonaws.com", null, "Access Analyzer SLR");

        assertEquals("AWSServiceRoleForAccessAnalyzer", role.getRoleName());
        assertEquals("/aws-service-role/access-analyzer.amazonaws.com/", role.getPath());
        assertTrue(role.getRoleId().startsWith("AROA"));
        assertEquals(
                "arn:aws:iam::000000000000:role/aws-service-role/access-analyzer.amazonaws.com/AWSServiceRoleForAccessAnalyzer",
                role.getArn());
        assertTrue(role.getAssumeRolePolicyDocument().contains("access-analyzer.amazonaws.com"),
                "trust policy should allow the service principal");
    }

    @Test
    void createServiceLinkedRoleWithCustomSuffix() {
        IamRole role = iamService.createServiceLinkedRole(
                "access-analyzer.amazonaws.com", "myapp", null);
        assertEquals("AWSServiceRoleForAccessAnalyzer_myapp", role.getRoleName());
    }

    @Test
    void createServiceLinkedRoleRejectsCaseInsensitiveRoleNameCollisionAsInvalidInput() {
        iamService.createRole("awsserviceroleforaccessanalyzer", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);

        AwsException error = assertThrows(AwsException.class,
                () -> iamService.createServiceLinkedRole("access-analyzer.amazonaws.com", null, null));

        assertEquals("InvalidInput", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void deleteRoleWithAttachedPolicyFails() {
        iamService.createRole("LambdaExec", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        String policyArn = iamService.createPolicy("P", "/", null, IDENTITY_POLICY, null).getArn();
        iamService.attachRolePolicy("LambdaExec", policyArn);
        assertThrows(AwsException.class, () -> iamService.deleteRole("LambdaExec"));
    }

    @Test
    void tagAndUntagRole() {
        iamService.createRole("MyRole", "/", EMPTY_POLICY_DOCUMENT, null, 0, Map.of("env", "test"));
        iamService.tagRole("MyRole", Map.of("owner", "team-a"));
        Map<String, String> tags = iamService.listRoleTags("MyRole");
        assertEquals("test", tags.get("env"));
        assertEquals("team-a", tags.get("owner"));

        iamService.untagRole("MyRole", List.of("env"));
        assertFalse(iamService.listRoleTags("MyRole").containsKey("env"));
    }

    // =========================================================================
    // Managed Policies
    // =========================================================================

    @Test
    void createAndGetPolicy() {
        String doc = IDENTITY_POLICY;
        IamPolicy policy = iamService.createPolicy("ReadOnly", "/", "Read-only access", doc, null);

        assertEquals("ReadOnly", policy.getPolicyName());
        assertEquals("/", policy.getPath());
        assertTrue(policy.getPolicyId().startsWith("ANPA"));
        assertEquals("arn:aws:iam::000000000000:policy/ReadOnly", policy.getArn());
        assertEquals("v1", policy.getDefaultVersionId());
        assertEquals(doc, policy.getDefaultDocument());
    }

    @Test
    void createPolicyRejectsCaseInsensitiveNameAcrossPaths() {
        iamService.createPolicy("CasePolicy", "/first/", null, IDENTITY_POLICY, null);

        AwsException error = assertThrows(AwsException.class,
                () -> iamService.createPolicy("casepolicy", "/second/", null, IDENTITY_POLICY, null));

        assertEquals("EntityAlreadyExists", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
    }

    @Test
    void awsManagedReadOnlyPolicyAllowsReadsButDeniesWrites() {
        String arn = AwsManagedPolicies.arnPrefix("aws") + "/AmazonS3ReadOnlyAccess";
        IamPolicy policy = iamService.getPolicy(arn);

        assertEquals("AmazonS3ReadOnlyAccess", policy.getPolicyName());
        assertEquals("v3", policy.getDefaultVersionId());
        assertEquals(IamPolicyEvaluator.Decision.ALLOW,
                new IamPolicyEvaluator(JacksonConfig.jsonMapper())
                        .evaluate(List.of(policy.getDefaultDocument()), "s3:GetObject", "arn:aws:s3:::bucket/key"));
        assertEquals(IamPolicyEvaluator.Decision.DENY,
                new IamPolicyEvaluator(JacksonConfig.jsonMapper())
                        .evaluate(List.of(policy.getDefaultDocument()), "s3:PutObject", "arn:aws:s3:::bucket/key"));
    }

    @Test
    void serviceScopedAndAdministratorManagedPoliciesUseTheirDocumentedScopes() {
        IamPolicy s3ReadOnly = iamService.getPolicy(
                AwsManagedPolicies.arnPrefix("aws") + "/AmazonS3ReadOnlyAccess");
        IamPolicy administrator = iamService.getPolicy(
                AwsManagedPolicies.arnPrefix("aws") + "/AdministratorAccess");
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());

        assertEquals(IamPolicyEvaluator.Decision.DENY,
                evaluator.evaluate(List.of(s3ReadOnly.getDefaultDocument()),
                        "ec2:RunInstances", "*"));
        assertEquals(IamPolicyEvaluator.Decision.ALLOW,
                evaluator.evaluate(List.of(administrator.getDefaultDocument()),
                        "s3:PutObject", "arn:aws:s3:::bucket/key"));
        assertEquals(IamPolicyEvaluator.Decision.ALLOW,
                evaluator.evaluate(List.of(administrator.getDefaultDocument()),
                        "ec2:RunInstances", "*"));
    }

    @Test
    void managedPolicyActsAsPermissionsBoundary() {
        IamUser user = iamService.createUser("boundary-user", "/");
        String adminArn = AwsManagedPolicies.arnPrefix("aws") + "/AdministratorAccess";
        String boundaryArn = AwsManagedPolicies.arnPrefix("aws") + "/AmazonS3ReadOnlyAccess";
        iamService.attachUserPolicy(user.getUserName(), adminArn);
        iamService.putUserPermissionsBoundary(user.getUserName(), boundaryArn);

        CallerContext caller = iamService.resolvePrincipalContext(user.getArn());
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());

        assertEquals(IamPolicyEvaluator.Decision.ALLOW,
                evaluator.evaluate(caller, null, "s3:GetObject", "arn:aws:s3:::bucket/key", null));
        assertEquals(IamPolicyEvaluator.Decision.DENY,
                evaluator.evaluate(caller, null, "s3:PutObject", "arn:aws:s3:::bucket/key", null));
        assertEquals(IamPolicyEvaluator.Decision.DENY,
                evaluator.evaluate(caller, null, "ec2:RunInstances", "*", null));
    }

    @Test
    void managedPolicyRetrievalPreservesFieldsAndUnavailableVersionFailsWithNoSuchEntity() {
        String arn = AwsManagedPolicies.arnPrefix("aws") + "/AmazonS3ReadOnlyAccess";
        IamPolicy policy = iamService.getPolicy(arn);
        assertEquals("AmazonS3ReadOnlyAccess", policy.getPolicyName());
        assertEquals(arn, policy.getArn());
        // AWS revised this policy twice; a real account reports v3, not v1.
        assertEquals("v3", policy.getDefaultVersionId());
        assertTrue(policy.getDefaultDocument().contains("s3:Get*"));

        PolicyVersion current = iamService.getPolicyVersion(arn, "v3");
        assertTrue(current.isDefaultVersion());
        assertEquals(policy.getDefaultDocument(), current.getDocument());

        // Neither a future version nor a superseded one whose document is not bundled resolves.
        for (String versionId : new String[] {"v9", "v1"}) {
            AwsException error = assertThrows(AwsException.class,
                    () -> iamService.getPolicyVersion(arn, versionId));
            assertEquals("NoSuchEntity", error.getErrorCode());
            assertEquals(404, error.getHttpStatus());
        }
    }

    @Test
    void aRestoreIsNotHeldToTheReadingAWriteIsHeldTo() {
        // A document an earlier version stored, which the writes refuse now. The rollback of a
        // failed CloudFormation update puts exactly this back, and refusing it there would leave
        // the role or the policy on what the failed update wrote.
        String legacy = "{}";
        iamService.createRole("R", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        assertThrows(AwsException.class, () -> iamService.updateAssumeRolePolicy("R", legacy));
        iamService.restoreAssumeRolePolicy("R", legacy);
        assertEquals(legacy, iamService.getRole("R").getAssumeRolePolicyDocument());

        assertThrows(AwsException.class, () -> iamService.putRolePolicy("R", "inline", legacy));
        iamService.restoreRolePolicy("R", "inline", legacy);
        assertEquals(legacy, iamService.getRole("R").getInlinePolicies().get("inline"));

        String noActions = "{\"Statement\":[{\"Effect\":\"Allow\"}]}";
        IamPolicy policy = iamService.createPolicy("P", "/", null, policyDocument("one"), null);
        assertThrows(AwsException.class,
                () -> iamService.createPolicyVersion(policy.getArn(), noActions, false));
        PolicyVersion restored = iamService.restorePolicyVersion(policy.getArn(), noActions, false);
        assertEquals(noActions, restored.getDocument());
    }

    @Test
    void createPolicyVersionAndSetDefault() {
        String doc1 = policyDocument("one");
        String doc2 = policyDocument("two");
        IamPolicy policy = iamService.createPolicy("P", "/", null, doc1, null);
        String policyArn = policy.getArn();

        PolicyVersion v2 = iamService.createPolicyVersion(policyArn, doc2, false);
        assertEquals("v2", v2.getVersionId());
        assertFalse(v2.isDefaultVersion());

        iamService.setDefaultPolicyVersion(policyArn, "v2");
        IamPolicy updated = iamService.getPolicy(policyArn);
        assertEquals("v2", updated.getDefaultVersionId());
        assertEquals(doc2, updated.getDefaultDocument());
    }

    @Test
    void deletePolicyVersionDefaultFails() {
        IamPolicy policy = iamService.createPolicy("P", "/", null, IDENTITY_POLICY, null);
        assertThrows(AwsException.class,
                () -> iamService.deletePolicyVersion(policy.getArn(), "v1"));
    }

    @Test
    void policyVersionLimit() {
        IamPolicy policy = iamService.createPolicy("P", "/", null, IDENTITY_POLICY, null);
        String arn = policy.getArn();
        for (int i = 2; i <= 5; i++) {
            iamService.createPolicyVersion(arn, policyDocument(i), false);
        }
        assertThrows(AwsException.class,
                () -> iamService.createPolicyVersion(arn, policyDocument(6), false));
    }

    @Test
    void createPolicyVersionAfterDeletionDoesNotReuseVersionIds() {
        IamPolicy policy = iamService.createPolicy("P", "/", null, IDENTITY_POLICY, null);
        String arn = policy.getArn();
        for (int i = 2; i <= 5; i++) {
            iamService.createPolicyVersion(arn, policyDocument(i), true);
        }
        // Prune the oldest non-default version (what CloudFormation does at the cap) and
        // create another. AWS version ids are monotonic — a deleted id is never reissued,
        // so the new version must be v6, not a rewrite of the surviving v5.
        iamService.deletePolicyVersion(arn, "v1");
        PolicyVersion next = iamService.createPolicyVersion(arn, policyDocument(6), true);
        assertEquals("v6", next.getVersionId());
        assertEquals(policyDocument(5), iamService.getPolicyVersion(arn, "v5").getDocument());
    }

    @Test
    void createPolicyVersionAfterDeletingHighestSurvivingIdDoesNotReuseIt() {
        // Deleting the HIGHEST surviving version (not the oldest, as above) is the case that
        // breaks a "derive from the live keys" implementation: with v5 gone, the live max is v4,
        // so a naive next-id computation reissues v5 rather than advancing to v6.
        IamPolicy policy = iamService.createPolicy("P", "/", null, IDENTITY_POLICY, null);
        String arn = policy.getArn();
        for (int i = 2; i <= 5; i++) {
            iamService.createPolicyVersion(arn, policyDocument(i), false);
        }
        iamService.deletePolicyVersion(arn, "v5");
        PolicyVersion next = iamService.createPolicyVersion(arn, policyDocument(6), false);
        assertEquals("v6", next.getVersionId());
        assertEquals(policyDocument(4), iamService.getPolicyVersion(arn, "v4").getDocument());
    }

    @Test
    void createPolicyVersionOnLegacyRehydratedPolicyDoesNotReuseADeletedTopVersion() {
        // Simulates a policy persisted by a Floci version that predates nextVersionNumber: the
        // field is absent from the old JSON, so it rehydrates at the class's fresh-policy default
        // (2) regardless of how many versions actually existed historically. Here we seed the
        // versions map directly (bypassing createPolicyVersion, which is the only path that would
        // have kept nextVersionNumber honest) to reproduce exactly that rehydrated shape: v1-v4
        // live, as if v5 had been created and deleted before this field ever existed on disk.
        IamPolicy policy = iamService.createPolicy("LegacyP", "/", null, policyDocument(1), null);
        String arn = policy.getArn();
        for (int i = 2; i <= 4; i++) {
            policy.getVersions().put("v" + i,
                    new io.floci.aws.services.iam.model.PolicyVersion(
                            "v" + i, policyDocument(i), false));
        }
        policy.setNextVersionNumber(null); // Jackson leaves this null when absent from old JSON
        PolicyVersion next = iamService.createPolicyVersion(arn, policyDocument("next"), false);
        assertNotEquals("v5", next.getVersionId(),
                "a legacy-rehydrated policy must not reissue the id of a version deleted before upgrade");
    }

    @Test
    void updateGroupRejectsAnotherGroupNameThatDiffersOnlyByCase() {
        IamGroup target = iamService.createGroup("CaseGroup", "/");
        IamGroup source = iamService.createGroup("OtherGroup", "/original/");

        AwsException exception = assertThrows(AwsException.class,
                () -> iamService.updateGroup("OtherGroup", "casegroup", "/changed/"));

        assertEquals("EntityAlreadyExists", exception.getErrorCode());
        assertEquals(source.getGroupId(), iamService.getGroup("OtherGroup").getGroupId());
        assertEquals("/original/", iamService.getGroup("OtherGroup").getPath());
        assertEquals(target.getGroupId(), iamService.getGroup("CaseGroup").getGroupId());
    }

    @Test
    void updateGroupAllowsChangingOnlyItsOwnNameCaseAndPreservesMembers() {
        IamGroup original = iamService.createGroup("CaseGroup", "/original/");
        iamService.createUser("case-group-member", "/");
        iamService.addUserToGroup("CaseGroup", "case-group-member");

        iamService.updateGroup("CaseGroup", "casegroup", "/changed/");

        IamGroup renamed = iamService.getGroup("casegroup");
        assertEquals(original.getGroupId(), renamed.getGroupId());
        assertEquals("/changed/", renamed.getPath());
        assertEquals(List.of("case-group-member"), renamed.getUserNames());
        assertEquals(List.of("casegroup"), iamService.getUser("case-group-member").getGroupNames());
        assertThrows(AwsException.class, () -> iamService.getGroup("CaseGroup"));
    }

    @Test
    void updateGroupMalformedNewGroupNameIsRejected() {
        iamService.createGroup("orig-group", "/");
        assertThrows(AwsException.class,
                () -> iamService.updateGroup("orig-group", "not a valid name!", null));
    }

    @Test
    void groupRenamePreservesPolicyResolutionForExistingMembers() {
        iamService.createGroup("g-rename", "/");
        iamService.putGroupPolicy("g-rename", "p",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}]}");
        iamService.createUser("member-user", "/");
        iamService.addUserToGroup("g-rename", "member-user");
        AccessKey key = iamService.createAccessKey("member-user");

        iamService.updateGroup("g-rename", "g-renamed", null);

        List<String> policies = iamService.resolveCallerPolicies(key.getAccessKeyId());
        assertNotNull(policies);
        assertTrue(policies.stream().anyMatch(doc -> doc.contains("\"Resource\":\"*\"")),
                "group policy should still resolve for the member after the group is renamed");
        assertTrue(iamService.listGroupsForUser("member-user").stream()
                        .anyMatch(g -> g.getGroupName().equals("g-renamed")),
                "ListGroupsForUser should reflect the new group name");
    }

    @Test
    void instanceProfileSetTagsRejectsNullAndDefensivelyCopies() {
        InstanceProfile profile = new InstanceProfile("AIPAX", "p", "/", "arn:aws:iam::111111111111:instance-profile/p");
        profile.setTags(null);
        assertNotNull(profile.getTags());
        assertTrue(profile.getTags().isEmpty());

        Map<String, String> source = new java.util.HashMap<>(Map.of("k", "v"));
        profile.setTags(source);
        source.put("k2", "v2");
        assertFalse(profile.getTags().containsKey("k2"),
                "setTags should defensively copy, not alias the caller's map");
    }

    @Test
    void deletePolicyWithAVersionBesideItsDefaultNamesTheVersions() {
        IamPolicy policy = iamService.createPolicy("P", "/", null, policyDocument("one"), null);
        iamService.createPolicyVersion(policy.getArn(), policyDocument("two"), false);

        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.deletePolicy(policy.getArn()));
        assertEquals("DeleteConflict", ex.getErrorCode());
        assertEquals("This policy has more than one version. Before you delete a policy, you must"
                + " delete the policy's versions. The default version is deleted with the policy.",
                ex.getMessage());
    }

    /**
     * What a stack's own cleanup does before it deletes a policy it owns: the default survives
     * with its document, every other version is gone, and the delete goes through.
     */
    @Test
    void clearingTheOtherVersionsKeepsTheDefaultAndFreesTheDelete() {
        String current = policyDocument("current");
        IamPolicy policy = iamService.createPolicy("P", "/", null, policyDocument("first"), null);
        String policyArn = policy.getArn();
        iamService.createPolicyVersion(policyArn, policyDocument("second"), false);
        iamService.createPolicyVersion(policyArn, current, true);

        iamService.clearNonDefaultPolicyVersions(policyArn);

        List<PolicyVersion> left = iamService.listPolicyVersions(policyArn);
        assertEquals(1, left.size());
        assertEquals("v3", left.getFirst().getVersionId());
        assertEquals(current, left.getFirst().getDocument());
        iamService.deletePolicy(policyArn);
        AwsException gone = assertThrows(AwsException.class, () -> iamService.getPolicy(policyArn));
        assertEquals("NoSuchEntity", gone.getErrorCode());
    }

    /**
     * The clearing is on the way to a delete that an attachment refuses, so it asks about the
     * attachment first: a stack whose policy some principal it never recorded still holds keeps
     * every version it had, and hears the same sentence the delete would have given it.
     */
    @Test
    void clearingIsRefusedWhileThePolicyIsAttachedAndKeepsEveryVersion() {
        iamService.createUser("outsider", "/");
        IamPolicy policy = iamService.createPolicy("P", "/", null, policyDocument("one"), null);
        String policyArn = policy.getArn();
        iamService.createPolicyVersion(policyArn, policyDocument("two"), false);
        iamService.attachUserPolicy("outsider", policyArn);

        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.clearNonDefaultPolicyVersions(policyArn));
        assertEquals("DeleteConflict", ex.getErrorCode());
        assertEquals("Cannot delete a policy attached to entities.",
                ex.getMessage());
        assertEquals(2, iamService.listPolicyVersions(policyArn).size());
    }

    /** The version a SetDefaultPolicyVersion just chose is the one the clearing keeps. */
    @Test
    void clearingKeepsTheVersionJustMadeDefault() {
        String second = policyDocument("second");
        IamPolicy policy = iamService.createPolicy("P", "/", null, policyDocument("first"), null);
        String policyArn = policy.getArn();
        iamService.createPolicyVersion(policyArn, second, false);
        iamService.setDefaultPolicyVersion(policyArn, "v2");

        iamService.clearNonDefaultPolicyVersions(policyArn);

        List<PolicyVersion> left = iamService.listPolicyVersions(policyArn);
        assertEquals(1, left.size());
        assertEquals("v2", left.getFirst().getVersionId());
        assertEquals(second, left.getFirst().getDocument());
        assertEquals("v2", iamService.getPolicy(policyArn).getDefaultVersionId());
    }

    @Test
    void deletePolicyWithAttachmentsFails() {
        iamService.createUser("alice", "/");
        IamPolicy policy = iamService.createPolicy("P", "/", null, IDENTITY_POLICY, null);
        iamService.attachUserPolicy("alice", policy.getArn());
        assertThrows(AwsException.class, () -> iamService.deletePolicy(policy.getArn()));
    }

    @Test
    void tagAndUntagPolicy() {
        IamPolicy policy = iamService.createPolicy("P", "/", null, IDENTITY_POLICY, null);
        iamService.tagPolicy(policy.getArn(), Map.of("team", "security"));
        assertEquals("security", iamService.listPolicyTags(policy.getArn()).get("team"));
        iamService.untagPolicy(policy.getArn(), List.of("team"));
        assertFalse(iamService.listPolicyTags(policy.getArn()).containsKey("team"));
    }

    // =========================================================================
    // Policy Attachments
    // =========================================================================

    @Test
    void attachAndDetachUserPolicy() {
        iamService.createUser("alice", "/");
        IamPolicy policy = iamService.createPolicy("P", "/", null, IDENTITY_POLICY, null);
        iamService.attachUserPolicy("alice", policy.getArn());

        List<IamPolicy> attached = iamService.listAttachedUserPolicies("alice", null);
        assertEquals(1, attached.size());
        assertEquals(policy.getArn(), attached.getFirst().getArn());
        assertEquals(1, iamService.getPolicy(policy.getArn()).getAttachmentCount());

        iamService.detachUserPolicy("alice", policy.getArn());
        assertTrue(iamService.listAttachedUserPolicies("alice", null).isEmpty());
        assertEquals(0, iamService.getPolicy(policy.getArn()).getAttachmentCount());
    }

    @Test
    void attachAndDetachGroupPolicy() {
        iamService.createGroup("dev", "/");
        IamPolicy policy = iamService.createPolicy("P", "/", null, IDENTITY_POLICY, null);
        iamService.attachGroupPolicy("dev", policy.getArn());

        assertEquals(1, iamService.listAttachedGroupPolicies("dev", null).size());
        iamService.detachGroupPolicy("dev", policy.getArn());
        assertTrue(iamService.listAttachedGroupPolicies("dev", null).isEmpty());
    }

    @Test
    void attachAndDetachRolePolicy() {
        iamService.createRole("LambdaExec", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        IamPolicy policy = iamService.createPolicy("P", "/", null, IDENTITY_POLICY, null);
        iamService.attachRolePolicy("LambdaExec", policy.getArn());

        assertEquals(1, iamService.listAttachedRolePolicies("LambdaExec", null).size());
        iamService.detachRolePolicy("LambdaExec", policy.getArn());
        assertTrue(iamService.listAttachedRolePolicies("LambdaExec", null).isEmpty());
    }

    @Test
    void detachNonAttachedPolicyThrows() {
        iamService.createUser("alice", "/");
        IamPolicy policy = iamService.createPolicy("P", "/", null, IDENTITY_POLICY, null);
        assertThrows(AwsException.class, () -> iamService.detachUserPolicy("alice", policy.getArn()));
    }

    // =========================================================================
    // Inline Policies
    // =========================================================================

    @Test
    void userInlinePolicyCrud() {
        iamService.createUser("alice", "/");
        String doc = EMPTY_POLICY_DOCUMENT;
        iamService.putUserPolicy("alice", "inline-1", doc);

        assertEquals(doc, iamService.getUserPolicy("alice", "inline-1"));
        assertEquals(List.of("inline-1"), iamService.listUserPolicies("alice"));

        iamService.deleteUserPolicy("alice", "inline-1");
        assertTrue(iamService.listUserPolicies("alice").isEmpty());
    }

    @Test
    void roleInlinePolicyCrud() {
        iamService.createRole("R", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        iamService.putRolePolicy("R", "inline-exec", policyDocument("inline"));
        assertEquals(policyDocument("inline"), iamService.getRolePolicy("R", "inline-exec"));
        iamService.deleteRolePolicy("R", "inline-exec");
        assertThrows(AwsException.class, () -> iamService.getRolePolicy("R", "inline-exec"));
    }

    // =========================================================================
    // Access Keys
    // =========================================================================

    @Test
    void createAndListAccessKeys() {
        iamService.createUser("alice", "/");
        AccessKey key = iamService.createAccessKey("alice");

        assertNotNull(key.getAccessKeyId());
        assertTrue(key.getAccessKeyId().startsWith("AKIA"));
        assertNotNull(key.getSecretAccessKey());
        assertEquals("alice", key.getUserName());
        assertEquals("Active", key.getStatus());

        List<AccessKey> keys = iamService.listAccessKeys("alice");
        assertEquals(1, keys.size());
    }

    @Test
    void accessKeySecretsAreFortyCharsAndUnique() {
        iamService.createUser("alice", "/");
        iamService.createUser("bob", "/");
        AccessKey first = iamService.createAccessKey("alice");
        AccessKey second = iamService.createAccessKey("bob");

        assertEquals(40, first.getSecretAccessKey().length());
        assertEquals(40, second.getSecretAccessKey().length());
        assertNotEquals(first.getSecretAccessKey(), second.getSecretAccessKey());
    }

    @Test
    void createThirdAccessKeyFails() {
        iamService.createUser("alice", "/");
        iamService.createAccessKey("alice");
        iamService.createAccessKey("alice");
        assertThrows(AwsException.class, () -> iamService.createAccessKey("alice"));
    }

    @Test
    void deleteAndUpdateAccessKey() {
        iamService.createUser("alice", "/");
        AccessKey key = iamService.createAccessKey("alice");

        iamService.updateAccessKey("alice", key.getAccessKeyId(), "Inactive");
        AccessKey updated = iamService.listAccessKeys("alice").getFirst();
        assertEquals("Inactive", updated.getStatus());

        iamService.deleteAccessKey("alice", key.getAccessKeyId());
        assertTrue(iamService.listAccessKeys("alice").isEmpty());
    }

    @Test
    void anAccessKeyTakesEveryStatusTheModelPublishes() {
        // statusType is Active, Inactive or Expired, which is what the reference's Valid Values
        // line on UpdateAccessKey lists, so Expired is a value to store rather than to refuse.
        iamService.createUser("alice", "/");
        AccessKey key = iamService.createAccessKey("alice");

        for (String status : List.of("Inactive", "Expired", "Active")) {
            iamService.updateAccessKey("alice", key.getAccessKeyId(), status);
            assertEquals(status, iamService.listAccessKeys("alice").getFirst().getStatus());
        }
    }

    @Test
    void aSessionWithNoRoleAndNoRecordedIssuerIsNoCredential() {
        // How GetSessionToken stored its sessions before it recorded the key that minted them. Such
        // a session used to bypass enforcement altogether.
        iamService.registerSession(
                "ASIAIOSFODNN7EXAMPLE",
                "temporary-secret",
                null,
                Instant.now().plusSeconds(3600),
                null
        );

        assertFalse(iamService.isKnownAccessKey("ASIAIOSFODNN7EXAMPLE"));
        assertNull(iamService.resolveCallerContext("ASIAIOSFODNN7EXAMPLE"));
        assertNull(iamService.resolveCallerPolicies("ASIAIOSFODNN7EXAMPLE"));
    }

    @Test
    void findSecretKeyRequiresTheTemporaryCredentialSessionToken() {
        String accessKeyId = "ASIASESSIONTOKENMATCH";
        iamService.registerIssuedSession(
                accessKeyId,
                "temporary-secret",
                "session-token",
                null,
                Instant.now().plusSeconds(3600),
                null,
                "000000000000",
                "000000000000"
        );

        assertEquals("temporary-secret", iamService.findSecretKey(accessKeyId, "session-token").orElseThrow());
        assertTrue(iamService.findSecretKey(accessKeyId).isPresent());
        assertTrue(iamService.findSecretKey(accessKeyId, "wrong-token").isEmpty());
        assertTrue(iamService.findSecretKey(accessKeyId, null).isEmpty());
    }

    // =========================================================================
    // Session account routing (SessionAccountLookup)
    // =========================================================================

    @Test
    void resolveAccountIdUsesRoleArnAccount() {
        iamService.registerSession(
                "ASIACROSSACCOUNT",
                "temp-secret",
                "arn:aws:iam::222233334444:role/CrossAccountAccess",
                Instant.now().plusSeconds(3600),
                null,
                "111122223333"
        );

        assertEquals("222233334444", iamService.resolveAccountId("ASIACROSSACCOUNT").orElseThrow());
    }

    @Test
    void resolveAccountIdFallsBackToOriginAccountWhenNoRoleArn() {
        // A GetSessionToken session the account's root minted.
        iamService.registerIssuedSession(
                "ASIASESSIONTOKEN",
                "temp-secret",
                "token",
                null,
                Instant.now().plusSeconds(3600),
                null,
                "111122223333",
                "111122223333"
        );

        assertEquals("111122223333", iamService.resolveAccountId("ASIASESSIONTOKEN").orElseThrow());
    }

    @Test
    void resolveAccountIdEmptyForUnknownKey() {
        assertTrue(iamService.resolveAccountId("ASIANOTREGISTERED").isEmpty());
        assertTrue(iamService.resolveAccountId(null).isEmpty());
    }

    @Test
    void resolveAccountIdUsesLongTermAccessKeyOwnerAccount() {
        AccountAwareStorageBackend<AccessKey> accessKeys = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        AccessKey accessKey = new AccessKey("AKIAIOSFODNN7EXAMPLE", "secret", "worker");
        accessKeys.putForAccount("111122223333", accessKey.getAccessKeyId(), accessKey);

        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());

        assertEquals("111122223333", service.resolveAccountId(accessKey.getAccessKeyId()).orElseThrow());
    }

    @Test
    void resolveAccountIdIgnoresInactiveLongTermAccessKey() {
        AccountAwareStorageBackend<AccessKey> accessKeys = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        AccessKey accessKey = new AccessKey("AKIAINACTIVEEXAMPLE", "secret", "worker");
        accessKey.setStatus("Inactive");
        accessKeys.putForAccount("111122223333", accessKey.getAccessKeyId(), accessKey);

        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());

        assertTrue(service.resolveAccountId(accessKey.getAccessKeyId()).isEmpty());
    }

    @Test
    void anInactiveAccessKeyIsReportedWhicheverAccountHoldsIt() {
        AccountAwareStorageBackend<AccessKey> accessKeys = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        AccessKey inactive = new AccessKey("AKIAINACTIVEEXAMPLE", "secret", "worker");
        inactive.setStatus("Inactive");
        accessKeys.putForAccount("111122223333", inactive.getAccessKeyId(), inactive);
        AccessKey active = new AccessKey("AKIAACTIVEEXAMPLE", "secret", "worker");
        accessKeys.putForAccount("111122223333", active.getAccessKeyId(), active);

        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());

        // Routing skips the inactive key, so a request lands in another account than the one holding it.
        assertTrue(service.isInactiveAccessKey(inactive.getAccessKeyId()));
        assertFalse(service.isInactiveAccessKey(active.getAccessKeyId()));
        assertFalse(service.isInactiveAccessKey("AKIADOESNOTEXIST0000"));
        assertFalse(service.isInactiveAccessKey("ASIATEMPORARYEXAMPLE"));
        assertFalse(service.isInactiveAccessKey(null));
    }

    @Test
    void anExpiredSessionIsReportedWhicheverAccountStoresItAndIsNotDeletedByAsking() {
        AccountAwareStorageBackend<SessionCredential> sessions = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        IamService service = iamService(false, new InMemoryStorage<>(), sessions);
        service.registerSessionForAccount("111122223333", "ASIAEXPIREDEXAMPLE", "secret",
                "arn:aws:iam::111122223333:role/worker", Instant.parse("2020-01-01T00:00:00Z"), null);
        service.registerSessionForAccount("111122223333", "ASIALIVEEXAMPLE", "secret",
                "arn:aws:iam::111122223333:role/worker", Instant.parse("2999-01-01T00:00:00Z"), null);

        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        assertTrue(service.isExpiredSession("ASIAEXPIREDEXAMPLE", now));
        // Still stored, so a second request is answered the same way.
        assertTrue(service.isExpiredSession("ASIAEXPIREDEXAMPLE", now));
        assertFalse(service.isExpiredSession("ASIALIVEEXAMPLE", now));
        assertFalse(service.isExpiredSession("ASIADOESNOTEXIST0000", now));
        assertFalse(service.isExpiredSession("AKIAEXPIREDEXAMPLE", now));
        assertFalse(service.isExpiredSession(null, now));
    }

    @Test
    void aSessionLiveAtTheMomentEnforcementAsksAboutIsResolvedAndKept() {
        // Enforcement asks both questions about one moment. A lookup reading its own, later clock
        // could find the session expired, delete it and leave it to be answered as unknown.
        IamService service = iamService(false, new InMemoryStorage<>(), new InMemoryStorage<>());
        Instant expiration = Instant.parse("2026-01-01T00:00:00Z");
        service.registerSessionForAccount("000000000000", "ASIAEXPIRINGEXAMPLE", "secret",
                "arn:aws:iam::000000000000:role/worker", expiration, null);
        Instant asked = expiration.minusNanos(1);

        assertFalse(service.isExpiredSession("ASIAEXPIRINGEXAMPLE", asked));
        assertNotNull(service.resolveCallerContext("ASIAEXPIRINGEXAMPLE", asked));
        // Not deleted, so the next request finds it expired rather than unknown.
        assertTrue(service.isExpiredSession("ASIAEXPIRINGEXAMPLE", expiration.plusNanos(1)));
    }

    @Test
    void anAccessKeyOfTheRequestAccountIsCheckedWithoutScanningOtherAccounts() {
        AccountAwareStorageBackend<AccessKey> accessKeys = Mockito.spy(new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000"));
        AccessKey active = new AccessKey("AKIAOWNACTIVEKEY", "secret", "dev");
        accessKeys.putForAccount("000000000000", active.getAccessKeyId(), active);
        AccessKey inactive = new AccessKey("AKIAOWNINACTIVEKEY", "secret", "dev");
        inactive.setStatus("Inactive");
        accessKeys.putForAccount("000000000000", inactive.getAccessKeyId(), inactive);

        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());

        assertFalse(service.isInactiveAccessKey(active.getAccessKeyId()));
        assertTrue(service.isInactiveAccessKey(inactive.getAccessKeyId()));
        Mockito.verify(accessKeys, Mockito.never()).scanAllAccountEntries(Mockito.any());
    }

    @Test
    void theActiveCopyOfADuplicateAccessKeyIdPicksTheAccount() {
        AccountAwareStorageBackend<AccessKey> accessKeys = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        putDuplicateKey(accessKeys, "AKIADUPFIRSTACTIVE", "111122223333", "Active");
        putDuplicateKey(accessKeys, "AKIADUPFIRSTACTIVE", "444455556666", "Inactive");
        putDuplicateKey(accessKeys, "AKIADUPSECONDACTIVE", "111122223333", "Inactive");
        putDuplicateKey(accessKeys, "AKIADUPSECONDACTIVE", "444455556666", "Active");

        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());

        assertEquals(Optional.of("111122223333"), service.resolveAccountId("AKIADUPFIRSTACTIVE"));
        assertEquals(Optional.of("444455556666"), service.resolveAccountId("AKIADUPSECONDACTIVE"));
    }

    private static void putDuplicateKey(AccountAwareStorageBackend<AccessKey> accessKeys, String id,
                                        String account, String status) {
        AccessKey accessKey = new AccessKey(id, "secret", "dev");
        accessKey.setStatus(status);
        accessKeys.putForAccount(account, id, accessKey);
    }

    @Test
    void resolvingAnAccountDoesNotScanTheAccessKeys() {
        AccountAwareStorageBackend<AccessKey> accessKeys = Mockito.spy(new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000"));
        AccessKey other = new AccessKey("AKIAOTHERACCOUNTKEY", "secret", "dev");
        accessKeys.putForAccount("111122223333", other.getAccessKeyId(), other);

        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());

        assertEquals(Optional.of("111122223333"), service.resolveAccountId(other.getAccessKeyId()));
        assertTrue(service.resolveAccountId("test").isEmpty());
        Mockito.verify(accessKeys, Mockito.never()).scanAllAccountEntries(Mockito.any());
    }

    @Test
    void findSecretKeyDoesNotResolveAnotherAccountsKey() {
        // The ElastiCache, MemoryDB and RDS IAM-auth proxies verify through findSecretKey and do
        // not compare the key's account with the cluster's, so another account's key must stay unknown.
        AccountAwareStorageBackend<AccessKey> accessKeys = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        AccessKey accessKey = new AccessKey("AKIAOTHERACCOUNTKEY", "other-secret", "worker");
        accessKeys.putForAccount("111122223333", accessKey.getAccessKeyId(), accessKey);

        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());

        assertTrue(service.findSecretKey(accessKey.getAccessKeyId()).isEmpty());
        assertTrue(service.findSecretKey(accessKey.getAccessKeyId(), null).isEmpty());
    }

    @Test
    void findSecretKeyInAnyAccountResolvesLongTermKeyFromAnotherAccount() {
        AccountAwareStorageBackend<AccessKey> accessKeys = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        AccessKey accessKey = new AccessKey("AKIAOTHERACCOUNTKEY", "other-secret", "worker");
        accessKeys.putForAccount("111122223333", accessKey.getAccessKeyId(), accessKey);

        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());

        IamService.OwnedSecretKey found = service.findSecretKeyInAnyAccount(accessKey.getAccessKeyId(), null).orElseThrow();
        assertEquals("other-secret", found.secretAccessKey());
        assertEquals("111122223333", found.accountId());
    }

    @Test
    void findSecretKeyInAnyAccountOfTheRequestAccountDoesNotScanOtherAccounts() {
        AccountAwareStorageBackend<AccessKey> accessKeys = Mockito.spy(new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000"));
        AccessKey accessKey = new AccessKey("AKIAOWNACCOUNTKEY", "own-secret", "dev");
        accessKeys.putForAccount("000000000000", accessKey.getAccessKeyId(), accessKey);

        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());

        IamService.OwnedSecretKey found = service.findSecretKeyInAnyAccount(accessKey.getAccessKeyId(), null).orElseThrow();
        assertEquals("own-secret", found.secretAccessKey());
        assertEquals("000000000000", found.accountId());
        Mockito.verify(accessKeys, Mockito.never()).scanAllAccountEntries(Mockito.any());
    }

    @Test
    void findSecretKeyInAnyAccountNamesTheRequestAccountAsTheOwnerOfItsOwnKey() {
        AccountAwareStorageBackend<AccessKey> accessKeys = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "111122223333");
        AccessKey accessKey = new AccessKey("AKIAREQUESTACCOUNT", "request-secret", "dev");
        accessKeys.putForAccount("111122223333", accessKey.getAccessKeyId(), accessKey);

        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());

        IamService.OwnedSecretKey found = service.findSecretKeyInAnyAccount(accessKey.getAccessKeyId(), null).orElseThrow();
        assertEquals("request-secret", found.secretAccessKey());
        assertEquals("111122223333", found.accountId());
    }

    @Test
    void findSecretKeyInAnyAccountPrefersTheRequestAccountsKeyOverADuplicateIdElsewhere() {
        AccountAwareStorageBackend<AccessKey> accessKeys = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "111122223333");
        accessKeys.putForAccount("111122223333", "AKIADUPLICATEKEYID",
                new AccessKey("AKIADUPLICATEKEYID", "request-secret", "dev"));
        accessKeys.putForAccount("444455556666", "AKIADUPLICATEKEYID",
                new AccessKey("AKIADUPLICATEKEYID", "other-secret", "worker"));

        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());

        IamService.OwnedSecretKey found = service.findSecretKeyInAnyAccount("AKIADUPLICATEKEYID", null).orElseThrow();
        assertEquals("request-secret", found.secretAccessKey());
        assertEquals("111122223333", found.accountId());
    }

    @Test
    void findSecretKeyInAnyAccountReportsTheAccountHoldingTheSecretItReturnsAmongDuplicateIds() {
        AccountAwareStorageBackend<AccessKey> accessKeys = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        accessKeys.putForAccount("111122223333", "AKIADUPLICATEKEYID",
                new AccessKey("AKIADUPLICATEKEYID", "secret-of-111122223333", "worker"));
        accessKeys.putForAccount("444455556666", "AKIADUPLICATEKEYID",
                new AccessKey("AKIADUPLICATEKEYID", "secret-of-444455556666", "worker"));

        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());

        // Either key may be found; the account must be the one whose secret signs the request.
        IamService.OwnedSecretKey found = service.findSecretKeyInAnyAccount("AKIADUPLICATEKEYID", null).orElseThrow();
        assertEquals("secret-of-" + found.accountId(), found.secretAccessKey());
    }

    @Test
    void findSecretKeyInAnyAccountOfATemporaryKeyDoesNotScanLongTermKeys() {
        AccountAwareStorageBackend<AccessKey> accessKeys = Mockito.spy(new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000"));
        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());

        service.findSecretKeyInAnyAccount("ASIATEMPORARYKEY1234", "session-token");

        Mockito.verify(accessKeys, Mockito.never()).scanAllAccountEntries(Mockito.any());
    }

    @Test
    void findSecretKeyInAnyAccountIgnoresInactiveKeyInAnotherAccount() {
        AccountAwareStorageBackend<AccessKey> accessKeys = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        AccessKey accessKey = new AccessKey("AKIAOTHERINACTIVE", "other-secret", "worker");
        accessKey.setStatus("Inactive");
        accessKeys.putForAccount("111122223333", accessKey.getAccessKeyId(), accessKey);

        IamService service = iamService(false, accessKeys, new InMemoryStorage<>());

        assertTrue(service.findSecretKeyInAnyAccount(accessKey.getAccessKeyId(), null).isEmpty());
    }

    private static final class CountingAccountAwareSessionStorage
            extends AccountAwareStorageBackend<SessionCredential> {

        private int scanAllAccountsAsMapCalls;

        private CountingAccountAwareSessionStorage() {
            super(new InMemoryStorage<>(), null, "000000000000");
        }

        @Override
        public Map<String, SessionCredential> scanAllAccountsAsMap() {
            scanAllAccountsAsMapCalls++;
            return super.scanAllAccountsAsMap();
        }
    }

    @Test
    void resolveAccountIdEmptyForExpiredSession() {
        iamService.registerSession(
                "ASIAEXPIRED",
                "temp-secret",
                "arn:aws:iam::222233334444:role/CrossAccountAccess",
                Instant.now().minusSeconds(60),
                null,
                "111122223333"
        );

        assertTrue(iamService.resolveAccountId("ASIAEXPIRED").isEmpty());
    }

    @Test
    void resolveCallerContextDeletesExpiredCrossAccountSessionFromOriginAccount() {
        String accessKeyId = "ASIAEXPIREDCROSSACCOUNT";
        AccountAwareStorageBackend<SessionCredential> sessions = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "222233334444");
        sessions.putForAccount("111122223333", accessKeyId, new SessionCredential(
                accessKeyId,
                "temp-secret",
                "arn:aws:iam::222233334444:role/CrossAccountAccess",
                Instant.now().minusSeconds(60),
                null,
                "111122223333"));
        IamService service = iamService(false, new InMemoryStorage<>(), sessions);

        assertNull(service.resolveCallerContext(accessKeyId));

        assertTrue(sessions.getForAccount("111122223333", accessKeyId).isEmpty());
    }

    @Test
    void lambdaExecutionRoleSessionUsesExplicitAccountAndHasNoExpiration() {
        String accountId = "222233334444";
        String accessKeyId = "ASIALAMBDAEXPLICIT";
        AccountAwareStorageBackend<SessionCredential> sessions = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        IamService service = iamService(false, new InMemoryStorage<>(), sessions);

        service.registerLambdaExecutionRoleSession(
                accountId, accessKeyId, "lambda-secret",
                "arn:aws:iam::222233334444:role/LambdaRole");

        SessionCredential stored = sessions.getForAccount(accountId, accessKeyId).orElseThrow();
        assertEquals(accountId, stored.getOriginAccountId());
        assertNull(stored.getExpiration());
        assertTrue(stored.isLambdaExecutionRole());
        assertTrue(sessions.getForAccount("000000000000", accessKeyId).isEmpty());

        service.unregisterSession(accountId, accessKeyId);
        assertTrue(sessions.getForAccount(accountId, accessKeyId).isEmpty());
    }

    @Test
    void anExecutionRoleSessionWithAnInlinePolicyIsScopedByItAsAnAssumedRolesIs() {
        String accountId = "222233334444";
        String accessKeyId = "ASIAEXECUTIONSCOPED";
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";
        AccountAwareStorageBackend<SessionCredential> sessions = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        IamService service = iamService(false, new InMemoryStorage<>(), sessions);

        service.registerLambdaExecutionRoleSession(accountId, accessKeyId, "secret", "token",
                "arn:aws:iam::222233334444:role/JobRole", "run-1", null, policy);

        assertEquals(policy, sessions.getForAccount(accountId, accessKeyId).orElseThrow().getSessionPolicyDocument());
        assertEquals(policy, service.resolveCallerContext(accessKeyId).sessionPolicyDocument());
    }

    @Test
    void temporarySessionUsesExplicitAccountNamespace() {
        String accountId = "222233334444";
        String accessKeyId = "ASIASIGNINEXPLICIT";
        AccountAwareStorageBackend<SessionCredential> sessions = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        IamService service = iamService(false, new InMemoryStorage<>(), sessions);

        service.registerSessionForAccount(
                accountId, accessKeyId, "signin-secret",
                "arn:aws:iam::222233334444:root", Instant.now().plusSeconds(900), null);

        SessionCredential stored = sessions.getForAccount(accountId, accessKeyId).orElseThrow();
        assertEquals(accountId, stored.getOriginAccountId());
        assertEquals("signin-secret", stored.getSecretAccessKey());
        assertTrue(sessions.getForAccount("000000000000", accessKeyId).isEmpty());
        assertEquals(accountId, service.resolveAccountId(accessKeyId).orElseThrow());
    }

    @Test
    void lambdaExecutionRoleSessionSweepPreservesStsSessions() {
        AccountAwareStorageBackend<SessionCredential> sessions = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        IamService service = iamService(false, new InMemoryStorage<>(), sessions);
        service.registerLambdaExecutionRoleSession(
                "222233334444", "ASIALAMBDAORPHAN", "lambda-secret",
                "arn:aws:iam::222233334444:role/LambdaRole");
        service.registerSession(
                "ASIASTSSESSION", "sts-secret", "arn:aws:iam::000000000000:role/StsRole",
                Instant.now().plusSeconds(3600), null, "000000000000");

        assertEquals(1, service.sweepOrphanedLambdaExecutionRoleSessions());

        assertTrue(sessions.getForAccount("222233334444", "ASIALAMBDAORPHAN").isEmpty());
        assertTrue(sessions.getForAccount("000000000000", "ASIASTSSESSION").isPresent());
    }

    @Test
    void spectrumScratchResourceRegistrationAndClear() {
        String accountId = "222233334444";
        String accessKeyId = "ASIASPECTRUM";
        AccountAwareStorageBackend<SessionCredential> sessions = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        IamService service = iamService(false, new InMemoryStorage<>(), sessions);

        service.registerSessionForAccount(
                accountId, accessKeyId, "secret", "token",
                "arn:aws:iam::222233334444:role/R", Instant.now().plusSeconds(900), null);

        assertTrue(service.scratchResourceArn(accessKeyId).isEmpty());

        String scratchArn = "arn:aws:s3:::floci-internal-redshift-spectrum-scratch/spectrum-1234.csv";
        service.registerScratchResource(accessKeyId, scratchArn);

        assertEquals(Optional.of(scratchArn), service.scratchResourceArn(accessKeyId));

        service.clearScratchResource(accessKeyId);

        assertTrue(service.scratchResourceArn(accessKeyId).isEmpty());
    }

    @Test
    void unloadScratchPrefixRegistrationAndClear() {
        String accountId = "222233334444";
        String accessKeyId = "ASIAUNLOAD";
        AccountAwareStorageBackend<SessionCredential> sessions = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, "000000000000");
        IamService service = iamService(false, new InMemoryStorage<>(), sessions);

        service.registerSessionForAccount(
                accountId, accessKeyId, "secret", "token",
                "arn:aws:iam::222233334444:role/R", Instant.now().plusSeconds(900), null);

        assertTrue(service.scratchResourceArn(accessKeyId).isEmpty());

        String scratchArn = "arn:aws:s3:::floci-internal-redshift-unload-staging/unload/123e4567-e89b-12d3-a456-426614174000/";
        service.registerScratchResource(accessKeyId, scratchArn);

        assertEquals(Optional.of(scratchArn), service.scratchResourceArn(accessKeyId));

        service.registerScratchResource(accessKeyId, null);

        assertTrue(service.scratchResourceArn(accessKeyId).isEmpty());
    }

    // =========================================================================
    // Instance Profiles
    // =========================================================================

    @Test
    void createAndGetInstanceProfile() {
        InstanceProfile profile = iamService.createInstanceProfile("MyProfile", "/");

        assertEquals("MyProfile", profile.getInstanceProfileName());
        assertTrue(profile.getInstanceProfileId().startsWith("AIPA"));
        assertEquals("arn:aws:iam::000000000000:instance-profile/MyProfile", profile.getArn());
    }

    @Test
    void createInstanceProfileRejectsNameThatDiffersOnlyByCase() {
        iamService.createInstanceProfile("CaseProfile", "/");

        AwsException error = assertThrows(AwsException.class,
                () -> iamService.createInstanceProfile("caseprofile", "/"));

        assertEquals("EntityAlreadyExists", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
    }

    @Test
    void addAndRemoveRoleFromInstanceProfile() {
        iamService.createRole("LambdaExec", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        iamService.createInstanceProfile("MyProfile", "/");

        iamService.addRoleToInstanceProfile("MyProfile", "LambdaExec");
        InstanceProfile profile = iamService.getInstanceProfile("MyProfile");
        assertTrue(profile.getRoleNames().contains("LambdaExec"));

        iamService.removeRoleFromInstanceProfile("MyProfile", "LambdaExec");
        assertFalse(iamService.getInstanceProfile("MyProfile").getRoleNames().contains("LambdaExec"));
    }

    @Test
    void instanceProfileMaxOneRole() {
        iamService.createRole("Role1", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        iamService.createRole("Role2", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        iamService.createInstanceProfile("Profile", "/");

        iamService.addRoleToInstanceProfile("Profile", "Role1");
        assertThrows(AwsException.class,
                () -> iamService.addRoleToInstanceProfile("Profile", "Role2"));
    }

    @Test
    void deleteInstanceProfileWithRoleFails() {
        iamService.createRole("R", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        iamService.createInstanceProfile("P", "/");
        iamService.addRoleToInstanceProfile("P", "R");
        assertThrows(AwsException.class, () -> iamService.deleteInstanceProfile("P"));
    }

    @Test
    void listInstanceProfilesForRole() {
        iamService.createRole("R", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        iamService.createInstanceProfile("P1", "/");
        iamService.createInstanceProfile("P2", "/");
        iamService.addRoleToInstanceProfile("P1", "R");

        List<InstanceProfile> profiles = iamService.listInstanceProfilesForRole("R");
        assertEquals(1, profiles.size());
        assertEquals("P1", profiles.getFirst().getInstanceProfileName());
    }

    /**
     * A role delete asks which profiles hold the role rather than reading every profile in the
     * account, so clearing out many roles while many profiles are about costs one lookup each and
     * still refuses exactly the role that is paired.
     */
    @Test
    void deletingManyRolesWithManyProfilesRefusesOnlyThePairedOne() {
        for (int i = 0; i < 40; i++) {
            iamService.createInstanceProfile("BulkProfile" + i, "/");
            iamService.createRole("BulkRole" + i, "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        }
        iamService.addRoleToInstanceProfile("BulkProfile7", "BulkRole7");

        for (int i = 0; i < 40; i++) {
            if (i != 7) {
                iamService.deleteRole("BulkRole" + i);
            }
        }
        assertEquals("DeleteConflict", assertThrows(AwsException.class,
                () -> iamService.deleteRole("BulkRole7")).getErrorCode());

        iamService.removeRoleFromInstanceProfile("BulkProfile7", "BulkRole7");
        iamService.deleteRole("BulkRole7");
    }

    /**
     * A pairing the store already carried is seen by a service that did not write it: the lookup
     * is filled from the profiles it finds, so a restart does not make a held role deletable.
     */
    @Test
    void aPairingAlreadyInStorageStillBlocksTheDelete() {
        StorageBackend<String, IamRole> roles = new InMemoryStorage<>();
        StorageBackend<String, InstanceProfile> profiles = new InMemoryStorage<>();
        IamService before = iamServiceOn(roles, profiles);
        before.createRole("CarriedRole", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        before.createInstanceProfile("CarriedProfile", "/");
        before.addRoleToInstanceProfile("CarriedProfile", "CarriedRole");

        IamService after = iamServiceOn(roles, profiles);

        assertEquals("DeleteConflict", assertThrows(AwsException.class,
                () -> after.deleteRole("CarriedRole")).getErrorCode());
        after.removeRoleFromInstanceProfile("CarriedProfile", "CarriedRole");
        after.deleteRole("CarriedRole");
    }

    private static IamService iamServiceOn(StorageBackend<String, IamRole> roles,
                                           StorageBackend<String, InstanceProfile> instanceProfiles) {
        return new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), roles, new InMemoryStorage<>(),
                new InMemoryStorage<>(), instanceProfiles, new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"), false);
    }

    // =========================================================================
    // AWS Managed Policy Seeding
    // =========================================================================

    @Test
    void seedAwsManagedPolicies() {
        iamService.seedAwsManagedPolicies();

        IamPolicy admin = iamService.getPolicy("arn:aws:iam::aws:policy/AdministratorAccess");
        assertEquals("AdministratorAccess", admin.getPolicyName());
        assertEquals("/", admin.getPath());
        assertTrue(admin.getPolicyId().startsWith("ANPA"));
        assertEquals("v1", admin.getDefaultVersionId());

        // Referenced by the roles `cdk bootstrap` and the aws-bench scenario stacks create.
        // A missing entry surfaces as "Policy <arn> does not exist" on the consuming role,
        // which rolls the whole stack back.
        for (String name : new String[] {
                "AWSCloudFormationReadOnlyAccess", "AmazonAthenaFullAccess",
                "AmazonRedshiftFullAccess", "AmazonS3TablesReadOnlyAccess" }) {
            IamPolicy seeded = iamService.getPolicy("arn:aws:iam::aws:policy/" + name);
            assertEquals(name, seeded.getPolicyName());
            assertEquals("/", seeded.getPath());
        }

        IamPolicy lambda = iamService.getPolicy(
                "arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole");
        assertEquals("AWSLambdaBasicExecutionRole", lambda.getPolicyName());
        assertEquals("/service-role/", lambda.getPath());

        IamPolicy ssm = iamService.getPolicy("arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore");
        assertEquals("AmazonSSMManagedInstanceCore", ssm.getPolicyName());
        assertEquals("/", ssm.getPath());

        IamPolicy cloudWatchAgent = iamService.getPolicy("arn:aws:iam::aws:policy/CloudWatchAgentServerPolicy");
        assertEquals("CloudWatchAgentServerPolicy", cloudWatchAgent.getPolicyName());
        assertEquals("/", cloudWatchAgent.getPath());

        IamPolicy ecrReadOnly = iamService.getPolicy("arn:aws:iam::aws:policy/AmazonEC2ContainerRegistryReadOnly");
        assertEquals("AmazonEC2ContainerRegistryReadOnly", ecrReadOnly.getPolicyName());
        assertEquals("/", ecrReadOnly.getPath());

        IamPolicy rdsMonitoring = iamService.getPolicy(
                "arn:aws:iam::aws:policy/service-role/AmazonRDSEnhancedMonitoringRole");
        assertEquals("AmazonRDSEnhancedMonitoringRole", rdsMonitoring.getPolicyName());
        assertEquals("/service-role/", rdsMonitoring.getPath());

        IamPolicy bedrock = iamService.getPolicy("arn:aws:iam::aws:policy/AmazonBedrockFullAccess");
        assertEquals("AmazonBedrockFullAccess", bedrock.getPolicyName());
        assertEquals("/", bedrock.getPath());

        IamPolicy bedrockReadOnly = iamService.getPolicy("arn:aws:iam::aws:policy/AmazonBedrockReadOnly");
        assertEquals("AmazonBedrockReadOnly", bedrockReadOnly.getPolicyName());
        assertEquals("/", bedrockReadOnly.getPath());

        // LZA's OperationsStack attaches these to its AWS Backup service roles.
        IamPolicy backup = iamService.getPolicy(
                "arn:aws:iam::aws:policy/service-role/AWSBackupServiceRolePolicyForBackup");
        assertEquals("AWSBackupServiceRolePolicyForBackup", backup.getPolicyName());
        assertEquals("/service-role/", backup.getPath());

        IamPolicy restore = iamService.getPolicy(
                "arn:aws:iam::aws:policy/service-role/AWSBackupServiceRolePolicyForRestores");
        assertEquals("AWSBackupServiceRolePolicyForRestores", restore.getPolicyName());
        assertEquals("/service-role/", restore.getPath());

        // The S3 variants live at the root path in real AWS, not /service-role/.
        IamPolicy s3Backup = iamService.getPolicy(
                "arn:aws:iam::aws:policy/AWSBackupServiceRolePolicyForS3Backup");
        assertEquals("AWSBackupServiceRolePolicyForS3Backup", s3Backup.getPolicyName());
        assertEquals("/", s3Backup.getPath());

        IamPolicy s3Restore = iamService.getPolicy(
                "arn:aws:iam::aws:policy/AWSBackupServiceRolePolicyForS3Restore");
        assertEquals("AWSBackupServiceRolePolicyForS3Restore", s3Restore.getPolicyName());
        assertEquals("/", s3Restore.getPath());
    }

    @Test
    void attachAmazonBedrockFullAccessToRole() {
        // Regression: AmazonBedrockFullAccess was absent from the seed catalog, so
        // AttachRolePolicy (the Terraform path — CloudFormation attaches inline and
        // never calls it) 404'd with NoSuchEntity. Attaching it must now succeed.
        iamService.createRole("BedrockRole", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        iamService.attachRolePolicy("BedrockRole", "arn:aws:iam::aws:policy/AmazonBedrockFullAccess");

        List<String> attached = iamService.listAttachedRolePolicies("BedrockRole", null).stream()
                .map(IamPolicy::getArn).toList();
        assertTrue(attached.contains("arn:aws:iam::aws:policy/AmazonBedrockFullAccess"));
    }

    @Test
    void seedIsIdempotent() {
        iamService.seedAwsManagedPolicies();
        String firstId = iamService.getPolicy("arn:aws:iam::aws:policy/AdministratorAccess").getPolicyId();

        iamService.seedAwsManagedPolicies();
        String secondId = iamService.getPolicy("arn:aws:iam::aws:policy/AdministratorAccess").getPolicyId();

        assertEquals(firstId, secondId);
    }

    @Test
    void seedDefaultsDoesNotCreateDefaultDeployerPrincipalByDefault() {
        iamService.seedDefaults();

        assertThrows(AwsException.class, () -> iamService.getUser("floci-deployer"));
        assertTrue(iamService.resolveCallerArn("floci").isEmpty());
    }

    @Test
    void seedDefaultsCreatesConfiguredDefaultDeployerPrincipal() {
        iamService = iamService(true);
        iamService.seedDefaults();

        IamUser user = iamService.getUser("floci-deployer");
        assertEquals("arn:aws:iam::000000000000:user/floci-deployer", user.getArn());
        assertTrue(user.getAttachedPolicyArns().contains("arn:aws:iam::aws:policy/AdministratorAccess"));
        assertEquals(
                "arn:aws:iam::000000000000:user/floci-deployer",
                iamService.resolveCallerArn("floci").orElseThrow());
        assertNotNull(iamService.resolveCallerContext("floci"));
        assertNotNull(iamService.resolvePrincipalContext(user.getArn()));
    }

    /**
     * Captured from a real account: a value over the member's 20-character minimum that parses as
     * no ARN is refused, where this service used to take whatever followed the last slash and
     * simulate against a user of that name. Both principal readers answer it, since both take the
     * same member.
     */
    @Test
    void aPolicySourceArnThatParsesAsNoArnIsRefused() {
        iamService.createUser("bob", "/");

        for (String malformed : List.of("arn:aws:iam:user/bob", "arn:aws:iam::user/bob",
                "not-an-arn-but-long-enough:user/bob")) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> iamService.resolvePrincipalContext(malformed));
            assertEquals("InvalidInput", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
            assertEquals("Invalid ARN provided in the request: " + malformed, ex.getMessage());
            assertEquals("InvalidInput", assertThrows(AwsException.class,
                    () -> iamService.resolveAttachedPrincipalContext(malformed)).getErrorCode());
        }
        // The user the tail named exists, so the refusal is the parse rather than the lookup.
        assertNotNull(iamService.resolvePrincipalContext("arn:aws:iam::000000000000:user/bob"));
    }

    /**
     * The model documents {@code PolicySourceArn} as "the ARN of a user, group, or role": a group's inline and attached
     * policies are simulated, one the account does not hold is answered as AWS's evaluation suite records a missing
     * principal, and the ARN of anything else is the simulator's invalid ARN.
     */
    @Test
    void simulatePrincipalPolicyReadsAGroupAndRefusesAnyOtherEntity() {
        iamService.createGroup("admins", "/");
        iamService.putGroupPolicy("admins", "inline", "{\"Version\":\"2012-10-17\",\"Statement\":"
                + "[{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}]}");
        assertEquals(1, iamService.resolvePrincipalContext("arn:aws:iam::000000000000:group/admins",
                PolicyExclusions.NONE).identityPolicies().size());

        AwsException missing = assertThrows(AwsException.class,
                () -> iamService.resolvePrincipalContext("arn:aws:iam::000000000000:group/absent"));
        assertEquals("NoSuchEntity", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
        assertEquals("Unable to retrieve specified IAM entity.", missing.getMessage());

        String profile = "arn:aws:iam::000000000000:instance-profile/web";
        AwsException other = assertThrows(AwsException.class, () -> iamService.resolvePrincipalContext(profile));
        assertEquals("InvalidInput", other.getErrorCode());
        assertEquals("Invalid ARN provided in the request: " + profile, other.getMessage());
    }

    @Test
    void seedDefaultsDoesNotReplaceExistingDeployerAccessKey() {
        InMemoryStorage<String, AccessKey> accessKeys = new InMemoryStorage<>();
        iamService = iamService(true, accessKeys);
        iamService.createUser("existing", "/");
        accessKeys.put("floci", new AccessKey("floci", "existing-secret", "existing"));

        iamService.seedDefaults();

        assertEquals(
                "arn:aws:iam::000000000000:user/existing",
                iamService.resolveCallerArn("floci").orElseThrow());
        assertEquals("existing-secret", iamService.findSecretKey("floci").orElseThrow());
    }

    /**
     * Starts with the deployer seeded under an access key ID, on the stores an earlier start left
     * behind, the way a restart under persistent storage does.
     */
    private static IamService startSeedingDeployerAs(String accessKeyId, StorageBackend<String, IamUser> users,
                                                     StorageBackend<String, AccessKey> accessKeys) {
        IamService service = new IamService(users, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), accessKeys, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"), true, accessKeyId, null, null, Map.of(),
                Clock.systemUTC());
        service.seedDefaults();
        return service;
    }

    private static List<String> accessKeyIds(IamService service, String userName) {
        return service.listAccessKeys(userName).stream().map(AccessKey::getAccessKeyId).sorted().toList();
    }

    @Test
    void seedingUnderAnotherAccessKeyIdDeletesTheKeySeededUnderTheEarlierOne() {
        InMemoryStorage<String, IamUser> users = new InMemoryStorage<>();
        InMemoryStorage<String, AccessKey> accessKeys = new InMemoryStorage<>();
        startSeedingDeployerAs("floci", users, accessKeys);

        IamService restarted = startSeedingDeployerAs("AKIAFLOCIDEPLOYER001", users, accessKeys);

        assertEquals(List.of("AKIAFLOCIDEPLOYER001"), accessKeyIds(restarted, "floci-deployer"));
        assertTrue(restarted.findSecretKey("floci").isEmpty());

        IamService restartedAgain = startSeedingDeployerAs("AKIAFLOCIDEPLOYER002", users, accessKeys);

        assertEquals(List.of("AKIAFLOCIDEPLOYER002"), accessKeyIds(restartedAgain, "floci-deployer"));
    }

    @Test
    void seedingUnderAnotherAccessKeyIdKeepsTheKeysCreatedForTheDeployer() {
        InMemoryStorage<String, IamUser> users = new InMemoryStorage<>();
        InMemoryStorage<String, AccessKey> accessKeys = new InMemoryStorage<>();
        String created = startSeedingDeployerAs("floci", users, accessKeys)
                .createAccessKey("floci-deployer").getAccessKeyId();

        IamService restarted = startSeedingDeployerAs("AKIAFLOCIDEPLOYER001", users, accessKeys);

        assertEquals(List.of("AKIAFLOCIDEPLOYER001", created).stream().sorted().toList(),
                accessKeyIds(restarted, "floci-deployer"));
    }

    /**
     * IAM takes an AccessKeyId of "Minimum length of 16. Maximum length of 128." matching
     * {@code [\w]+} (IAM API Reference, AccessKey), so a key seeded under any other ID could never
     * be deactivated or deleted. Only the legacy default is kept outside that format.
     */
    @Test
    void seedingRefusesAnAccessKeyIdOutsideIamsFormat() {
        for (String accessKeyId : List.of("AKIAFLOCIDEPLOY", "AKIA-FLOCI-DEPLOYER", "A".repeat(129), "test")) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> startSeedingDeployerAs(accessKeyId, new InMemoryStorage<>(), new InMemoryStorage<>()));
            assertTrue(ex.getMessage().contains("floci.services.iam.seed-deployer-access-key-id"), ex.getMessage());
        }
    }

    @Test
    void seedingAcceptsTheDefaultAccessKeyIdAndOnesInIamsFormat() {
        for (String accessKeyId : List.of("floci", "AKIAFLOCIDEPLOYE", "A".repeat(128), "AKIA_FLOCI_DEPLOYER")) {
            IamService seeded = startSeedingDeployerAs(accessKeyId, new InMemoryStorage<>(), new InMemoryStorage<>());
            assertEquals(List.of(accessKeyId), accessKeyIds(seeded, "floci-deployer"));
        }
    }

    @Test
    void attachManagedPolicyToRole() {
        iamService.seedAwsManagedPolicies();
        iamService.createRole("LambdaExec", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);

        String policyArn = "arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole";
        iamService.attachRolePolicy("LambdaExec", policyArn);

        List<IamPolicy> attached = iamService.listAttachedRolePolicies("LambdaExec", null);
        assertEquals(1, attached.size());
        assertEquals(policyArn, attached.getFirst().getArn());
    }

    @Test
    void attachSsmManagedInstanceCorePolicyToRole() {
        iamService.seedAwsManagedPolicies();
        iamService.createRole("Ec2Exec", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);

        String policyArn = "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore";
        iamService.attachRolePolicy("Ec2Exec", policyArn);

        List<IamPolicy> attached = iamService.listAttachedRolePolicies("Ec2Exec", null);
        assertEquals(1, attached.size());
        assertEquals(policyArn, attached.getFirst().getArn());
    }

    @Test
    void attachCloudWatchAgentServerPolicyToRole() {
        iamService.seedAwsManagedPolicies();
        iamService.createRole("Ec2Exec", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);

        String policyArn = "arn:aws:iam::aws:policy/CloudWatchAgentServerPolicy";
        iamService.attachRolePolicy("Ec2Exec", policyArn);

        List<IamPolicy> attached = iamService.listAttachedRolePolicies("Ec2Exec", null);
        assertEquals(1, attached.size());
        assertEquals(policyArn, attached.getFirst().getArn());
    }

    @Test
    void attachEcrReadOnlyPolicyToRole() {
        iamService.seedAwsManagedPolicies();
        iamService.createRole("Ec2Exec", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);

        String policyArn = "arn:aws:iam::aws:policy/AmazonEC2ContainerRegistryReadOnly";
        iamService.attachRolePolicy("Ec2Exec", policyArn);

        List<IamPolicy> attached = iamService.listAttachedRolePolicies("Ec2Exec", null);
        assertEquals(1, attached.size());
        assertEquals(policyArn, attached.getFirst().getArn());
    }

    @Test
    void attachRdsEnhancedMonitoringRolePolicyToRole() {
        iamService.seedAwsManagedPolicies();
        iamService.createRole("RdsMonitor", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);

        String policyArn = "arn:aws:iam::aws:policy/service-role/AmazonRDSEnhancedMonitoringRole";
        iamService.attachRolePolicy("RdsMonitor", policyArn);

        List<IamPolicy> attached = iamService.listAttachedRolePolicies("RdsMonitor", null);
        assertEquals(1, attached.size());
        assertEquals(policyArn, attached.getFirst().getArn());
    }

    @Test
    void awsManagedPolicyDeleteRejected() {
        iamService.seedAwsManagedPolicies();
        String arn = "arn:aws:iam::aws:policy/AdministratorAccess";
        AwsException ex = assertThrows(AwsException.class, () -> iamService.deletePolicy(arn));
        assertEquals("AccessDenied", ex.getErrorCode());
    }

    @Test
    void awsManagedPolicyCreateVersionRejected() {
        iamService.seedAwsManagedPolicies();
        String arn = "arn:aws:iam::aws:policy/AdministratorAccess";
        assertThrows(AwsException.class, () -> iamService.createPolicyVersion(arn, EMPTY_POLICY_DOCUMENT, false));
    }

    @Test
    void awsManagedPolicyTagRejected() {
        iamService.seedAwsManagedPolicies();
        String arn = "arn:aws:iam::aws:policy/AdministratorAccess";
        assertThrows(AwsException.class, () -> iamService.tagPolicy(arn, Map.of("k", "v")));
    }

    @Test
    void awsManagedPolicyUntagRejected() {
        iamService.seedAwsManagedPolicies();
        String arn = "arn:aws:iam::aws:policy/AdministratorAccess";
        assertThrows(AwsException.class, () -> iamService.untagPolicy(arn, List.of("k")));
    }

    @Test
    void listPoliciesInvalidScopeRejected() {
        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.listPolicies("Invalid", "/"));
        assertEquals("ValidationError", ex.getErrorCode());
    }

    @Test
    void listPoliciesScopeFiltering() {
        iamService.seedAwsManagedPolicies();
        iamService.createPolicy("MyCustomPolicy", "/", null, IDENTITY_POLICY, null);

        List<IamPolicy> awsOnly = iamService.listPolicies("AWS", "/");
        assertTrue(awsOnly.stream().allMatch(p -> p.getArn().startsWith("arn:aws:iam::aws:policy")));
        assertFalse(awsOnly.isEmpty());

        List<IamPolicy> localOnly = iamService.listPolicies("Local", "/");
        assertTrue(localOnly.stream().noneMatch(p -> p.getArn().startsWith("arn:aws:iam::aws:policy")));
        assertEquals(1, localOnly.size());

        List<IamPolicy> all = iamService.listPolicies(null, "/");
        assertEquals(awsOnly.size() + localOnly.size(), all.size());
    }

    // =========================================================================
    // OIDC Identity Providers
    // =========================================================================

    private static final String OIDC_URL =
            "https://oidc.eks.eu-central-1.amazonaws.com/id/EXAMPLED539D4633E53DE1B716D3041E";
    private static final String OIDC_HOST =
            "oidc.eks.eu-central-1.amazonaws.com/id/EXAMPLED539D4633E53DE1B716D3041E";
    private static final String THUMBPRINT = "9e99a48a9960b14926bb7f3b02e22da2b0ab7280";

    @Test
    void createOpenIDConnectProviderStripsTheSchemeFromUrlAndArn() {
        OpenIDConnectProvider provider = iamService.createOpenIDConnectProvider(
                OIDC_URL, List.of("sts.amazonaws.com"), List.of(THUMBPRINT), Map.of());

        assertEquals(OIDC_HOST, provider.getUrl());
        assertEquals("arn:aws:iam::000000000000:oidc-provider/" + OIDC_HOST, provider.getArn());
        assertEquals(List.of("sts.amazonaws.com"), provider.getClientIdList());
        assertEquals(List.of(THUMBPRINT), provider.getThumbprintList());
        assertNotNull(provider.getCreateDate());
    }

    @Test
    void createOpenIDConnectProviderRequiresHttps() {
        AwsException error = assertThrows(AwsException.class, () -> iamService.createOpenIDConnectProvider(
                "http://oidc.example.com/id/1", List.of(), List.of(), Map.of()));
        assertEquals("ValidationError", error.getErrorCode());
    }

    @Test
    void createDuplicateOpenIDConnectProviderFails() {
        iamService.createOpenIDConnectProvider(OIDC_URL, List.of(), List.of(THUMBPRINT), Map.of());

        AwsException error = assertThrows(AwsException.class, () -> iamService.createOpenIDConnectProvider(
                OIDC_URL, List.of(), List.of(THUMBPRINT), Map.of()));
        assertEquals("EntityAlreadyExists", error.getErrorCode());
    }

    @Test
    void getOpenIDConnectProviderNotFoundThrows() {
        AwsException error = assertThrows(AwsException.class, () -> iamService.getOpenIDConnectProvider(
                "arn:aws:iam::000000000000:oidc-provider/missing.example.com"));
        assertEquals("NoSuchEntity", error.getErrorCode());
    }

    @Test
    void listOpenIDConnectProviders() {
        assertTrue(iamService.listOpenIDConnectProviders().isEmpty());
        OpenIDConnectProvider provider =
                iamService.createOpenIDConnectProvider(OIDC_URL, List.of(), List.of(THUMBPRINT), Map.of());

        List<OpenIDConnectProvider> all = iamService.listOpenIDConnectProviders();
        assertEquals(1, all.size());
        assertEquals(provider.getArn(), all.getFirst().getArn());
    }

    @Test
    void deleteOpenIDConnectProvider() {
        OpenIDConnectProvider provider =
                iamService.createOpenIDConnectProvider(OIDC_URL, List.of(), List.of(THUMBPRINT), Map.of());

        iamService.deleteOpenIDConnectProvider(provider.getArn());

        assertTrue(iamService.listOpenIDConnectProviders().isEmpty());
        assertThrows(AwsException.class, () -> iamService.getOpenIDConnectProvider(provider.getArn()));
    }

    @Test
    void addAndRemoveClientId() {
        OpenIDConnectProvider provider = iamService.createOpenIDConnectProvider(
                OIDC_URL, List.of("sts.amazonaws.com"), List.of(THUMBPRINT), Map.of());

        iamService.addClientIdToOpenIDConnectProvider(provider.getArn(), "extra.audience");
        assertEquals(List.of("sts.amazonaws.com", "extra.audience"),
                iamService.getOpenIDConnectProvider(provider.getArn()).getClientIdList());

        iamService.removeClientIdFromOpenIDConnectProvider(provider.getArn(), "extra.audience");
        assertEquals(List.of("sts.amazonaws.com"),
                iamService.getOpenIDConnectProvider(provider.getArn()).getClientIdList());
    }

    /**
     * Verified against a live AWS account: adding a client ID that is already present and removing
     * one that was never added both succeed and change nothing.
     */
    @Test
    void clientIdAddAndRemoveAreIdempotent() {
        OpenIDConnectProvider provider = iamService.createOpenIDConnectProvider(
                OIDC_URL, List.of("sts.amazonaws.com"), List.of(THUMBPRINT), Map.of());

        iamService.addClientIdToOpenIDConnectProvider(provider.getArn(), "sts.amazonaws.com");
        assertEquals(List.of("sts.amazonaws.com"),
                iamService.getOpenIDConnectProvider(provider.getArn()).getClientIdList());

        iamService.removeClientIdFromOpenIDConnectProvider(provider.getArn(), "never.added");
        assertEquals(List.of("sts.amazonaws.com"),
                iamService.getOpenIDConnectProvider(provider.getArn()).getClientIdList());
    }

    @Test
    void updateThumbprintReplacesTheList() {
        OpenIDConnectProvider provider =
                iamService.createOpenIDConnectProvider(OIDC_URL, List.of(), List.of(THUMBPRINT), Map.of());

        iamService.updateOpenIDConnectProviderThumbprint(provider.getArn(), List.of("aaaa", "bbbb"));

        assertEquals(List.of("aaaa", "bbbb"),
                iamService.getOpenIDConnectProvider(provider.getArn()).getThumbprintList());
    }

    @Test
    void openIdConnectProviderUrlIsCappedAt255Characters() {
        String longUrl = "https://oidc.example.com/id/" + "a".repeat(255);

        AwsException error = assertThrows(AwsException.class, () ->
                iamService.createOpenIDConnectProvider(longUrl, List.of(), List.of(THUMBPRINT), Map.of()));
        assertEquals("ValidationError", error.getErrorCode());
    }

    @Test
    void thumbprintListIsCappedAtFive() {
        // Five is accepted; six is not, and AWS's emulator answers LimitExceeded on the create.
        iamService.createOpenIDConnectProvider(OIDC_URL, List.of(),
                List.of("a", "b", "c", "d", "e"), Map.of());

        AwsException error = assertThrows(AwsException.class, () -> iamService.createOpenIDConnectProvider(
                "https://oidc.example.com/id/six", List.of(), List.of("a", "b", "c", "d", "e", "f"), Map.of()));
        assertEquals("LimitExceeded", error.getErrorCode());
    }

    /**
     * A missing required parameter must fail as a ValidationError before any lookup. A null
     * ClientID would otherwise read as "not in the list" and report a no-op success, and a null
     * ARN as a missing provider.
     */
    @Test
    void oidcMutatorsRejectMissingRequiredParameters() {
        OpenIDConnectProvider provider = iamService.createOpenIDConnectProvider(
                OIDC_URL, List.of("sts.amazonaws.com"), List.of(THUMBPRINT), Map.of());

        assertEquals("ValidationError", assertThrows(AwsException.class, () ->
                iamService.removeClientIdFromOpenIDConnectProvider(provider.getArn(), null)).getErrorCode());
        assertEquals("ValidationError", assertThrows(AwsException.class, () ->
                iamService.addClientIdToOpenIDConnectProvider(provider.getArn(), null)).getErrorCode());
        assertEquals("ValidationError", assertThrows(AwsException.class, () ->
                iamService.deleteOpenIDConnectProvider(null)).getErrorCode());
        assertEquals("ValidationError", assertThrows(AwsException.class, () ->
                iamService.updateOpenIDConnectProviderThumbprint(null, List.of("aaaa"))).getErrorCode());

        // The provider and its client IDs are untouched by any of the rejected calls.
        assertEquals(List.of("sts.amazonaws.com"),
                iamService.getOpenIDConnectProvider(provider.getArn()).getClientIdList());
    }

    @Test
    void clientIdListIsCappedAtOneHundred() {
        List<String> tooMany = java.util.stream.IntStream.range(0, 101)
                .mapToObj(i -> "client-" + i).toList();

        AwsException error = assertThrows(AwsException.class, () ->
                iamService.createOpenIDConnectProvider(OIDC_URL, tooMany, List.of(THUMBPRINT), Map.of()));
        assertEquals("LimitExceeded", error.getErrorCode());
    }

    /**
     * Verified against a live AWS account: AWS does not normalize the URL, so a trailing slash or
     * a case difference yields a separate provider rather than a duplicate.
     */
    @Test
    void providerUrlsAreNotNormalized() {
        iamService.createOpenIDConnectProvider(OIDC_URL, List.of(), List.of(THUMBPRINT), Map.of());
        iamService.createOpenIDConnectProvider(OIDC_URL + "/", List.of(), List.of(THUMBPRINT), Map.of());
        iamService.createOpenIDConnectProvider(
                "https://OIDC.eks.eu-central-1.amazonaws.com/id/EXAMPLED539D4633E53DE1B716D3041E",
                List.of(), List.of(THUMBPRINT), Map.of());

        assertEquals(3, iamService.listOpenIDConnectProviders().size());
    }

    /**
     * A key list sent empty is answered ahead of the operation as AWS's evaluation suite records it and AWS's emulator
     * answers it on every untag operation ({@code aws/iam-validation-answers.json}); a provider left out is the
     * required member, in the walk's words.
     */
    @Test
    void oidcTagMutatorsRejectAnEmptyKeyListAndAnAbsentProvider() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("OpenIDConnectProviderArn", "arn:aws:iam::000000000000:oidc-provider/oidc.example.com");
        params.add("TagKeys", "");
        AwsException empty = assertThrows(AwsException.class,
                () -> IamRequestShapes.check("UntagOpenIDConnectProvider", params));
        assertEquals("InvalidInput", empty.getErrorCode());
        assertEquals("The provided tag keys must not be null/empty.", empty.getMessage());

        assertEquals("ValidationError", assertThrows(AwsException.class, () ->
                iamService.tagOpenIDConnectProvider(null, Map.of("k", "v"))).getErrorCode());
    }

    @Test
    void tagAndUntagOpenIDConnectProvider() {
        OpenIDConnectProvider provider = iamService.createOpenIDConnectProvider(
                OIDC_URL, List.of(), List.of(THUMBPRINT), Map.of("env", "prod"));

        assertEquals("prod", iamService.listOpenIDConnectProviderTags(provider.getArn()).get("env"));

        iamService.tagOpenIDConnectProvider(provider.getArn(), Map.of("team", "platform"));
        assertEquals(2, iamService.listOpenIDConnectProviderTags(provider.getArn()).size());

        iamService.untagOpenIDConnectProvider(provider.getArn(), List.of("env"));
        Map<String, String> remaining = iamService.listOpenIDConnectProviderTags(provider.getArn());
        assertEquals(1, remaining.size());
        assertEquals("platform", remaining.get("team"));
    }

    @Test
    void openIDConnectProviderTrustedIdentityPropagationLifecycleAndValidation() {
        String instanceArn = "arn:aws:sso:::instance/ssoins-1234567890abcdef";
        ContextProvider initial = new ContextProvider("sub", "user", null,
                List.of(new ContextProviderKeyDefinition("dept", "department")));

        // IdentityCenterInstanceArn without ContextProvider is refused.
        assertEquals("InvalidInput", assertThrows(AwsException.class, () ->
                iamService.createOpenIDConnectProvider(OIDC_URL, List.of(), List.of(THUMBPRINT),
                        Map.of(), null, instanceArn)).getErrorCode());

        // SubjectTypeValue and SubjectTypeSourceKey are mutually exclusive.
        ContextProvider bothSubjectTypes = new ContextProvider("sub", "user", "kind", List.of());
        assertEquals("InvalidInput", assertThrows(AwsException.class, () ->
                iamService.createOpenIDConnectProvider(OIDC_URL, List.of(), List.of(THUMBPRINT),
                        Map.of(), bothSubjectTypes, null)).getErrorCode());

        // The model bounds a key's length alone and records no character a key may not hold.
        ContextProvider anyCharacters = new ContextProvider("a  b<c>", null, null, List.of());
        OpenIDConnectProvider unusual = iamService.createOpenIDConnectProvider(
                "https://unusual.example.com", List.of(), List.of(THUMBPRINT), Map.of(), anyCharacters, null);
        assertEquals("a  b<c>", unusual.getContextProvider().getSubjectSourceKey());

        OpenIDConnectProvider created = iamService.createOpenIDConnectProvider(
                OIDC_URL, List.of("sts.amazonaws.com"), List.of(THUMBPRINT), Map.of(), initial, instanceArn);
        assertEquals("sub", created.getContextProvider().getSubjectSourceKey());
        assertEquals("user", created.getContextProvider().getSubjectTypeValue());
        assertEquals(1, created.getContextProvider().getKeyDefinitionList().size());
        assertEquals(instanceArn, created.getIdentityCenterInstanceArn());

        // Conflicting update requests are refused with InvalidInput.
        ContextProvider replacement = new ContextProvider("email", null, "account_type",
                List.of(new ContextProviderKeyDefinition("role", null)));
        assertEquals("InvalidInput", assertThrows(AwsException.class, () ->
                iamService.updateOpenIDConnectProvider(created.getArn(), replacement, null, true, false))
                .getErrorCode());
        assertEquals("InvalidInput", assertThrows(AwsException.class, () ->
                iamService.updateOpenIDConnectProvider(created.getArn(), null, instanceArn, false, true))
                .getErrorCode());
        assertEquals("InvalidInput", assertThrows(AwsException.class, () ->
                iamService.updateOpenIDConnectProvider(created.getArn(), replacement, instanceArn, false, false))
                .getErrorCode());
        assertEquals("InvalidInput", assertThrows(AwsException.class, () ->
                iamService.updateOpenIDConnectProvider(created.getArn(), replacement, null, false, true))
                .getErrorCode());
        // Cannot remove ContextProvider while an instance is associated.
        assertEquals("InvalidInput", assertThrows(AwsException.class, () ->
                iamService.updateOpenIDConnectProvider(created.getArn(), null, null, true, false))
                .getErrorCode());

        // Snapshot before update stays intact when an update replaces the provider atomically.
        OpenIDConnectProvider beforeUpdate = iamService.getOpenIDConnectProvider(created.getArn());
        iamService.updateOpenIDConnectProvider(created.getArn(), replacement, null, false, false);
        assertEquals("sub", beforeUpdate.getContextProvider().getSubjectSourceKey());

        OpenIDConnectProvider afterContextUpdate = iamService.getOpenIDConnectProvider(created.getArn());
        assertEquals("email", afterContextUpdate.getContextProvider().getSubjectSourceKey());
        assertNull(afterContextUpdate.getContextProvider().getSubjectTypeValue());
        assertEquals("account_type", afterContextUpdate.getContextProvider().getSubjectTypeSourceKey());
        assertEquals(instanceArn, afterContextUpdate.getIdentityCenterInstanceArn());

        // Remove instance first, then remove ContextProvider.
        iamService.updateOpenIDConnectProvider(created.getArn(), null, null, false, true);
        assertNull(iamService.getOpenIDConnectProvider(created.getArn()).getIdentityCenterInstanceArn());
        iamService.updateOpenIDConnectProvider(created.getArn(), null, null, true, false);
        assertNull(iamService.getOpenIDConnectProvider(created.getArn()).getContextProvider());

        // Cannot associate an instance once ContextProvider has been removed.
        assertEquals("InvalidInput", assertThrows(AwsException.class, () ->
                iamService.updateOpenIDConnectProvider(created.getArn(), null, instanceArn, false, false))
                .getErrorCode());

        // Missing SubjectSourceKey fails as the required member, in the walk's words.
        AwsException missingSubject = assertThrows(AwsException.class, () ->
                iamService.updateOpenIDConnectProvider(created.getArn(),
                        new ContextProvider(null, "user", null, List.of()), null, false, false));
        assertEquals("ValidationError", missingSubject.getErrorCode());
        assertEquals("1 validation error detected: Value at 'contextProvider.subjectSourceKey' failed to satisfy"
                + " constraint: Member must not be null", missingSubject.getMessage());

        // Parseable but malformed SSO instance ARNs (non-empty region/account or bad instance id) are rejected.
        assertEquals("InvalidInput", assertThrows(AwsException.class, () ->
                iamService.updateOpenIDConnectProvider(created.getArn(), null,
                        "arn:aws:sso:us-east-1:123456789012:instance/not-an-instance", false, false))
                .getErrorCode());
    }
    // =========================================================================
    // Account Aliases
    // =========================================================================

    @Test
    void createAndGetAccountAlias() {
        assertTrue(iamService.getAccountAlias().isEmpty());

        iamService.createAccountAlias("my-account");

        assertEquals("my-account", iamService.getAccountAlias().orElseThrow());
    }

    /**
     * Verified against a live AWS account: creating a free alias while another is set replaces it
     * rather than failing, which is how the one-alias-per-account rule is actually enforced.
     */
    @Test
    void createAccountAliasReplacesAnExistingOne() {
        iamService.createAccountAlias("my-account");

        iamService.createAccountAlias("other-account");

        assertEquals("other-account", iamService.getAccountAlias().orElseThrow());
    }

    /** Re-creating the alias the account already holds is the case AWS rejects. */
    @Test
    void createAccountAliasRejectsTheAliasAlreadyHeld() {
        iamService.createAccountAlias("my-account");

        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.createAccountAlias("my-account"));
        assertEquals("EntityAlreadyExists", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("my-account"));
        assertEquals("my-account", iamService.getAccountAlias().orElseThrow());
    }

    @Test
    void deleteAccountAliasRejectsAMalformedValue() {
        iamService.createAccountAlias("my-account");

        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.deleteAccountAlias("Bad_Alias"));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("my-account", iamService.getAccountAlias().orElseThrow());
    }

    @Test
    void deleteAccountAlias() {
        iamService.createAccountAlias("my-account");

        iamService.deleteAccountAlias("my-account");

        assertTrue(iamService.getAccountAlias().isEmpty());
    }

    @Test
    void deleteAccountAliasWithMismatchedNameFails() {
        iamService.createAccountAlias("my-account");

        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.deleteAccountAlias("some-other-alias"));
        assertEquals("NoSuchEntity", ex.getErrorCode());
        assertEquals("my-account", iamService.getAccountAlias().orElseThrow());
    }

    @Test
    void deleteAccountAliasWhenNoneSetFails() {
        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.deleteAccountAlias("my-account"));
        assertEquals("NoSuchEntity", ex.getErrorCode());
    }

    @Test
    void malformedAccountAliasesAreRejected() {
        for (String alias : List.of("ab", "-leading", "trailing-", "Upper", "under_score", "a".repeat(64))) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> iamService.createAccountAlias(alias), "expected rejection for: " + alias);
            assertEquals("ValidationError", ex.getErrorCode(), "wrong code for: " + alias);
        }
        assertThrows(AwsException.class, () -> iamService.createAccountAlias(null));
    }

    /**
     * AWS documents the pattern as {@code ^[a-z0-9]([a-z0-9]|-(?!-)){1,61}[a-z0-9]$} — consecutive
     * dashes are rejected, which a plain character class would let through.
     */
    @Test
    void accountAliasRejectsConsecutiveDashes() {
        AwsException ex = assertThrows(AwsException.class,
                () -> iamService.createAccountAlias("my--account"));
        assertEquals("ValidationError", ex.getErrorCode());
        assertTrue(iamService.getAccountAlias().isEmpty());

        iamService.createAccountAlias("my-account");
        assertEquals("my-account", iamService.getAccountAlias().orElseThrow());
    }

    @Test
    void accountAliasBoundaryLengthsAreAccepted() {
        iamService.createAccountAlias("abc");
        iamService.deleteAccountAlias("abc");

        iamService.createAccountAlias("a".repeat(63));
        assertEquals("a".repeat(63), iamService.getAccountAlias().orElseThrow());
    }

    // =========================================================================
    // GetAccountAuthorizationDetails
    // =========================================================================

    @Test
    void accountAuthorizationDetailsAlwaysIncludesLocalPoliciesEvenUnattached() {
        IamPolicy unattached = iamService.createPolicy("aad-unattached", "/", null,
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}",
                null);

        IamService.AccountAuthorizationDetails details = iamService.getAccountAuthorizationDetails();

        assertTrue(details.policies().stream().anyMatch(p -> p.getArn().equals(unattached.getArn())));
    }

    @Test
    void accountAuthorizationDetailsExcludesAnAwsManagedPolicyNotAttachedToAnything() {
        IamService.AccountAuthorizationDetails details = iamService.getAccountAuthorizationDetails();

        // A freshly constructed IamService has attached nothing, so a well-known AWS-managed
        // policy this test never touches must not appear.
        assertTrue(details.policies().stream()
                .noneMatch(p -> p.getArn().equals("arn:aws:iam::aws:policy/AdministratorAccess")));
    }

    @Test
    void accountAuthorizationDetailsIncludesAnAwsManagedPolicyOnceAttachedToAUser() {
        iamService.createUser("aad-user", "/");
        iamService.attachUserPolicy("aad-user", "arn:aws:iam::aws:policy/AdministratorAccess");

        IamService.AccountAuthorizationDetails details = iamService.getAccountAuthorizationDetails();

        assertTrue(details.policies().stream()
                .anyMatch(p -> p.getArn().equals("arn:aws:iam::aws:policy/AdministratorAccess")));
    }

    /**
     * AttachmentCount is computed by scanning this account's own users, groups and roles, not
     * read off {@code IamPolicy.getAttachmentCount()}: for an AWS-managed policy that field is
     * shared process-wide across every {@code IamService} instance's account, so a second,
     * independent instance attaching the same ARN must not change what this instance reports.
     */
    @Test
    void attachmentCountIsScopedToThisAccountNotTheSharedAwsManagedPolicyObject() {
        String arn = "arn:aws:iam::aws:policy/AdministratorAccess";
        iamService.createUser("aad-scoped-user", "/");
        iamService.attachUserPolicy("aad-scoped-user", arn);

        IamService other = iamService(false);
        other.createUser("other-account-user", "/");
        other.attachUserPolicy("other-account-user", arn);
        other.createUser("other-account-user-2", "/");
        other.attachUserPolicy("other-account-user-2", arn);

        IamService.AccountAuthorizationDetails details = iamService.getAccountAuthorizationDetails();

        assertEquals(1, details.attachmentCounts().get(arn));
    }

    @Test
    void attachmentCountTalliesAcrossUsersGroupsAndRoles() {
        String arn = "arn:aws:iam::aws:policy/ReadOnlyAccess";
        iamService.createUser("aad-tally-user", "/");
        iamService.attachUserPolicy("aad-tally-user", arn);
        iamService.createGroup("aad-tally-group", "/");
        iamService.attachGroupPolicy("aad-tally-group", arn);
        iamService.createRole("aad-tally-role", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        iamService.attachRolePolicy("aad-tally-role", arn);

        IamService.AccountAuthorizationDetails details = iamService.getAccountAuthorizationDetails();

        assertEquals(3, details.attachmentCounts().get(arn));
    }

    @Test
    void permissionsBoundaryUsageCountTalliesAcrossUsersAndRoles() {
        IamPolicy boundary = iamService.createPolicy("aad-boundary", "/", null,
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}]}",
                null);
        iamService.createUser("aad-boundary-user", "/");
        iamService.putUserPermissionsBoundary("aad-boundary-user", boundary.getArn());
        iamService.createRole("aad-boundary-role", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        iamService.putRolePermissionsBoundary("aad-boundary-role", boundary.getArn());

        IamService.AccountAuthorizationDetails details = iamService.getAccountAuthorizationDetails();

        assertEquals(2, details.permissionsBoundaryUsageCounts().get(boundary.getArn()));
    }

    @Test
    void accountAuthorizationDetailsListsEveryUserGroupAndRole() {
        iamService.createUser("aad-list-user", "/");
        iamService.createGroup("aad-list-group", "/");
        iamService.createRole("aad-list-role", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);

        IamService.AccountAuthorizationDetails details = iamService.getAccountAuthorizationDetails();

        assertTrue(details.users().stream().anyMatch(u -> u.getUserName().equals("aad-list-user")));
        assertTrue(details.groups().stream().anyMatch(g -> g.getGroupName().equals("aad-list-group")));
        assertTrue(details.roles().stream().anyMatch(r -> r.getRoleName().equals("aad-list-role")));
    }

    // =========================================================================
    // Credential Report
    // =========================================================================

    @Test
    void getCredentialReportBeforeAnyGenerateReturnsReportNotPresent() {
        AwsException ex = assertThrows(AwsException.class, () -> iamService.getCredentialReport());
        assertEquals("ReportNotPresent", ex.getErrorCode());
    }

    @Test
    void generateCredentialReportReturnsStartedWhenNoneExists() {
        IamService.CredentialReportGeneration generation = iamService.generateCredentialReport();

        assertEquals("STARTED", generation.state());
        assertEquals("No report exists. Starting a new report generation task", generation.description());
    }

    @Test
    void generateCredentialReportReturnsCompleteWithinFourHoursOfAnExistingReport() {
        iamService.generateCredentialReport();

        IamService.CredentialReportGeneration second = iamService.generateCredentialReport();

        assertEquals("COMPLETE", second.state());
    }

    @Test
    void getCredentialReportAfterGenerateReturnsDecodableCsvWithTheHeaderAndRootRow() {
        iamService.generateCredentialReport();

        IamService.CredentialReportContent content = iamService.getCredentialReport();

        assertEquals("text/csv", content.reportFormat());
        String csv = new String(Base64.getDecoder().decode(content.base64Content()));
        assertTrue(csv.startsWith("user,arn,user_creation_time,password_enabled,"),
                "expected the documented column header, got: " + csv);
        assertTrue(csv.contains("<root_account>,arn:aws:iam::"), "expected a root account row, got: " + csv);
    }

    /**
     * The User Guide's example report writes every timestamp as 2014-10-15T16:31:25+00:00: whole
     * seconds and a numeric offset, never a nanosecond fraction or a trailing Z.
     */
    @Test
    void credentialReportWritesTimestampsInTheDocumentedForm() {
        IamUser user = iamService.createUser("cred-report-time-user", "/");
        iamService.createLoginProfile("cred-report-time-user", "Sup3r-Secret!", false);
        AccessKey key = iamService.createAccessKey("cred-report-time-user");
        Instant passwordChanged = iamService.getLoginProfile("cred-report-time-user").getPasswordLastChanged();
        iamService.generateCredentialReport();

        String csv = new String(Base64.getDecoder().decode(iamService.getCredentialReport().base64Content()));
        String[] fields = csv.lines().filter(line -> line.startsWith("cred-report-time-user,")).findFirst()
                .orElseThrow(() -> new AssertionError("no row for cred-report-time-user in: " + csv))
                .split(",", -1);

        assertReportTime(user.getCreateDate(), fields[2], "user_creation_time");
        assertReportTime(passwordChanged, fields[5], "password_last_changed");
        assertReportTime(key.getCreateDate(), fields[9], "access_key_1_last_rotated");
    }

    private static void assertReportTime(Instant stored, String field, String column) {
        assertTrue(field.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\+00:00"), column + ": " + field);
        assertEquals(stored.truncatedTo(ChronoUnit.SECONDS), OffsetDateTime.parse(field).toInstant(), column);
    }

    @Test
    void getCredentialReportIncludesEveryUserWithPasswordAndAccessKeyState() {
        iamService.createUser("cred-report-user", "/");
        iamService.createLoginProfile("cred-report-user", "Sup3r-Secret!", false);
        iamService.createAccessKey("cred-report-user");
        iamService.generateCredentialReport();

        String csv = new String(Base64.getDecoder().decode(iamService.getCredentialReport().base64Content()));
        String row = csv.lines().filter(line -> line.startsWith("cred-report-user,")).findFirst()
                .orElseThrow(() -> new AssertionError("no row for cred-report-user in: " + csv));
        String[] fields = row.split(",", -1);

        assertEquals("TRUE", fields[3], "password_enabled");
        assertEquals("TRUE", fields[8], "access_key_1_active");
        assertEquals("FALSE", fields[7], "mfa_active, with no device enabled for this user");
    }

    /**
     * A user's keys fill the report's {@code access_key_1_*} and {@code access_key_2_*} columns in the order they were
     * created, whatever order the store lists them in: here it lists the newest first.
     */
    @Test
    void credentialReportListsAUsersKeysInTheOrderTheyWereCreated() {
        ListingStore keys = new ListingStore(Comparator.comparing(AccessKey::getCreateDate).reversed());
        IamService service = iamService(false, keys);
        service.createUser("cred-report-order", "/");
        Instant created = Instant.parse("2026-03-01T10:00:00Z");
        keyCreatedAt(keys, service.createAccessKey("cred-report-order"), created);
        AccessKey second = keyCreatedAt(keys, service.createAccessKey("cred-report-order"), created.plusSeconds(60));
        service.updateAccessKey("cred-report-order", second.getAccessKeyId(), "Inactive");

        String[] fields = reportFields(service, "cred-report-order");

        assertEquals("TRUE", fields[8], "access_key_1_active");
        assertEquals("2026-03-01T10:00:00+00:00", fields[9], "access_key_1_last_rotated");
        assertEquals("FALSE", fields[13], "access_key_2_active");
        assertEquals("2026-03-01T10:01:00+00:00", fields[14], "access_key_2_last_rotated");
    }

    /** Two keys created at the same instant are listed by key ID, so the report's order never varies. */
    @Test
    void credentialReportListsKeysCreatedAtTheSameInstantByKeyId() {
        ListingStore keys = new ListingStore(Comparator.comparing(AccessKey::getAccessKeyId).reversed());
        IamService service = iamService(false, keys);
        service.createUser("cred-report-tie", "/");
        Instant created = Instant.parse("2026-03-01T10:00:00Z");
        List<AccessKey> byId = List.of(
                        keyCreatedAt(keys, service.createAccessKey("cred-report-tie"), created),
                        keyCreatedAt(keys, service.createAccessKey("cred-report-tie"), created))
                .stream().sorted(Comparator.comparing(AccessKey::getAccessKeyId)).toList();
        service.updateAccessKey("cred-report-tie", byId.getLast().getAccessKeyId(), "Inactive");

        String[] fields = reportFields(service, "cred-report-tie");

        assertEquals("TRUE", fields[8], "access_key_1_active, the lower key ID");
        assertEquals("FALSE", fields[13], "access_key_2_active, the higher key ID");
    }

    private static AccessKey keyCreatedAt(ListingStore keys, AccessKey key, Instant created) {
        key.setCreateDate(created);
        keys.put(key.getAccessKeyId(), key);
        return key;
    }

    private static String[] reportFields(IamService service, String userName) {
        service.generateCredentialReport();
        String csv = new String(Base64.getDecoder().decode(service.getCredentialReport().base64Content()),
                StandardCharsets.UTF_8);
        return csv.lines().filter(line -> line.startsWith(userName + ",")).findFirst()
                .orElseThrow(() -> new AssertionError("no row for " + userName + " in: " + csv))
                .split(",", -1);
    }

    /** A store that lists its keys in a set order, standing in for a storage scan whose order is arbitrary. */
    private static final class ListingStore extends InMemoryStorage<String, AccessKey> {
        private final Comparator<AccessKey> order;

        ListingStore(Comparator<AccessKey> order) {
            this.order = order;
        }

        @Override
        public List<AccessKey> scan(Predicate<String> keyFilter) {
            List<AccessKey> listed = new ArrayList<>(super.scan(keyFilter));
            listed.sort(order);
            return listed;
        }
    }

    /**
     * The {@code mfa_active} column is backed by real device state rather than a constant, so a
     * user holding an enabled device reports TRUE while the untouched user beside them stays FALSE.
     */
    @Test
    void credentialReportMarksUsersHoldingAnMfaDeviceAsMfaActive() {
        iamService.createUser("mfa-report-with", "/");
        iamService.createUser("mfa-report-without", "/");
        VirtualMfaDevice device = iamService.createVirtualMfaDevice("mfa-report-device", "/", Map.of());
        String[] codes = consecutiveCodes(device.getBase32Seed());
        iamService.enableMfaDevice("mfa-report-with", device.getSerialNumber(), codes[0], codes[1]);
        iamService.generateCredentialReport();

        String csv = new String(Base64.getDecoder().decode(iamService.getCredentialReport().base64Content()));
        assertEquals("TRUE", mfaActiveColumn(csv, "mfa-report-with"));
        assertEquals("FALSE", mfaActiveColumn(csv, "mfa-report-without"));
    }

    private static String mfaActiveColumn(String csv, String userName) {
        return csv.lines().filter(line -> line.startsWith(userName + ","))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no row for " + userName + " in: " + csv))
                .split(",", -1)[7];
    }

    /** The pair an authenticator would show now, which is what EnableMFADevice asks for. */
    private static String[] consecutiveCodes(String base32Seed) {
        long step = Totp.stepAt(Instant.now());
        return new String[] {
                Totp.codeAt(base32Seed, step - 1),
                Totp.codeAt(base32Seed, step)
        };
    }

    /**
     * UpdateLoginProfile changes the password without touching LoginProfile's own createDate
     * (its meaning stays "profile created"), so the credential report's password_last_changed
     * column has to be backed by a separate field, updated whenever the password itself
     * changes: otherwise a changed password would still report the original creation time.
     */
    @Test
    void updateLoginProfilePasswordChangeMovesPasswordLastChanged() {
        ManualClock clock = new ManualClock(Instant.parse("2026-03-01T00:00:00Z"));
        IamService service = iamServiceOn(clock);
        service.createUser("cred-report-changed-user", "/");
        service.createLoginProfile("cred-report-changed-user", "Original-P4ss!", false);
        LoginProfile created = service.getLoginProfile("cred-report-changed-user");
        assertEquals(clock.instant(), created.getCreateDate());
        assertEquals(clock.instant(), created.getPasswordLastChanged());

        clock.advance(Duration.ofDays(30));
        service.updateLoginProfile("cred-report-changed-user", "Updated-P4ss!", null);

        LoginProfile changed = service.getLoginProfile("cred-report-changed-user");
        assertEquals(Instant.parse("2026-03-31T00:00:00Z"), changed.getPasswordLastChanged());
        assertEquals(Instant.parse("2026-03-01T00:00:00Z"), changed.getCreateDate());
    }

    /** Toggling only passwordResetRequired is not a password change, so the timestamp must not move. */
    @Test
    void updateLoginProfileWithoutAPasswordChangeLeavesPasswordLastChangedAlone() {
        iamService.createUser("cred-report-unchanged-user", "/");
        iamService.createLoginProfile("cred-report-unchanged-user", "Original-P4ss!", false);
        Instant createdAt = iamService.getLoginProfile("cred-report-unchanged-user").getPasswordLastChanged();

        iamService.updateLoginProfile("cred-report-unchanged-user", null, true);

        assertEquals(createdAt, iamService.getLoginProfile("cred-report-unchanged-user").getPasswordLastChanged());
    }

    @Test
    void getCredentialReportServesAReportUntilItIsOlderThanFourHours() {
        ManualClock clock = new ManualClock(Instant.parse("2026-03-01T00:00:00Z"));
        IamService service = iamServiceOn(clock);
        service.generateCredentialReport();

        clock.advance(Duration.ofHours(4));
        assertEquals(Instant.parse("2026-03-01T00:00:00Z"), service.getCredentialReport().generatedTime());

        clock.advance(Duration.ofMillis(1));
        AwsException ex = assertThrows(AwsException.class, service::getCredentialReport);
        assertEquals("ReportExpired", ex.getErrorCode());
    }

    @Test
    void generateCredentialReportReusesAReportUntilItIsFourHoursOld() {
        ManualClock clock = new ManualClock(Instant.parse("2026-03-01T00:00:00Z"));
        IamService service = iamServiceOn(clock);
        service.generateCredentialReport();

        clock.advance(Duration.ofHours(4).minusMillis(1));
        IamService.CredentialReportGeneration reused = service.generateCredentialReport();
        assertEquals("COMPLETE", reused.state());
        assertEquals(Instant.parse("2026-03-01T00:00:00Z"), service.getCredentialReport().generatedTime());

        clock.advance(Duration.ofMillis(1));
        IamService.CredentialReportGeneration regenerated = service.generateCredentialReport();
        assertEquals("STARTED", regenerated.state());
        assertEquals("The previous report has expired. Starting a new report generation task",
                regenerated.description());
        assertEquals(Instant.parse("2026-03-01T04:00:00Z"), service.getCredentialReport().generatedTime());
    }

    @Test
    void generateCredentialReportOnAnExpiredReportMakesItReadableAgain() {
        ManualClock clock = new ManualClock(Instant.parse("2026-03-01T00:00:00Z"));
        IamService service = iamServiceOn(clock);
        service.generateCredentialReport();
        clock.advance(Duration.ofHours(4).plusMillis(1));
        assertThrows(AwsException.class, service::getCredentialReport);

        IamService.CredentialReportGeneration generation = service.generateCredentialReport();

        assertEquals("STARTED", generation.state());
        assertEquals(clock.instant(), service.getCredentialReport().generatedTime());
    }

    /** A report read back from storage ages on the service's clock like one it generated itself. */
    @Test
    void aStoredCredentialReportExpiresOnTheServicesClock() {
        Instant start = Instant.parse("2026-03-01T00:00:00Z");
        StorageBackend<String, CredentialReport> credentialReports = new InMemoryStorage<>();
        credentialReports.put("credential-report/aws", new CredentialReport("dGVzdA==", start));
        ManualClock clock = new ManualClock(start.plus(Duration.ofHours(4)));
        IamService withStoredReport = new IamService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), credentialReports, new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"), false, null, clock);

        assertEquals(start, withStoredReport.getCredentialReport().generatedTime());

        clock.advance(Duration.ofMillis(1));
        AwsException ex = assertThrows(AwsException.class, withStoredReport::getCredentialReport);
        assertEquals("ReportExpired", ex.getErrorCode());
    }

    @Test
    void resolveCallerUserIdReturnsUserIdForIamUser() {
        IamUser user = iamService.createUser("testuser", "/");
        AccessKey ak = iamService.createAccessKey("testuser");
        Optional<String> userIdOpt = iamService.resolveCallerUserId(ak.getAccessKeyId());
        assertTrue(userIdOpt.isPresent());
        assertEquals(user.getUserId(), userIdOpt.get());
    }

    @Test
    void resolveCallerUserIdReturnsAssumedRoleIdForSession() {
        iamService.registerSession("ASIATESTKEY", "test-secret", "token",
                "arn:aws:iam::000000000000:role/testrole", Instant.now().plusSeconds(3600), null,
                "000000000000", "my-session", "AROATESTROLE:my-session");

        Optional<String> userIdOpt = iamService.resolveCallerUserId("ASIATESTKEY", "token");
        assertTrue(userIdOpt.isPresent());
        assertEquals("AROATESTROLE:my-session", userIdOpt.get());
    }

    @Test
    void resolveCallerUserIdReturnsEc2AssumedRoleIdForEc2Session() {
        SessionCredential session = new SessionCredential(
                "ASIAEC2KEY", "test-secret", "token", "arn:aws:iam::000000000000:role/ec2role",
                Instant.now().plusSeconds(3600), null, "000000000000");
        session.setEc2InstanceId("i-1234567890abcdef0");
        session.setEc2RoleId("AROAEC2ROLE");
        iamService.registerEc2InstanceSession(session);

        Optional<String> userIdOpt = iamService.resolveCallerUserId("ASIAEC2KEY", "token");
        assertTrue(userIdOpt.isPresent());
        assertEquals("AROAEC2ROLE:i-1234567890abcdef0", userIdOpt.get());
    }

    @Test
    void resolveCallerUserIdResolvesFromRoleArnWhenAssumedRoleIdNotExplicitlySet() {
        IamRole role = iamService.createRole("UnsetAssumedRole", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        iamService.registerSession(
                "ASIAROLEARNKEY", "test-secret", "token", role.getArn(),
                Instant.now().plusSeconds(3600), null, "000000000000",
                "custom-session", null);

        Optional<String> userIdOpt = iamService.resolveCallerUserId("ASIAROLEARNKEY", "token");
        assertTrue(userIdOpt.isPresent());
        assertEquals(role.getRoleId() + ":custom-session", userIdOpt.get());
    }

    @Test
    void resolveCallerUserIdReturnsAssumedRoleIdForLambdaExecutionRole() {
        IamRole role = iamService.createRole("LambdaFuncRole", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        String assumedRoleId = role.getRoleId() + ":my-function";
        iamService.registerLambdaExecutionRoleSession(
                "000000000000", "ASIALAMBDAKEY", "secret", "token", role.getArn(),
                "my-function", assumedRoleId);

        Optional<String> userIdOpt = iamService.resolveCallerUserId("ASIALAMBDAKEY", "token");
        assertTrue(userIdOpt.isPresent());
        assertEquals(assumedRoleId, userIdOpt.get());
    }

    @Test
    void resolveCallerUserIdRejectsTemporaryCredentialsWhenSessionTokenMismatchesOrMissing() {
        IamRole role = iamService.createRole("TokenCheckRole", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        String assumedRoleId = role.getRoleId() + ":token-check-session";
        iamService.registerSession(
                "ASIATOKENCHECKKEY", "test-secret", "correct-token", role.getArn(),
                Instant.now().plusSeconds(3600), null, "000000000000",
                "token-check-session", assumedRoleId);

        // Matching token -> resolves
        Optional<String> validOpt = iamService.resolveCallerUserId("ASIATOKENCHECKKEY", "correct-token");
        assertTrue(validOpt.isPresent());
        assertEquals(assumedRoleId, validOpt.get());

        // Wrong token -> empty
        Optional<String> wrongOpt = iamService.resolveCallerUserId("ASIATOKENCHECKKEY", "wrong-token");
        assertTrue(wrongOpt.isEmpty());

        // Null token -> empty
        Optional<String> nullOpt = iamService.resolveCallerUserId("ASIATOKENCHECKKEY", null);
        assertTrue(nullOpt.isEmpty());
    }
}

