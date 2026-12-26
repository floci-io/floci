package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.iam.IamAuthorizedActions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Optional;
import java.util.function.BiFunction;

/**
 * Decides the requests a bulk put items operation has DynamoDB make to Amazon S3 while it runs. The DynamoDB developer
 * guide: "DynamoDB uses the caller's credentials to access Amazon S3, so the caller's principal, not a DynamoDB service
 * principal, needs bucket access", the actions it lists for the input and the output, which the generated table gives
 * StartBulkPutItems by the member naming each ({@link IamAuthorizedActions#callerRunRequests}), and "the operation
 * fails with S3AccessDenied".
 */
@ApplicationScoped
public class DynamoDbBulkCallerAccess {

    static final String OPERATION = "StartBulkPutItems";
    static final String INPUT = "InputS3Configuration";
    static final String OUTPUT = "OutputS3Configuration";
    private static final String NAMESPACE = "dynamodb";

    private final IamEnforcementFilter iamEnforcement;

    @Inject
    public DynamoDbBulkCallerAccess(IamEnforcementFilter iamEnforcement) {
        this.iamEnforcement = iamEnforcement;
    }

    /**
     * The caller of the current request, as an operation it starts reads and writes as it: decided on the worker's
     * thread after the request was answered, against the policies IAM holds when asked
     * ({@link IamEnforcementFilter#serviceRequestCheck}). Unchecked with IAM enforcement off.
     */
    Caller currentCaller() {
        return iamEnforcement.enforces() ? new Caller(iamEnforcement.serviceRequestCheck()) : Caller.UNCHECKED;
    }

    /** A caller an operation reads and writes Amazon S3 as, {@code check} deciding each request it makes. */
    record Caller(BiFunction<String, String, Optional<String>> check) {

        static final Caller UNCHECKED = new Caller((action, resource) -> Optional.empty());

        /**
         * Throws S3's {@code AccessDenied}, the refusal its message, for the first request made on {@code arn} for what
         * the member {@code member} of the StartBulkPutItems request names that the caller may not make: each the
         * table gives the member whose ARN formats describe {@code arn}, in its order.
         */
        void requireAllowed(String member, String arn) {
            for (IamAuthorizedActions.RunRequest request
                    : IamAuthorizedActions.callerRunRequests(NAMESPACE, OPERATION, member)) {
                if (!request.describes(arn)) {
                    continue;
                }
                Optional<String> refusal = check.apply(request.action(), arn);
                if (refusal.isPresent()) {
                    throw new AwsException("AccessDenied", refusal.get(), 403);
                }
            }
        }
    }
}
