package io.floci.aws.core.common;

import jakarta.enterprise.context.RequestScoped;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Holds per-request derived values, account ID, region and partition, extracted from the
 * incoming AWS credential and Authorization header. Populated by
 * {@link AccountContextFilter} before any handler runs.
 */
@RequestScoped
public class RequestContext {

    private String accountId;
    private String region;
    private String partition;
    private String accessKeyId;
    private String sessionToken;
    private Boolean iamGovernanceBypass;
    private String s3VirtualHostBucket;
    private String s3AccessPointArn;
    private String s3AccessPointBucket;
    private String s3AccessPointBucketAccountId;
    private String s3AccessPointOperation;
    private String s3AccessPointRequestedName;
    /**
     * What this request's MFA members amounted to, or null until something asks. Held here because
     * the enforcement filter and the STS operation both read it and a code is spent when it
     * authenticates, so the two have to read one answer rather than each take their own.
     */
    private RequestMfaClaim mfaClaim;
    private AuthorizedValues authorizedValues;
    private boolean apiRequest;
    /** The keys a call made for this request with forward access sessions carries, null until set. */
    private Map<String, List<String>> forwardedConnectionKeys;
    /** Whether the request's own resources were decided, so its other checks leave those keys as they are. */
    private boolean forwardedConnectionKeysSettled;

    public String getAccountId() {
        return accountId;
    }

    public void setAccountId(String accountId) {
        this.accountId = accountId;
    }

