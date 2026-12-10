package io.floci.aws.core.common.auth;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamAuthorizedActions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;

/**
 * The policy check an IAM authentication token passes before it signs a user in to a cache or cluster, after its
 * signature has been verified. The guides of the services whose users sign in so name the action the connection needs
 * and what it is granted on: "The IAM identity needs an associated policy to grant the elasticache:Connect action to
 * the ElastiCache cache and ElastiCache user", and "to grant the memorydb:Connect action to the MemoryDB cluster and
 * MemoryDB user". The action is the IAM table's for the resources' namespace ({@link
 * IamAuthorizedActions#authTokenAction}), and the caller is the credential that signed the token, checked on each
 * resource as {@link IamEnforcementFilter#authorizeSignedCaller} checks a signed request, with the resource's tags as
 * condition keys. The connection's address is {@code aws:SourceIp} where the guide lists that key for one of the
 * resources' types ({@link IamAuthorizedActions#authTokenContextKeys}): "When using IAM authentication with replication
 * groups, aws:SourceIp and aws:ResourceTag/%s (from associated replication groups and users) are supported". Nothing
 * is checked with IAM enforcement off.
 */
@ApplicationScoped
public class IamAuthTokenAuthorizer {

    private static final Logger LOG = Logger.getLogger(IamAuthTokenAuthorizer.class);
    private static final String CREDENTIAL = "X-Amz-Credential";
    // The IAM User Guide's global condition key for "the requester's IP address".
    private static final String SOURCE_IP = "aws:SourceIp";

    private final IamEnforcementFilter iamEnforcement;

    @Inject
    public IamAuthTokenAuthorizer(IamEnforcementFilter iamEnforcement) {
        this.iamEnforcement = iamEnforcement;
    }

    /**
     * Whether the caller who signed the token whose query string is {@code rawQuery}, its signature already verified,
     * may connect to each of {@code resources}: the cache or cluster it signs in to and the user it signs in as, all of
     * one namespace and account, from {@code sourceIp}, the address the connection came from, or null where it names
     * none. The check runs as that account, in the cache's Region, since a proxy signs a user in on a thread of its own.
     * Refused when there is no resource to check, the resources are not of one namespace and account, or the table
     * names no action for their namespace. The Region is the first resource's, the cache or cluster: a user persisted
     * before its ARN was stored is named by the default-Region ARN it is reported with, wherever its cache is. A failure
     * inside Floci is thrown rather than taken for a refusal.
     */
    public boolean allows(String rawQuery, List<String> resources, String sourceIp) {
        if (!iamEnforcement.enforces()) {
            return true;
        }
        if (rawQuery == null || resources == null || resources.isEmpty()) {
            return false;
        }
        AwsArnUtils.Arn target;
        try {
            target = AwsArnUtils.parse(resources.getFirst());
            for (String resource : resources) {
                AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
                if (!arn.service().equals(target.service()) || !arn.accountId().equals(target.accountId())) {
                    return false;
                }
            }
        } catch (IllegalArgumentException e) {
            return false;
        }
        String action = IamAuthorizedActions.authTokenAction(target.service());
        String credential = SigV4RequestValidator.queryParameter(rawQuery, CREDENTIAL);
        if (action == null || credential == null) {
            return false;
        }
        String authorization = IamEnforcementFilter.requestAuthorization(null,
                new MultivaluedHashMap<>(Map.of(CREDENTIAL, credential)));
        Map<String, List<String>> context = sourceIp != null && carries(target.service(), resources, SOURCE_IP)
                ? Map.of(SOURCE_IP, List.of(sourceIp)) : Map.of();
        return RequestScopes.callAs(target.accountId(), target.region(), () -> {
            for (String resource : resources) {
                try {
                    iamEnforcement.authorizeSignedCaller(authorization, action, resource, context);
                } catch (AwsException e) {
                    if (e.getHttpStatus() >= 500) {
                        throw e;
                    }
                    LOG.debugv("IAM authentication token refused {0} on {1}: {2}", action, resource,
                            SigV4RequestValidator.sanitizeForLog(e.getMessage()));
                    return false;
                }
            }
            return true;
        });
    }

    /** Whether a token connection to {@code resources} of {@code namespace} carries the condition key {@code key}. */
    private static boolean carries(String namespace, List<String> resources, String key) {
        for (String resource : resources) {
            String type = IamConditionContextResolver.resourceType(namespace, resource);
            if (IamAuthorizedActions.authTokenContextKeys(namespace, type).contains(key)) {
                return true;
            }
        }
        return false;
    }
}
