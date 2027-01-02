package io.floci.aws.services.s3;

import io.floci.aws.core.common.AccessPointRequests;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestEndpoint;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.PolicyPrincipalIds;
import io.floci.aws.services.iam.ResourcePolicyScope;
import io.floci.aws.services.s3.model.S3AccessPoint;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.xml.XmlBuilder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

@ApplicationScoped
public class S3AccessPointService implements Resettable, AccountPurgeable {

    private static final Pattern ACCESS_POINT_NAME = Pattern.compile("[a-z0-9](?:[a-z0-9-]{1,48}[a-z0-9])");
    private static final int MAX_LIST_RESULTS = 1000;
    private static final int MAX_DNS_LABEL_LENGTH = 63;
    private static final String ALIAS_SUFFIX = "-s3alias";
    private static final String EXT_ALIAS_SUFFIX = "-ext-s3alias";
    private static final int ALIAS_HASH_LENGTH = 12;

    static final String DEFAULT_PUBLIC_ACCESS_BLOCK_XML = new XmlBuilder()
            .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
            .start("PublicAccessBlockConfiguration", AwsNamespaces.S3_CONTROL)
            .elem("BlockPublicAcls", "true")
            .elem("IgnorePublicAcls", "true")
            .elem("BlockPublicPolicy", "true")
            .elem("RestrictPublicBuckets", "true")
            .end("PublicAccessBlockConfiguration")
            .build();

    private final AccountAwareStorageBackend<S3AccessPoint> accessPointStore;
    private final S3Service s3Service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final Map<String, AliasTarget> aliasIndex = new ConcurrentHashMap<>();

    private record AliasTarget(String accountId, String region, String name) {}

    @Inject
    public S3AccessPointService(StorageFactory storageFactory, S3Service s3Service,
                                RegionResolver regionResolver, ObjectMapper objectMapper) {
        this(storageFactory.create("s3", "s3-access-points.json",
                        new TypeReference<Map<String, S3AccessPoint>>() {}),
                s3Service, regionResolver, objectMapper);
    }