    /**
     * What {@code work} gives run as a request of {@code accountId}, whose stores it reads, the request's own account
     * restored after it, whatever it throws: a browser POST names its caller only in its form.
     */
    public <T> T asAccount(String accountId, Supplier<T> work) {
        String own = this.accountId;
        this.accountId = accountId;
        try {
            return work.get();
        } finally {
            this.accountId = own;
        }
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    /**
     * Sets the Region the request runs in together with that Region's partition, as {@code regionResolver} scopes
     * it ({@link RegionResolver#partitionForRegion}). A request names its partition only through its Region, so
     * this is the way to set one: a request routed to the owner of an API or a function URL takes the owner's
     * partition with the owner's Region, and what is minted afterwards ({@link RegionResolver#buildGlobalArn}) is
     * in it. {@link #setRegion} alone leaves the partition of whatever Region was there before.
     */
    public void applyRegion(String region, RegionResolver regionResolver) {
        this.region = region;
        this.partition = regionResolver.partitionForRegion(region);
    }

    /**
     * The partition the request's signing region belongs to ({@code aws}, {@code aws-cn}, ...),
     * or null when nothing set it, in which case {@link RegionResolver#getPartition()} answers
     * with the deployment's partition.
     */
    public String getPartition() {
        return partition;
    }

    public void setPartition(String partition) {
        this.partition = partition;
    }

    public String getAccessKeyId() {
        return accessKeyId;
    }

    public void setAccessKeyId(String accessKeyId) {
        this.accessKeyId = accessKeyId;
    }

    public String getSessionToken() {
        return sessionToken;
    }

    public void setSessionToken(String sessionToken) {
        this.sessionToken = sessionToken;
    }

    /**
     * IAM's decision on an S3 delete or retention change that sends
     * {@code x-amz-bypass-governance-retention}: true when it overrides a governance lock and the caller
     * may bypass it, false when it overrides none, so no bypass permission was checked, and null when
     * IAM did not decide. S3Controller lets the operation bypass a lock only as far as this allows.
     */
    /**
     * Whether the scope is serving the API request the server received, which {@link AccountContextFilter} marks
     * it as: one operation, checked and then acted on. False in work {@link RequestScopes} runs, a background worker
     * or one service calling another on a customer's behalf, which can go on long after a check, as a Step
     * Functions execution does.
     */
    public boolean isApiRequest() {
        return apiRequest;
    }

    public void setApiRequest(boolean apiRequest) {
        this.apiRequest = apiRequest;
    }

    /**
     * The keys of this request's connection that a call a service makes for it with forward access sessions carries
     * the same value of ({@link IamConditionContextResolver#forwardedConnectionKeys}), as IAM decided the request on
     * them; none until it did.
     */
    public Map<String, List<String>> getForwardedConnectionKeys() {
        return forwardedConnectionKeys == null ? Map.of() : forwardedConnectionKeys;
    }

    /**
     * Takes {@code keys} as the ones IAM decided the request on for one of its resources: a key keeps its value only
     * while each resource was decided with that same value, so one the request carried for some resources and not
     * others is carried by none of its forwarded calls. Nothing once they are settled
     * ({@link #settleForwardedConnectionKeys}).
     */
    public void decidedOnForwardedConnectionKeys(Map<String, List<String>> keys) {
        if (forwardedConnectionKeysSettled) {
            return;
        }
        if (forwardedConnectionKeys == null) {
            forwardedConnectionKeys = Map.copyOf(keys);
            return;
        }
        Map<String, List<String>> agreed = new HashMap<>(forwardedConnectionKeys);
        agreed.entrySet().removeIf(kept -> !kept.getValue().equals(keys.get(kept.getKey())));
        forwardedConnectionKeys = Map.copyOf(agreed);
    }

    /**
     * Keeps the keys as the request's own resources were decided on them, those of the initial request a forwarded
     * call follows ("subsequent FAS requests use the same aws:SourceIP condition key value"): the checks made after
     * them, of what else the request needs (a routed resource in another Region, a companion, the tagging action),
     * leave them as they are, so a forwarded call the filter decides and one asked after the request was answered
     * carry the same values.
     */
    public void settleForwardedConnectionKeys() {
        forwardedConnectionKeysSettled = true;
    }

    /**
     * Runs {@code body} with {@code keys} as the ones a forwarded call carries ({@link #getForwardedConnectionKeys}),
     * restoring what this scope held afterwards: a check asked after its request was answered, in another scope.
     */
    public <T> T callWithForwardedConnectionKeys(Map<String, List<String>> keys, Supplier<T> body) {
        Map<String, List<String>> previous = forwardedConnectionKeys;
        forwardedConnectionKeys = keys;
        try {
            return body.get();
        } finally {
            forwardedConnectionKeys = previous;
        }
    }

    /**
     * The values IAM allows the caller of the ones the request's operation takes one or more of, or null when it has
     * none or IAM did not decide.
     */
    public AuthorizedValues getAuthorizedValues() {
        return authorizedValues;
    }

    public void setAuthorizedValues(AuthorizedValues authorizedValues) {
        this.authorizedValues = authorizedValues;
    }

    public RequestMfaClaim getMfaClaim() {
        return mfaClaim;
    }

    public void setMfaClaim(RequestMfaClaim mfaClaim) {
        this.mfaClaim = mfaClaim;
    }

    public Boolean getIamGovernanceBypass() {
        return iamGovernanceBypass;
    }

    public void setIamGovernanceBypass(Boolean iamGovernanceBypass) {
        this.iamGovernanceBypass = iamGovernanceBypass;
    }

    /**
     * The bucket S3VirtualHostFilter routed this request to, or null for a path-style request.
     * Held here because the controller derives response URLs from the routing decision, which
     * can come from an existing-bucket lookup that is not reproducible from the host alone.
     */
    public String getS3VirtualHostBucket() {
        return s3VirtualHostBucket;
    }

    public void setS3VirtualHostBucket(String s3VirtualHostBucket) {
        this.s3VirtualHostBucket = s3VirtualHostBucket;
    }

    /**
     * The S3 access point ARN that {@code S3VirtualHostFilter} routed this data-plane request
     * through, or null when the request targeted a bucket directly.
     */
    public String getS3AccessPointArn() {
        return s3AccessPointArn;
    }

    public void setS3AccessPointArn(String s3AccessPointArn) {
        this.s3AccessPointArn = s3AccessPointArn;
    }

    /**
     * The backing bucket name for the S3 access point route, or null when the request did not
     * arrive through an access point.
     */
    public String getS3AccessPointBucket() {
        return s3AccessPointBucket;
    }

    /**
     * The AWS account ID that owns the backing bucket for the S3 access point route, or null when
     * the request did not arrive through an access point.
     */
    public String getS3AccessPointBucketAccountId() {
        return s3AccessPointBucketAccountId;
    }

    /**
     * The operation a request routed through an S3 access point was matched to, as {@code <namespace>:<Operation>},
     * which says what it is checked on through the access point; null before it is matched, or for a request through
     * none.
     */
    public String getS3AccessPointOperation() {
        return s3AccessPointOperation;
    }

    public void setS3AccessPointOperation(String s3AccessPointOperation) {
        this.s3AccessPointOperation = s3AccessPointOperation;
    }

    /**
     * The name a request routed through an S3 access point gave it in place of a bucket's: its alias, or its ARN for a
     * request naming it by ARN or by name on its own host; null for a request through none.
     */
    public String getS3AccessPointRequestedName() {
        return s3AccessPointRequestedName;
    }

    public void setS3AccessPointRequestedName(String s3AccessPointRequestedName) {
        this.s3AccessPointRequestedName = s3AccessPointRequestedName;
    }

    public void setS3AccessPointRoute(String accessPointArn, String bucket, String bucketAccountId) {
        this.s3AccessPointArn = accessPointArn;
        this.s3AccessPointBucket = bucket;
        this.s3AccessPointBucketAccountId = bucketAccountId;
    }
}
