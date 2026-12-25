package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorMessages;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The requests AMP makes to AWS KMS for a workspace created with a customer managed key. The AMP user guide's
 * "Encryption at rest" page: "When you create an Amazon Managed Service for Prometheus workspace encrypted with a
 * customer managed key, Amazon Managed Service for Prometheus creates the three grants on your behalf by sending
 * CreateGrant requests to AWS KMS", made as the caller, as its AWS CloudTrail examples show, as is the DescribeKey that
 * checks the key. Which requests those are, and the members each sends, come from the generated table
 * ({@link IamAuthorizedActions#forwarded}); only the key is the workspace's to name.
 *
 * <p>What AMP can then do with the workspace's data is {@link #access}'s: the same page says that once AMP cannot use
 * the key, "the workspace data is no longer accessible. New data being sent to the workspace will not be accessible and
 * may be permanently lost", that restoring AMP's access to the key gets the data back and starts receiving new data
 * again, and that "If you revoke a grant, it can't be recreated, and the data in the workspace is lost permanently".
 */
@ApplicationScoped
class ApsWorkspaceKeys {

    /**
     * The tenant a read of a workspace whose key AMP cannot use is served from: one no write ever reaches, so Cortex
     * answers each API as for a workspace holding no data. Having no {@code _}, it is never read as a workspace's own
     * tenant, {@code <accountId>_<workspaceId>}, by what maps Cortex's tenants back to workspaces.
     */
    static final String UNREADABLE_TENANT = "floci-unreadable";

    private final CallerKeyRequests requests;
    private final KmsService kms;
    private final CortexAdminClient cortex;
    /** The Cortex, by its generation, each lost tenant's samples were last deleted in. */
    private final Map<String, Long> purged = new ConcurrentHashMap<>();

    @Inject
    ApsWorkspaceKeys(CallerKeyRequests requests, KmsService kms, CortexAdminClient cortex) {
        this.requests = requests;
        this.kms = kms;
        this.cortex = cortex;
    }

    /** What AMP can do with a workspace's data, as its key lets it. */
    enum Access {
        /** The workspace has no customer managed key, or AMP can use it. */
        USABLE,
        /** The key is disabled, scheduled for deletion or otherwise refuses AMP's data keys, until it is usable. */
        UNUSABLE,
        /** AMP's grant on the key is gone, revoked or with the key: the data is lost for good. */
        LOST
    }

    /** The grants AMP made on a workspace's key, by id, and what retires them. */
    record Grants(List<String> ids, Runnable retire) {
        static final Grants NONE = new Grants(List.of(), () -> { });
    }

    /**
     * Checks the caller {@code authorization} names for each request {@code operation} has AMP make to AWS KMS for the
     * key {@code keyArn}, a KMS key's ARN as the model's pattern has it, in the order the table gives them, then the
     * key itself. Nothing for a request naming no key, and the key alone for one naming no credential or with IAM
     * enforcement off. The guide gives no error for either, so each is the one the model gives the operation for it.
     *
     * @throws AwsException {@code AccessDeniedException} with AWS KMS's message where the caller's policies or the
     *         key's refuse one of the requests; {@code ValidationException} with AWS KMS's message for a key AWS KMS
     *         holds nothing under, or one that is not a symmetric encryption key or not enabled
     */
    void authorize(String operation, String keyArn, String region, String authorization) {
        if (keyArn == null) {
            return;
        }
        AwsArnUtils.Arn key = AwsArnUtils.parse(keyArn);
        requests.authorize(namespaced(operation), keyArn, key.accountId(), region, authorization, null);
        kms.dataKeyRefusal(keyArn, key.accountId(), key.region()).ifPresent(refusal -> {
            throw unusable(refusal.error());
        });
    }

    /**
     * Makes, as AMP, each request {@code operation} has AMP make to AWS KMS for the key {@code keyArn}, in the order
     * the table gives them, sent to AWS KMS in the workspace's Region {@code region}, in the key's account, with none
     * of the caller's credentials, once {@link #authorize} has passed: the DescribeKey that, the guide says, verifies
     * "the AWS KMS customer managed key associated with your workspace exists in the account and region", so a key of
     * another Region is refused as AWS KMS refuses its ARN there, and the grant AMP creates on the key, so ListGrants
     * lists it.
     *
     * @return the grants made, and what retires them as AMP, for a workspace that is then not stored
     * @throws AwsException {@code ValidationException} with AWS KMS's message where AWS KMS refuses a request, the
     *         grants made before it retired
     */
    Grants make(String operation, String keyArn, String region) {
        if (keyArn == null) {
            return Grants.NONE;
        }
        AwsArnUtils.Arn key = AwsArnUtils.parse(keyArn);
        try {
            List<String> grants = requests.make(namespaced(operation), keyArn, key.accountId(), region, null);
            return new Grants(grants, () -> requests.retire(grants, keyArn, key.accountId(), region));
        } catch (AwsException e) {
            throw unusable(e);
        }
    }

    /**
     * What AMP can do with the data of {@code workspace}: {@link Access#LOST} once its key is deleted or a grant AMP
     * made on it for the workspace is no longer on it, as a revocation leaves it; else {@link Access#UNUSABLE} while
     * AWS KMS refuses a data key on the key, as for one disabled or scheduled for deletion; else
     * {@link Access#USABLE}. A workspace stored before Floci kept its grants goes by its key alone. A lost workspace's
     * samples are deleted in the Cortex in use, once for each Cortex.
     */
    Access access(PrometheusWorkspace workspace) {
        String keyArn = workspace.getKmsKeyArn();
        if (keyArn == null) {
            return Access.USABLE;
        }
        AwsArnUtils.Arn key = AwsArnUtils.parse(keyArn);
        Optional<KmsService.KeyRefusal> refusal = kms.dataKeyRefusal(keyArn, key.accountId(), key.region());
        // A refusal with no state is for a key AWS KMS no longer holds: the other, an enabled key of another kind,
        // cannot be a workspace's, whose key was checked as a symmetric encryption key when the workspace was created.
        boolean deleted = refusal.isPresent() && refusal.get().keyState() == null;
        if (deleted || grantGone(workspace.getKmsGrantIds(), key)) {
            loseSamples(ApsService.tenant(AwsArnUtils.parse(workspace.getArn()).accountId(),
                    workspace.getWorkspaceId()));
            return Access.LOST;
        }
        return refusal.isPresent() ? Access.UNUSABLE : Access.USABLE;
    }

    /**
     * The tenant a read of {@code workspace}'s samples is served from: its own, {@code tenant}, while AMP can use its
     * key, else {@link #UNREADABLE_TENANT}.
     */
    String readTenant(PrometheusWorkspace workspace, String tenant) {
        return access(workspace) == Access.USABLE ? tenant : UNREADABLE_TENANT;
    }

    // Whether a grant AMP made for the workspace is gone, each read by its id where the key is, not every grant there.
    private boolean grantGone(List<String> grantIds, AwsArnUtils.Arn key) {
        if (grantIds == null) {
            return false;
        }
        return RequestScopes.callAs(key.accountId(), key.region(), () -> grantIds.stream()
                .anyMatch(id -> kms.findNamedGrant(null, id, key.region()).isEmpty()));
    }

    // Once for each Cortex, claimed atomically, so concurrent requests delete once and a Cortex refusing the deletion
    // is not asked again by every request; the next Cortex is, and deletes too what the workspace's recording rules
    // wrote since. With no Cortex in use nothing serves the samples, and the first request under the next one deletes
    // them.
    private void loseSamples(String tenant) {
        Optional<CortexSidecarManager.InUse> inUse = cortex.inUse();
        if (inUse.isEmpty()) {
            return;
        }
        long generation = inUse.get().generation();
        Long before = purged.put(tenant, generation);
        if (before == null || before != generation) {
            cortex.deleteSamples(inUse.get().url(), tenant);
        }
    }

    /** The error AMP answers a request with whose key AWS KMS refuses with {@code error}, as the model gives it. */
    private static AwsException unusable(AwsException error) {
        return ApsRequestShapes.invalidField("kmsKeyArn",
                AwsErrorMessages.relayed(error.getMessage(), "Kms", error.getHttpStatus()));
    }

    private static String namespaced(String operation) {
        return ApsService.NAMESPACE + ":" + operation;
    }
}
