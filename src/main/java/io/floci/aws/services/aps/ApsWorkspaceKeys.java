package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorMessages;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.KmsJsonHandler;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * The requests AMP makes to AWS KMS for a workspace created with a customer managed key. The AMP user guide's
 * "Encryption at rest" page: "When you create an Amazon Managed Service for Prometheus workspace encrypted with a
 * customer managed key, Amazon Managed Service for Prometheus creates the three grants on your behalf by sending
 * CreateGrant requests to AWS KMS", made as the caller, as its AWS CloudTrail examples show, as is the DescribeKey that
 * checks the key. Which requests those are, and the members each sends, come from the generated table
 * ({@link IamAuthorizedActions#forwarded}); only the key is the workspace's to name.
 */
@ApplicationScoped
class ApsWorkspaceKeys {

    private final IamEnforcementFilter iam;
    private final KmsService kms;
    private final KmsJsonHandler kmsHandler;

    @Inject
    ApsWorkspaceKeys(IamEnforcementFilter iam, KmsService kms, KmsJsonHandler kmsHandler) {
        this.iam = iam;
        this.kms = kms;
        this.kmsHandler = kmsHandler;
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
        if (authorization != null && iam.enforces()) {
            // Sent from AMP's endpoint in the request's Region, which kms:ViaService names.
            for (IamAuthorizedActions.Forwarded use : IamAuthorizedActions.forwarded(namespaced(operation))) {
                iam.forwardedRefusal(authorization, use, keyArn, key.accountId(), region,
                        request(use, keyArn, region)).ifPresent(refusal -> {
                            throw new AwsException("AccessDeniedException", refusal, 403);
                        });
            }
        }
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
     * @return what retires, as AMP, the grants made, for a workspace that is then not stored
     * @throws AwsException {@code ValidationException} with AWS KMS's message where AWS KMS refuses a request, the
     *         grants made before it retired
     */
    Runnable make(String operation, String keyArn, String region) {
        if (keyArn == null) {
            return () -> { };
        }
        AwsArnUtils.Arn key = AwsArnUtils.parse(keyArn);
        List<String> grants = new ArrayList<>();
        Runnable retire = () -> grants.forEach(grant -> RequestScopes.callAsService(key.accountId(), region, () -> {
            kms.retireGrant(null, keyArn, grant, region);
            return null;
        }));
        try {
            for (IamAuthorizedActions.Forwarded use : IamAuthorizedActions.forwarded(namespaced(operation))) {
                JsonNode request = request(use, keyArn, region);
                Response made = RequestScopes.callAsService(key.accountId(), region,
                        () -> kmsHandler.handle(kmsOperation(use), request, region));
                // The grant a CreateGrant answers with, by the id its response gives it.
                if (made.getEntity() instanceof JsonNode answer && answer.path("GrantId").isString()) {
                    grants.add(answer.path("GrantId").asString());
                }
            }
        } catch (AwsException e) {
            retire.run();
            throw unusable(e);
        }
        return retire;
    }

    /** The error AMP answers a request with whose key AWS KMS refuses with {@code error}, as the model gives it. */
    private static AwsException unusable(AwsException error) {
        return new AwsException("ValidationException",
                AwsErrorMessages.relayed(error.getMessage(), "Kms", error.getHttpStatus()), 400);
    }

    /**
     * The request AMP sends for {@code use}: the members the table gives it, sent from AMP's endpoint in
     * {@code region}, and the key, under each key member the AWS KMS operation requires.
     */
    private static JsonNode request(IamAuthorizedActions.Forwarded use, String keyArn, String region) {
        String via = AwsPartitions.forRegionOrCommercial(region).regionalHostname(use.endpoint(), region);
        return KmsJsonHandler.requestForKey(kmsOperation(use), keyArn, use.requestSentFrom(via));
    }

    private static String kmsOperation(IamAuthorizedActions.Forwarded use) {
        return use.action().substring(use.action().indexOf(':') + 1);
    }

    private static String namespaced(String operation) {
        return ApsService.NAMESPACE + ":" + operation;
    }
}
