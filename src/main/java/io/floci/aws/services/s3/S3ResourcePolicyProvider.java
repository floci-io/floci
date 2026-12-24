package io.floci.aws.services.s3;

import io.floci.aws.core.common.AccessPointRequests;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.s3.model.S3AccessPoint;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Supplies S3 bucket and access point policies to the IAM policy evaluation pipeline, and the accounts the ACLs of
 * buckets and objects grant. A bucket's is read from the ARN of a bucket or an object, in its global form or the
 * regional form a control tagging route names; an access point's from the ARN of an access point or of an object
 * through one ({@link AccessPointRequests#accessPointOf}); any other S3 ARN names no bucket.
 */
@ApplicationScoped
public class S3ResourcePolicyProvider implements ResourcePolicyProvider {

    private final S3Service s3Service;
    private final Instance<S3AccessPointService> accessPoints;

    @Inject
    public S3ResourcePolicyProvider(S3Service s3Service, Instance<S3AccessPointService> accessPoints) {
        this.s3Service = s3Service;
        this.accessPoints = accessPoints;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        if (!"s3".equalsIgnoreCase(credentialScope) || resourceArn == null) {
            return List.of();
        }
        String accessPoint = AccessPointRequests.accessPointOf(resourceArn);
        if (accessPoint != null) {
            return accessPoint(accessPoint)
                    .map(found -> List.of(new ResourcePolicy(found.getPolicy(), found.getAccountId())))
                    .orElseGet(List::of);
        }
        AwsArnUtils.Arn arn = s3Arn(resourceArn);
        String bucketName = arn == null ? null : extractBucketName(arn);
        if (bucketName == null || bucketName.isEmpty() || "*".equals(bucketName)) {
            return List.of();
        }
        Optional<S3Service.BucketPolicyInfo> policyInfo = S3ControlArnUtils.regionalBucketForm(arn)
                ? s3Service.findBucketPolicyInfoForAccount(arn.accountId(), bucketName)
                : s3Service.findBucketPolicyInfo(bucketName);
        return policyInfo.map(info -> List.of(new ResourcePolicy(info.policy(), info.ownerAccountId())))
                .orElseGet(List::of);
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String action, String resourceArn) {
        List<ResourcePolicy> policies = getResourcePolicies(credentialScope, resourceArn);
        if (createsBucket(action) && !policies.isEmpty() && !s3Service.ownsBucket(extractBucketName(resourceArn))) {
            return List.of();
        }
        return policies;
    }

    @Override
    public String resolveResourceArn(String credentialScope, String resourceArn) {
        if (!"s3".equalsIgnoreCase(credentialScope) || resourceArn == null) {
            return resourceArn;
        }
        AwsArnUtils.Arn arn = s3Arn(resourceArn);
        // Only the global form a bucket or an object is named in is minted again, in the bucket's partition.
        if (arn == null || !arn.region().isEmpty() || !arn.accountId().isEmpty()) {
            return resourceArn;
        }
        String bucketName = extractBucketName(arn);
        if (bucketName.isEmpty() || "*".equals(bucketName)) {
            return resourceArn;
        }
        return AwsArnUtils.Arn.global(s3Service.bucketPartition(bucketName), "s3", "", arn.resource()).toString();
    }

    /**
     * The caller's account, when the ACL of the bucket or object {@code resourceArn} names grants it a permission the
     * S3 user guide's ACL overview maps to {@code action} ({@link S3Service#aclGrantsAccount}). An ACL grants accounts
     * and groups, "the grantee cannot be an IAM user", and "the AWS accounts can delegate their permissions to users
     * under their accounts", so a grant decides the request as a policy naming the caller's account does: the
     * account's root is allowed, and its users and roles still need their own policies. An explicit Deny still
     * refuses it. A request naming a version is decided by that version's ACL.
     */
    @Override
    public List<String> grantees(String resourceArn, String action, Map<String, List<String>> context,
                                 Supplier<JsonNode> request) {
        AwsArnUtils.Arn arn = s3Arn(resourceArn);
        String account = IamConditionContextResolver.principalAccount(context);
        if (arn == null || account == null || S3ControlArnUtils.regionalBucketForm(arn)) {
            return List.of();
        }
        String bucketName = extractBucketName(arn);
        int slash = arn.resource().indexOf('/');
        String key = slash < 0 ? null : arn.resource().substring(slash + 1);
        if (bucketName.isEmpty() || "*".equals(bucketName) || key != null && key.isEmpty()) {
            return List.of();
        }
        String versionId = S3ObjectActions.versionNamed(action, context);
        return s3Service.aclGrantsAccount(bucketName, key, versionId, action, account) ? List.of(account) : List.of();
    }

    /**
     * Keeps a request an ACL grant admitted on who owns the object, a deletion or a write, where nothing else the
     * bucket holds allowed it, for the delete or the store to check again ({@link S3Service#ownershipGrantDecided}).
     */
    @Override
    public void decidedByGrants(String resourceArn, String action, String account) {
        AwsArnUtils.Arn arn = s3Arn(resourceArn);
        if (arn == null || S3ControlArnUtils.regionalBucketForm(arn)) {
            return;
        }
        int slash = arn.resource().indexOf('/');
        if (slash > 0 && !extractBucketName(arn).isEmpty()) {
            s3Service.ownershipGrantDecided(extractBucketName(arn), arn.resource().substring(slash + 1), action,
                    account);
        }
    }

    /**
     * Whether the bucket of {@code resourceArn} refuses a caller of {@code account} for its public policy
     * ({@link S3Service#restrictsAccount}): the user guide says {@code RestrictPublicBuckets} "blocks all cross-account
     * access to the access point or bucket (except by AWS service principals)" whose policy is public, even what the
     * policy delegates to a named account, and "any denial resulting from the RestrictPublicBuckets setting is
     * explicit". A regional tagging ARN's bucket is the one in the account it names, whose policy
     * {@link #getResourcePolicies(String, String)} reads. A bucket creation naming an existing bucket is answered as a
     * name already taken, which reads no policy of the bucket either. A request through an access point is refused on
     * the access point's own setting and policy ({@link S3AccessPointService#restrictsAccount}).
     */
    @Override
    public boolean refuses(String resourceArn, String action, String account) {
        String accessPoint = AccessPointRequests.accessPointOf(resourceArn);
        if (accessPoint != null) {
            S3AccessPointService service = S3AccessPointLookup.resolveService(accessPoints);
            return service != null && service.findByArn(accessPoint)
                    .map(found -> service.restrictsAccount(found, account))
                    .orElse(false);
        }
        AwsArnUtils.Arn arn = s3Arn(resourceArn);
        String bucketName = arn == null ? null : extractBucketName(arn);
        if (bucketName == null || bucketName.isEmpty() || "*".equals(bucketName) || createsBucket(action)) {
            return false;
        }
        return S3ControlArnUtils.regionalBucketForm(arn)
                ? s3Service.restrictsAccount(arn.accountId(), bucketName, account)
                : s3Service.restrictsAccount(bucketName, account);
    }

    private static boolean createsBucket(String action) {
        return S3ObjectActions.forOperation("CreateBucket").equals(action);
    }

    /** The Region the bucket of {@code resourceArn} lives in ({@link S3Service#findBucketRegion}); null for none. */
    @Override
    public String resourceRegion(String credentialScope, String resourceArn) {
        if (!"s3".equalsIgnoreCase(credentialScope) || resourceArn == null) {
            return null;
        }
        AwsArnUtils.Arn arn = s3Arn(resourceArn);
        String bucketName = arn == null ? null : extractBucketName(arn);
        if (bucketName == null || bucketName.isEmpty() || "*".equals(bucketName)) {
            return null;
        }
        return s3Service.findBucketRegion(bucketName).orElse(null);
    }

    /** The access point the ARN {@code accessPoint} names, where one is stored. */
    private Optional<S3AccessPoint> accessPoint(String accessPoint) {
        S3AccessPointService service = S3AccessPointLookup.resolveService(accessPoints);
        return service == null ? Optional.empty() : service.findByArn(accessPoint);
    }

    /**
     * The request's resource, parsed without decoding: every ARN reaching here is already in its
     * decoded form, the data plane's from the request path and a control tagging one re-minted
     * by the rule that read it off the wire, so decoding again would rewrite an object key like
     * {@code a+b.txt} before IAM checks it. Null when it is not an s3 ARN, which leaves the
     * request its identity policy alone: no bucket policy applies, as when the bucket has none.
     */
    private static AwsArnUtils.Arn s3Arn(String resourceArn) {
        return AwsArnUtils.isArnFor(resourceArn, "s3") ? AwsArnUtils.parse(resourceArn) : null;
    }

    /**
     * The bucket of an S3 ARN in any partition. Keyed on a literal {@code arn:aws:} this found
     * no policy for a China or GovCloud bucket, which silently changed the access decision.
     */
    static String extractBucketName(String resourceArn) {
        AwsArnUtils.Arn arn = s3Arn(resourceArn);
        return arn == null ? null : extractBucketName(arn);
    }

    /**
     * The bucket of a parsed S3 ARN: the one after {@code bucket/} in the regional form a
     * control tagging route names, so a policy is looked up from the bucket the handler acts on
     * and not from a bucket named {@code bucket} with the real name as its key, and the bucket
     * before the first slash in the global form of a bucket or an object. Empty for any other regional ARN (an access
     * point's), which names no bucket: read as a data-plane one it would name a bucket {@code accesspoint}.
     */
    static String extractBucketName(AwsArnUtils.Arn arn) {
        if (S3ControlArnUtils.regionalBucketForm(arn)) {
            return S3ControlArnUtils.bucketName(arn);
        }
        if (!arn.region().isEmpty() || !arn.accountId().isEmpty()) {
            return "";
        }
        int slash = arn.resource().indexOf('/');
        return slash < 0 ? arn.resource() : arn.resource().substring(0, slash);
    }
}
