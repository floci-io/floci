package io.floci.aws.services.macie2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.macie2.model.MacieMember;
import io.floci.aws.services.macie2.model.MacieState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class MacieServiceTest {
    private static final String REGION = "us-east-1";
    private static final String MANAGEMENT_ACCOUNT = "222222222222";
    private static final String ADMIN_ACCOUNT = "111111111111";

    private MacieService service;

    @BeforeEach
    void setUp() {
        service = new MacieService(
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT), mock(IamService.class));
    }

    @Test
    void enablingMacieCreatesItsServiceLinkedRole() {
        IamService iamService = mock(IamService.class);
        MacieService macie = new MacieService(AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT), iamService);
        macie.enableMacie(REGION);
        verify(iamService).ensureServiceLinkedRole("macie.amazonaws.com", null, null);

        assertThrows(AwsException.class, () -> macie.enableMacie(REGION));
        verifyNoMoreInteractions(iamService);
    }

    @Test
    void designatingAnAdministratorMakesTheRoleOfTheMacieItEnables() {
        IamService iamService = mock(IamService.class);
        MacieService macie = new MacieService(AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT), iamService);
        macie.enableOrganizationAdminAccount(REGION, ADMIN_ACCOUNT);
        verify(iamService).ensureServiceLinkedRole("macie.amazonaws.com", null, null);
    }

    @Test
    void aDesignationThatCannotMakeTheRoleSavesNothing() {
        IamService iamService = mock(IamService.class);
        when(iamService.ensureServiceLinkedRole("macie.amazonaws.com", null, null))
                .thenThrow(new AwsException("InvalidInput", "refused", 400));
        MacieService macie = new MacieService(AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT),
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT), iamService);

        assertThrows(AwsException.class, () -> macie.enableOrganizationAdminAccount(REGION, ADMIN_ACCOUNT));

        assertNull(macie.state(REGION).getAdminAccountId());
    }

    @Test
    void delegationEnablesMacieForAdministratorAccount() {
        service.enableOrganizationAdminAccount(REGION, ADMIN_ACCOUNT);

        MacieState delegated = service.requireAdministratorSession(REGION, ADMIN_ACCOUNT);
        assertTrue(delegated.isEnabled());
        assertEquals(ADMIN_ACCOUNT, delegated.getAdminAccountId());
    }

    @Test
    void managementAccountCannotUpdateAdministratorConfiguration() {
        service.enableOrganizationAdminAccount(REGION, ADMIN_ACCOUNT);
        service.enableMacie(REGION);

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateOrganizationConfiguration(REGION, MANAGEMENT_ACCOUNT, true));
        assertEquals("AccessDeniedException", error.getErrorCode());
    }

    @Test
    void delegatedAdministratorCanUpdateConfiguration() {
        service.enableOrganizationAdminAccount(REGION, ADMIN_ACCOUNT);

        service.updateOrganizationConfiguration(REGION, ADMIN_ACCOUNT, true);

        assertTrue(service.requireAdministratorSession(REGION, ADMIN_ACCOUNT).isAutoEnable());
    }

    @Test
    void conflictingAdministratorDesignationIsRejected() {
        service.enableOrganizationAdminAccount(REGION, ADMIN_ACCOUNT);

        AwsException error = assertThrows(AwsException.class,
                () -> service.enableOrganizationAdminAccount(REGION, "333333333333"));
        assertEquals("ConflictException", error.getErrorCode());
    }


    @Test
    void delegatedAdministratorCreatesEnabledMember() {
        service.enableOrganizationAdminAccount(REGION, ADMIN_ACCOUNT);

        MacieMember member = service.createMember(
                REGION, ADMIN_ACCOUNT, "333333333333", "member@example.com", Map.of("team", "security"));

        assertEquals("Enabled", member.relationshipStatus());
        assertEquals("arn:aws:macie2:us-east-1:111111111111:member/333333333333", member.arn());
        assertEquals("security", member.tags().get("team"));
        List<MacieMember> members = service.listMembers(REGION, ADMIN_ACCOUNT, null, null, null).items();
        assertEquals(1, members.size());
        assertEquals("333333333333", members.getFirst().accountId());
    }

    /**
     * The tags a member was created with are what IAM reads by its ARN, for the administrator account that holds it;
     * an ARN of another account, Region or kind, or of an account it holds no member for, has none.
     */
    @Test
    void storedTagsReadTheMemberTheArnNames() {
        service.enableOrganizationAdminAccount(REGION, ADMIN_ACCOUNT);
        String arn = service.createMember(REGION, ADMIN_ACCOUNT, "333333333333", "member@example.com",
                Map.of("team", "blue")).arn();
        MacieStoredResourceArns stored = new MacieStoredResourceArns(service, new RegionResolver(REGION, ADMIN_ACCOUNT));

        assertEquals(Map.of("team", "blue"), stored.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(arn, MANAGEMENT_ACCOUNT));
        assertEquals(Map.of(), stored.storedTags(arn.replace(REGION, "eu-west-1")));
        assertEquals(Map.of(), stored.storedTags(arn.replace("arn:aws:", "arn:aws-cn:")));
        assertEquals(Map.of(), stored.storedTags(arn.replace("333333333333", "444444444444")));
        assertEquals(Map.of(), stored.storedTags(arn.replace(":member/", ":allow-list/")));
        assertEquals(Map.of(), stored.storedTags("333333333333"));
    }

    @Test
    void standaloneAdministratorCreatesAssociationExcludedFromDefaultMemberList() {
        service.enableMacie(REGION);

        service.createMember(
                REGION, MANAGEMENT_ACCOUNT, "333333333333", "member@example.com", Map.of());

        assertTrue(service.listMembers(REGION, MANAGEMENT_ACCOUNT, null, null, null).items().isEmpty());
        List<MacieMember> all = service.listMembers(
                REGION, MANAGEMENT_ACCOUNT, null, null, "false").items();
        assertEquals(1, all.size());
        assertEquals("Created", all.getFirst().relationshipStatus());
    }

    @Test
    void duplicateMemberAssociationIsConflict() {
        service.enableOrganizationAdminAccount(REGION, ADMIN_ACCOUNT);
        service.createMember(REGION, ADMIN_ACCOUNT, "333333333333", "member@example.com", Map.of());

        AwsException error = assertThrows(AwsException.class,
                () -> service.createMember(
                        REGION, ADMIN_ACCOUNT, "333333333333", "member@example.com", Map.of()));

        assertEquals("ConflictException", error.getErrorCode());
    }

    @Test
    void memberCannotBeAssociatedWithDifferentAdministrator() {
        AccountAwareStorageBackend<MacieState> states = AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT);
        AccountAwareStorageBackend<MacieMember> members = AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT);
        MacieService localService = new MacieService(states, members, mock(IamService.class));

        localService.enableMacie(REGION);
        localService.createMember(
                REGION, MANAGEMENT_ACCOUNT, "333333333333", "member@example.com", Map.of());

        MacieState secondAdmin = new MacieState();
        secondAdmin.setEnabled(true);
        secondAdmin.setAdminAccountId(ADMIN_ACCOUNT);
        states.putForAccount(ADMIN_ACCOUNT, REGION, secondAdmin);

        AwsException error = assertThrows(AwsException.class,
                () -> localService.createMember(
                        REGION, ADMIN_ACCOUNT, "333333333333", "member@example.com", Map.of()));

        assertEquals("ConflictException", error.getErrorCode());
    }

    @Test
    void listMembersPaginatesAndValidatesNextToken() {
        service.enableOrganizationAdminAccount(REGION, ADMIN_ACCOUNT);
        service.createMember(REGION, ADMIN_ACCOUNT, "333333333331", "one@example.com", Map.of());
        service.createMember(REGION, ADMIN_ACCOUNT, "333333333332", "two@example.com", Map.of());
        service.createMember(REGION, ADMIN_ACCOUNT, "333333333333", "three@example.com", Map.of());

        MacieService.Page<MacieMember> first = service.listMembers(
                REGION, ADMIN_ACCOUNT, "2", null, null);
        assertEquals(List.of("333333333331", "333333333332"),
                first.items().stream().map(MacieMember::accountId).toList());
        assertTrue(first.nextToken() != null && !first.nextToken().isBlank());

        MacieService.Page<MacieMember> second = service.listMembers(
                REGION, ADMIN_ACCOUNT, "2", first.nextToken(), null);
        assertEquals(List.of("333333333333"), second.items().stream().map(MacieMember::accountId).toList());
        assertNull(second.nextToken());

        AwsException error = assertThrows(AwsException.class,
                () -> service.listMembers(REGION, ADMIN_ACCOUNT, "2", "not-base64", null));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void listMembersDefaultsAndCapsMaxResultsAtTwentyFive() {
        service.enableOrganizationAdminAccount(REGION, ADMIN_ACCOUNT);
        for (int i = 0; i < 26; i++) {
            String accountId = String.format("333333333%03d", i);
            service.createMember(REGION, ADMIN_ACCOUNT, accountId, "member" + i + "@example.com", Map.of());
        }

        MacieService.Page<MacieMember> defaultPage = service.listMembers(
                REGION, ADMIN_ACCOUNT, null, null, null);
        assertEquals(25, defaultPage.items().size());
        assertTrue(defaultPage.nextToken() != null && !defaultPage.nextToken().isBlank());

        AwsException error = assertThrows(AwsException.class,
                () -> service.listMembers(REGION, ADMIN_ACCOUNT, "26", null, null));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void createMemberValidatesAccountEmailAndTagQuota() {
        service.enableOrganizationAdminAccount(REGION, ADMIN_ACCOUNT);

        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> service.createMember(REGION, ADMIN_ACCOUNT, "bad", "member@example.com", Map.of()))
                .getErrorCode());
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> service.createMember(REGION, ADMIN_ACCOUNT, "333333333333", "not-an-email", Map.of()))
                .getErrorCode());
        Map<String, String> tooManyTags = new LinkedHashMap<>();
        for (int i = 0; i < 51; i++) {
            tooManyTags.put("k" + i, "v");
        }
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> service.createMember(
                        REGION, ADMIN_ACCOUNT, "333333333333", "member@example.com", tooManyTags))
                .getErrorCode());
    }

    @Test
    void clearRemovesMacieState() {
        service.enableOrganizationAdminAccount(REGION, ADMIN_ACCOUNT);
        assertTrue(service.requireAdministratorSession(REGION, ADMIN_ACCOUNT).isEnabled());

        service.clear();

        assertFalse(service.state(REGION).isEnabled());
        AwsException error = assertThrows(AwsException.class,
                () -> service.requireAdministratorSession(REGION, ADMIN_ACCOUNT));
        assertEquals("ResourceNotFoundException", error.getErrorCode());
    }
}
