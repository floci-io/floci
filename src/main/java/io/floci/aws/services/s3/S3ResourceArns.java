package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestResources;

import java.util.List;
import java.util.Locale;

/**
 * The ARNs an IAM policy names an S3 bucket and an object by: {@code arn:<partition>:s3:::<bucket>} and
 * {@code arn:<partition>:s3:::<bucket>/<key>}, with no Region and no account. A direct request, a presigned
 * URL, a Redshift COPY and a Step Functions task all check an S3 action on these, so they are minted here once.
 * The key is the object's key as stored, slashes and all; nothing is encoded.
 */
public final class S3ResourceArns {

    private S3ResourceArns() {}

    public static String bucket(String partition, String bucketName) {
        return AwsArnUtils.Arn.global(partition, "s3", "", bucketName).toString();
    }

    public static String object(String partition, String bucketName, String key) {
        return bucket(partition, bucketName) + "/" + key;
    }

    /**
     * Whether the Service Reference has {@code action}, as {@code s3:<Action>}, act on an object rather than a bucket
     * ({@link RequestResources#policyActions}): {@code s3:PutObject} does, {@code s3:GetBucketAcl} does not.
     */
    public static boolean isOnObject(String action) {
        String name = action.substring(action.indexOf(':') + 1).toLowerCase(Locale.ROOT);
        return RequestResources.policyActions("s3").getOrDefault(name, List.of()).contains("object");
    }

    /** The object key an ARN {@link #object} mints names, or null for a bucket's ARN. */
    public static String keyOf(String arn) {
        String resource = AwsArnUtils.parse(arn).resource();
        int slash = resource.indexOf('/');
        return slash < 0 ? null : resource.substring(slash + 1);
    }

    /** The bucket an ARN {@link #bucket} or {@link #object} mints names. */
    public static String bucketOf(String arn) {
        String resource = AwsArnUtils.parse(arn).resource();
        int slash = resource.indexOf('/');
        return slash < 0 ? resource : resource.substring(0, slash);
    }
}