    S3AccessPointService(AccountAwareStorageBackend<S3AccessPoint> accessPointStore, S3Service s3Service,
                         RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.accessPointStore = accessPointStore;
        this.s3Service = s3Service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    public S3AccessPoint create(String name, String bucketName, String accountId,
                                String bucketAccountId, String vpcId,
                                String publicAccessBlockXml) {
        return create(name, bucketName, accountId, bucketAccountId, vpcId, publicAccessBlockXml, Map.of());
    }

    /**
     * {@link #create} with the tags the request gives the access point: "You can tag access points when you create
     * them".
     */
    public S3AccessPoint create(String name, String bucketName, String accountId,
                                String bucketAccountId, String vpcId,
                                String publicAccessBlockXml, Map<String, String> tags) {
        validateName(name);
        requireAccountId(accountId);
        if (bucketName == null || bucketName.isBlank()) {
            throw new AwsException("InvalidRequest", "The bucket name is required.", 400);
        }
        String effectiveBucketAccount = (bucketAccountId == null || bucketAccountId.isBlank())
                ? accountId : bucketAccountId;
        if (!AccountResolver.isAccountId(effectiveBucketAccount)) {
            throw new AwsException("InvalidRequest", "The specified BucketAccountId is invalid.", 400);
        }

        // Acquire the same bucket lifecycle lock held by S3Service.deleteBucket so bucket deletion
        // cannot race between bucket existence validation and access point publication.
        Lock bucketLock = s3Service.bucketLifecycleLock(bucketName);
        if (bucketLock != null) {
            bucketLock.lock();
        }
        try {
            synchronized (this) {
                String region = effectiveRegion(null);
                String storeKey = key(region, name);
                if (accessPointStore.getForAccount(accountId, storeKey).isPresent()) {
                    throw new AwsException("AccessPointAlreadyOwnedByYou",
                            "Your previous request to create the named accesspoint succeeded and you already own it.",
                            409);
                }

                Optional<String> bucketRegionOpt = s3Service.findBucketRegionForAccount(
                        effectiveBucketAccount, bucketName);
                if (bucketRegionOpt.isEmpty()) {
                    if (!effectiveBucketAccount.equals(accountId)
                            && s3Service.findBucketRegionForAccount(accountId, bucketName).isPresent()) {
                        throw new AwsException("InvalidRequest",
                                "The specified bucket is not owned by the expected account.", 400);
                    }
                    throw new AwsException("InvalidRequest",
                            "Amazon S3 AccessPoint can only be created for existing bucket", 400);
                }

                String bucketRegion = bucketRegionOpt.get();
                if (bucketRegion == null || bucketRegion.isBlank()) {
                    bucketRegion = regionResolver.getDefaultRegion();
                }
                if (!region.equals(bucketRegion)) {
                    throw new AwsException("InvalidRequest",
                            "The access point and bucket must be in the same Region.", 400);
                }

                String networkOrigin = (vpcId != null && !vpcId.isBlank()) ? "VPC" : "Internet";
                String effectiveVpcId = "VPC".equals(networkOrigin) ? vpcId : null;
                String effectivePab = (publicAccessBlockXml == null || publicAccessBlockXml.isBlank())
                        ? DEFAULT_PUBLIC_ACCESS_BLOCK_XML : publicAccessBlockXml;
                String partition = regionResolver.partitionForRegion(region);
                String alias = generateAlias(name, accountId, region);

                S3AccessPoint accessPoint = new S3AccessPoint(
                        name, accountId, region, partition, bucketName, effectiveBucketAccount,
                        alias, networkOrigin, effectiveVpcId, effectivePab);
                accessPoint.setTags(new LinkedHashMap<>(tags));
                accessPointStore.putForAccount(accountId, storeKey, accessPoint);
                aliasIndex.put(alias, new AliasTarget(accountId, region, name));
                return accessPoint;
            }
        } finally {
            if (bucketLock != null) {
                bucketLock.unlock();
            }
        }
    }

    public PaginatedResult<S3AccessPoint> list(String accountId, String region, String bucketName,
                                               Integer maxResults, String nextToken) {
        requireAccountId(accountId);
        if (maxResults != null && (maxResults < 1 || maxResults > MAX_LIST_RESULTS)) {
            throw new AwsException("InvalidArgument",
                    "maxResults must be between 1 and " + MAX_LIST_RESULTS + ".", 400);
        }
        String targetRegion = effectiveRegion(region);
        List<S3AccessPoint> matching = AccountAwareStorageBackend
                .readAllInAccount(accessPointStore, accountId, ignored -> true).stream()
                .filter(ap -> targetRegion.equals(ap.getRegion()))
                .filter(ap -> bucketName == null || bucketName.isBlank() || bucketName.equals(ap.getBucket()))
                .sorted(Comparator.comparing(S3AccessPoint::getName))
                .toList();
        int limit = maxResults == null ? MAX_LIST_RESULTS : maxResults;
        return Pagination.paginate(matching, S3AccessPoint::getName, limit, nextToken,
                "s3-access-points:" + accountId + ":" + targetRegion,
                token -> new AwsException("InvalidToken", "The continuation token is invalid.", 400));
    }

    public S3AccessPoint get(String name, String accountId, String region) {
        requireAccountId(accountId);
        String targetRegion = effectiveRegion(region);
        return accessPointStore.getForAccount(accountId, key(targetRegion, name))
                .orElseThrow(S3AccessPointService::noSuchAccessPoint);
    }

    public Optional<S3AccessPoint> findByName(String accountId, String region, String name) {
        if (accountId == null || region == null || name == null
                || !AccountResolver.isAccountId(accountId) || region.isBlank() || name.isBlank()) {
            return Optional.empty();
        }
        return accessPointStore.getForAccount(accountId, key(region, name));
    }

    public Optional<S3AccessPoint> findByAlias(String alias) {
        if (alias == null || !alias.endsWith(ALIAS_SUFFIX)) {
            return Optional.empty();
        }
        AliasTarget indexed = aliasIndex.get(alias);
        if (indexed != null) {
            Optional<S3AccessPoint> found = accessPointStore.getForAccount(
                    indexed.accountId(), key(indexed.region(), indexed.name()));
            if (found.isPresent() && alias.equals(found.get().getAlias())) {
                return found;
            }
            aliasIndex.remove(alias, indexed);
        }
        for (S3AccessPoint ap : accessPointStore.scanAllAccounts()) {
            if (alias.equals(ap.getAlias())) {
                aliasIndex.put(alias, new AliasTarget(ap.getAccountId(), ap.getRegion(), ap.getName()));
                return Optional.of(ap);
            }
        }
        return Optional.empty();
    }

    /**
     * The record of the access point the ARN {@code arn} names, each member as GetAccessPoint answers it
     * ({@code NetworkOrigin}, a structure's as {@code VpcConfiguration.VpcId}), those it holds no value in left out;
     * empty for an ARN naming no stored access point.
     */
    public Map<String, String> record(String arn) {
        return findByArn(arn).map(S3AccessPointService::record).orElseGet(Map::of);
    }

    /**
     * What the record of the access point {@code arn} names ({@link #record}) holds in each of {@code members}, those
     * it holds no value in left out.
     */
    public Map<String, List<String>> recorded(String arn, Collection<String> members) {
        Map<String, String> record = record(arn);
        Map<String, List<String>> found = new LinkedHashMap<>();
        for (String member : members) {
            String value = record.get(member);
            if (value != null) {
                found.put(member, List.of(value));
            }
        }
        return found;
    }

    /**
     * Whether {@code accessPoint} allows a request made over {@code connection}, as the request resource table gives
     * the members of its record that confine the connections it allows ({@link AccessPointRequests#allows}): "this
     * access point will only allow connections from the specified VPC ID", a connection being from the VPC of the VPC
     * endpoint it was made through, "the VPC that the VPC endpoint is attached to" (IAM's {@code aws:SourceVpc}).
     */
    public boolean allows(S3AccessPoint accessPoint, RequestConnection connection) {
        RequestEndpoint endpoint = connection == null ? null : connection.endpoint();
        return AccessPointRequests.allows(accessPoint.arn(), endpoint == null ? null : endpoint.vpcId(),
                this::recorded);
    }

    private static Map<String, String> record(S3AccessPoint accessPoint) {
        Map<String, String> record = new LinkedHashMap<>();
        record.put("Name", accessPoint.getName());
        record.put("Bucket", accessPoint.getBucket());
        record.put("NetworkOrigin", accessPoint.getNetworkOrigin());
        record.put("VpcConfiguration.VpcId", accessPoint.getVpcId());
        record.put("Alias", accessPoint.getAlias());
        record.put("AccessPointArn", accessPoint.arn());
        record.put("BucketAccountId", accessPoint.getBucketAccountId());
        record.values().removeIf(Objects::isNull);
        return record;
    }

    public Optional<S3AccessPoint> findByArn(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "s3", "accesspoint")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (parsed.region().isBlank() || !AccountResolver.isAccountId(parsed.accountId())) {
            return Optional.empty();
        }
        String name = parsed.resourceId();
        if (name.isEmpty() || !parsed.resource().equals("accesspoint/" + name)) {
            return Optional.empty();
        }
        return accessPointStore.getForAccount(parsed.accountId(), key(parsed.region(), name))
                .filter(ap -> parsed.partition().equals(ap.getPartition()));
    }

