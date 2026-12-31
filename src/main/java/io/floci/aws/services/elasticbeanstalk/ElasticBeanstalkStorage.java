package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Optional;

/** What Elastic Beanstalk keeps in the account's S3 buckets. */
@ApplicationScoped
class ElasticBeanstalkStorage {

    private static final Logger LOG = Logger.getLogger(ElasticBeanstalkStorage.class);

    private final S3Service s3Service;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;

    @Inject
    ElasticBeanstalkStorage(S3Service s3Service, RoleResourceAccessAuthorizer roleAccess, EmulatorConfig config,
                            RegionResolver regionResolver) {
        this.s3Service = s3Service;
        this.roleAccess = roleAccess;
        this.config = config;
        this.regionResolver = regionResolver;
    }

    /**
     * The account's bucket for the Region, created when it is not there. Its ACLs are enabled, as AWS documents
     * (https://docs.aws.amazon.com/elasticbeanstalk/latest/dg/AWSHowTo.S3.html).
     */
    synchronized String createStorageLocation(String region) {
        String bucket = "elasticbeanstalk-" + region + "-" + regionResolver.getAccountId();
        if (!ownsBucket(bucket)) {
            s3Service.createBucket(bucket, region, "ObjectWriter", null, null, null, null, null, null);
        }
        return bucket;
    }

    /** Deletes a version's source bundle as the application's service role; one that cannot be deleted stays. */
    void deleteSourceBundle(String roleArn, String bucket, String key) {
        try {
            if (!s3Service.bucketExists(bucket)) {
                LOG.warnv("The source bundle {0}/{1} is in no bucket", bucket, key);
                return;
            }
            Optional<String> refusal = refusal(roleArn, bucket, key);
            if (refusal.isPresent()) {
                LOG.warnv("The source bundle {0}/{1} stays: {2}", bucket, key, refusal.get());
                return;
            }
            s3Service.deleteObject(bucket, key);
        } catch (AwsException e) {
            LOG.warnv(e, "Could not delete the source bundle {0}/{1}", bucket, key);
        }
    }

    private Optional<String> refusal(String roleArn, String bucket, String key) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        return roleAccess.resourceRefusal(roleArn, IamAuthorizedActions.actionFor("s3", "DeleteObject"),
                S3ResourceArns.object(s3Service.bucketPartition(bucket), bucket, key),
                s3Service.findBucketRegion(bucket).orElseGet(regionResolver::getRegion));
    }

    private boolean ownsBucket(String bucket) {
        return s3Service.bucketExists(bucket)
                && regionResolver.getAccountId().equals(s3Service.getBucketOwnerAccountId(bucket));
    }
}
