package io.floci.aws.services.detective;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.detective.model.DetectiveMember;
import io.floci.aws.services.detective.model.DetectiveState;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.aws.services.organizations.model.OrganizationAccount;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DetectiveServiceTest {
    private static final String REGION = "us-east-1";
    private static final String MANAGEMENT_ACCOUNT = "222222222222";
    private static final String ADMIN_ACCOUNT = MANAGEMENT_ACCOUNT;
    private static final String MEMBER_ACCOUNT = "333333333333";
    private static final Instant CREATED = Instant.parse("2026-12-27T10:00:00Z");

    private RegionResolver regionResolver;
    private OrganizationsService organizationsService;
    private DetectiveService service;

    @BeforeEach
    void setUp() {
        regionResolver = mock(RegionResolver.class);
        organizationsService = mock(OrganizationsService.class);
        when(regionResolver.getAccountId()).thenReturn(MANAGEMENT_ACCOUNT);

        Organization organization = new Organization();
        organization.setMasterAccountId(MANAGEMENT_ACCOUNT);
        OrganizationAccount management = new OrganizationAccount();
        management.setId(MANAGEMENT_ACCOUNT);
        OrganizationAccount member = new OrganizationAccount();
        member.setId(MEMBER_ACCOUNT);
        when(organizationsService.describeOrganization(MANAGEMENT_ACCOUNT)).thenReturn(organization);
        when(organizationsService.listAccounts(MANAGEMENT_ACCOUNT)).thenReturn(List.of(management, member));

        service = new DetectiveService(
                AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT), regionResolver, organizationsService,
                new ManualClock(CREATED));
    }

    @Test
    void delegationCreatesGraphForAdministratorAccount() {
        service.enableAdmin(REGION, MANAGEMENT_ACCOUNT, ADMIN_ACCOUNT);

        when(regionResolver.getAccountId()).thenReturn(ADMIN_ACCOUNT);
        assertTrue(service.state(REGION).isGraph());
        assertEquals(ADMIN_ACCOUNT, service.state(REGION).getAdminAccountId());
    }

    @Test
    void organizationMemberDoesNotRequireEmailAddress() {
        service.enableAdmin(REGION, MANAGEMENT_ACCOUNT, ADMIN_ACCOUNT);
        when(regionResolver.getAccountId()).thenReturn(ADMIN_ACCOUNT);
        String graphArn = service.graphArn(REGION);

        DetectiveMember member = service.createMember(REGION, graphArn, MEMBER_ACCOUNT, null);

        assertEquals(MEMBER_ACCOUNT, member.getAccountId());
        assertNull(member.getEmailAddress());
        assertEquals("ACCEPTED_BUT_DISABLED", member.getStatus());
    }

    @Test
    void omittedAutoEnableLeavesConfigurationUnchanged() {
        service.enableAdmin(REGION, MANAGEMENT_ACCOUNT, ADMIN_ACCOUNT);
        when(regionResolver.getAccountId()).thenReturn(ADMIN_ACCOUNT);
        String graphArn = service.graphArn(REGION);
        service.updateOrganizationConfiguration(REGION, graphArn, true);

        service.updateOrganizationConfiguration(REGION, graphArn, null);

        assertTrue(service.state(REGION).isAutoEnable());
    }

    @Test
    void startMonitoringRequiresAcceptedButDisabledMember() {
        service.enableAdmin(REGION, MANAGEMENT_ACCOUNT, ADMIN_ACCOUNT);
        when(regionResolver.getAccountId()).thenReturn(ADMIN_ACCOUNT);
        String graphArn = service.graphArn(REGION);
        service.createMember(REGION, graphArn, MEMBER_ACCOUNT, null);

        assertEquals("ENABLED", service.startMonitoring(REGION, MEMBER_ACCOUNT, graphArn).getStatus());
        AwsException error = assertThrows(AwsException.class,
                () -> service.startMonitoring(REGION, MEMBER_ACCOUNT, graphArn));
        assertEquals("ConflictException", error.getErrorCode());
    }

    @Test
    void nonManagementAccountCannotDesignateAdministrator() {
        String memberCaller = MEMBER_ACCOUNT;
        Organization organization = new Organization();
        organization.setMasterAccountId(MANAGEMENT_ACCOUNT);
        when(organizationsService.describeOrganization(memberCaller)).thenReturn(organization);

        AwsException error = assertThrows(AwsException.class,
                () -> service.enableAdmin(REGION, memberCaller, MANAGEMENT_ACCOUNT));

        assertEquals("AccessDeniedException", error.getErrorCode());
        assertNull(service.state(REGION).getAdminAccountId());
    }

    @Test
    void administratorMustBelongToOrganization() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.enableAdmin(REGION, MANAGEMENT_ACCOUNT, "999999999999"));

        assertEquals("ValidationException", error.getErrorCode());
        assertNull(service.state(REGION).getAdminAccountId());
    }

    @Test
    void anAccountHasOneGraphPerRegion() {
        String arn = service.createGraph(REGION, Map.of("team", "a"));

        assertEquals(arn, service.createGraph(REGION, Map.of("team", "b")));
        assertEquals(arn, service.graphArn(REGION));
        assertEquals(CREATED, service.state(REGION).getCreatedTime());
        assertEquals(Map.of("team", "a"), service.listTags(REGION, arn));
        assertNotEquals(arn, service.createGraph("eu-west-1", Map.of()));
    }

    @Test
    void designatingTheAdministratorKeepsTheGraphItHas() {
        String arn = service.createGraph(REGION, Map.of());

        service.enableAdmin(REGION, MANAGEMENT_ACCOUNT, ADMIN_ACCOUNT);

        assertEquals(arn, service.graphArn(REGION));
    }

    @Test
    void deletingTheGraphDropsWhatItHeldAndKeepsTheAdministrator() {
        service.enableAdmin(REGION, MANAGEMENT_ACCOUNT, ADMIN_ACCOUNT);
        String arn = service.graphArn(REGION);
        service.updateOrganizationConfiguration(REGION, arn, true);
        service.createMember(REGION, arn, MEMBER_ACCOUNT, null);
        service.tagGraph(REGION, arn, Map.of("team", "a"));

        service.deleteGraph(REGION, arn);

        assertFalse(service.state(REGION).isGraph());
        assertEquals(ADMIN_ACCOUNT, service.state(REGION).getAdminAccountId());
        assertRefused("ResourceNotFoundException", null, () -> service.deleteGraph(REGION, arn));
        assertRefused("ResourceNotFoundException", "Graph not found", () -> service.listMembers(REGION, arn));
        assertRefused("ResourceNotFoundException", "Graph not found", () -> service.listTags(REGION, arn));

        String next = service.createGraph(REGION, Map.of());
        assertNotEquals(arn, next);
        assertEquals(List.of(), service.listMembers(REGION, next));
        assertEquals(Map.of(), service.listTags(REGION, next));
        assertFalse(service.state(REGION).isAutoEnable());
    }

    @Test
    void tagsMergeUpToTheLimitAndAnUnknownKeyIsNotMissed() {
        String arn = service.createGraph(REGION, Map.of("team", "a", "env", "dev"));

        service.tagGraph(REGION, arn, Map.of("env", "prod"));
        service.untagGraph(REGION, arn, List.of("team", "missing"));
        assertEquals(Map.of("env", "prod"), service.listTags(REGION, arn));

        Map<String, String> fifty = new HashMap<>();
        for (int i = 0; i < 50; i++) {
            fifty.put("key" + i, "v");
        }
        assertRefused("ValidationException", "A behavior graph can have at most 50 tags.",
                () -> service.tagGraph(REGION, arn, fifty));
        assertEquals(Map.of("env", "prod"), service.listTags(REGION, arn));
    }

    @Test
    void aGraphStoredBeforeGraphsHadTheirOwnIdKeepsItsArn() {
        AccountAwareStorageBackend<DetectiveState> stored = AccountAwareStorageBackend.inMemory(MANAGEMENT_ACCOUNT);
        DetectiveState state = new DetectiveState();
        state.setGraph(true);
        stored.put(REGION, state);
        service = new DetectiveService(stored, regionResolver, organizationsService, new ManualClock(CREATED));

        assertEquals("arn:aws:detective:us-east-1:222222222222:graph:00000000000000000000000000000001",
                service.createGraph(REGION, Map.of()));
    }

    private static void assertRefused(String code, String message, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals(code, refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }

    @Test
    void clearRemovesAllDetectiveState() {
        service.enableAdmin(REGION, MANAGEMENT_ACCOUNT, ADMIN_ACCOUNT);
        assertEquals(ADMIN_ACCOUNT, service.state(REGION).getAdminAccountId());

        service.clear();

        assertNull(service.state(REGION).getAdminAccountId());
        assertFalse(service.state(REGION).isGraph());
    }
}
