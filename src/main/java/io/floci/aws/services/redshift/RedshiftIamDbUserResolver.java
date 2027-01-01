package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.IamService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Optional;

/**
 * Derives the Redshift Data API DbUser name for GetClusterCredentialsWithIAM from
 * an IAM identity: an IAM user becomes "IAM:<name>", a role or an assumed role
 * becomes "IAMR:<role>". When the identity cannot be resolved (for example a bare
 * test key with no registered identity) the call still succeeds with a fixed
 * fallback so local and CI flows are not blocked.
 */
@ApplicationScoped
public class RedshiftIamDbUserResolver {

    private static final Logger LOG = Logger.getLogger(RedshiftIamDbUserResolver.class);
    private static final String FALLBACK_DB_USER = "IAMR:floci";

    private final IamService iamService;
    private final AccountResolver accountResolver;

    @Inject
    public RedshiftIamDbUserResolver(IamService iamService, AccountResolver accountResolver) {
        this.iamService = iamService;
        this.accountResolver = accountResolver;
    }

    public String resolveDbUser(String authorizationHeader) {
        return resolveDbUserForAccessKey(callerAccessKeyId(authorizationHeader));
    }

    /** The access key that signed the request, or null when it is unsigned. */
    public String callerAccessKeyId(String authorizationHeader) {
        return accountResolver.extractAccessKeyId(authorizationHeader);
    }

    public String resolveDbUserForAccessKey(String accessKeyId) {
        Optional<String> arn = iamService.resolveCallerArn(accessKeyId);
        if (arn.isEmpty()) {
            LOG.warnv("GetClusterCredentialsWithIAM caller could not be resolved; using {0}", FALLBACK_DB_USER);
            return FALLBACK_DB_USER;
        }
        return resolveDbUserForPrincipal(arn.get());
    }

    /**
     * The database user of the IAM identity {@code principalArn} names: the assumed-role ARN of a caller
     * that signs with a role session, or the role ARN itself when an AWS service runs a statement with the
     * role of an EventBridge, Pipes or Scheduler target.
     */
    public String resolveDbUserForPrincipal(String principalArn) {
        if (!AwsArnUtils.isArn(principalArn)) {
            LOG.warnv("GetClusterCredentialsWithIAM identity {0} is not an ARN; using {1}",
                    principalArn, FALLBACK_DB_USER);
            return FALLBACK_DB_USER;
        }
        String resource = AwsArnUtils.parse(principalArn).resource();
        if (resource.startsWith("assumed-role/")) {
            String[] parts = resource.split("/");
            return parts.length >= 2 ? "IAMR:" + parts[1] : FALLBACK_DB_USER;
        }
        // Drop any IAM path prefix (user/team/alice -> alice), matching how AWS names the DbUser. A role
        // session's ARN carries no path, so a role ARN maps to the same name its sessions do.
        if (resource.startsWith("role/")) {
            return "IAMR:" + resource.substring(resource.lastIndexOf('/') + 1);
        }
        if (resource.startsWith("user/")) {
            return "IAM:" + resource.substring(resource.lastIndexOf('/') + 1);
        }
        LOG.warnv("GetClusterCredentialsWithIAM caller ARN {0} is not a user or role; using {1}",
                principalArn, FALLBACK_DB_USER);
        return FALLBACK_DB_USER;
    }
}
