package io.floci.aws.services.ssoadmin.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A provisioning and the role it made. {@code roleId} is held only by a record stored before IAM marked Identity
 * Center's roles, which named its role by ARN and ID: it is read at startup to mark that very role
 * ({@code SsoLegacyRoleStartupHook}). A new provisioning is written without it; marking a legacy record stale
 * ({@code SsoAdminService#markPermissionSetProvisioningStale}) keeps it, so the role is still matched by its ID.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record PermissionSetProvisioning(String permissionSetArn, String accountId, String status, String roleArn,
                                        @JsonInclude(JsonInclude.Include.NON_NULL) String roleId) {
    public PermissionSetProvisioning(String permissionSetArn, String accountId, String status, String roleArn) {
        this(permissionSetArn, accountId, status, roleArn, null);
    }

    public PermissionSetProvisioning(String permissionSetArn, String accountId, String status) {
        this(permissionSetArn, accountId, status, null);
    }
}
