package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorMessages;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.iam.IamAuthorizedActions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Checks the requests Step Functions makes to KMS as the caller of an operation on data encrypted with a customer
 * managed key: "When an IAM role or user calls the Step Functions API, the Step Functions service calls AWS KMS on
 * behalf of the API caller. In this case, you must grant AWS KMS permission to the API caller." Which actions an
 * operation needs, what leaves them out and the encryption context they carry come from the generated table
 * ({@link IamAuthorizedActions#forwarded}); only the key is Step Functions' to name.
 */
@ApplicationScoped
public class StepFunctionsKeyAuthorizer {

    private static final int KMS_REFUSAL_STATUS = 400;

    private final IamEnforcementFilter iamEnforcementFilter;

    @Inject
    public StepFunctionsKeyAuthorizer(IamEnforcementFilter iamEnforcementFilter) {
        this.iamEnforcementFilter = iamEnforcementFilter;
    }

    /**
     * Checks the caller {@code authorization} names for what {@code operation} needs on {@code key}, in the order the
     * table gives it. A key named by its id or an alias is read in the account and Region of the state machine or
     * activity it encrypts.
     *
     * @throws AwsException {@code KmsAccessDeniedException} with KMS's message when the caller's policies or the key's
     *         refuse one of the actions
     */
    void authorize(String operation, JsonNode request, String authorization, EncryptionKey key) {
        if (authorization == null || !iamEnforcementFilter.enforces()) {
            return;
        }
        AwsArnUtils.Arn resource = AwsArnUtils.parse(key.resourceArn());
        for (IamAuthorizedActions.Forwarded use : IamAuthorizedActions.forwarded("states:" + operation)) {
            if (!use.madeFor(request)) {
                continue;
            }
            iamEnforcementFilter.forwardedRefusal(authorization, use, key.keyId(), resource.accountId(),
                    resource.region(), kmsRequest(use.context(), key)).ifPresent(refusal -> {
                        throw new AwsException("KmsAccessDeniedException",
                                AwsErrorMessages.relayed(refusal, "Kms", KMS_REFUSAL_STATUS), KMS_REFUSAL_STATUS);
                    });
        }
    }

    /** The body of the request Step Functions sends KMS: its encryption context; null where the table gives none. */
    private static ObjectNode kmsRequest(IamAuthorizedActions.ForwardedContext context, EncryptionKey key) {
        if (context == null) {
            return null;
        }
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        request.putObject(context.member()).put(context.key(), key.resourceArn());
        return request;
    }
}
