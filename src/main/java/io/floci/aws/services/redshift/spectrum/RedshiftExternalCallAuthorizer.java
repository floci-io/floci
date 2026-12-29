package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.redshift.proxy.RedshiftRoleAccess;
import io.floci.aws.services.redshift.proxy.RedshiftRoleCaller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Optional;
import java.util.function.Function;

/**
 * Decides whether Redshift may call another service for a query with the role a Lambda UDF or a Redshift ML model
 * names. Redshift has to be able to use the role, or chain of roles, as it checks one for COPY, UNLOAD and Spectrum
 * ({@link RedshiftRoleAccess#chainRefusal}): the first role attached to the cluster and trusting Redshift, and each
 * role allowed to assume the next. The chain's last role must then be allowed the action the vendored sources give the
 * role of the command ({@link RedshiftRoleCaller#commandAction}) on the resource called, with that resource's
 * condition keys and those the generated request condition key table reads for the action from the headers of the call
 * ({@link RoleResourceAccessAuthorizer#resourceRefusal}, {@link IamConditionContextResolver#headerConditions}).
 * Nothing is checked with IAM enforcement off.
 */
@ApplicationScoped
public class RedshiftExternalCallAuthorizer {

    private static final Logger LOG = Logger.getLogger(RedshiftExternalCallAuthorizer.class);
    private static final String NOT_AUTHORIZED = "42501";

    private final IamService iamService;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final EmulatorConfig config;

    @Inject
    public RedshiftExternalCallAuthorizer(IamService iamService, RoleResourceAccessAuthorizer roleAccess,
                                          EmulatorConfig config) {
        this.iamService = iamService;
        this.roleAccess = roleAccess;
        this.config = config;
    }

    /**
     * Refuses the call unless Redshift may make it for {@code caller} with {@code iamRole}: {@code action} on
     * {@code resourceArn}, called in {@code region} with a request whose headers {@code header} gives by name, null
     * for one it does not carry.
     *
     * @param iamRole the role, or comma-separated chain of roles, the function or model names
     * @throws SpectrumSqlException with SQLSTATE 42501, naming what refused the call
     */
    public void requireAuthorized(String iamRole, RedshiftRoleCaller caller, String action, String resourceArn,
                                  String region, Function<String, String> header) {
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        Optional<String> refusal = RedshiftRoleAccess.chainRefusal(iamRole, iamService, caller);
        if (refusal.isEmpty()) {
            refusal = roleAccess.resourceRefusal(RedshiftRoleAccess.RoleChain.terminalRoleArn(iamRole), action,
                    resourceArn, region, IamConditionContextResolver.headerConditions(action, false, header));
        }
        if (refusal.isPresent()) {
            LOG.infov("IAM enforcement DENY: Redshift call of {0} on {1} with {2}: {3}", action, resourceArn, iamRole,
                    refusal.get());
            throw new SpectrumSqlException(NOT_AUTHORIZED, refusal.get());
        }
    }
}
