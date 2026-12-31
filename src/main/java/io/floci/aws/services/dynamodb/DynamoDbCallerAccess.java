package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Decides the requests a bulk put items operation, an import and an export have DynamoDB make to Amazon S3 as their
 * caller while they run. The DynamoDB developer guide's import and export pages give the policy of a caller starting
 * one, its Amazon S3 actions beside the operation ("You can import data from any Amazon S3 bucket you have permission
 * to read from"), which the generated table gives ImportTable and ExportTableToPointInTime
 * ({@link IamAuthorizedActions#callerRequests}). For a bulk put items operation the guide says: "DynamoDB uses the
 * caller's credentials to access Amazon S3, so the caller's principal, not a DynamoDB service principal, needs bucket
 * access", the actions it lists for the input and the output, which the generated table gives StartBulkPutItems by the
 * member naming each ({@link IamAuthorizedActions#callerRunRequests}), and "the operation fails with S3AccessDenied".
 * Each such request is S3's own, so the requests S3 makes to AWS KMS as its caller for it are the caller's to make too
 * ({@link IamAuthorizedActions#forwarded}): a read of an object under a KMS key needs {@code kms:Decrypt} on the key, a
 * write under one {@code kms:GenerateDataKey}, as the bulk page's {@code AllowKMSAccess} statement grants "If you use
 * AWS KMS encryption on the Amazon S3 objects", and the import page asks "make sure that the role or user initiating
 * the import has access to decrypt using the AWS KMS key". The bulk page also says "DynamoDB checks the
 * caller's permissions again while the operation runs", which the generated table gives StartBulkPutItems
 * ({@link IamAuthorizedActions#callerRunChecks}) with the code a lost one fails the operation with; the guide's table
 * of failure codes gives the code of a lost key "an AWS KMS key for the table or the Amazon S3 objects", so the
 * generated check fails a refused request S3 makes to AWS KMS for an object with it too
 * ({@link IamAuthorizedActions.RunCheck#failsThrough}). An operation another service calls as a role it acts as (an
 * API Gateway integration's, a Step Functions task's) has that role as its caller ({@link #asRole}).
 */
@ApplicationScoped
public class DynamoDbCallerAccess {

    static final String OPERATION = "StartBulkPutItems";
    static final String IMPORT_OPERATION = "ImportTable";
    static final String EXPORT_OPERATION = "ExportTableToPointInTime";
    static final String INPUT = "InputS3Configuration";
    static final String OUTPUT = "OutputS3Configuration";
    private static final String NAMESPACE = "dynamodb";
    private static final ThreadLocal<Caller> ROLE_CALLER = new ThreadLocal<>();

    private final IamEnforcementFilter iamEnforcement;
    private final S3Service s3Service;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public DynamoDbCallerAccess(IamEnforcementFilter iamEnforcement, S3Service s3Service,
                                RoleResourceAccessAuthorizer roleAccess) {
        this.iamEnforcement = iamEnforcement;
        this.s3Service = s3Service;
        this.roleAccess = roleAccess;
    }

    /**
     * Runs {@code call}, an operation another service calls in {@code region} as the role {@code roleArn} it acts
     * as, with the role as the caller the operation reads and writes as ({@link #currentCaller}): each request it
     * makes as its caller decided for the role ({@link RoleResourceAccessAuthorizer#requestCheck}), as is each S3
     * makes to AWS KMS for one ({@link RoleResourceAccessAuthorizer#forwardedRequestCheck}), and what it checks again
     * while it runs ({@link RoleResourceAccessAuthorizer#operationRecheck}). The import page asks "make sure that the
     * role or user initiating the import has access to decrypt using the AWS KMS key".
     */
    <T> T asRole(String roleArn, String region, Callable<T> call) throws Exception {
        Caller previous = ROLE_CALLER.get();
        ROLE_CALLER.set(iamEnforcement.enforces()
                ? new Caller(roleAccess.requestCheck(roleArn, region), roleAccess.forwardedRequestCheck(roleArn),
                        s3Service::forwardedKmsRequest, roleAccess.operationRecheck(roleArn, region))
                : Caller.UNCHECKED);
        try {
            return call.call();
        } finally {
            if (previous == null) {
                ROLE_CALLER.remove();
            } else {
                ROLE_CALLER.set(previous);
            }
        }
    }

    /**
     * The caller of the current request, as an operation it starts reads and writes as it: decided on the worker's
     * thread after the request was answered, against the policies IAM holds when asked
     * ({@link IamEnforcementFilter#callerRequestCheck}, {@link IamEnforcementFilter#forwardedRequestCheck}), and
     * checked again for what it started ({@link IamEnforcementFilter#operationRecheck}); the role of an operation
     * another service calls as it ({@link #asRole}). Unchecked with IAM enforcement off.
     */
    Caller currentCaller() {
        Caller role = ROLE_CALLER.get();
        if (role != null) {
            return role;
        }
        return iamEnforcement.enforces()
                ? new Caller(iamEnforcement.callerRequestCheck(), iamEnforcement.forwardedRequestCheck(),
                        s3Service::forwardedKmsRequest, iamEnforcement.operationRecheck())
                : Caller.UNCHECKED;
    }

    /**
     * A caller an operation reads and writes Amazon S3 as: {@code check} deciding each request it makes, called via the
     * service the table says makes it, and {@code forwarded} each S3 makes to AWS KMS for one, called via that service
     * and then S3, with the body {@code keyRequest} writes for a key; {@code recheck} asking again what the
     * operation's start decided.
     */
    record Caller(IamEnforcementFilter.CallerRequestCheck check,
                  IamEnforcementFilter.ForwardedRequestCheck forwarded,
                  BiFunction<IamAuthorizedActions.ForwardedContext, S3Service.NamedKmsKey, JsonNode> keyRequest,
                  IamEnforcementFilter.OperationRecheck recheck) {

        static final Caller UNCHECKED = new Caller(IamEnforcementFilter.CallerRequestCheck.UNCHECKED,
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
            requireEach(describing(member, arn), arn);
        }

        /**
         * Throws S3's {@code AccessDenied}, the refusal its message, for the first request {@code operation} makes on
         * {@code arn} that the caller may not make: each the table gives the operation
         * ({@link IamAuthorizedActions#callerRequests}) whose ARN formats describe {@code arn}, in its order.
         */
        void requireRequestAllowed(String operation, String arn) {
            requireEach(requested(operation, arn), arn);
        }

        /** Throws S3's {@code AccessDenied}, the refusal its message, for the first of {@code requests} refused. */
        private void requireEach(List<IamAuthorizedActions.RunRequest> requests, String arn) {
            for (IamAuthorizedActions.RunRequest request : requests) {
                refuse(check.refusal(request.endpoint(), request.action(), arn));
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
            requireKeys(OPERATION, describing(member, arn), arn, key);
        }

        /**
         * As {@link #requireKeyAllowed}, for the requests {@link #requireRequestAllowed} decides for
         * {@code operation}: a refusal is S3's {@code AccessDenied} unless the table has the operation checked again
         * through the request.
         */
        void requireRequestKeyAllowed(String operation, String arn, Supplier<S3Service.NamedKmsKey> key) {
            requireKeys(operation, requested(operation, arn), arn, key);
        }

        private void requireKeys(String operation, List<IamAuthorizedActions.RunRequest> requests, String arn,
                                 Supplier<S3Service.NamedKmsKey> key) {
            if (forwarded == IamEnforcementFilter.ForwardedRequestCheck.UNCHECKED) {
                return;
            }
            if (requests.stream().allMatch(request -> forwardedFor(request.action()).isEmpty())) {
                return;
            }
            S3Service.NamedKmsKey named = key.get();
            if (named == null) {
                return;
            }
            for (IamAuthorizedActions.RunRequest request : requests) {
                for (IamAuthorizedActions.Forwarded use : forwardedFor(request.action())) {
                    Optional<String> refusal = forwarded.refusal(request.endpoint(), use, named.name(),
                            named.account(), named.region(), keyRequest.apply(use.context(), named));
                    if (refusal.isPresent()) {
                        throw keyRefused(operation, request.action(), use, refusal.get());
                    }
                }
            }
        }

        /**
         * What a refusal of {@code use}, a request S3 makes to AWS KMS for {@code action}'s, throws: the failure with
         * the code of the first check the table gives {@code operation} that it fails through, S3's
         * {@code AccessDenied} where none does.
         */
        private static AwsException keyRefused(String operation, String action, IamAuthorizedActions.Forwarded use,
                                               String refusal) {
            return IamAuthorizedActions.callerRunChecks(NAMESPACE, operation).stream()
                    .filter(check -> check.failsThrough(action, use))
                    .<AwsException>map(check -> new OperationFailure(check.failureCode(), refusal))
                    .findFirst()
                    .orElseGet(() -> accessDenied(refusal));
        }

        /** The requests the table gives {@code operation} whose ARN formats describe {@code arn}. */
        private static List<IamAuthorizedActions.RunRequest> requested(String operation, String arn) {
            return IamAuthorizedActions.callerRequests(NAMESPACE, operation).stream()
                    .filter(request -> request.describes(arn)).toList();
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
