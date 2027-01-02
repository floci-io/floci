package io.floci.aws.services.organizations;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.organizations.model.CreateAccountStatus;
import io.floci.aws.services.organizations.model.Handshake;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.aws.services.organizations.model.OrganizationAccount;
import io.floci.aws.services.organizations.model.OrganizationPolicy;
import io.floci.aws.services.organizations.model.OrganizationalUnit;
import io.floci.aws.testing.KeptPrincipalFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit coverage for the parts of {@link OrganizationsService} that are awkward to pin down over
 * the wire: generated id formats, effective-policy merging down the OU chain, and the handshake
 * state machine including expiry.
 */
class OrganizationsServiceTest {

    private static final String MANAGEMENT_ACCOUNT = "100000000001";
    private static final RegionResolver REGION_RESOLVER = new RegionResolver("us-east-1", MANAGEMENT_ACCOUNT);
    private static final String OUTSIDER_ACCOUNT = "100000000009";

    private OrganizationsService service;
    private AccountAwareStorageBackend<Handshake> handshakes;

    @BeforeEach
    void setUp() {
        handshakes = AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT);
        service = new OrganizationsService(
                JacksonConfig.jsonMapper(),
                REGION_RESOLVER,
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                handshakes);
    }

    @Test
    void generatedIdsMatchTheAwsFormats() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");

        assertTrue(organization.getId().matches("o-[a-z0-9]{10}"), organization.getId());
        assertTrue(organization.getRoot().getId().matches("r-[0-9a-z]{4}"), organization.getRoot().getId());

        String rootSuffix = organization.getRoot().getId().substring(2);
        OrganizationalUnit unit =
                service.createOrganizationalUnit(MANAGEMENT_ACCOUNT, organization.getRoot().getId(), "Unit", null);
        assertTrue(unit.getId().matches("ou-" + rootSuffix + "-[a-z0-9]{8}"), unit.getId());

        service.enablePolicyType(MANAGEMENT_ACCOUNT, organization.getRoot().getId(), "SERVICE_CONTROL_POLICY");
        OrganizationPolicy policy = service.createPolicy(MANAGEMENT_ACCOUNT, "{}", null, "Policy",
                "SERVICE_CONTROL_POLICY", null);
        assertTrue(policy.getId().matches("p-[a-z0-9]{8}"), policy.getId());

        CreateAccountStatus status =
                service.createAccount(MANAGEMENT_ACCOUNT, "dev@example.com", "Dev", null, false);
        assertTrue(status.getId().matches("car-[a-z0-9]{8}"), status.getId());
        assertTrue(status.getAccountId().matches("\\d{12}"), status.getAccountId());
    }

    @Test
    void createAccountStoresTheRequestedTags() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");

        CreateAccountStatus status = service.createAccount(MANAGEMENT_ACCOUNT, "tagged@example.com", "Tagged",
                Map.of("team", "platform"), false);

        assertEquals(Map.of("team", "platform"),
                service.listTagsForResource(MANAGEMENT_ACCOUNT, status.getAccountId()));
    }

    @Test
    void closeAccountLeavesTheAccountClosedInItsOrganization() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();

        service.closeAccount(MANAGEMENT_ACCOUNT, member);

        OrganizationAccount closed = service.describeAccount(MANAGEMENT_ACCOUNT, member);
        assertEquals("SUSPENDED", closed.getStatus());
        assertEquals("CLOSED", OrganizationsService.accountState(closed));
        assertTrue(service.isClosed(member));
        assertFalse(service.isClosed(MANAGEMENT_ACCOUNT));
    }

    @Test
    void closeAccountRefusesAnAccountAlreadyClosed() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();
        service.closeAccount(MANAGEMENT_ACCOUNT, member);

        AwsException error = assertThrows(AwsException.class, () -> service.closeAccount(MANAGEMENT_ACCOUNT, member));

        assertEquals("AccountAlreadyClosedException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void anActiveAccountKeepsItsStatusAsItsState() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");

        OrganizationAccount management = service.describeAccount(MANAGEMENT_ACCOUNT, MANAGEMENT_ACCOUNT);

        assertEquals("ACTIVE", OrganizationsService.accountState(management));
    }

    @Test
    void anAccountOutsideEveryOrganizationIsNotClosed() {
        assertFalse(service.isClosed(OUTSIDER_ACCOUNT));
        assertFalse(service.isClosed(null));
    }

    @Test
    void aClosedAccountCannotBecomeADelegatedAdministrator() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();
        service.closeAccount(MANAGEMENT_ACCOUNT, member);

        AwsException error = assertThrows(AwsException.class,
                () -> service.registerDelegatedAdministrator(MANAGEMENT_ACCOUNT, member, "config.amazonaws.com"));

        assertEquals("ConstraintViolationException", error.getErrorCode());
        assertEquals("You cannot register a suspended account as a delegated administrator.", error.getMessage());
    }

    @Test
    void aClosedAccountStaysInItsOrganization() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();
        service.closeAccount(MANAGEMENT_ACCOUNT, member);

        AwsException removed = assertThrows(AwsException.class,
                () -> service.removeAccountFromOrganization(MANAGEMENT_ACCOUNT, member));
        AwsException left = assertThrows(AwsException.class, () -> service.leaveOrganization(member));

        assertEquals("ConstraintViolationException", removed.getErrorCode());
        assertEquals("ConstraintViolationException", left.getErrorCode());
        assertTrue(service.isClosed(member));
    }

    @Test
    void aClosedAccountLeavesItsOrganizationWhenItsPostClosurePeriodEnds() {
        List<String> purged = new ArrayList<>();
        OrganizationsService service =
                serviceWithPostClosurePeriod(Duration.ofDays(90), purged::add, purged::contains);
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String closed = service.createAccount(MANAGEMENT_ACCOUNT, "closed@example.com", "Closed", null, false)
                .getAccountId();
        String open = service.createAccount(MANAGEMENT_ACCOUNT, "open@example.com", "Open", null, false)
                .getAccountId();
        service.closeAccount(MANAGEMENT_ACCOUNT, closed);
        Instant closedAt = service.describeAccount(MANAGEMENT_ACCOUNT, closed).getClosedTimestamp();

        service.endPostClosurePeriods(closedAt.plus(Duration.ofDays(90)).minusMillis(1));
        assertEquals("CLOSED",
                OrganizationsService.accountState(service.describeAccount(MANAGEMENT_ACCOUNT, closed)));
        assertEquals(List.of(), purged, "nothing is deleted inside the period");

        service.endPostClosurePeriods(closedAt.plus(Duration.ofDays(90)));
        AwsException gone = assertThrows(AwsException.class,
                () -> service.describeAccount(MANAGEMENT_ACCOUNT, closed));
        assertEquals("AccountNotFoundException", gone.getErrorCode());
        assertEquals(Set.of(MANAGEMENT_ACCOUNT, open), Set.copyOf(service.listAccounts(MANAGEMENT_ACCOUNT).stream()
                .map(OrganizationAccount::getId).toList()));
        assertEquals(List.of(closed), purged);
        assertTrue(service.isClosed(closed), "its credentials stay refused");
        assertFalse(service.isClosed(open));
    }

    @Test
    void aPeriodOfZeroDaysEndsAtTheNextSweep() {
        List<String> purged = new ArrayList<>();
        OrganizationsService service = serviceWithPostClosurePeriod(Duration.ZERO, purged::add, purged::contains);
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();
        service.closeAccount(MANAGEMENT_ACCOUNT, member);

        service.endPostClosurePeriods(service.describeAccount(MANAGEMENT_ACCOUNT, member).getClosedTimestamp());

        assertEquals(List.of(MANAGEMENT_ACCOUNT),
                service.listAccounts(MANAGEMENT_ACCOUNT).stream().map(OrganizationAccount::getId).toList());
        assertEquals(List.of(member), purged);
    }

    @Test
    void aPermanentlyClosedAccountStaysClosedAfterItsOrganizationIsDeleted() {
        List<String> purged = new ArrayList<>();
        OrganizationsService service = serviceWithPostClosurePeriod(Duration.ZERO, purged::add, purged::contains);
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();
        service.closeAccount(MANAGEMENT_ACCOUNT, member);
        service.endPostClosurePeriods(Instant.now());

        service.deleteOrganization(MANAGEMENT_ACCOUNT);

        assertTrue(service.isClosed(member));
        assertTrue(service.findAccount(member).isEmpty());
    }

    /** Closing was not timed before the post-closure period existed, so a stored record may have no time. */
    @Test
    void anAccountClosedWithoutATimeStartsItsPeriodAtTheFirstSweep() {
        AccountAwareStorageBackend<OrganizationAccount> accounts =
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT);
        OrganizationsService service = serviceWithPostClosurePeriod(accounts, Duration.ofDays(90), accountId -> { },
                accountId -> false);
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();
        service.closeAccount(MANAGEMENT_ACCOUNT, member);
        OrganizationAccount untimed = accounts.getForAccount(MANAGEMENT_ACCOUNT, member).orElseThrow();
        untimed.setClosedTimestamp(null);
        accounts.putForAccount(MANAGEMENT_ACCOUNT, member, untimed);
        Instant firstSweep = Instant.parse("2026-12-18T00:00:00Z");

        service.endPostClosurePeriods(firstSweep);
        assertEquals(firstSweep, service.describeAccount(MANAGEMENT_ACCOUNT, member).getClosedTimestamp());

        service.endPostClosurePeriods(firstSweep.plus(Duration.ofDays(90)));
        assertThrows(AwsException.class, () -> service.describeAccount(MANAGEMENT_ACCOUNT, member));
    }

    @Test
    void aPurgeThatFailsIsRetriedByTheNextSweepAndDoesNotHoldUpTheOtherAccounts() {
        List<String> purged = new ArrayList<>();
        List<String> failing = new ArrayList<>();
        OrganizationsService service = serviceWithPostClosurePeriod(Duration.ZERO, accountId -> {
            if (failing.contains(accountId)) {
                throw new IllegalStateException("storage is not writable");
            }
            purged.add(accountId);
        }, purged::contains);
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String stuck = service.createAccount(MANAGEMENT_ACCOUNT, "stuck@example.com", "Stuck", null, false)
                .getAccountId();
        String other = service.createAccount(MANAGEMENT_ACCOUNT, "other@example.com", "Other", null, false)
                .getAccountId();
        service.closeAccount(MANAGEMENT_ACCOUNT, stuck);
        service.closeAccount(MANAGEMENT_ACCOUNT, other);
        failing.add(stuck);
        Instant now = Instant.now();

        service.endPostClosurePeriods(now);
        assertEquals(List.of(other), purged);
        assertEquals("CLOSED", OrganizationsService.accountState(service.describeAccount(MANAGEMENT_ACCOUNT, stuck)),
                "still a closed member, so the next sweep finds it");
        assertTrue(service.isClosed(stuck));

        failing.clear();
        service.endPostClosurePeriods(now);
        service.endPostClosurePeriods(now);

        assertEquals(List.of(other, stuck), purged);
        assertEquals(List.of(MANAGEMENT_ACCOUNT),
                service.listAccounts(MANAGEMENT_ACCOUNT).stream().map(OrganizationAccount::getId).toList());
    }

    @Test
    void theAccountsDataIsPurgedBeforeItLeavesItsOrganization() {
        List<String> stateAtPurge = new ArrayList<>();
        OrganizationsService[] service = new OrganizationsService[1];
        service[0] = serviceWithPostClosurePeriod(Duration.ZERO, accountId -> stateAtPurge.add(
                OrganizationsService.accountState(service[0].describeAccount(MANAGEMENT_ACCOUNT, accountId))),
                accountId -> false);
        service[0].createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String member = service[0].createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();
        service[0].closeAccount(MANAGEMENT_ACCOUNT, member);

        service[0].endPostClosurePeriods(Instant.now());

        assertEquals(List.of("CLOSED"), stateAtPurge);
    }

    @Test
    void createAccountDoesNotHandOutTheIdOfAPermanentlyClosedAccount() {
        List<String> permanentlyClosed = new ArrayList<>();
        // The first id CreateAccount tries is the id of a permanently closed account.
        OrganizationsService service = serviceWithPostClosurePeriod(Duration.ofDays(90), accountId -> { },
                accountId -> permanentlyClosed.isEmpty()
                        ? permanentlyClosed.add(accountId)
                        : permanentlyClosed.contains(accountId));
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");

        String created = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();

        assertEquals(1, permanentlyClosed.size());
        assertFalse(permanentlyClosed.contains(MANAGEMENT_ACCOUNT));
        assertFalse(permanentlyClosed.contains(created));
    }

    @Test
    void aNegativePostClosurePeriodIsRefused() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> serviceWithPostClosurePeriod(Duration.ofDays(-1), accountId -> { }, accountId -> false));

        assertTrue(refused.getMessage().contains("post-closure-period-days"), refused.getMessage());
    }

    @Test
    void renameAccountRenamesAMemberAccountAndTheManagementAccount() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();

        service.renameAccount(member, "Renamed Member");
        service.renameAccount(MANAGEMENT_ACCOUNT, "Renamed Management");

        assertEquals("Renamed Member", service.describeAccount(MANAGEMENT_ACCOUNT, member).getName());
        assertEquals("Renamed Management", service.describeAccount(MANAGEMENT_ACCOUNT, MANAGEMENT_ACCOUNT).getName());
        assertEquals(Set.of("Renamed Member", "Renamed Management"), Set.copyOf(service.listAccounts(MANAGEMENT_ACCOUNT)
                .stream().map(OrganizationAccount::getName).toList()));
        assertEquals("Renamed Member", service.findAccount(member).orElseThrow().getName());
    }

    @Test
    void accountInNoOrganizationIsNeitherFoundNorRenamed() {
        service.renameAccount(OUTSIDER_ACCOUNT, "Outsider");

        assertTrue(service.findAccount(OUTSIDER_ACCOUNT).isEmpty());
    }

    /** {@code accountPurge} and {@code purgedAccounts} stand in for the purge and the storage factory's record of it. */
    private OrganizationsService serviceWithPostClosurePeriod(Duration period, Consumer<String> accountPurge,
                                                              Predicate<String> purgedAccounts) {
        return serviceWithPostClosurePeriod(AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT), period,
                accountPurge, purgedAccounts);
    }

    private OrganizationsService serviceWithPostClosurePeriod(
            AccountAwareStorageBackend<OrganizationAccount> accounts, Duration period,
            Consumer<String> accountPurge, Predicate<String> purgedAccounts) {
        return new OrganizationsService(
                JacksonConfig.jsonMapper(),
                REGION_RESOLVER,
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                accounts,
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                true,
                null,
                AccountAccessRoleProvisioner.NOOP,
                accountPurge,
                purgedAccounts,
                period);
    }

    /** The (member account, role name, management account) triples a provisioner received. */
    private static final class RecordedProvisions implements AccountAccessRoleProvisioner {
        final List<String> calls = new ArrayList<>();

        @Override
        public void provision(String memberAccountId, String roleName, String managementAccountId) {
            calls.add(memberAccountId + "|" + roleName + "|" + managementAccountId);
        }
    }

    private OrganizationsService serviceWithProvisioner(RecordedProvisions provisioner) {
        return new OrganizationsService(
                JacksonConfig.jsonMapper(),
                REGION_RESOLVER,
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                true,
                null,
                provisioner);
    }

    @Test
    void createAccountProvisionsTheDefaultAccountAccessRole() {
        RecordedProvisions provisioner = new RecordedProvisions();
        OrganizationsService provisioning = serviceWithProvisioner(provisioner);
        provisioning.createOrganization(MANAGEMENT_ACCOUNT, "ALL");

        CreateAccountStatus status = provisioning.createAccount(
                MANAGEMENT_ACCOUNT, "dev@example.com", "Dev", null, null, false);

        assertEquals("SUCCEEDED", status.getState());
        assertEquals(List.of(status.getAccountId() + "|OrganizationAccountAccessRole|" + MANAGEMENT_ACCOUNT),
                provisioner.calls);
    }

    @Test
    void createAccountWithARoleNameProvisionsThatName() {
        RecordedProvisions provisioner = new RecordedProvisions();
        OrganizationsService provisioning = serviceWithProvisioner(provisioner);
        provisioning.createOrganization(MANAGEMENT_ACCOUNT, "ALL");

        CreateAccountStatus status = provisioning.createAccount(
                MANAGEMENT_ACCOUNT, "dev@example.com", "Dev", null, "CustomAccessRole", false);

        assertEquals(status.getAccountId() + "|CustomAccessRole|" + MANAGEMENT_ACCOUNT,
                provisioner.calls.get(0));
    }

    @Test
    void createAccountWithAnInvalidRoleNameIsRejected() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");

        for (String roleName : List.of("bad name", "", "x".repeat(65))) {
            AwsException error = assertThrows(AwsException.class, () -> service.createAccount(
                    MANAGEMENT_ACCOUNT, "dev@example.com", "Dev", null, roleName, false));
            assertEquals("InvalidInputException", error.getErrorCode());
            assertEquals("INVALID_PATTERN", error.getExtendedData().get("Reason"));
        }

        AwsException reserved = assertThrows(AwsException.class, () -> service.createAccount(
                MANAGEMENT_ACCOUNT, "dev@example.com", "Dev", null, "AWSServiceRoleForOrganizations", false));
        assertEquals("InvalidInputException", reserved.getErrorCode());
        assertEquals("INVALID_ROLE_NAME", reserved.getExtendedData().get("Reason"));
    }

    @Test
    void createAccountWithADuplicateEmailProvisionsNoRole() {
        RecordedProvisions provisioner = new RecordedProvisions();
        OrganizationsService provisioning = serviceWithProvisioner(provisioner);
        provisioning.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        provisioning.createAccount(MANAGEMENT_ACCOUNT, "dev@example.com", "Dev", null, null, false);
        int provisionedSoFar = provisioner.calls.size();

        CreateAccountStatus failed = provisioning.createAccount(
                MANAGEMENT_ACCOUNT, "dev@example.com", "Dev2", null, null, false);

        assertEquals("FAILED", failed.getState());
        assertEquals(provisionedSoFar, provisioner.calls.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"INSPECTOR_POLICY", "UPGRADE_ROLLOUT_POLICY", "BEDROCK_POLICY",
            "S3_POLICY", "NETWORK_SECURITY_DIRECTOR_POLICY", "GUARDDUTY_POLICY", "SECURITYHUB_CSPM_POLICY"})
    void managementPolicyTypesSupportTheExistingLifecycle(String type) {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String rootId = organization.getRoot().getId();
        AwsException disabled = assertThrows(AwsException.class, () -> service.createPolicy(
                MANAGEMENT_ACCOUNT, "{}", "description", "Policy", type, null));
        assertEquals("PolicyTypeNotEnabledException", disabled.getErrorCode());

        service.enablePolicyType(MANAGEMENT_ACCOUNT, rootId, type);
        OrganizationPolicy policy = service.createPolicy(MANAGEMENT_ACCOUNT, "{}", "description", "Policy", type, null);
        assertEquals(type, policy.getType());
        assertEquals(List.of(policy), service.listPolicies(MANAGEMENT_ACCOUNT, type));
        service.attachPolicy(MANAGEMENT_ACCOUNT, policy.getId(), rootId);
        assertEquals(List.of(policy), service.listPoliciesForTarget(MANAGEMENT_ACCOUNT, rootId, type));
        OrganizationsService.EffectivePolicy effective = service.describeEffectivePolicy(
                MANAGEMENT_ACCOUNT, type, MANAGEMENT_ACCOUNT);
        assertEquals(type, effective.policyType());
        assertEquals("{}", effective.policyContent());
        assertEquals(MANAGEMENT_ACCOUNT, effective.targetId());
        assertTrue(service.listAccountsWithInvalidEffectivePolicy(MANAGEMENT_ACCOUNT, type).isEmpty());
        service.detachPolicy(MANAGEMENT_ACCOUNT, policy.getId(), rootId);
        assertTrue(service.listPoliciesForTarget(MANAGEMENT_ACCOUNT, rootId, type).isEmpty());
        service.deletePolicy(MANAGEMENT_ACCOUNT, policy.getId());
        assertTrue(service.listPolicies(MANAGEMENT_ACCOUNT, type).isEmpty());
        service.disablePolicyType(MANAGEMENT_ACCOUNT, rootId, type);
        assertTrue(organization.getRoot().getPolicyTypes().stream().noneMatch(entry -> type.equals(entry.getType())));
    }

    @Test
    void guardDutyWithNoAttachedPolicyReportsTheMissingEffectivePolicy() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        AwsException missing = assertThrows(AwsException.class, () -> service.describeEffectivePolicy(
                MANAGEMENT_ACCOUNT, "GUARDDUTY_POLICY", MANAGEMENT_ACCOUNT));
        assertEquals("EffectivePolicyNotFoundException", missing.getErrorCode());
    }

    @Test
    void organizationsArnsTakeTheRequestsPartition() {
        OrganizationsService china = new OrganizationsService(
                JacksonConfig.jsonMapper(),
                new RegionResolver("cn-north-1", MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT));
        Organization organization = china.createOrganization(MANAGEMENT_ACCOUNT, "ALL");

        assertEquals("arn:aws-cn:organizations::" + MANAGEMENT_ACCOUNT + ":organization/" + organization.getId(),
                organization.getArn());
    }

    @Test
    void organizationsArnsCarryNoRegion() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");

        assertEquals("arn:aws:organizations::" + MANAGEMENT_ACCOUNT + ":organization/" + organization.getId(),
                organization.getArn());
        assertEquals("arn:aws:organizations::" + MANAGEMENT_ACCOUNT + ":root/" + organization.getId()
                + "/" + organization.getRoot().getId(), organization.getRoot().getArn());
    }

    /** botocore's example of ListPolicies answers the policy AWS manages, its ARN of no organization. */
    @Test
    void fullAwsAccessIsThePolicyAwsManages() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");

        OrganizationPolicy policy = service.describePolicy(MANAGEMENT_ACCOUNT, "p-FullAWSAccess");

        assertEquals(ManagedPolicyArns.FULL_AWS_ACCESS, policy.getArn());
        assertEquals("FullAWSAccess", policy.getName());
        assertEquals("Allows access to every operation", policy.getDescription());
        assertEquals("SERVICE_CONTROL_POLICY", policy.getType());
        assertTrue(policy.isAwsManaged());
        assertEquals("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"*\","
                + "\"Resource\":\"*\"}]}", policy.getContent());
    }

    /**
     * The guide: RCPFullAWSAccess "is automatically attached to the organization root, every OU, and every account in
     * your organization, when you enable resource control policies (RCPs)", as the API Reference's example of
     * ListPolicies answers it. No page prints its document, so it has no Content.
     */
    @Test
    void enablingResourceControlPoliciesAttachesRcpFullAwsAccessToEveryEntity() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String rootId = organization.getRoot().getId();
        String unit = service.createOrganizationalUnit(MANAGEMENT_ACCOUNT, rootId, "Unit", null).getId();
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();
        AwsException absent = assertThrows(AwsException.class,
                () -> service.describePolicy(MANAGEMENT_ACCOUNT, "p-RCPFullAWSAccess"));
        assertEquals("PolicyNotFoundException", absent.getErrorCode());

        service.enablePolicyType(MANAGEMENT_ACCOUNT, rootId, "RESOURCE_CONTROL_POLICY");
        OrganizationPolicy policy = service.describePolicy(MANAGEMENT_ACCOUNT, "p-RCPFullAWSAccess");
        assertEquals(ManagedPolicyArns.RCP_FULL_AWS_ACCESS, policy.getArn());
        assertEquals("RCPFullAWSAccess", policy.getName());
        assertEquals("Allows access to every resource", policy.getDescription());
        assertEquals("RESOURCE_CONTROL_POLICY", policy.getType());
        assertTrue(policy.isAwsManaged());
        assertNull(policy.getContent());
        assertEquals(Set.of(rootId, unit, MANAGEMENT_ACCOUNT, member), policy.getTargets());

        String laterUnit = service.createOrganizationalUnit(MANAGEMENT_ACCOUNT, unit, "Later", null).getId();
        String laterMember = service.createAccount(MANAGEMENT_ACCOUNT, "later@example.com", "Later", null, false)
                .getAccountId();
        assertEquals(Set.of(rootId, unit, MANAGEMENT_ACCOUNT, member, laterUnit, laterMember),
                service.describePolicy(MANAGEMENT_ACCOUNT, "p-RCPFullAWSAccess").getTargets());
        assertEquals(List.of("p-RCPFullAWSAccess"), service.listPoliciesForTarget(MANAGEMENT_ACCOUNT, laterMember,
                "RESOURCE_CONTROL_POLICY").stream().map(OrganizationPolicy::getId).toList());
    }

    /**
     * The guide: "You cannot detach this policy", which the API Reference's InvalidInputException reasons give as
     * NON_DETACHABLE_POLICY; and "You can't delete any AWS managed RCP such as the RCP named RCPFullAWSAccess."
     */
    @Test
    void rcpFullAwsAccessIsNeitherDetachedNorDeleted() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String rootId = organization.getRoot().getId();
        service.enablePolicyType(MANAGEMENT_ACCOUNT, rootId, "RESOURCE_CONTROL_POLICY");

        AwsException detached = assertThrows(AwsException.class,
                () -> service.detachPolicy(MANAGEMENT_ACCOUNT, "p-RCPFullAWSAccess", rootId));
        assertEquals("InvalidInputException", detached.getErrorCode());
        assertEquals("NON_DETACHABLE_POLICY", detached.getExtendedData().get("Reason"));
        AwsException deleted = assertThrows(AwsException.class,
                () -> service.deletePolicy(MANAGEMENT_ACCOUNT, "p-RCPFullAWSAccess"));
        assertEquals("ConstraintViolationException", deleted.getErrorCode());
        assertTrue(service.describePolicy(MANAGEMENT_ACCOUNT, "p-RCPFullAWSAccess").getTargets().contains(rootId));
    }

    /**
     * The guide: "When you disable a policy type, all policies of the specified type are automatically detached from
     * all entities in the organization root. The policies are not deleted", and "If you re-enable the SCP policy type
     * later, all entities in the organization root are initially attached to only the default FullAWSAccess SCP."
     */
    @Test
    void disablingAPolicyTypeDetachesItsPoliciesAndEnablingAttachesOnlyWhatAwsManages() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String rootId = organization.getRoot().getId();
        String unit = service.createOrganizationalUnit(MANAGEMENT_ACCOUNT, rootId, "Unit", null).getId();
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();
        service.enablePolicyType(MANAGEMENT_ACCOUNT, rootId, "SERVICE_CONTROL_POLICY");
        service.enablePolicyType(MANAGEMENT_ACCOUNT, rootId, "RESOURCE_CONTROL_POLICY");
        String own = service.createPolicy(MANAGEMENT_ACCOUNT, "{}", null, "Own", "SERVICE_CONTROL_POLICY", null)
                .getId();
        service.attachPolicy(MANAGEMENT_ACCOUNT, own, member);
        service.detachPolicy(MANAGEMENT_ACCOUNT, "p-FullAWSAccess", member);

        service.disablePolicyType(MANAGEMENT_ACCOUNT, rootId, "SERVICE_CONTROL_POLICY");
        service.disablePolicyType(MANAGEMENT_ACCOUNT, rootId, "RESOURCE_CONTROL_POLICY");
        assertTrue(service.describePolicy(MANAGEMENT_ACCOUNT, own).getTargets().isEmpty());
        assertTrue(service.describePolicy(MANAGEMENT_ACCOUNT, "p-FullAWSAccess").getTargets().isEmpty());
        assertTrue(service.describePolicy(MANAGEMENT_ACCOUNT, "p-RCPFullAWSAccess").getTargets().isEmpty());
        String whileDisabled = service.createAccount(MANAGEMENT_ACCOUNT, "off@example.com", "Off", null, false)
                .getAccountId();
        assertFalse(service.describePolicy(MANAGEMENT_ACCOUNT, "p-RCPFullAWSAccess").getTargets()
                .contains(whileDisabled));

        service.enablePolicyType(MANAGEMENT_ACCOUNT, rootId, "SERVICE_CONTROL_POLICY");
        Set<String> everyEntity = Set.of(rootId, unit, MANAGEMENT_ACCOUNT, member, whileDisabled);
        assertEquals(everyEntity, service.describePolicy(MANAGEMENT_ACCOUNT, "p-FullAWSAccess").getTargets());
        assertTrue(service.describePolicy(MANAGEMENT_ACCOUNT, own).getTargets().isEmpty());
        assertTrue(service.describePolicy(MANAGEMENT_ACCOUNT, "p-RCPFullAWSAccess").getTargets().isEmpty());
        service.enablePolicyType(MANAGEMENT_ACCOUNT, rootId, "RESOURCE_CONTROL_POLICY");
        assertEquals(everyEntity, service.describePolicy(MANAGEMENT_ACCOUNT, "p-RCPFullAWSAccess").getTargets());
    }

    /**
     * The ARN of a policy AWS manages names no organization, so the caller's governs a request on it: with its
     * delegation policy, or with none, which still names the management account.
     */
    @Test
    void theCallersOrganizationGovernsThePolicyAwsManages() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "dev@example.com", "Dev", Map.of(), false)
                .getAccountId();
        ResourcePolicyProvider ofMember = policiesAskedBy(member);

        assertEquals(List.of(new ResourcePolicy(null, MANAGEMENT_ACCOUNT)),
                ofMember.getResourcePolicies("organizations", ManagedPolicyArns.FULL_AWS_ACCESS));

        String delegation = "{\"Version\":\"2012-10-17\"}";
        service.putResourcePolicy(MANAGEMENT_ACCOUNT, delegation, null);
        assertEquals(List.of(new ResourcePolicy(delegation, MANAGEMENT_ACCOUNT)),
                ofMember.getResourcePolicies("organizations", ManagedPolicyArns.FULL_AWS_ACCESS));
        assertEquals(List.of(), ofMember.getResourcePolicies("organizations", ManagedPolicyArns.FULL_AWS_ACCESS + "2"));
        assertEquals(List.of(), ofMember.getResourcePolicies("s3", "arn:aws:s3:::bucket"));
        assertEquals(List.of(),
                policiesAskedBy(OUTSIDER_ACCOUNT).getResourcePolicies("organizations", ManagedPolicyArns.FULL_AWS_ACCESS));
    }

    /** TagResource takes a policy of any type; the tags of one AWS manages are those the caller's organization gave. */
    @Test
    void thePolicyAwsManagesHasTheTagsOfTheCallersOrganization() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "dev@example.com", "Dev", Map.of(), false)
                .getAccountId();
        service.createOrganization(OUTSIDER_ACCOUNT, "ALL");
        service.tagResource(MANAGEMENT_ACCOUNT, "p-FullAWSAccess", Map.of("team", "sec"));

        assertEquals(Map.of("team", "sec"), tagsAskedBy(MANAGEMENT_ACCOUNT, ManagedPolicyArns.FULL_AWS_ACCESS));
        assertEquals(Map.of("team", "sec"), tagsAskedBy(member, ManagedPolicyArns.FULL_AWS_ACCESS));
        assertEquals(Map.of(), tagsAskedBy(OUTSIDER_ACCOUNT, ManagedPolicyArns.FULL_AWS_ACCESS));
        assertEquals(Map.of(), tagsAskedBy(MANAGEMENT_ACCOUNT, ManagedPolicyArns.FULL_AWS_ACCESS + "2"));
    }

    private Map<String, String> tagsAskedBy(String account, String arn) {
        return new OrganizationsStoredResourceArns(service, new RegionResolver("us-east-1", account)).storedTags(arn);
    }

    private ResourcePolicyProvider policiesAskedBy(String account) {
        return new OrganizationsResourcePolicyProvider(service, new RegionResolver("us-east-1", account));
    }

    @Test
    void fullAwsAccessIsAttachedToEveryNewTargetAndCannotBeDetachedAlone() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String rootId = organization.getRoot().getId();
        OrganizationalUnit unit = service.createOrganizationalUnit(MANAGEMENT_ACCOUNT, rootId, "Unit", null);

        List<OrganizationPolicy> attached = service.listPoliciesForTarget(
                MANAGEMENT_ACCOUNT, unit.getId(), "SERVICE_CONTROL_POLICY");
        assertEquals(1, attached.size());
        assertEquals("p-FullAWSAccess", attached.get(0).getId());

        AwsException error = assertThrows(AwsException.class, () -> service.detachPolicy(
                MANAGEMENT_ACCOUNT, "p-FullAWSAccess", unit.getId()));
        assertEquals("ConstraintViolationException", error.getErrorCode());
    }

    @Test
    void effectivePolicyMergesDownTheChainWithTheClosestAncestorWinning() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String rootId = organization.getRoot().getId();
        service.enablePolicyType(MANAGEMENT_ACCOUNT, rootId, "TAG_POLICY");

        OrganizationalUnit unit = service.createOrganizationalUnit(MANAGEMENT_ACCOUNT, rootId, "Unit", null);
        String accountId =
                service.createAccount(MANAGEMENT_ACCOUNT, "dev@example.com", "Dev", null, false).getAccountId();
        service.moveAccount(MANAGEMENT_ACCOUNT, accountId, rootId, unit.getId());

        OrganizationPolicy rootPolicy = service.createPolicy(MANAGEMENT_ACCOUNT,
                "{\"tags\":{\"cost\":{\"tag_key\":{\"@@assign\":\"from-root\"}},"
                        + "\"owner\":{\"tag_key\":{\"@@assign\":\"platform\"}}}}",
                null, "RootTags", "TAG_POLICY", null);
        OrganizationPolicy unitPolicy = service.createPolicy(MANAGEMENT_ACCOUNT,
                "{\"tags\":{\"cost\":{\"tag_key\":{\"@@assign\":\"from-ou\"}}}}",
                null, "UnitTags", "TAG_POLICY", null);
        service.attachPolicy(MANAGEMENT_ACCOUNT, rootPolicy.getId(), rootId);
        service.attachPolicy(MANAGEMENT_ACCOUNT, unitPolicy.getId(), unit.getId());

        OrganizationsService.EffectivePolicy effective =
                service.describeEffectivePolicy(MANAGEMENT_ACCOUNT, "TAG_POLICY", accountId);

        assertEquals(accountId, effective.targetId());
        assertEquals("{\"tags\":{\"cost\":{\"tag_key\":\"from-ou\"},\"owner\":{\"tag_key\":\"platform\"}}}",
                effective.policyContent());
    }

    @Test
    void thePolicyAttachedFirstAssignsUntilItIsAttachedAgain() {
        String rootId = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL").getRoot().getId();
        service.enablePolicyType(MANAGEMENT_ACCOUNT, rootId, "TAG_POLICY");
        List<String> ids = new ArrayList<>();
        for (String name : List.of("one", "two", "three")) {
            String id = service.createPolicy(MANAGEMENT_ACCOUNT, "{\"tags\":{\"cost\":{\"tag_key\":{\"@@assign\":\""
                    + name + "\"}}}}", null, name, "TAG_POLICY", null).getId();
            service.attachPolicy(MANAGEMENT_ACCOUNT, id, rootId);
            ids.add(id);
        }

        for (String first : List.of("one", "two", "three", "one")) {
            assertEquals("{\"tags\":{\"cost\":{\"tag_key\":\"" + first + "\"}}}", service.describeEffectivePolicy(
                    MANAGEMENT_ACCOUNT, "TAG_POLICY", rootId).policyContent());
            String id = ids.removeFirst();
            service.detachPolicy(MANAGEMENT_ACCOUNT, id, rootId);
            service.attachPolicy(MANAGEMENT_ACCOUNT, id, rootId);
            ids.add(id);
        }
    }

    @Test
    void organizationPathsRunFromTheOrganizationDownToTheResourceItself() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String rootId = organization.getRoot().getId();
        OrganizationalUnit parent =
                service.createOrganizationalUnit(MANAGEMENT_ACCOUNT, rootId, "Parent", null);
        OrganizationalUnit child =
                service.createOrganizationalUnit(MANAGEMENT_ACCOUNT, parent.getId(), "Child", null);
        String accountId =
                service.createAccount(MANAGEMENT_ACCOUNT, "dev@example.com", "Dev", null, false).getAccountId();
        service.moveAccount(MANAGEMENT_ACCOUNT, accountId, rootId, child.getId());

        String root = organization.getId() + "/" + rootId + "/";
        assertEquals(root, service.organizationPath(MANAGEMENT_ACCOUNT, rootId));
        assertEquals(root + parent.getId() + "/",
                service.organizationPath(MANAGEMENT_ACCOUNT, parent.getId()));
        assertEquals(root + parent.getId() + "/" + child.getId() + "/",
                service.organizationPath(MANAGEMENT_ACCOUNT, child.getId()));

        // An account's path names every OU above it and ends with the account, the way ListAccounts
        // reports Paths — and it tracks the move rather than the parent the account was created in.
        String accountPath = root + parent.getId() + "/" + child.getId() + "/" + accountId + "/";
        assertEquals(accountPath, service.organizationPath(MANAGEMENT_ACCOUNT, accountId));
        // The Path shape AWS publishes for the Organizations API and the registry schemas.
        assertTrue(accountPath.matches(
                        "^(o-[a-z0-9]{10,32}/r-[0-9a-z]{4,32}(/ou-[0-9a-z]{4,32}-[a-z0-9]{8,32})*(/\\d{12})*)/"),
                accountPath);
    }

    @Test
    void effectivePolicyRejectsAccessControlPolicyTypes() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");

        AwsException error = assertThrows(AwsException.class, () -> service.describeEffectivePolicy(
                MANAGEMENT_ACCOUNT, "SERVICE_CONTROL_POLICY", organization.getRoot().getId()));
        assertEquals("InvalidInputException", error.getErrorCode());
    }

    @Test
    void anExpiredHandshakeReportsExpiredAndCannotBeAccepted() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        Handshake handshake = service.inviteAccountToOrganization(
                MANAGEMENT_ACCOUNT, OUTSIDER_ACCOUNT, "ACCOUNT", null, null);

        handshake.setExpirationTimestamp(Instant.now().minus(1, ChronoUnit.DAYS));
        handshakes.putForAccount(MANAGEMENT_ACCOUNT, handshake.getId(), handshake);

        assertEquals("EXPIRED", service.describeHandshake(MANAGEMENT_ACCOUNT, handshake.getId()).getState());

        AwsException error = assertThrows(AwsException.class,
                () -> service.acceptHandshake(OUTSIDER_ACCOUNT, handshake.getId()));
        assertEquals("InvalidHandshakeTransitionException", error.getErrorCode());
    }

    @Test
    void acceptingAnInvitationJoinsTheOrganizationAsAnInvitedMember() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        Handshake handshake = service.inviteAccountToOrganization(
                MANAGEMENT_ACCOUNT, OUTSIDER_ACCOUNT, "ACCOUNT", null, null);

        Handshake accepted = service.acceptHandshake(OUTSIDER_ACCOUNT, handshake.getId());
        assertEquals("ACCEPTED", accepted.getState());

        OrganizationAccount joined = service.describeAccount(OUTSIDER_ACCOUNT, OUTSIDER_ACCOUNT);
        assertEquals("INVITED", joined.getJoinedMethod());
        assertEquals(organization.getRoot().getId(), joined.getParentId());
        assertEquals(organization.getId(), service.describeOrganization(OUTSIDER_ACCOUNT).getId());
    }

    @Test
    void acceptingAnInvitationAttachesItsTagsToTheAccount() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        Handshake handshake = service.inviteAccountToOrganization(
                MANAGEMENT_ACCOUNT, OUTSIDER_ACCOUNT, "ACCOUNT", null, Map.of("team", "red"));

        service.acceptHandshake(OUTSIDER_ACCOUNT, handshake.getId());

        assertEquals(Map.of("team", "red"), service.listTagsForResource(MANAGEMENT_ACCOUNT, OUTSIDER_ACCOUNT));
    }

    @Test
    void anInvalidTagFailsTheWholeInvitation() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");

        AwsException error = assertThrows(AwsException.class, () -> service.inviteAccountToOrganization(
                MANAGEMENT_ACCOUNT, OUTSIDER_ACCOUNT, "ACCOUNT", null, Map.of("", "red")));
        assertEquals("InvalidInputException", error.getErrorCode());
        assertTrue(service.listHandshakesForOrganization(MANAGEMENT_ACCOUNT, null, null).isEmpty());
    }

    @Test
    void memberAccountsCannotPerformManagementActions() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        Handshake handshake = service.inviteAccountToOrganization(
                MANAGEMENT_ACCOUNT, OUTSIDER_ACCOUNT, "ACCOUNT", null, null);
        service.acceptHandshake(OUTSIDER_ACCOUNT, handshake.getId());

        AwsException error = assertThrows(AwsException.class, () -> service.createOrganizationalUnit(
                OUTSIDER_ACCOUNT, organization.getRoot().getId(), "Unit", null));
        assertEquals("AccessDeniedException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void tagsRoundTripAcrossEveryTaggableResourceType() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String rootId = organization.getRoot().getId();
        OrganizationalUnit unit = service.createOrganizationalUnit(MANAGEMENT_ACCOUNT, rootId, "Unit", null);
        service.enablePolicyType(MANAGEMENT_ACCOUNT, rootId, "SERVICE_CONTROL_POLICY");
        OrganizationPolicy policy = service.createPolicy(MANAGEMENT_ACCOUNT, "{}", null, "Policy",
                "SERVICE_CONTROL_POLICY", null);
        String resourcePolicyId = service.putResourcePolicy(MANAGEMENT_ACCOUNT, "{}", null).id();

        for (String resourceId : List.of(rootId, unit.getId(), policy.getId(), MANAGEMENT_ACCOUNT, resourcePolicyId)) {
            service.tagResource(MANAGEMENT_ACCOUNT, resourceId, Map.of("env", "test"));
            assertEquals(Map.of("env", "test"), service.listTagsForResource(MANAGEMENT_ACCOUNT, resourceId));
            service.untagResource(MANAGEMENT_ACCOUNT, resourceId, List.of("env"));
            assertTrue(service.listTagsForResource(MANAGEMENT_ACCOUNT, resourceId).isEmpty());
        }
    }

    /** The delegation policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
    @Test
    void theDelegationPolicyKeepsItsPrincipalsByUniqueId(@TempDir Path dir) {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        service.useIamService(fixture.iam());
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String policy = KeptPrincipalFixture.policy("organizations:DescribeOrganization", "*");
        OrganizationsService.ResourcePolicyView put = service.putResourcePolicy(MANAGEMENT_ACCOUNT, policy, null);
        assertEquals(policy, put.content());

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, service.describeResourcePolicy(MANAGEMENT_ACCOUNT).content());
        assertEquals(Optional.of(kept), service.storedResourcePolicy(put.arn()));
    }

    @Test
    void putResourcePolicyWithoutTagsCreatesAnUntaggedPolicy() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String policyId = service.putResourcePolicy(MANAGEMENT_ACCOUNT, "{\"Version\":\"2012-10-17\"}", null).id();

        assertTrue(service.listTagsForResource(MANAGEMENT_ACCOUNT, policyId).isEmpty());
    }

    @Test
    void putResourcePolicyRefusesTagsForAnExistingPolicyAndChangesNothing() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String content = "{\"Version\":\"2012-10-17\"}";
        service.putResourcePolicy(MANAGEMENT_ACCOUNT, content, Map.of("env", "test"));

        AwsException error = assertThrows(AwsException.class, () -> service.putResourcePolicy(
                MANAGEMENT_ACCOUNT, "{\"Statement\":[]}", Map.of("env", "prod")));
        assertEquals("InvalidInputException", error.getErrorCode());

        OrganizationsService.ResourcePolicyView policy = service.describeResourcePolicy(MANAGEMENT_ACCOUNT);
        assertEquals(content, policy.content());
        assertEquals(Map.of("env", "test"), policy.tags());
    }

    @Test
    void putResourcePolicyWithoutTagsUpdatesAnExistingPolicyAndKeepsItsTags() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String policyId = service.putResourcePolicy(MANAGEMENT_ACCOUNT, "{\"Version\":\"2012-10-17\"}",
                Map.of("env", "test")).id();
        String updated = "{\"Statement\":[]}";

        OrganizationsService.ResourcePolicyView policy = service.putResourcePolicy(MANAGEMENT_ACCOUNT, updated, null);
        assertEquals(policyId, policy.id());
        assertEquals(updated, policy.content());
        assertEquals(Map.of("env", "test"), policy.tags());

        // An empty Tags list has no tags to apply, so it is not refused either.
        assertEquals(Map.of("env", "test"), service.putResourcePolicy(MANAGEMENT_ACCOUNT, updated, Map.of()).tags());
    }

    @Test
    void putResourcePolicyTagsAreListedThroughItsId() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String policyId = service.putResourcePolicy(MANAGEMENT_ACCOUNT, "{\"Version\":\"2012-10-17\"}",
                Map.of("env", "test")).id();

        assertEquals(Map.of("env", "test"), service.listTagsForResource(MANAGEMENT_ACCOUNT, policyId));
    }

    @Test
    void anUnknownResourcePolicyIdIsNotATagTarget() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        service.putResourcePolicy(MANAGEMENT_ACCOUNT, "{\"Version\":\"2012-10-17\"}", null);

        AwsException error = assertThrows(AwsException.class, () -> service.tagResource(
                MANAGEMENT_ACCOUNT, "rp-doesnotexist", Map.of("env", "test")));
        assertEquals("TargetNotFoundException", error.getErrorCode());
    }

    @Test
    void anAccountOutsideAnyOrganizationGetsNotInUse() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.describeOrganization(OUTSIDER_ACCOUNT));
        assertEquals("AWSOrganizationsNotInUseException", error.getErrorCode());
    }

    @Test
    void controlTowerGuardrailsReconcileRegisteredAndSecurityOusIdempotently() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String rootId = organization.getRoot().getId();
        String registered = service.createOrganizationalUnit(MANAGEMENT_ACCOUNT, rootId, "Infrastructure", null).getId();
        String security = service.createOrganizationalUnit(MANAGEMENT_ACCOUNT, rootId, "Security", null).getId();
        String unrelated = service.createOrganizationalUnit(MANAGEMENT_ACCOUNT, rootId, "Suspended", null).getId();

        service.ensureControlTowerGuardrails(MANAGEMENT_ACCOUNT, Set.of(registered));
        service.ensureControlTowerGuardrails(MANAGEMENT_ACCOUNT, Set.of(registered));

        OrganizationPolicy guardrail =
                service.describePolicy(MANAGEMENT_ACCOUNT, OrganizationsService.CONTROL_TOWER_GUARDRAIL_ID);
        assertEquals(OrganizationsService.CONTROL_TOWER_GUARDRAIL_NAME, guardrail.getName());
        assertFalse(guardrail.isAwsManaged());
        assertTrue(guardrail.getTargets().containsAll(Set.of(registered, security)));
        assertFalse(guardrail.getTargets().contains(unrelated));
        assertTrue(service.listPoliciesForTarget(MANAGEMENT_ACCOUNT, registered, "SERVICE_CONTROL_POLICY")
                .stream().anyMatch(policy -> policy.getName().startsWith("aws-guardrails-")));
        assertTrue(service.listPoliciesForTarget(MANAGEMENT_ACCOUNT, security, "SERVICE_CONTROL_POLICY")
                .stream().anyMatch(policy -> policy.getName().startsWith("aws-guardrails-")));
        assertFalse(service.listPoliciesForTarget(MANAGEMENT_ACCOUNT, unrelated, "SERVICE_CONTROL_POLICY")
                .stream().anyMatch(policy -> policy.getName().startsWith("aws-guardrails-")));
    }

    // ──────────────────────────── effective SCP levels ────────────────────────────

    private static final String DENY_S3 =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
                    + "\"Action\":\"s3:*\",\"Resource\":\"*\"}]}";

    @Test
    void effectiveScpLevelsWalkRootOuAccountChain() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String rootId = organization.getRoot().getId();
        String ouId = service.createOrganizationalUnit(MANAGEMENT_ACCOUNT, rootId, "workloads", null).getId();
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();
        service.moveAccount(MANAGEMENT_ACCOUNT, member, rootId, ouId);
        service.enablePolicyType(MANAGEMENT_ACCOUNT, rootId, "SERVICE_CONTROL_POLICY");

        // FullAWSAccess sits on root, OU, and account: three levels.
        List<List<String>> levels = service.effectiveScpLevels(member);
        assertEquals(3, levels.size());
        assertTrue(levels.get(0).get(0).contains("\"Allow\""));

        // A deny-s3 SCP attached to the OU shows up on the middle level.
        String policyId = service.createPolicy(MANAGEMENT_ACCOUNT, DENY_S3, null,
                "deny-s3", "SERVICE_CONTROL_POLICY", null).getId();
        service.attachPolicy(MANAGEMENT_ACCOUNT, policyId, ouId);
        levels = service.effectiveScpLevels(member);
        assertEquals(2, levels.get(1).size());
    }

    @Test
    void theManagementAccountIsExemptFromScps() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        service.enablePolicyType(MANAGEMENT_ACCOUNT, organization.getRoot().getId(), "SERVICE_CONTROL_POLICY");
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();

        // The member is under the same root and does get a ceiling, so the exemption is what
        // separates the two — not an organization-wide absence of SCPs.
        assertNotNull(service.effectiveScpLevels(member));
        assertNull(service.effectiveScpLevels(MANAGEMENT_ACCOUNT));
    }

    @Test
    void anAccountOutsideAnyOrganizationHasNoScpCeiling() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        assertNull(service.effectiveScpLevels(OUTSIDER_ACCOUNT));
    }

    @Test
    void scpsBindOnlyWhileTheirPolicyTypeIsEnabledOnTheRoot() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();
        // A new root has no policy types enabled, so there is no ceiling until SCPs are turned on.
        assertNull(service.effectiveScpLevels(member));

        service.enablePolicyType(MANAGEMENT_ACCOUNT, organization.getRoot().getId(), "SERVICE_CONTROL_POLICY");
        assertNotNull(service.effectiveScpLevels(member));

        service.disablePolicyType(MANAGEMENT_ACCOUNT, organization.getRoot().getId(), "SERVICE_CONTROL_POLICY");
        assertNull(service.effectiveScpLevels(member));
    }

    @Test
    void effectiveScpLevelsAreNullWhenEnforcementDisabled() {
        OrganizationsService disabled = new OrganizationsService(
                JacksonConfig.jsonMapper(),
                REGION_RESOLVER,
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                false);
        disabled.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String member = disabled.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();
        assertNull(disabled.effectiveScpLevels(member));
    }

    @Test
    void managementAccountEmailDefaultsToSynthesizedAddress() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");

        assertEquals("master@" + MANAGEMENT_ACCOUNT + ".example.com", organization.getMasterAccountEmail());
    }

    @Test
    void managementAccountEmailOverrideIsUsedForOrganizationAndAccount() {
        OrganizationsService configured = new OrganizationsService(
                JacksonConfig.jsonMapper(),
                REGION_RESOLVER,
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                true,
                "root@corp.example");
        Organization organization = configured.createOrganization(MANAGEMENT_ACCOUNT, "ALL");

        assertEquals("root@corp.example", organization.getMasterAccountEmail());
        assertEquals("root@corp.example",
                configured.describeAccount(MANAGEMENT_ACCOUNT, MANAGEMENT_ACCOUNT).getEmail());
        assertEquals("root@corp.example",
                configured.describeOrganization(MANAGEMENT_ACCOUNT).getMasterAccountEmail());
    }

    @Test
    void malformedManagementAccountEmailOverrideIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new OrganizationsService(
                JacksonConfig.jsonMapper(),
                REGION_RESOLVER,
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                true,
                "not-an-email"));
    }

    /** A handshake enabling all features is received by each member of its organization, and by no other account. */
    @Test
    void aHandshakeEnablingAllFeaturesIsReceivedByEachMember() {
        service.createOrganization(MANAGEMENT_ACCOUNT, "CONSOLIDATED_BILLING");
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "member@example.com", "Member", null, false)
                .getAccountId();
        Handshake handshake = service.enableAllFeatures(MANAGEMENT_ACCOUNT);

        assertEquals(Optional.of(handshake.getArn()), service.findHandshakeArn(member, handshake.getId()));
        assertTrue(service.handshakeSentTo(handshake.getArn(), member));
        assertEquals(Optional.empty(), service.findHandshakeArn(OUTSIDER_ACCOUNT, handshake.getId()));
        assertFalse(service.handshakeSentTo(handshake.getArn(), OUTSIDER_ACCOUNT));
    }

    /**
     * IAM finds an account, OU, root or policy a request names by its id alone in the caller's organization, for a
     * member as for the management account, and a handshake where the caller is one of its two parties, which its
     * invitee acts on in the management account; and reads the tags of the resource a whole ARN names, in the
     * management account and organization that ARN names.
     */
    @Test
    void iamFindsAResourceByItsIdInTheCallersOrganizationAndReadsTheTagsOfItsWholeArn() {
        Organization organization = service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String rootId = organization.getRoot().getId();
        String rootArn = organization.getRoot().getArn();
        OrganizationalUnit unit =
                service.createOrganizationalUnit(MANAGEMENT_ACCOUNT, rootId, "Unit", Map.of("team", "data"));
        service.enablePolicyType(MANAGEMENT_ACCOUNT, rootId, "SERVICE_CONTROL_POLICY");
        OrganizationPolicy policy = service.createPolicy(MANAGEMENT_ACCOUNT, "{}", null, "Policy",
                "SERVICE_CONTROL_POLICY", Map.of("team", "ops"));
        String member = service.createAccount(MANAGEMENT_ACCOUNT, "dev@example.com", "Dev", Map.of("team", "dev"),
                false).getAccountId();
        String accountArn = service.describeAccount(MANAGEMENT_ACCOUNT, member).getArn();
        Handshake handshake = service.inviteAccountToOrganization(
                MANAGEMENT_ACCOUNT, OUTSIDER_ACCOUNT, "ACCOUNT", null, null);

        assertEquals(Optional.of(accountArn), service.findAccountArn(MANAGEMENT_ACCOUNT, member));
        assertEquals(Optional.of(accountArn), service.findAccountArn(member, member));
        assertEquals(Optional.of(unit.getArn()), service.findOrganizationalUnitArn(member, unit.getId()));
        assertEquals(Optional.of(rootArn), service.findRootArn(MANAGEMENT_ACCOUNT, rootId));
        assertEquals(Optional.of(policy.getArn()), service.findPolicyArn(MANAGEMENT_ACCOUNT, policy.getId()));
        assertEquals(Optional.of(service.describePolicy(MANAGEMENT_ACCOUNT, "p-FullAWSAccess").getArn()),
                service.findPolicyArn(member, "p-FullAWSAccess"));
        assertEquals(Optional.of(handshake.getArn()), service.findHandshakeArn(MANAGEMENT_ACCOUNT, handshake.getId()));
        assertEquals(Optional.of(handshake.getArn()), service.findHandshakeArn(OUTSIDER_ACCOUNT, handshake.getId()));
        // A caller in no organization, an id naming nothing, or a handshake the caller is no party to, finds none.
        assertEquals(Optional.empty(), service.findAccountArn(OUTSIDER_ACCOUNT, member));
        assertEquals(Optional.empty(), service.findOrganizationalUnitArn(OUTSIDER_ACCOUNT, unit.getId()));
        assertEquals(Optional.empty(), service.findRootArn(MANAGEMENT_ACCOUNT, "r-zzzz"));
        assertEquals(Optional.empty(), service.findPolicyArn(MANAGEMENT_ACCOUNT, "p-missing1"));
        assertEquals(Optional.empty(), service.findHandshakeArn(member, handshake.getId()));
        // The invitee acts on the handshake in the management account; anyone else, or another ARN, does not.
        assertTrue(service.handshakeSentTo(handshake.getArn(), OUTSIDER_ACCOUNT));
        assertFalse(service.handshakeSentTo(handshake.getArn(), member));
        assertFalse(service.handshakeSentTo(handshake.getArn().replace(organization.getId(), "o-zzzzzzzzzz"),
                OUTSIDER_ACCOUNT));
        assertFalse(service.handshakeSentTo(accountArn, OUTSIDER_ACCOUNT));
        // An invitation by email naming no account yet is received by any account, which may claim it.
        Handshake byEmail = service.inviteAccountToOrganization(
                MANAGEMENT_ACCOUNT, "claim@example.com", "EMAIL", null, null);
        assertEquals(Optional.of(byEmail.getArn()), service.findHandshakeArn(OUTSIDER_ACCOUNT, byEmail.getId()));
        assertTrue(service.handshakeSentTo(byEmail.getArn(), OUTSIDER_ACCOUNT));

        assertEquals(Map.of("team", "data"), service.storedTags(MANAGEMENT_ACCOUNT, unit.getArn()));
        assertEquals(Map.of("team", "ops"), service.storedTags(MANAGEMENT_ACCOUNT, policy.getArn()));
        assertEquals(Map.of("team", "dev"), service.storedTags(MANAGEMENT_ACCOUNT, accountArn));
        assertEquals(Map.of(), service.storedTags(MANAGEMENT_ACCOUNT, rootArn));
        String resourcePolicy = service.putResourcePolicy(MANAGEMENT_ACCOUNT, "{\"Version\":\"2012-10-17\","
                + "\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + member + "\"},"
                + "\"Action\":\"organizations:DescribeOrganization\",\"Resource\":\"*\"}]}",
                Map.of("team", "sec")).arn();
        assertEquals(Map.of("team", "sec"), service.storedTags(MANAGEMENT_ACCOUNT, resourcePolicy));
        assertEquals(Map.of(), service.storedTags(MANAGEMENT_ACCOUNT, resourcePolicy.replace("/rp-", "/rp-0")));
        service.tagResource(MANAGEMENT_ACCOUNT, rootId, Map.of("level", "top"));
        assertEquals(Map.of("level", "top"), service.storedTags(MANAGEMENT_ACCOUNT, rootArn));
        // Another management account, organization, kind or service names none.
        assertEquals(Map.of(), service.storedTags(MANAGEMENT_ACCOUNT, accountArn.replace(":" + MANAGEMENT_ACCOUNT + ":",
                ":" + OUTSIDER_ACCOUNT + ":")));
        assertEquals(Map.of(), service.storedTags(MANAGEMENT_ACCOUNT, accountArn.replace(organization.getId(), "o-zzzzzzzzzz")));
        assertEquals(Map.of(), service.storedTags(MANAGEMENT_ACCOUNT, accountArn.replace(":account/", ":ou/")));
        assertEquals(Map.of(), service.storedTags(MANAGEMENT_ACCOUNT, "arn:aws:iam::" + MANAGEMENT_ACCOUNT + ":user/dev"));
    }
}
