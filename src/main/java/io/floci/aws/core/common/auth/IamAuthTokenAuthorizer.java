package io.floci.aws.core.common.auth;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamAuthorizedActions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import org.jboss.logging.Logger;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The policy check an IAM authentication token passes before it signs a user in to a cache, cluster or database, after
 * its signature has been verified. The guides of the services whose users sign in so name the action the connection
 * needs and what it is granted on: "The IAM identity needs an associated policy to grant the elasticache:Connect action
 * to the ElastiCache cache and ElastiCache user", "to grant the memorydb:Connect action to the MemoryDB cluster and
 * MemoryDB user", "Specify rds-db:connect to allow connections to the DB instance", and for Aurora DSQL "Use
 * dsql:DbConnectAdmin if you're using the admin role" and "Use dsql:DbConnect if you're using a custom database role".
 * The action is the IAM table's for the resources' namespace and the role signed in as ({@link
 * IamAuthorizedActions#authTokenAction(String, String)}), and the caller is the credential that signed the token,
 * checked on each resource as {@link IamEnforcementFilter#authorizeSignedCaller} checks a signed request, with the
 * resource's tags as condition keys and its own policy deciding beside the caller's where its service holds one. The
 * connection's address goes under each key the generated global condition keys table says takes the requester's IP
 * address ({@link IamGlobalConditionKeys#requesterAddressKeys}) where the guide lists that key for one of the
 * resources' types ({@link IamAuthorizedActions#authTokenContextKeys}): "When using IAM authentication with
 * replication groups, aws:SourceIp and aws:ResourceTag/%s (from associated replication groups and users) are
 * supported". Nothing is checked with IAM enforcement off.
 */
@ApplicationScoped
public class IamAuthTokenAuthorizer {

    private static final Logger LOG = Logger.getLogger(IamAuthTokenAuthorizer.class);
    private static final String CREDENTIAL = "X-Amz-Credential";

    private final IamEnforcementFilter iamEnforcement;

    @Inject
    public IamAuthTokenAuthorizer(IamEnforcementFilter iamEnforcement) {
        this.iamEnforcement = iamEnforcement;
    }

    /**
     * Whether the caller who signed the token whose query string is {@code rawQuery}, its signature already verified,
     * may connect to each of {@code resources}: the cache, cluster or database user it signs in to and, where its guide
     * grants the action on it too, the user it signs in as, all of one namespace and account, from {@code sourceIp}, the
     * address the connection came from, or null where it names none. The check runs as that account, in the first
     * resource's Region, since a proxy signs a user in on a thread of its own. Refused when there is no resource to
     * check, the resources are not of one namespace and account, or the table names no action for their namespace. The
     * Region is the first resource's, the cache or cluster: an ElastiCache user persisted before its ARN was stored is
     * named by the default-Region ARN it is reported with, wherever its cache is. A failure inside Floci is thrown rather
     * than taken for a refusal.
     */
    public boolean allows(String rawQuery, List<String> resources, String sourceIp) {
        return refusal(rawQuery, null, resources, sourceIp).isEmpty();
    }

    /**
     * Why the caller who signed the token whose query string is {@code rawQuery} may not sign in as {@code role}, the
     * database role or user the token names, to each of {@code resources}, as {@link #allows} checks it with the action
     * the table names for that role; empty when it may. The refusal is the message the check is refused with: "User:
     * <caller> is not authorized to perform: <action> on resource: <resource>" and the policy type that refused it,
     * where a policy did.
     */
    public Optional<String> refusal(String rawQuery, String role, List<String> resources, String sourceIp) {
        if (!iamEnforcement.enforces()) {
            return Optional.empty();
        }
        if (rawQuery == null || resources == null || resources.isEmpty()) {
            return Optional.of("The token names no query string or no resource to connect to");
        }
        AwsArnUtils.Arn target;
        try {
            target = AwsArnUtils.parse(resources.getFirst());
            for (String resource : resources) {
                AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
                if (!arn.service().equals(target.service()) || !arn.accountId().equals(target.accountId())) {
                    return Optional.of("The resources to connect to are not of one namespace and account");
                }
            }
        } catch (IllegalArgumentException e) {
            return Optional.of("A resource to connect to is no ARN");
        }
        String action = IamAuthorizedActions.authTokenAction(target.service(), role);
        String credential = SigV4RequestValidator.queryParameter(rawQuery, CREDENTIAL);
        if (action == null || credential == null) {
            return Optional.of("The token names no credential, or " + target.service() + " no action to connect");
        }
        String authorization = IamEnforcementFilter.requestAuthorization(null,
                new MultivaluedHashMap<>(Map.of(CREDENTIAL, credential)));
        Map<String, List<String>> context = new HashMap<>();
        if (sourceIp != null) {
            for (String key : IamGlobalConditionKeys.requesterAddressKeys()) {
                if (carries(target.service(), resources, key)) {
                    context.put(key, List.of(sourceIp));
                }
            }
        }
        return RequestScopes.callAs(target.accountId(), target.region(), () -> {
            for (String resource : resources) {
                try {
                    iamEnforcement.authorizeSignedCaller(authorization, action, resource, context);
                } catch (AwsException e) {
                    if (e.getHttpStatus() >= 500) {
                        throw e;
                    }
                    LOG.debugv("IAM authentication token refused {0} on {1}: {2}", action,
                            SigV4RequestValidator.sanitizeForLog(resource),
                            SigV4RequestValidator.sanitizeForLog(e.getMessage()));
                    return Optional.of(e.getMessage());
                }
            }
            return Optional.<String>empty();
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
