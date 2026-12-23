package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.eks.model.AccessConfig;
import io.floci.aws.services.eks.model.AccessEntry;
import io.floci.aws.services.eks.model.AccessScope;
import io.floci.aws.services.eks.model.AssociateAccessPolicyRequest;
import io.floci.aws.services.eks.model.AssociatedAccessPolicy;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.CreateAccessEntryRequest;
import io.floci.aws.services.eks.model.UpdateAccessEntryRequest;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EksAccessEntryServiceTest {
    private static final String PRINCIPAL = "arn:aws:iam::123456789012:role/path/worker";
    private static final String ADMIN = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSClusterAdminPolicy";
    private static final String VIEW = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSViewPolicy";
    private static final String EDIT = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSEditPolicy";

    @Test
    void nodeEntryUsesGeneratedIdentityAndCapturesStablePrincipalId() throws Exception {
        Fixture fixture = fixture();
        AccessEntry entry = fixture.service.create(fixture.cluster, request(PRINCIPAL, "EC2_LINUX", "retry"));
        assertEquals("system:node:{{EC2PrivateDNSName}}", entry.username());
        assertEquals(List.of("system:nodes"), entry.kubernetesGroups());
        assertEquals(Map.of("team", "platform"), entry.tags());
        assertTrue(entry.createdAt() > 0);
        EksAccessEntryService.StoredEntry stored = fixture.storage.scan(key -> true).getFirst();
        assertEquals("AROA-worker", stored.principalId());
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        EksAccessEntryService.StoredEntry restored = mapper.readValue(mapper.writeValueAsBytes(stored),
                EksAccessEntryService.StoredEntry.class);
        assertEquals(stored, restored);
        assertFalse(mapper.writeValueAsString(entry).contains("principalId"));
        fixture.role.setRoleId("AROA-recreated");
        assertEquals("AROA-worker", fixture.storage.scan(key -> true).getFirst().principalId());
        assertEquals(entry, fixture.service.describe(fixture.cluster, PRINCIPAL));
    }

    @Test
    void retriesAreIdempotentButConflictingRequestsAndDuplicatesFail() {
        Fixture fixture = fixture();
        CreateAccessEntryRequest request = request(PRINCIPAL, "EC2_LINUX", "retry");
        AccessEntry first = fixture.service.create(fixture.cluster, request);
        assertEquals(first, fixture.service.create(fixture.cluster, request));
        assertEquals("InvalidParameterException", assertThrows(AwsException.class, () -> fixture.service.create(
                fixture.cluster, request(PRINCIPAL, "STANDARD", "retry"))).getErrorCode());
        assertEquals(409, assertThrows(AwsException.class, () -> fixture.service.create(
                fixture.cluster, request(PRINCIPAL, "EC2_LINUX", "other"))).getHttpStatus());
    }

    @Test
    void standardRoleDefaultsStripTheIamPath() {
        Fixture fixture = fixture();
        AccessEntry entry = fixture.service.create(fixture.cluster, request(PRINCIPAL, null, null));
        assertEquals("STANDARD", entry.type());
        assertEquals("arn:aws:sts::123456789012:assumed-role/worker/{{SessionName}}", entry.username());
    }

    @Test
    void standardUserCanBelongToAnotherAccount() {
        Fixture fixture = fixture();
        String principal = "arn:aws:iam::999999999999:user/team/reader";
        when(fixture.iam.findUser("999999999999", "reader")).thenReturn(Optional.of(
                new IamUser("AIDA-reader", "reader", "/team/", principal)));
        AccessEntry entry = fixture.service.create(fixture.cluster,
                new CreateAccessEntryRequest(principal, null, null, List.of("readers"), null, null));
        assertEquals(principal, entry.username());
        assertEquals(List.of("readers"), entry.kubernetesGroups());
        assertEquals("AIDA-reader", fixture.storage.scan(key -> true).getFirst().principalId());
    }

    @Test
    void nodeOverridesForeignAccountsAndMissingPrincipalsAreRejected() {
        Fixture fixture = fixture();
        assertThrows(AwsException.class, () -> fixture.service.create(fixture.cluster,
                new CreateAccessEntryRequest(PRINCIPAL, "EC2_LINUX", "custom", null, null, null)));
        assertThrows(AwsException.class, () -> fixture.service.create(fixture.cluster,
                new CreateAccessEntryRequest(PRINCIPAL, "EC2_LINUX", null, List.of(), null, null)));
        assertThrows(AwsException.class, () -> fixture.service.create(fixture.cluster,
                request(PRINCIPAL.replace("123456789012", "999999999999"), "EC2_LINUX", null)));
        when(fixture.iam.findRole("123456789012", "worker")).thenReturn(Optional.empty());
        assertThrows(AwsException.class, () -> fixture.service.create(fixture.cluster,
                request(PRINCIPAL, "STANDARD", null)));
    }

    @Test
    void paginationTokensCannotCrossClusterOrAccountBoundaries() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request(PRINCIPAL, "STANDARD", null));
        String second = PRINCIPAL.replace("worker", "worker2");
        when(fixture.iam.findRole("123456789012", "worker2")).thenReturn(Optional.of(
                new IamRole("AROA-second", "worker2", "/path/", second, "{}")));
        fixture.service.create(fixture.cluster, request(second, "STANDARD", null));
        EksAccessEntryService.Page first = fixture.service.list(fixture.cluster, 1, null);
        assertEquals(List.of(PRINCIPAL), first.accessEntries());
        assertNotNull(first.nextToken());
        EksAccessEntryService.Page next = fixture.service.list(fixture.cluster, 1, first.nextToken());
        assertEquals(List.of(second), next.accessEntries());
        assertNull(next.nextToken());
        for (Executable invalid : List.<Executable>of(
                () -> fixture.service.list(fixture.cluster, 0, null),
                () -> fixture.service.list(fixture.cluster, 101, null),
                () -> fixture.service.list(fixture.cluster, 1, "invalid"))) {
            assertEquals("InvalidParameterException", assertThrows(AwsException.class, invalid).getErrorCode());
        }
        fixture.cluster.setArn(fixture.cluster.getArn().replace("123456789012", "999999999999"));
        assertTrue(fixture.service.list(fixture.cluster, 100, null).accessEntries().isEmpty());
        assertEquals("InvalidParameterException", assertThrows(AwsException.class,
                () -> fixture.service.list(fixture.cluster, 1, first.nextToken())).getErrorCode());
    }

    @Test
    void listingByAssociatedPolicyReturnsOnlyTheEntriesHoldingIt() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request(PRINCIPAL, "STANDARD", null));
        String second = PRINCIPAL.replace("worker", "worker2");
        when(fixture.iam.findRole("123456789012", "worker2")).thenReturn(Optional.of(
                new IamRole("AROA-second", "worker2", "/path/", second, "{}")));
        fixture.service.create(fixture.cluster, request(second, "STANDARD", null));
        fixture.service.associate(fixture.cluster, second, policy(ADMIN, "cluster", null));
        fixture.service.associate(fixture.cluster, PRINCIPAL, policy(VIEW, "cluster", null));
        assertEquals(List.of(second), fixture.service.list(fixture.cluster, null, null, ADMIN).accessEntries());
        assertEquals(List.of(PRINCIPAL), fixture.service.list(fixture.cluster, null, null, VIEW).accessEntries());
        assertEquals(List.of(PRINCIPAL, second), fixture.service.list(fixture.cluster, null, null, null).accessEntries());
        // A page token carries on the filtered listing it came from.
        fixture.service.associate(fixture.cluster, PRINCIPAL, policy(ADMIN, "cluster", null));
        EksAccessEntryService.Page first = fixture.service.list(fixture.cluster, 1, null, ADMIN);
        assertEquals(List.of(PRINCIPAL), first.accessEntries());
        assertEquals(List.of(second), fixture.service.list(fixture.cluster, 1, first.nextToken(), ADMIN).accessEntries());
    }

    @Test
    void clusterDeletionCleansEntriesAndRecreationCannotInheritThem() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request(PRINCIPAL, "STANDARD", null));
        fixture.service.associate(fixture.cluster, PRINCIPAL, policy(ADMIN, "cluster", null));
        fixture.service.deleteClusterEntries(fixture.cluster);
        assertTrue(fixture.storage.scan(key -> true).isEmpty());
        fixture.service.create(fixture.cluster, request(PRINCIPAL, "STANDARD", null));
        assertTrue(fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, null, null)
                .associatedAccessPolicies().isEmpty());
        fixture.cluster.setCreatedAt(fixture.cluster.getCreatedAt().plusSeconds(1));
        assertTrue(fixture.service.list(fixture.cluster, null, null).accessEntries().isEmpty());
        assertEquals(404, assertThrows(AwsException.class,
                () -> fixture.service.describe(fixture.cluster, PRINCIPAL)).getHttpStatus());
    }

    @Test
    void configMapAndInactiveClustersRejectAccessEntryOperations() {
        Fixture fixture = fixture();
        fixture.cluster.setAccessConfig(new AccessConfig("CONFIG_MAP", true));
        assertEquals("InvalidRequestException", assertThrows(AwsException.class,
                () -> fixture.service.list(fixture.cluster, null, null)).getErrorCode());
        fixture.cluster.setAccessConfig(new AccessConfig("API", false));
        fixture.cluster.setStatus(ClusterStatus.CREATING);
        assertThrows(AwsException.class, () -> fixture.service.create(fixture.cluster,
                request(PRINCIPAL, "EC2_LINUX", null)));
    }

    @Test
    void associatingAgainReplacesTheScopeAndKeepsTheAssociationTime() {
        Fixture fixture = fixture();
        Clock clock = mock(Clock.class);
        when(clock.millis()).thenReturn(1_000L, 2_000L, 3_000L);
        EksAccessEntryService service = new EksAccessEntryService(fixture.storage, fixture.iam, clock);
        service.create(fixture.cluster, request(PRINCIPAL, "STANDARD", null));
        AssociatedAccessPolicy first = service.associate(fixture.cluster, PRINCIPAL, policy(ADMIN, "cluster", null));
        assertEquals(new AccessScope("cluster", List.of()), first.accessScope());
        assertEquals(2.0, first.associatedAt());
        assertEquals(2.0, first.modifiedAt());
        AssociatedAccessPolicy replaced = service.associate(fixture.cluster, PRINCIPAL,
                policy(ADMIN, "namespace", List.of("dev-*", "payments", "dev-*")));
        assertEquals(new AccessScope("namespace", List.of("dev-*", "payments")), replaced.accessScope());
        assertEquals(2.0, replaced.associatedAt());
        assertEquals(3.0, replaced.modifiedAt());
        service.associate(fixture.cluster, PRINCIPAL, policy(VIEW, "cluster", List.of()));
        assertEquals(List.of(ADMIN, VIEW), service.listAccessPolicies(fixture.cluster, PRINCIPAL, null, null)
                .associatedAccessPolicies().stream().map(AssociatedAccessPolicy::policyArn).toList());
        assertEquals(replaced, service.listAccessPolicies(fixture.cluster, PRINCIPAL, null, null)
                .associatedAccessPolicies().getFirst());
    }

    @Test
    void disassociatingRemovesOnlyThatPolicyAndAMissingOneIsANoOp() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request(PRINCIPAL, "STANDARD", null));
        fixture.service.associate(fixture.cluster, PRINCIPAL, policy(ADMIN, "cluster", null));
        fixture.service.associate(fixture.cluster, PRINCIPAL, policy(VIEW, "cluster", null));
        fixture.service.disassociate(fixture.cluster, PRINCIPAL, ADMIN);
        assertEquals(List.of(VIEW), fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, null, null)
                .associatedAccessPolicies().stream().map(AssociatedAccessPolicy::policyArn).toList());
        // EKS documents no error for a policy the entry does not hold, so removing it again succeeds; the
        // entry itself must still exist.
        fixture.service.disassociate(fixture.cluster, PRINCIPAL, ADMIN);
        assertEquals(List.of(VIEW), fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, null, null)
                .associatedAccessPolicies().stream().map(AssociatedAccessPolicy::policyArn).toList());
        AwsException missing = assertThrows(AwsException.class,
                () -> fixture.service.disassociate(fixture.cluster, PRINCIPAL.replace("worker", "absent"), ADMIN));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
        // The no-op covers a policy that could be associated, not an ARN associate would refuse.
        AwsException otherPartition = assertThrows(AwsException.class,
                () -> fixture.service.disassociate(fixture.cluster, PRINCIPAL, VIEW.replace("arn:aws:", "arn:aws-cn:")));
        assertEquals("InvalidParameterException", otherPartition.getErrorCode());
        assertEquals(List.of(VIEW), fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, null, null)
                .associatedAccessPolicies().stream().map(AssociatedAccessPolicy::policyArn).toList());
    }

    @Test
    void deletingTheEntryDropsItsPoliciesSoARecreatedEntryStartsEmpty() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request(PRINCIPAL, "STANDARD", null));
        fixture.service.associate(fixture.cluster, PRINCIPAL, policy(ADMIN, "cluster", null));
        fixture.service.delete(fixture.cluster, PRINCIPAL);
        assertEquals(404, assertThrows(AwsException.class, () -> fixture.service.listAccessPolicies(
                fixture.cluster, PRINCIPAL, null, null)).getHttpStatus());
        fixture.service.create(fixture.cluster, request(PRINCIPAL, "STANDARD", null));
        assertTrue(fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, null, null)
                .associatedAccessPolicies().isEmpty());
    }

    @Test
    void invalidAssociationsAreRejectedWithoutStoringAnything() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request(PRINCIPAL, "STANDARD", null));
        for (AssociateAccessPolicyRequest invalid : List.of(
                new AssociateAccessPolicyRequest(null, new AccessScope("cluster", null)),
                new AssociateAccessPolicyRequest(ADMIN, null),
                policy("arn:aws:iam::aws:policy/AdministratorAccess", "cluster", null),
                policy(ADMIN.replace("arn:aws:", "arn:aws-cn:"), "cluster", null),
                policy(ADMIN + "/extra", "cluster", null),
                policy("", "cluster", null),
                policy("not-an-arn", "cluster", null),
                policy(ADMIN.replace("eks::", "eks:us-east-1:"), "cluster", null),
                policy(ADMIN.replace("::aws:", "::123456789012:"), "cluster", null),
                policy(ADMIN.replace("AdminPolicy", "Admin.Policy"), "cluster", null),
                policy(ADMIN.replace("AmazonEKSClusterAdminPolicy", ""), "cluster", null),
                policy(ADMIN.replace("cluster-access-policy/", "policy/"), "cluster", null),
                policy(ADMIN, null, null),
                policy(ADMIN, "global", null),
                policy(ADMIN, "namespace", null),
                policy(ADMIN, "namespace", List.of()),
                policy(ADMIN, "namespace", Arrays.asList("dev", null)),
                policy(ADMIN, "namespace", List.of("dev", " ")),
                policy(ADMIN, "cluster", List.of("dev")))) {
            assertEquals("InvalidParameterException", assertThrows(AwsException.class,
                    () -> fixture.service.associate(fixture.cluster, PRINCIPAL, invalid)).getErrorCode(),
                    invalid.toString());
        }
        assertTrue(fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, null, null)
                .associatedAccessPolicies().isEmpty());
        assertEquals(404, assertThrows(AwsException.class, () -> fixture.service.associate(fixture.cluster,
                PRINCIPAL.replace("worker", "absent"), policy(ADMIN, "cluster", null))).getHttpStatus());
    }

    @Test
    void onlyStandardEntriesTakeAccessPolicies() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request(PRINCIPAL, "EC2_LINUX", null));
        assertEquals("InvalidRequestException", assertThrows(AwsException.class, () -> fixture.service.associate(
                fixture.cluster, PRINCIPAL, policy(ADMIN, "cluster", null))).getErrorCode());
        assertTrue(fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, null, null)
                .associatedAccessPolicies().isEmpty());
    }

    @Test
    void associatedPolicyPagesCannotBeContinuedForAnotherEntry() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request(PRINCIPAL, "STANDARD", null));
        String second = PRINCIPAL.replace("worker", "worker2");
        when(fixture.iam.findRole("123456789012", "worker2")).thenReturn(Optional.of(
                new IamRole("AROA-second", "worker2", "/path/", second, "{}")));
        fixture.service.create(fixture.cluster, request(second, "STANDARD", null));
        fixture.service.associate(fixture.cluster, PRINCIPAL, policy(ADMIN, "cluster", null));
        fixture.service.associate(fixture.cluster, PRINCIPAL, policy(VIEW, "cluster", null));
        fixture.service.associate(fixture.cluster, second, policy(EDIT, "cluster", null));
        fixture.service.associate(fixture.cluster, second, policy(VIEW, "cluster", null));
        EksAccessEntryService.PolicyPage first = fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, 1, null);
        assertEquals(List.of(ADMIN), first.associatedAccessPolicies().stream().map(AssociatedAccessPolicy::policyArn).toList());
        assertNotNull(first.nextToken());
        EksAccessEntryService.PolicyPage next = fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, 1,
                first.nextToken());
        assertEquals(List.of(VIEW), next.associatedAccessPolicies().stream().map(AssociatedAccessPolicy::policyArn).toList());
        assertNull(next.nextToken());
        for (Executable invalid : List.<Executable>of(
                () -> fixture.service.listAccessPolicies(fixture.cluster, second, 1, first.nextToken()),
                () -> fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, 0, null),
                () -> fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, 101, null),
                () -> fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, 1, "x"))) {
            assertEquals("InvalidParameterException", assertThrows(AwsException.class, invalid).getErrorCode());
        }
    }

    @Test
    void entriesPersistedBeforeAccessPoliciesExistedStillLoad(@TempDir Path directory) throws Exception {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request(PRINCIPAL, "STANDARD", null));
        String key = fixture.storage.keys().iterator().next();
        EksAccessEntryService.StoredEntry stored = fixture.storage.get(key).orElseThrow();
        Path file = directory.resolve("eks-access-entries.json");
        Files.writeString(file, JacksonConfig.jsonMapper().writeValueAsString(Map.of(key,
                Map.of("entry", stored.entry(), "principalId", stored.principalId()))));
        TypeReference<Map<String, EksAccessEntryService.StoredEntry>> type = new TypeReference<>() {};
        PersistentStorage<String, EksAccessEntryService.StoredEntry> persisted = new PersistentStorage<>(file, type);
        persisted.load();
        EksAccessEntryService service = new EksAccessEntryService(persisted, fixture.iam);
        assertTrue(service.listAccessPolicies(fixture.cluster, PRINCIPAL, null, null).associatedAccessPolicies().isEmpty());
        AssociatedAccessPolicy association = service.associate(fixture.cluster, PRINCIPAL,
                policy(ADMIN, "namespace", List.of("dev")));
        persisted.flush();
        PersistentStorage<String, EksAccessEntryService.StoredEntry> reloaded = new PersistentStorage<>(file, type);
        reloaded.load();
        assertEquals(List.of(association), new EksAccessEntryService(reloaded, fixture.iam)
                .listAccessPolicies(fixture.cluster, PRINCIPAL, null, null).associatedAccessPolicies());
    }

    @Test
    void policiesFollowTheClusterPartition() {
        Fixture fixture = fixture("aws-cn");
        String principal = cn(PRINCIPAL);
        fixture.service.create(fixture.cluster, request(principal, "STANDARD", null));
        fixture.service.associate(fixture.cluster, principal, policy(cn(ADMIN), "cluster", null));
        assertEquals(List.of(cn(ADMIN)), fixture.service.listAccessPolicies(fixture.cluster, principal, null, null)
                .associatedAccessPolicies().stream().map(AssociatedAccessPolicy::policyArn).toList());
        assertEquals("InvalidParameterException", assertThrows(AwsException.class,
                () -> fixture.service.associate(fixture.cluster, principal, policy(VIEW, "cluster", null))).getErrorCode());
        fixture.service.disassociate(fixture.cluster, principal, cn(ADMIN));
        assertTrue(fixture.service.listAccessPolicies(fixture.cluster, principal, null, null)
                .associatedAccessPolicies().isEmpty());
    }

    /** Measured on AWS: an EC2 entry gets the Auto Mode node identity and can hold access policies. */
    @Test
    void anEc2EntryGetsTheAutoModeNodeIdentityAndTakesAccessPolicies() {
        Fixture fixture = fixture();
        AccessEntry entry = fixture.service.create(fixture.cluster, request(PRINCIPAL, "EC2", null));

        assertEquals("EC2", entry.type());
        assertEquals("system:node:{{SessionName}}", entry.username());
        assertEquals(List.of("system:nodes"), entry.kubernetesGroups());
        assertTrue(fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, null, null)
                .associatedAccessPolicies().isEmpty());
        fixture.service.associate(fixture.cluster, PRINCIPAL, policy(ADMIN, "cluster", null));
        assertEquals(List.of(ADMIN), fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, null, null)
                .associatedAccessPolicies().stream().map(AssociatedAccessPolicy::policyArn).toList());
    }

    /** AWS's messages, measured. */
    @Test
    void anEc2EntryRefusesGroupsAUsernameAndAnIamUserAsAwsDoes() {
        Fixture fixture = fixture();
        AwsException groups = assertThrows(AwsException.class, () -> fixture.service.create(fixture.cluster,
                new CreateAccessEntryRequest(PRINCIPAL, "EC2", null, List.of("g1"), null, null)));
        assertEquals("InvalidParameterException", groups.getErrorCode());
        assertEquals("The specified kubernetesGroups is invalid: setting kubernetesGroups is not allowed when the type "
                + "is \"EC2\".", groups.getMessage());
        AwsException username = assertThrows(AwsException.class, () -> fixture.service.create(fixture.cluster,
                new CreateAccessEntryRequest(PRINCIPAL, "EC2", "someone", null, null, null)));
        assertEquals("The specified username is invalid: setting username is not allowed when the type is \"EC2\".",
                username.getMessage());
        AwsException user = assertThrows(AwsException.class, () -> fixture.service.create(fixture.cluster,
                request("arn:aws:iam::123456789012:user/floci-cli", "EC2", null)));
        assertEquals("AccessEntry principalArn must be IAM role when using types "
                + "[EC2_LINUX, EC2_WINDOWS, FARGATE_LINUX, HYBRID_LINUX, EC2]", user.getMessage());
    }

    @Test
    void autoModeMakesTheNodeRolesEntryWithTheAutoNodePolicyOnTheClusterOnce() {
        Fixture fixture = fixture();
        fixture.cluster.setStatus(ClusterStatus.CREATING);

        fixture.service.ensureAutoModeNodeEntry(fixture.cluster, PRINCIPAL);
        fixture.service.ensureAutoModeNodeEntry(fixture.cluster, PRINCIPAL);

        fixture.cluster.setStatus(ClusterStatus.ACTIVE);
        AccessEntry entry = fixture.service.describe(fixture.cluster, PRINCIPAL);
        assertEquals("EC2", entry.type());
        assertEquals("system:node:{{SessionName}}", entry.username());
        assertEquals(List.of("system:nodes"), entry.kubernetesGroups());
        assertEquals("AROA-worker", fixture.storage.scan(key -> true).getFirst().principalId());
        List<AssociatedAccessPolicy> policies = fixture.service.listAccessPolicies(fixture.cluster, PRINCIPAL, null,
                null).associatedAccessPolicies();
        assertEquals(List.of("arn:aws:eks::aws:cluster-access-policy/AmazonEKSAutoNodePolicy"),
                policies.stream().map(AssociatedAccessPolicy::policyArn).toList());
        assertEquals(new AccessScope("cluster", List.of()), policies.getFirst().accessScope());
        assertEquals(List.of(PRINCIPAL), fixture.service.list(fixture.cluster, null, null).accessEntries());
    }

    @Test
    void autoModeKeepsAnEntryTheNodeRoleHasAndMakesNoneWithoutAccessEntriesOrTheRole() {
        Fixture standard = fixture();
        AccessEntry existing = standard.service.create(standard.cluster, request(PRINCIPAL, "STANDARD", null));
        standard.service.ensureAutoModeNodeEntry(standard.cluster, PRINCIPAL);
        assertEquals(existing, standard.service.describe(standard.cluster, PRINCIPAL));

        Fixture configMap = fixture();
        configMap.cluster.setAccessConfig(new AccessConfig("CONFIG_MAP", true));
        configMap.service.ensureAutoModeNodeEntry(configMap.cluster, PRINCIPAL);
        assertTrue(configMap.storage.scan(key -> true).isEmpty());

        Fixture noRole = fixture();
        when(noRole.iam.findRole("123456789012", "worker")).thenReturn(Optional.empty());
        noRole.service.ensureAutoModeNodeEntry(noRole.cluster, PRINCIPAL);
        assertTrue(noRole.storage.scan(key -> true).isEmpty());
    }

    @Test
    void aServiceMakesTheStandardEntryOfItsOwnServiceLinkedRoleThatACallerCannot() {
        Fixture fixture = fixture();
        String linked = "arn:aws:iam::123456789012:role/aws-service-role/scraper.aps.amazonaws.com/"
                + "AWSServiceRoleForAmazonPrometheusScraper_1234abcd-56ef-7";
        String name = linked.substring(linked.lastIndexOf('/') + 1);
        when(fixture.iam.findRole("123456789012", name)).thenReturn(Optional.of(
                new IamRole("AROA-scraper", name, "/aws-service-role/scraper.aps.amazonaws.com/", linked, "{}")));
        assertThrows(AwsException.class, () -> fixture.service.create(fixture.cluster, request(linked, null, null)));

        fixture.service.ensureServiceLinkedRoleEntry(fixture.cluster, linked);
        fixture.service.ensureServiceLinkedRoleEntry(fixture.cluster, linked);

        AccessEntry entry = fixture.service.describe(fixture.cluster, linked);
        assertEquals("STANDARD", entry.type());
        // EKS's username for a role: its sessions' ARN, without the role's path.
        assertEquals("arn:aws:sts::123456789012:assumed-role/AWSServiceRoleForAmazonPrometheusScraper_1234abcd-56ef-7/"
                + "{{SessionName}}", entry.username());
        assertEquals(List.of(), entry.kubernetesGroups());
        assertEquals(List.of(), fixture.service.listAccessPolicies(fixture.cluster, linked, null, null)
                .associatedAccessPolicies());
        assertEquals("AROA-scraper", fixture.storage.scan(key -> true).getFirst().principalId());
        assertEquals(List.of(linked), fixture.service.list(fixture.cluster, null, null).accessEntries());

        fixture.service.deleteIfPresent(fixture.cluster, linked);
        fixture.service.deleteIfPresent(fixture.cluster, linked);
        assertTrue(fixture.storage.scan(key -> true).isEmpty());
    }

    @Test
    void aServiceLinkedRoleEntryIsNotMadeForARoleIamDoesNotHaveNorOverAnEntryTheRoleHas() {
        Fixture noRole = fixture();
        noRole.service.ensureServiceLinkedRoleEntry(noRole.cluster,
                "arn:aws:iam::123456789012:role/aws-service-role/scraper.aps.amazonaws.com/Gone");
        noRole.service.ensureServiceLinkedRoleEntry(noRole.cluster, null);
        noRole.service.ensureServiceLinkedRoleEntry(noRole.cluster, "scraper-role");
        assertTrue(noRole.storage.scan(key -> true).isEmpty());

        Fixture existing = fixture();
        AccessEntry created = existing.service.create(existing.cluster, request(PRINCIPAL, "STANDARD", null));
        existing.service.ensureServiceLinkedRoleEntry(existing.cluster, PRINCIPAL);
        assertEquals(created, existing.service.describe(existing.cluster, PRINCIPAL));
    }

    @Test
    void updateSetsBothMembersAndKeepsTheRestOfTheEntry() {
        Fixture fixture = fixture();
        Clock clock = mock(Clock.class);
        when(clock.millis()).thenReturn(1_000L, 9_000L, 20_000L);
        EksAccessEntryService service = new EksAccessEntryService(fixture.storage, fixture.iam, clock);
        AccessEntry created = service.create(fixture.cluster, new CreateAccessEntryRequest(PRINCIPAL, null, "alice",
                List.of("readers"), Map.of("team", "platform"), "create-token"));
        service.associate(fixture.cluster, PRINCIPAL, policy(VIEW, "cluster", null));
        String principalId = fixture.storage.scan(key -> true).getFirst().principalId();

        AccessEntry updated = service.update(fixture.cluster, PRINCIPAL,
                new UpdateAccessEntryRequest(List.of("writers", "auditors"), "bob", "update-token"));

        assertEquals(List.of("writers", "auditors"), updated.kubernetesGroups());
        assertEquals("bob", updated.username());
        assertEquals(created.accessEntryArn(), updated.accessEntryArn());
        assertEquals(created.principalArn(), updated.principalArn());
        assertEquals("STANDARD", updated.type());
        assertEquals(Map.of("team", "platform"), updated.tags());
        assertEquals(created.createdAt(), updated.createdAt());
        assertTrue(updated.modifiedAt() > created.modifiedAt());
        assertEquals(updated, service.describe(fixture.cluster, PRINCIPAL));
        EksAccessEntryService.StoredEntry stored = fixture.storage.scan(key -> true).getFirst();
        assertEquals(principalId, stored.principalId());
        assertEquals("create-token", stored.clientRequestToken());
        assertEquals(List.of(VIEW), stored.accessPolicies().stream().map(AssociatedAccessPolicy::policyArn).toList());
    }

    @Test
    void updateResetsTheMemberARequestLeavesOutToItsDefault() {
        // EKS reads the two members as the entry's whole identity: hashicorp/terraform-provider-aws#36480 records
        // an update of one alone reverting the other.
        Fixture fixture = fixture();
        String generated = "arn:aws:sts::123456789012:assumed-role/worker/{{SessionName}}";
        fixture.service.create(fixture.cluster,
                new CreateAccessEntryRequest(PRINCIPAL, null, "alice", List.of("readers"), null, null));

        AccessEntry groupsOnly = fixture.service.update(fixture.cluster, PRINCIPAL,
                new UpdateAccessEntryRequest(List.of("writers"), null, null));
        assertEquals(generated, groupsOnly.username());
        assertEquals(List.of("writers"), groupsOnly.kubernetesGroups());

        AccessEntry usernameOnly = fixture.service.update(fixture.cluster, PRINCIPAL,
                new UpdateAccessEntryRequest(null, "bob", null));
        assertEquals("bob", usernameOnly.username());
        assertEquals(List.of(), usernameOnly.kubernetesGroups());

        AccessEntry neither = fixture.service.update(fixture.cluster, PRINCIPAL,
                new UpdateAccessEntryRequest(null, null, null));
        assertEquals(generated, neither.username());
        assertEquals(List.of(), neither.kubernetesGroups());
    }

    @Test
    void updateGivesAUserEntryItsOwnArnAsTheDefaultUsername() {
        Fixture fixture = fixture();
        String principal = "arn:aws:iam::999999999999:user/team/reader";
        when(fixture.iam.findUser("999999999999", "reader")).thenReturn(Optional.of(
                new IamUser("AIDA-reader", "reader", "/team/", principal)));
        fixture.service.create(fixture.cluster,
                new CreateAccessEntryRequest(principal, null, "alice", null, null, null));

        AccessEntry updated = fixture.service.update(fixture.cluster, principal,
                new UpdateAccessEntryRequest(List.of("readers"), null, null));

        assertEquals(principal, updated.username());
    }

    @Test
    void updateRefusesWhatCreateRefusesAndLeavesTheEntryAsItWas() {
        Fixture fixture = fixture();
        AccessEntry created = fixture.service.create(fixture.cluster,
                new CreateAccessEntryRequest(PRINCIPAL, null, "alice", List.of("readers"), null, null));
        for (UpdateAccessEntryRequest refused : List.of(
                new UpdateAccessEntryRequest(null, "system:admin", null),
                new UpdateAccessEntryRequest(null, "system:\nadmin", null),
                new UpdateAccessEntryRequest(null, " ", null),
                new UpdateAccessEntryRequest(null, "{{SessionName}}", null),
                new UpdateAccessEntryRequest(Arrays.asList("writers", " "), "bob", null))) {
            AwsException error = assertThrows(AwsException.class,
                    () -> fixture.service.update(fixture.cluster, PRINCIPAL, refused));
            assertEquals("InvalidParameterException", error.getErrorCode());
            assertEquals(created, fixture.service.describe(fixture.cluster, PRINCIPAL));
        }
        AwsException missing = assertThrows(AwsException.class, () -> fixture.service.update(fixture.cluster,
                "arn:aws:iam::123456789012:role/absent", new UpdateAccessEntryRequest(List.of("writers"), null, null)));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
    }

    @Test
    void updateKeepsANodeEntrysGeneratedIdentity() {
        Fixture fixture = fixture();
        AccessEntry node = fixture.service.create(fixture.cluster, request(PRINCIPAL, "EC2_LINUX", null));
        for (UpdateAccessEntryRequest refused : List.of(
                new UpdateAccessEntryRequest(List.of("writers"), null, null),
                new UpdateAccessEntryRequest(null, "bob", null))) {
            assertEquals("InvalidParameterException", assertThrows(AwsException.class,
                    () -> fixture.service.update(fixture.cluster, PRINCIPAL, refused)).getErrorCode());
        }
        assertEquals(node, fixture.service.describe(fixture.cluster, PRINCIPAL));
        // Neither resending what a client read back nor leaving both members out changes the generated identity.
        for (UpdateAccessEntryRequest kept : List.of(
                new UpdateAccessEntryRequest(node.kubernetesGroups(), node.username(), null),
                new UpdateAccessEntryRequest(null, null, null))) {
            AccessEntry same = fixture.service.update(fixture.cluster, PRINCIPAL, kept);
            assertEquals(node.username(), same.username());
            assertEquals(node.kubernetesGroups(), same.kubernetesGroups());
        }
    }

    @Test
    void updateAcceptsTheGeneratedUsernameResentWithNewGroups() {
        // Terraform's aws_eks_access_entry sends kubernetesGroups and the username it last read on every update.
        Fixture fixture = fixture();
        AccessEntry created = fixture.service.create(fixture.cluster, new CreateAccessEntryRequest(PRINCIPAL, null,
                null, List.of("readers"), null, null));
        assertEquals("arn:aws:sts::123456789012:assumed-role/worker/{{SessionName}}", created.username());

        AccessEntry updated = fixture.service.update(fixture.cluster, PRINCIPAL,
                new UpdateAccessEntryRequest(List.of("writers"), created.username(), null));

        assertEquals(created.username(), updated.username());
        assertEquals(List.of("writers"), updated.kubernetesGroups());
    }

    private static String cn(String arn) {
        return arn.replace("arn:aws:", "arn:aws-cn:");
    }

    private static AssociateAccessPolicyRequest policy(String arn, String type, List<String> namespaces) {
        return new AssociateAccessPolicyRequest(arn, new AccessScope(type, namespaces));
    }

    private static CreateAccessEntryRequest request(String principal, String type, String token) {
        return new CreateAccessEntryRequest(principal, type, null, null, Map.of("team", "platform"), token);
    }

    private static Fixture fixture() {
        return fixture("aws");
    }

    private static Fixture fixture(String partition) {
        Cluster cluster = new Cluster();
        cluster.setName("nodes");
        cluster.setArn("arn:" + partition + ":eks:us-east-1:123456789012:cluster/nodes");
        cluster.setCreatedAt(Instant.parse("2026-09-16T10:00:00Z"));
        cluster.setStatus(ClusterStatus.ACTIVE);
        cluster.setAccessConfig(new AccessConfig("API", false));
        IamService iam = mock(IamService.class);
        IamRole role = new IamRole("AROA-worker", "worker", "/path/",
                PRINCIPAL.replace("arn:aws:", "arn:" + partition + ":"), "{}");
        when(iam.findRole("123456789012", "worker")).thenReturn(Optional.of(role));
        InMemoryStorage<String, EksAccessEntryService.StoredEntry> storage = new InMemoryStorage<>();
        return new Fixture(cluster, iam, role, storage, new EksAccessEntryService(storage, iam));
    }

    private record Fixture(Cluster cluster, IamService iam, IamRole role,
                           InMemoryStorage<String, EksAccessEntryService.StoredEntry> storage,
                           EksAccessEntryService service) {}
}
