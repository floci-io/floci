package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.bedrock.model.ModelInvocationJob;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.s3.S3ConditionKeys;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides, with IAM enforcement on, whether a batch inference job's service role lets Amazon Bedrock read the job's
 * input and write its output, as the user guide's page on that role gives it
 * (https://docs.aws.amazon.com/bedrock/latest/userguide/batch-iam-sr.html): its trust "allows Amazon Bedrock to assume
 * this role and submit and manage batch inference jobs", with the {@code aws:SourceAccount} and {@code aws:SourceArn}
 * conditions it recommends, and "To allow a service role to access the Amazon S3 bucket containing your input data and
 * the bucket to which to write your output data, attach the following policy to the service role".
 *
 * <p>Each read and write is decided as S3 decides the same request signed by the role: the action the IAM table gives
 * the operation the job makes, on the bucket or the object, by the role's policies and the bucket's, a write offered
 * the condition keys its encryption headers carry, then each request the table says S3 makes to AWS KMS for the
 * object's key ({@link IamAuthorizedActions#forwarded}), as the guide says of a customer managed key: "the service role
 * also needs permissions on that key". A key KMS no longer acts on (a disabled one) is refused whatever the policies
 * say, as S3 refuses it. With enforcement off, nothing is refused.
 */
@ApplicationScoped
class BatchInferenceRoleAccess {

    /** The S3 operation a job reads an input file with. */
    private static final String READ = "GetObject";
    /** The S3 operation a job writes an output file with. */
    private static final String WRITE = "PutObject";

    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final S3Service s3Service;
    private final IamConditionContextResolver conditionContext;

    @Inject
    BatchInferenceRoleAccess(ServiceRoleAuthorizer serviceRoles, RoleResourceAccessAuthorizer roleAccess,
                             S3Service s3Service, IamConditionContextResolver conditionContext) {
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
        this.s3Service = s3Service;
        this.conditionContext = conditionContext;
    }

    /**
     * Why the job's role may not be assumed by the principal of the job's own service for the job, or nothing when it
     * may: the role has to exist and trust that principal, the request carrying the job's ARN as {@code aws:SourceArn}
     * and its account as {@code aws:SourceAccount}.
     */
    Optional<String> trustRefusal(ModelInvocationJob job) {
        AwsArnUtils.Arn jobArn = AwsArnUtils.parse(job.getJobArn());
        return serviceRoles.refusal(job.getRoleArn(), jobArn.accountId(), ServicePrincipals.of(jobArn.service()),
                job.getJobArn(), List.of());
    }

    /** Why the job's role may not list {@code bucket} under {@code prefix}, or nothing when it may. */
    Optional<String> listRefusal(ModelInvocationJob job, String bucket, String prefix) {
        if (!serviceRoles.enforces()) {
            return Optional.empty();
        }
        return roleAccess.resourceRefusal(job.getRoleArn(), S3ObjectActions.forOperation("ListObjectsV2"),
                S3ResourceArns.bucket(s3Service.bucketPartition(bucket), bucket), region(job, bucket),
                S3ConditionKeys.listing(prefix));
    }

    /** Why the job's role may not read {@code key} of {@code bucket}, or nothing when it may. */
    Optional<String> readRefusal(ModelInvocationJob job, String bucket, String key) {
        if (!serviceRoles.enforces()) {
            return Optional.empty();
        }
        return objectRefusal(job, READ, bucket, key, Map.of());
    }

    /**
     * Why the job's role may not use the KMS key {@code object} is encrypted under, or nothing when it may: the object
     * as the job opened it, so the key decided is the one of what it reads, whatever another writer puts in its place.
     */
    Optional<String> readKeyRefusal(ModelInvocationJob job, S3Object object) {
        if (!serviceRoles.enforces()) {
            return Optional.empty();
        }
        return kmsRefusal(job, READ, object.getBucketName(), s3Service.objectKmsKey(object));
    }

    /**
     * Why the job's role may not write {@code key} to {@code bucket} under the KMS key {@code kmsKeyId} names, or the
     * bucket's default encryption for none, or may not use that key. The write is offered the condition keys of the
     * encryption headers it sends, the key they name found as S3 finds it, in the role's account and the bucket's
     * Region; one naming no key sends none, the bucket's default applying.
     */
    Optional<String> writeRefusal(ModelInvocationJob job, String bucket, String key, String kmsKeyId) {
        if (!serviceRoles.enforces()) {
            return Optional.empty();
        }
        String encryption = kmsKeyId == null ? null : BatchInferenceStorage.KMS_ENCRYPTION;
        String named = named(WRITE);
        Map<String, List<String>> carried = conditionContext.withFoundResourceArns(named,
                S3ObjectActions.objectCreationConditions(named, S3Service.encryptionHeaders(encryption, kmsKeyId)::get),
                AwsArnUtils.parse(job.getRoleArn()).accountId(), region(job, bucket));
        Optional<String> refusal = objectRefusal(job, WRITE, bucket, key, carried == null ? Map.of() : carried);
        return refusal.isPresent() ? refusal : kmsRefusal(job, WRITE, bucket,
                s3Service.creationKmsKey(bucket, key, encryption, kmsKeyId, false, null, null));
    }

    private Optional<String> objectRefusal(ModelInvocationJob job, String operation, String bucket, String key,
                                           Map<String, List<String>> conditions) {
        return roleAccess.resourceRefusal(job.getRoleArn(), S3ObjectActions.forOperation(operation),
                S3ResourceArns.object(s3Service.bucketPartition(bucket), bucket, key), region(job, bucket), conditions);
    }

    /**
     * Why the job's role may not have S3 make each request it makes to AWS KMS for {@code kmsKey}, or nothing when it
     * may or there is no key: refused as well where KMS no longer acts on the key.
     */
    private Optional<String> kmsRefusal(ModelInvocationJob job, String operation, String bucket,
                                        S3Service.NamedKmsKey kmsKey) {
        if (kmsKey == null) {
            return Optional.empty();
        }
        String roleArn = job.getRoleArn();
        String account = kmsKey.account() == null ? AwsArnUtils.parse(roleArn).accountId() : kmsKey.account();
        String region = region(job, bucket);
        return IamAuthorizedActions.forwarded(named(operation)).stream()
                .map(use -> roleAccess.forwardedRequestCheck(roleArn).refusal(null, use, kmsKey.name(), account,
                        region, s3Service.forwardedKmsRequest(use.context(), kmsKey)))
                .flatMap(Optional::stream)
                .findFirst();
    }

    /** {@code operation} as the generated tables name it, {@code <namespace>:<Operation>}, its action's namespace. */
    private static String named(String operation) {
        String action = S3ObjectActions.forOperation(operation);
        return action.substring(0, action.indexOf(':') + 1) + operation;
    }

    /** The Region S3 serves {@code bucket} in, which the request is made in, else the job's. */
    private String region(ModelInvocationJob job, String bucket) {
        return s3Service.findBucketRegion(bucket).orElse(AwsArnUtils.parse(job.getJobArn()).region());
    }
}