    /** The access point the ARN {@code arn} names; NoSuchAccessPoint when it names none. */
    public S3AccessPoint getByArn(String arn) {
        return findByArn(arn).orElseThrow(S3AccessPointService::noSuchAccessPoint);
    }

    public boolean hasAccessPointsForBucket(String bucketAccountId, String bucketName) {
        if (bucketName == null || bucketName.isBlank()) {
            return false;
        }
        for (S3AccessPoint ap : accessPointStore.scanAllAccounts()) {
            if (bucketName.equals(ap.getBucket())
                    && (bucketAccountId == null || bucketAccountId.equals(ap.getBucketAccountId()))) {
                return true;
            }
        }
        return false;
    }

    /** The tags of the access point the ARN {@code arn} names; none for an ARN naming no stored access point. */
    public Map<String, String> tags(String arn) {
        return findByArn(arn).map(accessPoint -> Map.copyOf(accessPoint.getTags())).orElseGet(Map::of);
    }

    /**
     * Applies {@code update} to the tags of the access point the ARN {@code arn} names, as TagResource and
     * UntagResource change them; NoSuchAccessPoint when it names none.
     */
    public synchronized void updateTags(String arn, UnaryOperator<Map<String, String>> update) {
        S3AccessPoint accessPoint = findByArn(arn).orElseThrow(S3AccessPointService::noSuchAccessPoint);
        accessPoint.setTags(new LinkedHashMap<>(update.apply(Map.copyOf(accessPoint.getTags()))));
        accessPointStore.putForAccount(accessPoint.getAccountId(),
                key(accessPoint.getRegion(), accessPoint.getName()), accessPoint);
    }

    public synchronized void delete(String name, String accountId, String region) {
        S3AccessPoint accessPoint = get(name, accountId, region);
        accessPointStore.deleteForAccount(accountId, key(accessPoint.getRegion(), accessPoint.getName()));
        if (accessPoint.getAlias() != null) {
            aliasIndex.remove(accessPoint.getAlias());
        }
    }

