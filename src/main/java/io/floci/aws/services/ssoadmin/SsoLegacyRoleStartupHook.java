package io.floci.aws.services.ssoadmin;

import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Marks the roles stored provisionings made before IAM marked Identity Center's roles, once the stores are loaded
 * from disk. A bean of its own rather than {@link SsoAdminService}, so the lifecycle reading its order does not create
 * the service ahead of the storage load; the service is created by {@link #onStartup()}.
 */
@ApplicationScoped
public class SsoLegacyRoleStartupHook implements StartupHook {

    private final SsoAdminService ssoAdminService;

    @Inject
    public SsoLegacyRoleStartupHook(SsoAdminService ssoAdminService) {
        this.ssoAdminService = ssoAdminService;
    }

    @Override
    public String startupHookName() {
        return "IAM Identity Center legacy roles";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STATE_RECOVERY + 70;
    }

    @Override
    public void onStartup() {
        ssoAdminService.markLegacyProvisionedRoles();
    }
}
