package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.eks.model.AccessConfig;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.CreateAccessEntryRequest;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.IamService.EksSessionIdentity;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EksWorkerAuthenticationTest {
    private static final String ACCOUNT = "123456789012";
    private static final String OTHER_ACCOUNT = "111122223333";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String LONG_TERM_KEY = "AKIAUSERKEY";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/path/worker";
    private static final String KEY = "ASIAWORKER";
    private static final Instant CREATED = Instant.parse("2026-09-17T00:00:00Z");
    private final IamService iam = mock(IamService.class);
    private final EksService eks = mock(EksService.class);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final EksAccessEntryService entries = new EksAccessEntryService(new InMemoryStorage<>(), iam,
            Clock.systemUTC(), mock(RequestCallerResolver.class));
    private final Cluster cluster = new Cluster();
    private final Instance instance = new Instance();
    private final IamRole role = new IamRole("AROA-original", "worker", "/path/", ROLE, "{}");
    private final EmulatorConfig config = mock(EmulatorConfig.class);
    private final EksWorkerAuthentication auth = new EksWorkerAuthentication(iam, eks, ec2, entries, config);
    private final EksTokenValidator.VerifiedToken verified = new EksTokenValidator.VerifiedToken(KEY, REGION, null);

    @BeforeEach
    void setup() {
        when(config.defaultAccountId()).thenReturn(DEFAULT_ACCOUNT);
        cluster.setName("demo");
        cluster.setArn("arn:aws:eks:" + REGION + ":" + ACCOUNT + ":cluster/demo");
        cluster.setCreatedAt(CREATED);
        cluster.setStatus(ClusterStatus.ACTIVE);
        cluster.setAccessConfig(new AccessConfig("API", false));
        instance.setInstanceId("i-worker");
        instance.setRegion(REGION);
        instance.setState(InstanceState.running());
        instance.setPrivateDnsName("ip-10-0-0-1.ec2.internal");
        instance.setIamInstanceProfileArn("arn:aws:iam::" + ACCOUNT + ":instance-profile/path/worker-profile");
        InstanceProfile profile = new InstanceProfile("AIPA", "worker-profile", "/path/", instance.getIamInstanceProfileArn());
        profile.setRoleNames(List.of("worker"));
        when(iam.findRole(ACCOUNT, "worker")).thenReturn(Optional.of(role));
        when(iam.findInstanceProfile(ACCOUNT, "worker-profile")).thenReturn(Optional.of(profile));
        when(iam.findEksSessionIdentity(KEY)).thenReturn(Optional.of(
                new EksSessionIdentity(ACCOUNT, ROLE, role.getRoleId(), instance.getInstanceId())));
        when(eks.findAuthenticationCluster(ACCOUNT, REGION, "demo")).thenReturn(Optional.of(cluster));
        when(ec2.findInstanceForAccount(ACCOUNT, REGION, "i-worker")).thenReturn(Optional.of(instance));
        createEntry("EC2_LINUX");
    }

    @Test
    void signedWorkerTokenProducesNodeIdentityWithoutAdministratorGroup() throws Exception {
        when(iam.findSecretKeyInAnyAccount(KEY, "session-token"))
                .thenReturn(Optional.of(new IamService.OwnedSecretKey("worker-secret", null)));
        String token = SigV4TokenTestHelper.createEksToken("demo", KEY, "worker-secret", Instant.now(), 60, "session-token");
        EksTokenWebhookController controller = new EksTokenWebhookController(new EksTokenValidator(iam), auth);
        Map<?, ?> response = (Map<?, ?>) controller.review("demo", ACCOUNT, REGION, CREATED.toString(),
                Map.of("spec", Map.of("token", token))).getEntity();
        Map<?, ?> status = (Map<?, ?>) response.get("status");
        assertEquals(true, status.get("authenticated"));
        Map<?, ?> user = (Map<?, ?>) status.get("user");
        assertEquals("system:node:ip-10-0-0-1.ec2.internal", user.get("username"));
        assertEquals(List.of("system:bootstrappers", "system:nodes"), user.get("groups"));
        when(iam.findSecretKeyInAnyAccount(KEY, "session-token")).thenReturn(Optional.empty());
        response = (Map<?, ?>) controller.review("demo", ACCOUNT, REGION, CREATED.toString(),
                Map.of("spec", Map.of("token", token))).getEntity();
        assertEquals(Map.of("authenticated", false), response.get("status"));
    }

    @Test
    void longTermKeyOfTheClustersAccountGetsTheLegacyIdentity() {
        when(iam.findEksSessionIdentity(LONG_TERM_KEY)).thenReturn(Optional.empty());
        Optional<Map<String, Object>> user = auth.authenticate(longTermToken(ACCOUNT), "demo", ACCOUNT, REGION, CREATED.toString());
        assertEquals(List.of("system:masters"), user.orElseThrow().get("groups"));
        verify(iam, never()).resolveAccountId(any());
    }

    @Test
    void longTermKeyOfAnotherAccountIsRejected() {
        when(iam.findEksSessionIdentity(LONG_TERM_KEY)).thenReturn(Optional.empty());
        assertTrue(auth.authenticate(longTermToken(OTHER_ACCOUNT), "demo", ACCOUNT, REGION, CREATED.toString()).isEmpty());
    }

    @Test
    void longTermKeyOfNoKnownAccountIsRejected() {
        when(iam.findEksSessionIdentity(LONG_TERM_KEY)).thenReturn(Optional.empty());
        assertTrue(auth.authenticate(longTermToken(null), "demo", ACCOUNT, REGION, CREATED.toString()).isEmpty());
    }

    @Test
    void unscopedWebhookAdmitsOnlyTheDefaultAccountsKeys() {
        // Clusters created before scoped webhook paths call it without an account.
        when(iam.findEksSessionIdentity(LONG_TERM_KEY)).thenReturn(Optional.empty());
        assertTrue(auth.authenticate(longTermToken(DEFAULT_ACCOUNT), "demo", null, null, null).isPresent());
        assertTrue(auth.authenticate(longTermToken(OTHER_ACCOUNT), "demo", null, null, null).isEmpty());
    }

    @Test
    void sessionOfARoleInTheClustersAccountGetsTheLegacyIdentity() {
        // Assumed from another account, the session still acts in its role's.
        session(OTHER_ACCOUNT, ROLE);
        assertEquals(List.of("system:masters"), authenticate().orElseThrow().get("groups"));
    }

    @Test
    void sessionOfARoleInAnotherAccountIsRejected() {
        session(ACCOUNT, "arn:aws:iam::" + OTHER_ACCOUNT + ":role/worker");
        assertTrue(authenticate().isEmpty());
    }

    @Test
    void sessionWithoutARoleActsInTheAccountItBelongsTo() {
        session(ACCOUNT, null);
        assertEquals(List.of("system:masters"), authenticate().orElseThrow().get("groups"));
        session(OTHER_ACCOUNT, null);
        assertTrue(authenticate().isEmpty());
        session(null, null);
        assertTrue(authenticate().isEmpty());
    }

    @Test
    void unscopedWebhookAdmitsOnlyTheDefaultAccountsSessions() {
        session(OTHER_ACCOUNT, "arn:aws:iam::" + DEFAULT_ACCOUNT + ":role/worker");
        assertTrue(auth.authenticate(verified, "demo", null, null, null).isPresent());
        session(DEFAULT_ACCOUNT, ROLE);
        assertTrue(auth.authenticate(verified, "demo", null, null, null).isEmpty());
    }

    /** A session that is not an EC2 instance's. */
    private void session(String owner, String roleArn) {
        when(iam.findEksSessionIdentity(KEY)).thenReturn(Optional.of(
                new EksSessionIdentity(owner, roleArn, null, null)));
    }

    private static EksTokenValidator.VerifiedToken longTermToken(String keyAccountId) {
        return new EksTokenValidator.VerifiedToken(LONG_TERM_KEY, REGION, keyAccountId);
    }

    @Test
    void missingOrStandardEntryDoesNotFallBackToAdministrator() {
        entries.delete(cluster, ROLE);
        assertTrue(authenticate().isEmpty());
        createEntry("STANDARD");
        assertTrue(authenticate().isEmpty());
    }

    @Test
    void changedRoleIdInvalidatesEntryAndOldInstanceCredentials() {
        role.setRoleId("AROA-recreated");
        assertTrue(authenticate().isEmpty());
        when(iam.findEksSessionIdentity(KEY)).thenReturn(Optional.of(
                new EksSessionIdentity(ACCOUNT, ROLE, role.getRoleId(), "i-worker")));
        assertTrue(authenticate().isEmpty());
        entries.delete(cluster, ROLE);
        createEntry("EC2_LINUX");
        assertTrue(authenticate().isPresent());
    }

    @Test
    void missingStoppedOrUnprofiledInstanceIsRejected() {
        instance.setState(InstanceState.terminated());
        assertTrue(authenticate().isEmpty());
        instance.setState(InstanceState.running());
        instance.setIamInstanceProfileArn(null);
        assertTrue(authenticate().isEmpty());
        when(ec2.findInstanceForAccount(ACCOUNT, REGION, "i-worker")).thenReturn(Optional.empty());
        assertTrue(authenticate().isEmpty());
    }

    @Test
    void wrongTargetOrClusterIncarnationIsRejected() {
        assertTrue(auth.authenticate(verified, "demo", "999999999999", REGION, CREATED.toString()).isEmpty());
        assertTrue(auth.authenticate(verified, "demo", ACCOUNT, "us-west-2", CREATED.toString()).isEmpty());
        assertTrue(auth.authenticate(verified, "other", ACCOUNT, REGION, CREATED.toString()).isEmpty());
        assertTrue(auth.authenticate(verified, "demo", null, null, null).isEmpty());
        cluster.setCreatedAt(CREATED.plusSeconds(1));
        assertTrue(authenticate().isEmpty());
        assertTrue(auth.authenticate(verified, "demo", ACCOUNT, REGION, cluster.getCreatedAt().toString()).isEmpty());
    }

    @Test
    void configMapAndInactiveClustersRejectWorkers() {
        cluster.setStatus(ClusterStatus.CREATING);
        assertTrue(authenticate().isEmpty());
        cluster.setStatus(ClusterStatus.ACTIVE);
        cluster.setAccessConfig(new AccessConfig("CONFIG_MAP", false));
        assertTrue(authenticate().isEmpty());
    }

    @Test
    void revokedSessionDoesNotFallBackToAdministrator() {
        when(iam.findEksSessionIdentity(KEY)).thenReturn(Optional.empty());
        assertTrue(authenticate().isEmpty());
    }

    @Test
    void missingRoleIdOrPrivateDnsIsRejected() {
        instance.setPrivateDnsName("");
        assertTrue(authenticate().isEmpty());
        when(iam.findEksSessionIdentity(KEY)).thenReturn(Optional.of(new EksSessionIdentity(ACCOUNT, ROLE, null, "i-worker")));
        assertTrue(authenticate().isEmpty());
    }

    private Optional<Map<String, Object>> authenticate() {
        return auth.authenticate(verified, "demo", ACCOUNT, REGION, CREATED.toString());
    }

    /** An EKS Auto Mode node role's EC2 entry names the node by {{SessionName}}: the instance profile's, its ID. */
    @Test
    void anAutoModeNodeRolesEc2EntryNamesTheNodeByItsSessionName() {
        entries.delete(cluster, ROLE);
        entries.ensureAutoModeNodeEntry(cluster, ROLE);
        instance.setPrivateDnsName(null);

        Map<String, Object> user = auth.authenticate(verified, "demo", ACCOUNT, REGION, CREATED.toString()).orElseThrow();

        assertEquals("system:node:i-worker", user.get("username"));
        assertEquals(List.of("system:bootstrappers", "system:nodes"), user.get("groups"));
    }

    private void createEntry(String type) {
        entries.create(cluster, new CreateAccessEntryRequest(ROLE, type, null, null, null, null));
    }

    // Catches: a role session with a STANDARD entry given system:masters under IAM enforcement rather than the
    // identity its entry names, its session's name not rendered as the user guide says, or the uid and extra values
    // not aws-iam-authenticator's.
    @Test
    void underIamEnforcementARoleSessionIsTheIdentityItsAccessEntryNames() {
        String admin = "arn:aws:iam::" + ACCOUNT + ":role/teams/admin";
        when(iam.findRole(ACCOUNT, "admin")).thenReturn(Optional.of(new IamRole("AROAADMIN", "admin", "/teams/", admin,
                "{}")));
        entries.create(cluster, new CreateAccessEntryRequest(admin, "STANDARD",
                "ops:{{SessionName}}:{{SessionNameRaw}}", List.of("ops"), null, null));
        session(ACCOUNT, admin);
        when(iam.resolveCallerArns(KEY)).thenReturn(Optional.of(new CallerArns(
                "arn:aws:sts::" + ACCOUNT + ":assumed-role/admin/jane@example.com", admin, CallerArns.TYPE_ASSUMED_ROLE,
                "AROAADMIN:jane@example.com", null, false)));

        Map<String, Object> user = enforcing(true).authenticateWithAccessEntries(verified, "demo", ACCOUNT, REGION,
                CREATED.toString()).orElseThrow();

        assertEquals("ops:jane-example.com:jane@example.com", user.get("username"));
        assertEquals(List.of("ops"), user.get("groups"));
        assertEquals("aws-iam-authenticator:" + ACCOUNT + ":AROAADMIN:jane@example.com", user.get("uid"));
        Map<?, ?> extra = (Map<?, ?>) user.get("extra");
        assertEquals(List.of("arn:aws:sts::" + ACCOUNT + ":assumed-role/admin/jane@example.com"), extra.get("arn"));
        assertEquals(List.of("arn:aws:iam::" + ACCOUNT + ":role/admin"), extra.get("canonicalArn"));
        assertEquals(List.of("jane@example.com"), extra.get("sessionName"));
        assertEquals(List.of(KEY), extra.get("accessKeyId"));
        assertEquals(List.of("AROAADMIN:jane@example.com"), extra.get("principalId"));
        assertEquals(1, ((List<?>) extra.get(EksWorkerAuthentication.ACCESS_ENTRY_EXTRA)).size());
    }

    // Catches: an IAM user without an access entry, or one made again under its ARN, authenticated under IAM
    // enforcement (as system:masters, or as the old entry's identity), or the account's root refused.
    @Test
    void underIamEnforcementOnlyAnEntrysOwnPrincipalAndTheAccountsRootAreAuthenticated() {
        String userArn = "arn:aws:iam::" + ACCOUNT + ":user/jane";
        IamUser jane = new IamUser("AIDAJANE", "jane", "/", userArn);
        when(iam.findEksSessionIdentity(LONG_TERM_KEY)).thenReturn(Optional.empty());
        when(iam.resolveCallerArns(LONG_TERM_KEY)).thenReturn(Optional.of(new CallerArns(userArn, userArn,
                CallerArns.TYPE_USER, "AIDAJANE", "jane", false)));
        EksWorkerAuthentication enforced = enforcing(true);

        assertTrue(enforced.authenticateWithAccessEntries(longTermToken(ACCOUNT), "demo", ACCOUNT, REGION,
                CREATED.toString()).isEmpty());

        when(iam.findUser(ACCOUNT, "jane")).thenReturn(Optional.of(jane));
        entries.create(cluster, new CreateAccessEntryRequest(userArn, "STANDARD", null, List.of("viewers"), null,
                null));
        Map<String, Object> user = enforced.authenticateWithAccessEntries(longTermToken(ACCOUNT), "demo", ACCOUNT,
                REGION, CREATED.toString()).orElseThrow();
        assertEquals(userArn, user.get("username"));
        assertEquals(List.of("viewers"), user.get("groups"));

        when(iam.resolveCallerArns(LONG_TERM_KEY)).thenReturn(Optional.of(new CallerArns(userArn, userArn,
                CallerArns.TYPE_USER, "AIDAJANEAGAIN", "jane", false)));
        assertTrue(enforced.authenticateWithAccessEntries(longTermToken(ACCOUNT), "demo", ACCOUNT, REGION,
                CREATED.toString()).isEmpty());

        when(iam.resolveCallerArns(LONG_TERM_KEY)).thenReturn(Optional.empty());
        assertEquals(List.of("system:masters"), enforced.authenticateWithAccessEntries(longTermToken(ACCOUNT), "demo",
                ACCOUNT, REGION, CREATED.toString()).orElseThrow().get("groups"));
        assertTrue(enforced.authenticateWithAccessEntries(longTermToken(OTHER_ACCOUNT), "demo", ACCOUNT, REGION,
                CREATED.toString()).isEmpty());
    }

    // Catches: access entries applied without IAM enforcement, or in CONFIG_MAP mode, which has none, so callers that
    // had cluster admin lose it; or a cluster the path's scope doesn't name answered with the legacy identity.
    @Test
    void withoutIamEnforcementOrInConfigMapModeCallersKeepTheLegacyIdentity() {
        when(iam.findEksSessionIdentity(LONG_TERM_KEY)).thenReturn(Optional.empty());

        assertEquals(List.of("system:masters"), enforcing(false).authenticateWithAccessEntries(longTermToken(ACCOUNT),
                "demo", ACCOUNT, REGION, CREATED.toString()).orElseThrow().get("groups"));
        cluster.setAccessConfig(new AccessConfig("CONFIG_MAP", true));
        assertEquals(List.of("system:masters"), enforcing(true).authenticateWithAccessEntries(longTermToken(ACCOUNT),
                "demo", ACCOUNT, REGION, CREATED.toString()).orElseThrow().get("groups"));
        assertTrue(enforcing(true).authenticateWithAccessEntries(longTermToken(ACCOUNT), "demo", ACCOUNT, REGION,
                CREATED.plusSeconds(1).toString()).isEmpty());
        verify(iam, never()).resolveCallerArns(any());
    }

    private EksWorkerAuthentication enforcing(boolean enforcement) {
        EmulatorConfig enforced = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(enforced.defaultAccountId()).thenReturn(DEFAULT_ACCOUNT);
        when(enforced.services().iam().enforcementEnabled()).thenReturn(enforcement);
        return new EksWorkerAuthentication(iam, eks, ec2, entries, enforced);
    }
}
