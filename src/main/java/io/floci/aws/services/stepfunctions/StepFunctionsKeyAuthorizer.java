package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorMessages;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;

/**
 * Checks the requests made to KMS for data encrypted with a customer managed key: those Step Functions makes as the
 * caller of an operation, and those an execution's role makes. "When an IAM role or user calls the Step Functions API,
 * the Step Functions service calls AWS KMS on behalf of the API caller. In this case, you must grant AWS KMS
 * permission to the API caller. When an execution role calls AWS KMS directly, you must grant AWS KMS permissions on
 * the execution role." Which actions an operation or an execution needs, what leaves them out and the encryption
 * context they carry come from the generated table ({@link IamAuthorizedActions#forwarded},
 * {@link IamAuthorizedActions#executionRole}); only the key is Step Functions' to name.
 */
@ApplicationScoped
public class StepFunctionsKeyAuthorizer {

    private static final int KMS_REFUSAL_STATUS = 400;

    private final IamEnforcementFilter iamEnforcementFilter;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public StepFunctionsKeyAuthorizer(IamEnforcementFilter iamEnforcementFilter,
                                      RoleResourceAccessAuthorizer roleAccess) {
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.roleAccess = roleAccess;
    }

    /** What an execution's role uses a key for, named as the guide names the kind of workflow or task. */
    enum RoleUse {
        STANDARD("Standard"),
        ASYNCHRONOUS_EXPRESS("Asynchronous Express"),
        SYNCHRONOUS_EXPRESS("Synchronous Express"),
        ACTIVITY_TASK("Activity Task");

        private final String kind;

        RoleUse(String kind) {
            this.kind = kind;
        }

        String kind() {
            return kind;
        }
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
        if (authorization == null) {
            return;
        }
        authorizeCaller(operation, request, key, (use, resource, kmsRequest) -> iamEnforcementFilter.forwardedRefusal(
                authorization, use, key.keyId(), resource.accountId(), resource.region(), kmsRequest));
    }

    /**
     * As {@link #authorize}, for a caller no request is signed by: the role {@code roleArn}, which another service
     * calls {@code operation} as, such as an API Gateway integration's credentials or the role of a task.
     *
     * @throws AwsException {@code KmsAccessDeniedException} with KMS's message when the role's policies or the key's
     *         refuse one of the actions, or the role does not exist
     */
    void authorizeCallingRole(String operation, JsonNode request, String roleArn, EncryptionKey key) {
        authorizeCaller(operation, request, key, (use, resource, kmsRequest) -> roleAccess.forwardedRefusal(
                roleArn, use, key.keyId(), resource.accountId(), resource.region(), kmsRequest));
    }

    private void authorizeCaller(String operation, JsonNode request, EncryptionKey key, CallerDecision decision) {
        if (!iamEnforcementFilter.enforces()) {
            return;
        }
        AwsArnUtils.Arn resource = AwsArnUtils.parse(key.resourceArn());
        for (IamAuthorizedActions.Forwarded use : IamAuthorizedActions.forwarded("states:" + operation)) {
            if (!use.madeFor(request)) {
                continue;
            }
            decision.refusal(use, resource, kmsRequest(use.context(), key)).ifPresent(refusal -> {
                throw refused(refusal);
            });
        }
    }

    /** Why a caller may not have one of the requests it needs made to KMS, or nothing. */
    @FunctionalInterface
    private interface CallerDecision {
        Optional<String> refusal(IamAuthorizedActions.Forwarded use, AwsArnUtils.Arn resource, ObjectNode kmsRequest);
    }

    /**
     * Checks the execution role {@code roleArn} for what {@code use} needs on {@code key}, in the order the table gives
     * it. The role is the one making the requests, whoever started the execution.
     *
     * @throws AwsException {@code KmsAccessDeniedException} with KMS's message when the role's policies or the key's
     *         refuse one of the actions, or the role does not exist
     */
    void authorizeRole(String roleArn, RoleUse use, EncryptionKey key) {
        if (!iamEnforcementFilter.enforces()) {
            return;
        }
        AwsArnUtils.Arn resource = AwsArnUtils.parse(key.resourceArn());
        List<IamAuthorizedActions.RoleAction> actions = IamAuthorizedActions.executionRole("states", use.kind());
        if (actions.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives no key action for " + use.kind());
        }
        for (IamAuthorizedActions.RoleAction needed : actions) {
            roleAccess.namedResourceRefusal(roleArn, needed.action(), needed.type(), key.keyId(), resource.accountId(),
                    resource.region(), kmsRequest(needed.context(), key)).ifPresent(refusal -> {
                        throw refused(refusal);
                    });
        }
    }

    private static AwsException refused(String refusal) {
        return new AwsException("KmsAccessDeniedException",
                AwsErrorMessages.relayed(refusal, "Kms", KMS_REFUSAL_STATUS), KMS_REFUSAL_STATUS);
    }

    /** The body of the request sent to KMS: its encryption context; null where the table gives none. */
    private static ObjectNode kmsRequest(IamAuthorizedActions.ForwardedContext context, EncryptionKey key) {
        if (context == null) {
            return null;
        }
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        request.putObject(context.member()).put(context.key(), key.resourceArn());
        return request;
    }
}
