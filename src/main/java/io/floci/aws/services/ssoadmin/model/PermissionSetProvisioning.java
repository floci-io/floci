package io.floci.aws.services.ssoadmin.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** A provisioning stored before holds its role's ID too, which is not read. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record PermissionSetProvisioning(String permissionSetArn, String accountId, String status, String roleArn) {
    public PermissionSetProvisioning(String permissionSetArn, String accountId, String status) {
        this(permissionSetArn, accountId, status, null);
    }
}
