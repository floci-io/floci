package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Decides the requests a bulk put items operation has DynamoDB make to Amazon S3 while it runs. The DynamoDB developer
 * guide: "DynamoDB uses the caller's credentials to access Amazon S3, so the caller's principal, not a DynamoDB service
 * principal, needs bucket access", the actions it lists for the input and the output, which the generated table gives
 * StartBulkPutItems by the member naming each ({@link IamAuthorizedActions#callerRunRequests}), and "the operation
 * fails with S3AccessDenied". Each such request is S3's own, so the requests S3 makes to AWS KMS as its caller for it
 * are the caller's to make too ({@link IamAuthorizedActions#forwarded}): a read of an object under a KMS key needs
 * {@code kms:Decrypt} on the key, a write under one {@code kms:GenerateDataKey}, as the page's {@code AllowKMSAccess}
 * statement grants "If you use AWS KMS encryption on the Amazon S3 objects". The page also says "DynamoDB checks the
 * caller's permissions again while the operation runs", which the generated table gives StartBulkPutItems
 * ({@link IamAuthorizedActions#callerRunChecks}) with the code a lost one fails the operation with; the guide's table
 * of failure codes gives the code of a lost key "an AWS KMS key for the table or the Amazon S3 objects", so the
 * generated check fails a refused request S3 makes to AWS KMS for an object with it too
 * ({@link IamAuthorizedActions.RunCheck#failsThrough}).
 */
@ApplicationScoped
public class DynamoDbBulkCallerAccess {

    static final String OPERATION = "StartBulkPutItems";
    static final String INPUT = "InputS3Configuration";
    static final String OUTPUT = "OutputS3Configuration";
    private static final String NAMESPACE = "dynamodb";

    private final IamEnforcementFilter iamEnforcement;
    private final S3Service s3Service;

    @Inject
    public DynamoDbBulkCallerAccess(IamEnforcementFilter iamEnforcement, S3Service s3Service) {
        this.iamEnforcement = iamEnforcement;
        this.s3Service = s3Service;
    }

    /**
     * The caller of the current request, as an operation it starts reads and writes as it: decided on the worker's
     * thread after the request was answered, against the policies IAM holds when asked
     * ({@link IamEnforcementFilter#serviceRequestCheck}, {@link IamEnforcementFilter#forwardedRequestCheck}), and
     * checked again for what it started ({@link IamEnforcementFilter#operationRecheck}). Unchecked with IAM enforcement
     * off.
     */
    Caller currentCaller() {
        return iamEnforcement.enforces()
                ? new Caller(iamEnforcement.serviceRequestCheck(), iamEnforcement.forwardedRequestCheck(),
                        s3Service::forwardedKmsRequest, iamEnforcement.operationRecheck())
                : Caller.UNCHECKED;
    }

    /**
     * A caller an operation reads and writes Amazon S3 as: {@code check} deciding each request it makes, and
     * {@code forwarded} each S3 makes to AWS KMS for one, with the body {@code keyRequest} writes for a key;
     * {@code recheck} asking again what the operation's start decided.
     */
    record Caller(BiFunction<String, String, Optional<String>> check,
                  IamEnforcementFilter.ForwardedRequestCheck forwarded,
                  BiFunction<IamAuthorizedActions.ForwardedContext, S3Service.NamedKmsKey, JsonNode> keyRequest,
                  IamEnforcementFilter.OperationRecheck recheck) {

        static final Caller UNCHECKED = new Caller((action, resource) -> Optional.empty(),
                IamEnforcementFilter.ForwardedRequestCheck.UNCHECKED, (context, key) -> null,
                IamEnforcementFilter.OperationRecheck.UNCHECKED);

        /**
         * Throws, with the code the table gives it as its error code and the refusal as its message, for the first of
         * what the service checks again of the caller while the operation runs that it no longer allows, in the
         * table's order: each action on {@code table}, the table the operation writes to, and the requests the
         * operation makes to another service on what the table holds (its customer managed key's).
         */
        void requireStillAllowed(String table) {
            for (IamAuthorizedActions.RunCheck check : IamAuthorizedActions.callerRunChecks(NAMESPACE, OPERATION)) {
                if (check.describes(table)) {
                    lost(check, recheck.action(check.action(), table));
                }
                for (IamAuthorizedActions.HeldUse held : IamAuthorizedActions.heldUses(NAMESPACE + ":" + OPERATION)) {
                    if (check.asksAgain(held)) {
                        lost(check, recheck.held(held, table));
                    }
                }
            }
        }

        private static void lost(IamAuthorizedActions.RunCheck check, Optional<String> refusal) {
            if (refusal.isPresent()) {
                throw new OperationFailure(check.failureCode(), refusal.get());
            }
        }

        /**
         * Throws S3's {@code AccessDenied}, the refusal its message, for the first request made on {@code arn} for what
         * the member {@code member} of the StartBulkPutItems request names that the caller may not make: each the
         * table gives the member whose ARN formats describe {@code arn}, in its order.
         */
        void requireAllowed(String member, String arn) {
            for (IamAuthorizedActions.RunRequest request : describing(member, arn)) {
                refuse(check.apply(request.action(), arn));
            }
        }

        /**
         * Throws, the refusal its message, for the first request S3 makes to AWS KMS as the caller, for those
         * {@link #requireAllowed(String, String)} decides, that the caller may not make, on {@code key}: the KMS key
         * the object is read or written under, null for none, as {@link S3Service#objectKmsKey(S3Object)} and
         * {@link S3Service#creationKmsKey} answer. It fails the operation with the code of the check the table fails
         * it through ({@link IamAuthorizedActions.RunCheck#failsThrough}), and is S3's {@code AccessDenied} where
         * none does. The key is looked up only where a request is decided on it, so never with IAM enforcement off.
         */
        void requireKeyAllowed(String member, String arn, Supplier<S3Service.NamedKmsKey> key) {
            if (forwarded == IamEnforcementFilter.ForwardedRequestCheck.UNCHECKED) {
                return;
            }
            List<IamAuthorizedActions.RunRequest> requests = describing(member, arn);
            if (requests.stream().allMatch(request -> forwardedFor(request.action()).isEmpty())) {
                return;
            }
            S3Service.NamedKmsKey named = key.get();
            if (named == null) {
                return;
            }
            for (IamAuthorizedActions.RunRequest request : requests) {
                for (IamAuthorizedActions.Forwarded use : forwardedFor(request.action())) {
                    Optional<String> refusal = forwarded.refusal(use, named.name(), named.account(), named.region(),
                            keyRequest.apply(use.context(), named));
                    if (refusal.isPresent()) {
                        throw keyRefused(request.action(), use, refusal.get());
                    }
                }
            }
        }

        /**
         * What a refusal of {@code use}, a request S3 makes to AWS KMS for {@code action}'s, throws: the failure with
         * the code of the first check the table fails it through, S3's {@code AccessDenied} where none does.
         */
        private static AwsException keyRefused(String action, IamAuthorizedActions.Forwarded use, String refusal) {
            return IamAuthorizedActions.callerRunChecks(NAMESPACE, OPERATION).stream()
                    .filter(check -> check.failsThrough(action, use))
                    .<AwsException>map(check -> new OperationFailure(check.failureCode(), refusal))
                    .findFirst()
                    .orElseGet(() -> accessDenied(refusal));
        }

        /** The requests the table gives the member {@code member} whose ARN formats describe {@code arn}. */
        private static List<IamAuthorizedActions.RunRequest> describing(String member, String arn) {
            return IamAuthorizedActions.callerRunRequests(NAMESPACE, OPERATION, member).stream()
                    .filter(request -> request.describes(arn)).toList();
        }

        private static void refuse(Optional<String> refusal) {
            if (refusal.isPresent()) {
                throw accessDenied(refusal.get());
            }
        }

        private static AwsException accessDenied(String refusal) {
            return new AwsException("AccessDenied", refusal, 403);
        }

        /**
         * The requests S3 makes to another service as its caller for {@code action}'s request: those of the operation
         * the action is named after where the table has that operation checked as the action
         * ({@link IamAuthorizedActions#actionFor}), the GetObject and PutObject the worker makes.
         */
        private static List<IamAuthorizedActions.Forwarded> forwardedFor(String action) {
            int colon = action.indexOf(':');
            String operation = action.substring(colon + 1);
            return action.equals(IamAuthorizedActions.actionFor(action.substring(0, colon), operation))
                    ? IamAuthorizedActions.forwarded(action) : List.of();
        }
    }

    /**
     * A refusal that fails the operation with its own code, the one the generated table gives it
     * ({@link IamAuthorizedActions#callerRunChecks}): never a bucket's or an object's failure.
     */
    static final class OperationFailure extends AwsException {

        OperationFailure(String code, String refusal) {
            super(code, refusal, 403);
        }
    }
}
