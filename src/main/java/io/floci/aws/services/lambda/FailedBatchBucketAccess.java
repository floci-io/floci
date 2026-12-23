package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * Decides whether a function's execution role may write a discarded stream batch to its S3 OnFailure destination. The
 * Lambda developer guide: "Your execution role must have permissions for the destination", listing the actions the
 * generated table gives ({@link IamAuthorizedActions#onFailureDestinationRoleActions}), and "If you've enabled
 * encryption with your own KMS key for an S3 destination, your function's execution role must also have permission to
 * call kms:GenerateDataKey."
 */
@ApplicationScoped
public class FailedBatchBucketAccess {

    private static final String NAMESPACE = "s3";
    private static final String BUCKET = "bucket";

    private final EmulatorConfig config;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final S3Service s3Service;

    @Inject
    public FailedBatchBucketAccess(EmulatorConfig config, RoleResourceAccessAuthorizer roleAccess,
                                   S3Service s3Service) {
        this.config = config;
        this.roleAccess = roleAccess;
        this.s3Service = s3Service;
    }

    /**
     * Returns why {@code roleArn} may not write {@code key} to {@code bucket}, or nothing when it may or IAM
     * enforcement is off: each action the guide lists for an S3 destination first, on the bucket or the object as the
     * action is on, then the KMS key the bucket's default encryption writes the object under, as the role's own
     * PutObject is checked. The request is made in the bucket's Region, or in {@code region} for a bucket S3 does not
     * hold. Runs in the request scope of the mapping's account, which S3 looks the bucket up from.
     */
    Optional<String> writeRefusal(String roleArn, String bucket, String key, String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        String calledIn = s3Service.findBucketRegion(bucket).orElse(region);
        String partition = s3Service.bucketPartition(bucket);
        List<IamAuthorizedActions.DestinationAction> actions =
                IamAuthorizedActions.onFailureDestinationRoleActions(NAMESPACE);
        for (IamAuthorizedActions.DestinationAction needed : actions) {
            String resource = needed.types().contains(BUCKET)
                    ? S3ResourceArns.bucket(partition, bucket) : S3ResourceArns.object(partition, bucket, key);
            Optional<String> refusal = roleAccess.resourceRefusal(roleArn, needed.action(), resource, calledIn);
            if (refusal.isPresent()) {
                return refusal;
            }
        }
        return keyRefusal(roleArn, actions, bucket, key, calledIn);
    }

    private Optional<String> keyRefusal(String roleArn, List<IamAuthorizedActions.DestinationAction> actions,
                                        String bucket, String key, String region) {
        S3Service.NamedKmsKey kmsKey = s3Service.creationKmsKey(bucket, key, null, null, false, null, null);
        if (kmsKey == null) {
            return Optional.empty();
        }
        String account = AwsArnUtils.parse(roleArn).accountId();
        return actions.stream()
                .flatMap(needed -> IamAuthorizedActions.forwarded(needed.action()).stream())
                .map(use -> roleAccess.forwardedRefusal(roleArn, use, kmsKey.name(), account, region,
                        s3Service.forwardedKmsRequest(use.context(), kmsKey)))
                .flatMap(Optional::stream)
                .findFirst();
    }
}