    /**
     * PutAccessPointPolicy, {@code operation} as S3 Control's model names it: refuses a policy as S3 Control answered
     * the policies AWS's evaluation suite recorded, an empty one as one that is not JSON
     * ({@link S3BucketPolicyValidator#validateAccessPointPolicy}), checked as the action the IAM table gives the
     * operation, and a public one as Block Public Access refuses the operation. Keeps, beside
     * the policy, the unique id of each role or user it names, as a bucket policy does ({@link S3PolicyPrincipalIds}):
     * the IAM User Guide says "the principal ID appears in resource-based policies", and the S3 User Guide names "S3
     * resource-based policies (bucket policies and access point policies)".
     */
    public synchronized void putPolicy(String operation, String name, String accountId, String region,
                                       String policy) {
        S3AccessPoint accessPoint = get(name, accountId, region);
        // The ids are read before the check, so a principal the check finds is one whose id is kept.
        Map<String, String> principalIds = PolicyPrincipalIds.kept(policy, this::heldPrincipalId);
        String partition = AwsArnUtils.parse(accessPoint.arn()).partition();
        S3BucketPolicyValidator.validateAccessPointPolicy(policy, ResourcePolicyScope.of(
                S3ObjectActions.forControlOperation(operation), accessPoint.arn()),
                arn -> principalIds.containsKey(arn) || holdsPrincipal(partition, arn));
        S3BlockPublicAccessSettings inForce = effectivePublicAccessBlock(accessPoint);
        S3BlockPublicAccessSettings bucket = sameAccountBucketPublicAccessBlock(accessPoint);
        // S3 Control answers the refusal with the bare message, naming neither the caller nor the setting, whether
        // the access point's own setting or its account's refused it (aws-emulator-evaluation-suite,
        // access-point-public-policy-blocked-by-own-block-public-policy-rejected,
        // account-public-access-block-blocks-public-access-point-policy-rejected).
        if (isPolicyPublic(accessPoint, policy)
                && S3BlockPublicAccessRefusals.refuses(operation, inForce, inForce, bucket)) {
            throw new AwsException("AccessDenied", "Access Denied", 403);
        }
        accessPoint.setPolicy(policy);
        accessPoint.setPolicyPrincipalIds(principalIds.isEmpty() ? null : principalIds);
        accessPointStore.putForAccount(accountId, key(accessPoint.getRegion(), accessPoint.getName()), accessPoint);
    }

    /**
     * Whether the principal a policy of an access point in {@code partition} names by {@code arn} exists, as S3 answers
     * it for a bucket policy; none without S3.
     */
    private boolean holdsPrincipal(String partition, String arn) {
        return s3Service != null && s3Service.holdsPrincipal(partition, arn);
    }

    /** The unique id of the role or user IAM holds under exactly {@code arn}; none without S3. */
    private Optional<String> heldPrincipalId(String arn) {
        return s3Service == null ? Optional.empty() : s3Service.heldPrincipalId(arn);
    }

    /**
     * The policy of {@code accessPoint} as it is shown and evaluated: a role or user it names written as the ARN IAM
     * holds the unique id it was kept by under now, and as that id when IAM holds it no more
     * ({@link S3PolicyPrincipalIds#shown}); as put without S3.
     */
    String shownPolicy(S3AccessPoint accessPoint) {
        return PolicyPrincipalIds.shown(accessPoint.getPolicy(), accessPoint.getPolicyPrincipalIds(),
                (arn, id) -> s3Service == null ? Optional.empty() : s3Service.heldPrincipalArn(arn, id));
    }

    public String getPolicy(String name, String accountId, String region) {
        String policy = shownPolicy(get(name, accountId, region));
        if (policy == null || policy.isBlank()) {
            throw noSuchAccessPointPolicy();
        }
        return policy;
    }

    public synchronized void deletePolicy(String name, String accountId, String region) {
        S3AccessPoint accessPoint = get(name, accountId, region);
        if (accessPoint.getPolicy() == null || accessPoint.getPolicy().isBlank()) {
            return;
        }
        accessPoint.setPolicy(null);
        accessPoint.setPolicyPrincipalIds(null);
        accessPointStore.putForAccount(accountId, key(accessPoint.getRegion(), accessPoint.getName()), accessPoint);
    }

    public boolean isPolicyPublic(String name, String accountId, String region) {
        S3AccessPoint accessPoint = get(name, accountId, region);
        String policy = shownPolicy(accessPoint);
        if (policy == null || policy.isBlank()) {
            throw noSuchAccessPointPolicy();
        }
        return isPolicyPublic(accessPoint, policy);
    }

    boolean isPolicyPublic(S3AccessPoint accessPoint, String policy) {
        return S3PublicAccessEvaluator.accessPointPolicyIsPublic(objectMapper, accessPoint, policy);
    }

