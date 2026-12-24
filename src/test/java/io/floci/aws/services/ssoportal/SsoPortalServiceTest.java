package io.floci.aws.services.ssoportal;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.Assignment;
import io.floci.aws.services.ssoadmin.model.PermissionSet;
import io.floci.aws.services.ssooidc.SsoOidcException;
import io.floci.aws.services.ssooidc.SsoOidcService;
import io.floci.aws.services.ssooidc.model.TokenSession;
import io.floci.aws.services.ssoportal.model.PortalAccountInfo;
import io.floci.aws.services.ssoportal.model.PortalRoleCredentials;
import io.floci.aws.services.ssoportal.model.PortalRoleInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SsoPortalServiceTest {
    private SsoOidcService oidcService;
    private SsoAdminService ssoAdminService;
    private OrganizationsService organizationsService;
    private IamService iamService;
    private SsoPortalService service;

    @BeforeEach
    void setUp() {
        oidcService = mock(SsoOidcService.class);
        ssoAdminService = mock(SsoAdminService.class);
        organizationsService = mock(OrganizationsService.class);
        iamService = mock(IamService.class);
        service = new SsoPortalService(oidcService, ssoAdminService, organizationsService, iamService);
    }

    @Test
    void listsAssignedAccountsAndRolesAndIssuesCredentials() {
        String accessToken = "access-token";
        String principalId = "11111111-2222-3333-4444-555555555555";
        String accountId = "123456789012";
        String permissionSetArn = "arn:aws:sso:::permissionSet/ssoins-7223b02a5d9f7c8e/ps-1234567890abcdef";
        when(oidcService.requireAccessToken(accessToken)).thenReturn(new TokenSession(
                accessToken, "refresh-token", "client-id", List.of("sso:account:access"),
                Instant.now().plusSeconds(3600).getEpochSecond(), Instant.now().plusSeconds(7200).getEpochSecond(), principalId));
        when(ssoAdminService.portalAssignmentsForUser(principalId)).thenReturn(List.of(
                new Assignment(accountId, permissionSetArn, principalId, "USER")));
        when(organizationsService.findAccount(accountId)).thenReturn(Optional.empty());
        when(ssoAdminService.permissionSetForPortal(permissionSetArn)).thenReturn(new PermissionSet(
                permissionSetArn, "PlatformAdmins", null, "PT1H", Map.of(), Map.of(), null, null, Map.of(), null));

        String provisionedArn = "arn:aws-cn:iam::" + accountId
                + ":role/aws-reserved/sso.amazonaws.com/cn-north-1/AWSReservedSSO_PlatformAdmins_1234567890abcdef";
        when(ssoAdminService.provisionedRoleForPortal(permissionSetArn, accountId)).thenReturn(
                new IamRole("AROAidentity", "AWSReservedSSO_PlatformAdmins_1234567890abcdef", "/", provisionedArn, null));

        PaginatedResult<PortalAccountInfo> accounts = service.listAccounts(accessToken, null, null);
        assertEquals(List.of(accountId), accounts.items().stream().map(a -> a.accountId()).toList());

        PaginatedResult<PortalRoleInfo> roles = service.listAccountRoles(accessToken, accountId, null, null);
        assertEquals("PlatformAdmins", roles.items().getFirst().roleName());

        when(ssoAdminService.portalSessionName(any(), eq(principalId))).thenReturn(Optional.of("alice@example.com"));
        PortalRoleCredentials credentials = service.getRoleCredentials(accessToken, accountId, "PlatformAdmins");
        assertTrue(credentials.accessKeyId().startsWith("ASIA"));
        assertTrue(credentials.expiration() > System.currentTimeMillis());

        ArgumentCaptor<String> roleArn = ArgumentCaptor.forClass(String.class);
        // The role session is named after the Identity Store user, as IAM Identity Center names it.
        verify(iamService).registerSessionForAccount(eq(accountId), any(), any(), any(), roleArn.capture(), any(), eq(null),
                eq("alice@example.com"));
        assertEquals(provisionedArn, roleArn.getValue());
    }

    @Test
    void credentialsOfAPermissionSetAreOfThatOneNotAnotherInstancesOfTheSameName() {
        String accountId = "123456789012";
        String other = "arn:aws:sso:::permissionSet/ssoins-1111111111111111/ps-1111111111111111";
        String wanted = "arn:aws:sso:::permissionSet/ssoins-2222222222222222/ps-2222222222222222";
        String roleArn = "arn:aws:iam::" + accountId + ":role/AWSReservedSSO_Airflow_2222222222222222";
        when(ssoAdminService.portalAssignmentsForUser("user")).thenReturn(List.of(
                new Assignment(accountId, other, "user", "USER"), new Assignment(accountId, wanted, "user", "USER")));
        when(ssoAdminService.provisionedRoleForPortal(wanted, accountId)).thenReturn(
                new IamRole("AROAwanted", "AWSReservedSSO_Airflow_2222222222222222", "/", roleArn, null));

        service.roleCredentials("user", accountId, wanted);

        verify(iamService).registerSessionForAccount(eq(accountId), any(), any(), any(), eq(roleArn), any(), eq(null),
                eq(null));
    }

    @Test
    void logoutRevokesTheAccessTokenSession() {
        when(oidcService.requireAccessToken("access-token")).thenReturn(new TokenSession(
                "access-token", null, "client-id", List.of(),
                Instant.now().plusSeconds(3600).getEpochSecond(), 0, "principal"));

        service.logout("access-token");

        verify(oidcService).revokeAccessTokenSession("access-token");
    }

    @Test
    void rejectsInvalidOrExpiredTokens() {
        when(oidcService.requireAccessToken("bad-token")).thenThrow(new SsoOidcException("invalid_token", "expired", 401));

        AwsException error = assertThrows(AwsException.class,
                () -> service.listAccounts("bad-token", null, null));
        assertEquals("UnauthorizedException", error.getErrorCode());
    }
}
