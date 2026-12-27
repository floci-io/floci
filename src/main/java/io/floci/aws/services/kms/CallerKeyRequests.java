package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamAuthorizedActions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * The requests a service makes to AWS KMS as the caller of its own operation, for the customer managed key the operation
 * names: AMP's for a workspace, Amazon MWAA's for an environment. Which requests those are, and the members each sends,
 * come from the generated table ({@link IamAuthorizedActions#forwarded}); only the key is the caller's to name.
 */
@ApplicationScoped
public class CallerKeyRequests {

    private static final Logger LOG = Logger.getLogger(CallerKeyRequests.class);

    private final IamEnforcementFilter iam;
    private final KmsService kms;
    private final KmsJsonHandler kmsHandler;

    @Inject
    public CallerKeyRequests(IamEnforcementFilter iam, KmsService kms, KmsJsonHandler kmsHandler) {
        this.iam = iam;
        this.kms = kms;
        this.kmsHandler = kmsHandler;
    }

    /**
     * Checks the caller {@code authorization} names for each request {@code operation} makes for {@code key}, in the
     * order the table gives them, sent from the service's endpoint in {@code region}, which {@code kms:ViaService}
     * names. Nothing is checked for a request naming no credential, or with IAM enforcement off.
     *
     * @param operation the service's operation, {@code aps:CreateWorkspace}
     * @param key       the key's ID or ARN
     * @param account   the key's account, or null for the caller's
     * @param request   the operation's own request, whose members the table's requests can name, or null
     * @throws AwsException {@code AccessDeniedException} with AWS KMS's message where the caller's policies or the
     *         key's refuse one of the requests
     */
    public void authorize(String operation, String key, String account, String region, String authorization,
                          JsonNode request) {
        if (authorization == null || !iam.enforces()) {
            return;
        }
        for (IamAuthorizedActions.Forwarded use : IamAuthorizedActions.forwarded(operation)) {
            iam.forwardedRefusal(authorization, use, key, account, region, sent(use, key, region, request))
                    .ifPresent(refusal -> {
                        throw new AwsException("AccessDeniedException", refusal, 403);
                    });
        }
    }

    /**
     * Makes each request {@code operation} makes for {@code key}, in {@code account}, as the service, with none of the
     * caller's credentials, once {@link #authorize} has passed.
     *
     * @return the ids of the grants made
     * @throws AwsException AWS KMS's, where it refuses a request, the grants made before it retired
     */
    public List<String> make(String operation, String key, String account, String region, JsonNode request) {
        List<String> grants = new ArrayList<>();
        try {
            for (IamAuthorizedActions.Forwarded use : IamAuthorizedActions.forwarded(operation)) {
                JsonNode sent = sent(use, key, region, request);
                Response made = RequestScopes.callAsService(account, region,
                        () -> kmsHandler.handle(kmsOperation(use), sent, region));
                // The grant a CreateGrant answers with, by the id its response gives it.
                if (made.getEntity() instanceof JsonNode answer && answer.path("GrantId").isString()) {
                    grants.add(answer.path("GrantId").asString());
                }
            }
        } catch (RuntimeException e) {
            undo(grants, key, account, region);
            throw e;
        }
        return grants;
    }

    /** Retires each of the grants it can: the caller gets the error that stopped the rest, not one of these. */
    private void undo(List<String> grants, String key, String account, String region) {
        for (String grant : grants) {
            try {
                retire(List.of(grant), key, account, region);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not retire grant {0} on KMS key {1}", grant, key);
            }
        }
    }

    /** Retires, as the service, the grants {@link #make} made. */
    public void retire(List<String> grants, String key, String account, String region) {
        grants.forEach(grant -> RequestScopes.callAsService(account, region, () -> {
            // RetireGrant names a key by its ARN alone.
            String arn = AwsArnUtils.isArn(key) ? key : kms.describeKey(key, region).getArn();
            kms.retireGrant(null, arn, grant, region);
            return null;
        }));
    }

    /**
     * The request sent for {@code use}: the members the table gives it, and the key, under each key member the AWS KMS
     * operation requires.
     */
    private static JsonNode sent(IamAuthorizedActions.Forwarded use, String key, String region, JsonNode request) {
        String principal = ServicePrincipals.of(use.endpoint() + "." + region);
        return KmsJsonHandler.requestForKey(kmsOperation(use), key, use.requestSentBy(principal, request));
    }

    private static String kmsOperation(IamAuthorizedActions.Forwarded use) {
        return use.action().substring(use.action().indexOf(':') + 1);
    }
}