    /**
     * Whether {@code accessPoint} refuses a caller of the account {@code accountId} because its
     * {@code RestrictPublicBuckets} restricts its public policy to the account that owns it: the S3 user guide says the
     * setting "blocks all cross-account access to the access point or bucket (except by AWS service principals)" whose
     * policy is public. The access point's own account is not refused.
     */
    boolean restrictsAccount(S3AccessPoint accessPoint, String accountId) {
        return !accessPoint.getAccountId().equals(accountId) && restrictsPublicPolicy(accessPoint);
    }

    /** Whether {@code RestrictPublicBuckets} applies to {@code accessPoint}, its policy being public. */
    boolean restrictsPublicPolicy(S3AccessPoint accessPoint) {
        return effectivePublicAccessBlock(accessPoint).restrictPublicBuckets()
                && isPolicyPublic(accessPoint, shownPolicy(accessPoint));
    }

    /** The settings in force on {@code accessPoint}'s bucket where the access point's account owns it, else none. */
    private S3BlockPublicAccessSettings sameAccountBucketPublicAccessBlock(S3AccessPoint accessPoint) {
        return s3Service == null ? S3BlockPublicAccessSettings.NONE
                : S3BlockPublicAccessSettings.NONE.mostRestrictive(s3Service.sameAccountBucketBlockPublicAccess(
                        accessPoint.getBucket(), accessPoint.getBucketAccountId(), accessPoint.getAccountId()));
    }

    S3BlockPublicAccessSettings effectivePublicAccessBlock(S3AccessPoint accessPoint) {
        S3BlockPublicAccessSettings apSettings = S3BlockPublicAccessSettings.parse(
                accessPoint.getPublicAccessBlockConfiguration());
        S3BlockPublicAccessSettings accountSettings = s3Service == null
                ? S3BlockPublicAccessSettings.NONE
                : s3Service.accountBlockPublicAccess(accessPoint.getAccountId());
        return apSettings.mostRestrictive(accountSettings);
    }

    static String generateAlias(String name, String accountId, String region) {
        String hash = Digests.sha256Hex((accountId + ":" + region + ":" + name).getBytes(StandardCharsets.UTF_8))
                .substring(0, ALIAS_HASH_LENGTH);
        int maxPrefix = MAX_DNS_LABEL_LENGTH - 1 - ALIAS_HASH_LENGTH - ALIAS_SUFFIX.length();
        String prefix = name.length() > maxPrefix ? name.substring(0, maxPrefix) : name;
        while (prefix.endsWith("-")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        return prefix + "-" + hash + ALIAS_SUFFIX;
    }

    private static String key(String region, String name) {
        return region + "/" + name;
    }

    private String effectiveRegion(String region) {
        if (region != null && !region.isBlank()) {
            return region;
        }
        String requestRegion = regionResolver.getRegion();
        return requestRegion == null || requestRegion.isBlank() ? regionResolver.getDefaultRegion() : requestRegion;
    }

    private static void validateName(String name) {
        if (name == null) {
            throw new AwsException("InvalidRequest",
                    "Your Amazon S3 AccessPoint name is invalid", 400);
        }
        if (name.length() > 50 || hasUppercase(name)) {
            throw new AwsException("InvalidURI",
                    "Couldn't parse the specified URI.", 400);
        }
        if (!ACCESS_POINT_NAME.matcher(name).matches()
                || name.length() < 3
                || name.endsWith(ALIAS_SUFFIX) || name.endsWith(EXT_ALIAS_SUFFIX)) {
            throw new AwsException("InvalidRequest",
                    "Your Amazon S3 AccessPoint name is invalid", 400);
        }
    }

    private static boolean hasUppercase(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isUpperCase(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static void requireAccountId(String accountId) {
        if (!AccountResolver.isAccountId(accountId)) {
            throw new AwsException("InvalidRequest",
                    "A valid x-amz-account-id header is required.", 400);
        }
    }

    /** S3's answer for an access point that does not exist, wherever a request names one. */
    static AwsException noSuchAccessPoint() {
        return new AwsException("NoSuchAccessPoint",
                "The specified accesspoint does not exist", 404);
    }

    private static AwsException noSuchAccessPointPolicy() {
        return new AwsException("NoSuchAccessPointPolicy",
                "The specified accesspoint policy does not exist", 404);
    }

    @Override
    public void purgeAccount(String accountId) {
        aliasIndex.values().removeIf(target -> accountId.equals(target.accountId()));
    }

    @Override
    public void clear() {
        accessPointStore.clear();
        aliasIndex.clear();
    }
}
