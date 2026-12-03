package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/** Checks the role a REST API Lambda integration invokes as when IAM enforcement is enabled. */
@ApplicationScoped
public class ApiGatewayLambdaRoleAuthorizer {

    private final EmulatorConfig config;
    private final ServiceRoleAuthorizer serviceRoleAuthorizer;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public ApiGatewayLambdaRoleAuthorizer(EmulatorConfig config, ServiceRoleAuthorizer serviceRoleAuthorizer,
                                          RoleResourceAccessAuthorizer roleAccess) {
        this.config = config;
        this.serviceRoleAuthorizer = serviceRoleAuthorizer;
        this.roleAccess = roleAccess;
    }

    public boolean mayInvoke(String credentials, String apiAccountId, String sourceArn,
                             String functionArn, String functionRegion) {
        if (!config.services().iam().enforcementEnabled()) {
            return true;
        }
        // Caller pass-through is not an IAM role and fails the role check. Invoking as the caller
        // needs a separate identity path before it can be admitted here.
        return serviceRoleAuthorizer.refusal(credentials, apiAccountId, ServicePrincipals.of("apigateway"),
                sourceArn, List.of()).isEmpty()
                && roleAccess.refusal(credentials, "lambda:InvokeFunction", functionArn,
                functionRegion, Map.of()).isEmpty();
    }
}
