package io.floci.aws.services.ssoadmin;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.ssoadmin.model.PermissionSet;
import io.floci.aws.services.ssoadmin.model.PermissionSetProvisioning;
import io.floci.aws.services.ssoadmin.model.SsoInstance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SsoPermissionSetRoleProvisionerTest {

    private static final String ACCOUNT = "123456789012";
    private static final String STATUS = "LATEST_PERMISSION_SET_PROVISIONED";
    private static final String PATH = "/aws-reserved/sso.amazonaws.com/";
    private static final String NAME = "AWSReservedSSO_ReadOnly_0123456789abcdef";
    private static final String ARN = "arn:aws:iam::" + ACCOUNT + ":role" + PATH + NAME;

    private final IamService iam = mock(IamService.class);
    private final SsoPermissionSetRoleProvisioner provisioner = new SsoPermissionSetRoleProvisioner(iam);

    @ParameterizedTest
    @CsvSource({"us-east-1, aws, ''", "eu-west-1, aws, eu-west-1/", "cn-north-1, aws-cn, cn-north-1/"})
    void provisionUsesTheInstanceRegionPathAndRetainsTheIamPartition(String region, String partition, String subPath) {
        stubCreate(partition);

        IamRole role = provisioner.provision(permissionSet(), instance(region), ACCOUNT, null);

        assertEquals(PATH + subPath, role.getPath());
        assertEquals("arn:" + partition + ":iam::" + ACCOUNT + ":role" + PATH + subPath + role.getRoleName(),
                role.getArn());
        String provider = "arn:" + partition + ":iam::" + ACCOUNT
                + ":saml-provider/AWSSSO_7223b02a5d9f7c8e_DO_NOT_DELETE";
        verify(iam).createIdentityCenterRole(startsWith("ReadOnly_"), eq(subPath),
                contains("\"Principal\":{\"Federated\":\"" + provider + "\"}"));
        PermissionSetProvisioning mapping = new PermissionSetProvisioning("permission-set", ACCOUNT, STATUS,
                role.getArn());
        when(iam.findRole(ACCOUNT, role.getRoleName())).thenReturn(Optional.of(role));
        assertSame(role, provisioner.forPortal(mapping, region));
    }

    @Test
    void legacyMappingRequiresExplicitReprovisionBeforePortalCredentials() {
        PermissionSetProvisioning legacy = new PermissionSetProvisioning("permission-set", ACCOUNT, STATUS);
        AwsException missing = assertThrows(AwsException.class, () -> provisioner.forPortal(legacy, "us-east-1"));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
        verifyNoInteractions(iam);
        stubCreate("aws");

        IamRole role = provisioner.provision(permissionSet(), instance("us-east-1"), ACCOUNT, legacy);
        PermissionSetProvisioning migrated = new PermissionSetProvisioning("permission-set", ACCOUNT, STATUS,
                role.getArn());
        when(iam.findRole(ACCOUNT, role.getRoleName())).thenReturn(Optional.of(role));

        assertSame(role, provisioner.forPortal(migrated, "us-east-1"));
    }

    /**
     * IAM refuses the account any change to a role Identity Center made, so the role of the name the mapping's ARN
     * gives, marked as Identity Center's, is the one it made: it is updated, used and deleted whatever ID it holds.
     */
    @Test
    void theRoleOfTheNameTheMappingGivesIsTheOneUpdatedUsedAndDeleted() {
        PermissionSetProvisioning original = new PermissionSetProvisioning("permission-set", ACCOUNT, STATUS, ARN);
        IamRole role = new IamRole("current-role-id", NAME, PATH, ARN, "{}");
        role.setIdentityCenterRole(true);
        when(iam.findRole(ACCOUNT, NAME)).thenReturn(Optional.of(role));

        assertSame(role, provisioner.provision(permissionSet(), instance("us-east-1"), ACCOUNT, original));
        assertSame(role, provisioner.forPortal(original, "us-east-1"));
        assertDoesNotThrow(() -> provisioner.remove(original, "us-east-1"));

        verify(iam, never()).createIdentityCenterRole(anyString(), anyString(), anyString());
        verify(iam).replaceRolePolicies(NAME, List.of(), Map.of(), null, 3600);
        verify(iam).replaceRolePolicies(NAME, List.of(), Map.of(), null, 0);
        verify(iam).deleteIdentityCenterRole(NAME);
        verify(iam, never()).deleteRole(anyString());
    }

    /** A role of that name the account made itself is not the one Identity Center made: no credentials come of it. */
    @Test
    void aRoleOfTheNameTheAccountMadeIsNotTheOneIdentityCenterMade() {
        PermissionSetProvisioning original = new PermissionSetProvisioning("permission-set", ACCOUNT, STATUS, ARN);
        IamRole theAccounts = new IamRole("account-role-id", NAME, PATH, ARN, "{}");
        when(iam.findRole(ACCOUNT, NAME)).thenReturn(Optional.of(theAccounts));

        AwsException missing = assertThrows(AwsException.class, () -> provisioner.forPortal(original, "us-east-1"));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
    }

    /**
     * A legacy record a build without the role ID wrote back holds the ARN alone: the role of that ARN is the one
     * marked, as no ID is left to tell it by.
     */
    @Test
    void aLegacyRoleOfTheArnOfARecordWithoutItsIdIsMarked() {
        PermissionSetProvisioning provisioning = new PermissionSetProvisioning("permission-set", ACCOUNT, STATUS, ARN);
        when(iam.findRole(ACCOUNT, NAME)).thenReturn(Optional.of(new IamRole("any-id", NAME, PATH, ARN, "{}")));
        when(iam.markIdentityCenterRole(NAME)).thenReturn(true);

        assertTrue(provisioner.markLegacyRole(provisioning, "us-east-1"));

        verify(iam).markIdentityCenterRole(NAME);
    }

    /** The role of the ARN and ID a legacy provisioning holds is the one it made, so startup marks that one. */
    @Test
    void aLegacyRoleOfTheProvisioningsArnAndIdIsMarked() {
        PermissionSetProvisioning provisioning = new PermissionSetProvisioning("permission-set", ACCOUNT, STATUS, ARN,
                "role-id");
        when(iam.findRole(ACCOUNT, NAME)).thenReturn(Optional.of(new IamRole("role-id", NAME, PATH, ARN, "{}")));
        when(iam.markIdentityCenterRole(NAME)).thenReturn(true);

        assertTrue(provisioner.markLegacyRole(provisioning, "us-east-1"));

        verify(iam).markIdentityCenterRole(NAME);
    }

    /**
     * A role the account made in the provisioning's role's place, of its ARN but another ID, or of its name on another
     * path, is not the one the provisioning made; nor is any role when the record holds no ARN.
     */
    @Test
    void noRoleButTheOneOfTheProvisioningsArnAndIdIsMarked() {
        PermissionSetProvisioning provisioning = new PermissionSetProvisioning("permission-set", ACCOUNT, STATUS, ARN,
                "role-id");
        when(iam.findRole(ACCOUNT, NAME)).thenReturn(Optional.of(new IamRole("accounts-role-id", NAME, PATH, ARN,
                "{}")));
        assertFalse(provisioner.markLegacyRole(provisioning, "us-east-1"));

        when(iam.findRole(ACCOUNT, NAME)).thenReturn(Optional.of(new IamRole("role-id", NAME, "/",
                "arn:aws:iam::" + ACCOUNT + ":role/" + NAME, "{}")));
        assertFalse(provisioner.markLegacyRole(provisioning, "us-east-1"));

        when(iam.findRole(ACCOUNT, NAME)).thenReturn(Optional.empty());
        assertFalse(provisioner.markLegacyRole(provisioning, "us-east-1"));

        assertFalse(provisioner.markLegacyRole(new PermissionSetProvisioning("permission-set", ACCOUNT, STATUS),
                "us-east-1"));
        verify(iam, never()).markIdentityCenterRole(anyString());
    }

    @Test
    void cleanupFailureDoesNotReplaceTheOriginalProvisioningFailure() {
        stubCreate("aws");
        AwsException policyFailure = new AwsException("MalformedPolicyDocument", "Invalid policy", 400);
        AwsException cleanupFailure = new AwsException("DeleteConflict", "Cannot remove role", 409);
        doThrow(policyFailure).when(iam).replaceRolePolicies(anyString(), any(), any(), isNull(), anyInt());
        doThrow(cleanupFailure).when(iam).deleteIdentityCenterRole(anyString());

        AwsException thrown = assertThrows(AwsException.class,
                () -> provisioner.provision(permissionSet(), instance("us-east-1"), ACCOUNT, null));

        assertSame(policyFailure, thrown);
        assertEquals(List.of(cleanupFailure), List.of(thrown.getSuppressed()));
    }

    /**
     * Removing an assignment empties the role before deleting it, so a role an instance profile
     * holds has to be refused before that: otherwise the delete it cannot finish would leave the
     * assignment's role in place with nothing on it.
     */
    @Test
    void anAssignmentWhoseRoleAProfileHoldsKeepsItsPolicies() {
        PermissionSetProvisioning provisioning = new PermissionSetProvisioning("permission-set", ACCOUNT, STATUS,
                ARN);
        IamRole role = new IamRole("role-id", NAME, PATH, ARN, "{}");
        role.setIdentityCenterRole(true);
        when(iam.findRole(ACCOUNT, NAME)).thenReturn(Optional.of(role));
        doThrow(new AwsException("DeleteConflict",
                "Cannot delete entity, must remove roles from instance profile first.", 409))
                .when(iam).requireNotHeldByAnInstanceProfile(NAME);

        assertEquals("DeleteConflict", assertThrows(AwsException.class,
                () -> provisioner.remove(provisioning, "us-east-1")).getErrorCode());

        verify(iam, never()).replaceRolePolicies(anyString(), any(), any(), any(), anyInt());
        verify(iam, never()).deleteIdentityCenterRole(anyString());
    }

    @Test
    void provisioningJsonPreservesItsRoleAndAcceptsEarlierRecords() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        PermissionSetProvisioning original = new PermissionSetProvisioning("permission-set", ACCOUNT, STATUS, ARN);

        assertEquals(original, mapper.readValue(mapper.writeValueAsString(original), PermissionSetProvisioning.class));
        PermissionSetProvisioning legacy = mapper.readValue("""
                {"permissionSetArn":"permission-set","accountId":"123456789012",
                "status":"LATEST_PERMISSION_SET_PROVISIONED"}
                """, PermissionSetProvisioning.class);
        assertEquals("permission-set", legacy.permissionSetArn());
        assertEquals(ACCOUNT, legacy.accountId());
        assertEquals(STATUS, legacy.status());
        assertNull(legacy.roleArn());
        assertFalse(mapper.writeValueAsString(original).contains("roleId"));
        PermissionSetProvisioning withRoleId = mapper.readValue("""
                {"permissionSetArn":"permission-set","accountId":"123456789012",
                "status":"LATEST_PERMISSION_SET_PROVISIONED",
                "roleArn":"%s","roleId":"original-role-id"}
                """.formatted(ARN), PermissionSetProvisioning.class);
        assertEquals(new PermissionSetProvisioning("permission-set", ACCOUNT, STATUS, ARN, "original-role-id"),
                withRoleId);
    }

    /** IAM's creation of an Identity Center role, on the guide's path and with its prefix. */
    private void stubCreate(String partition) {
        when(iam.createIdentityCenterRole(anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    String name = "AWSReservedSSO_" + invocation.getArgument(0);
                    String path = PATH + invocation.getArgument(1);
                    IamRole role = new IamRole("created-role-id", name, path,
                            "arn:" + partition + ":iam::" + ACCOUNT + ":role" + path + name, "{}");
                    role.setIdentityCenterRole(true);
                    return role;
                });
    }

    private PermissionSet permissionSet() {
        return new PermissionSet("permission-set", "ReadOnly", null, "PT1H", Map.of(), Map.of(),
                null, null, Map.of(), 0L);
    }

    private SsoInstance instance(String region) {
        String instanceArn = "arn:" + AwsRegions.partitionFor(region) + ":sso:::instance/ssoins-7223b02a5d9f7c8e";
        return new SsoInstance(instanceArn, "identity-store", "Instance", ACCOUNT, region, 0L,
                "ACTIVE", null, false, Map.of());
    }
}
