package io.floci.aws.services.s3;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.s3.model.S3AccessPoint;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.regex.Pattern;

@ApplicationScoped
public class S3AccessPointService implements Resettable {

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
                            "An access point with the specified name already exists.", 409);
                }

                Optional<String> bucketRegionOpt = s3Service.findBucketRegionForAccount(
                        effectiveBucketAccount, bucketName);
                if (bucketRegionOpt.isEmpty()) {
                    if (!effectiveBucketAccount.equals(accountId)
                            && s3Service.findBucketRegionForAccount(accountId, bucketName).isPresent()) {
                        throw new AwsException("InvalidRequest",
                                "The specified bucket is not owned by the expected account.", 400);
                    }
                    throw new AwsException("NoSuchBucket",
                            "The specified bucket does not exist", 404);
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

    public Optional<S3AccessPoint> findByArn(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "s3", "accesspoint")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (parsed.region().isBlank() || !AccountResolver.isAccountId(parsed.accountId())
                || !parsed.resource().startsWith("accesspoint/")) {
            return Optional.empty();
        }
        String rest = parsed.resource().substring("accesspoint/".length());
        int slash = rest.indexOf('/');
        String name = slash >= 0 ? rest.substring(0, slash) : rest;
        if (name.isEmpty()) {
            return Optional.empty();
        }
        return accessPointStore.getForAccount(parsed.accountId(), key(parsed.region(), name));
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

    public synchronized void delete(String name, String accountId, String region) {
        S3AccessPoint accessPoint = get(name, accountId, region);
        accessPointStore.deleteForAccount(accountId, key(accessPoint.getRegion(), accessPoint.getName()));
        if (accessPoint.getAlias() != null) {
            aliasIndex.remove(accessPoint.getAlias());
        }
    }

    public synchronized void putPolicy(String name, String accountId, String region, String policy) {
        if (policy == null || policy.isBlank()) {
            throw new AwsException("MalformedPolicy",
                    "The access point policy is missing or empty.", 400);
        }
        S3BucketPolicyValidator.validate(policy);
        S3AccessPoint accessPoint = get(name, accountId, region);
        if (effectivePublicAccessBlock(accessPoint).blockPublicPolicy()
                && isPolicyPublic(accessPoint, policy)) {
            throw new AwsException("AccessDenied",
                    "Access Denied: public policies are prevented by the BlockPublicPolicy setting.", 403);
        }
        accessPoint.setPolicy(policy);
        accessPointStore.putForAccount(accountId, key(accessPoint.getRegion(), accessPoint.getName()), accessPoint);
    }

    public String getPolicy(String name, String accountId, String region) {
        String policy = get(name, accountId, region).getPolicy();
        if (policy == null || policy.isBlank()) {
            throw new AwsException("NoSuchAccessPointPolicy",
                    "The access point does not have a policy.", 404);
        }
        return policy;
    }

    public synchronized void deletePolicy(String name, String accountId, String region) {
        S3AccessPoint accessPoint = get(name, accountId, region);
        if (accessPoint.getPolicy() == null || accessPoint.getPolicy().isBlank()) {
            throw new AwsException("NoSuchAccessPointPolicy",
                    "The access point does not have a policy.", 404);
        }
        accessPoint.setPolicy(null);
        accessPointStore.putForAccount(accountId, key(accessPoint.getRegion(), accessPoint.getName()), accessPoint);
    }

    public boolean isPolicyPublic(String name, String accountId, String region) {
        S3AccessPoint accessPoint = get(name, accountId, region);
        String policy = accessPoint.getPolicy();
        if (policy == null || policy.isBlank()) {
            throw new AwsException("NoSuchAccessPointPolicy",
                    "The access point does not have a policy.", 404);
        }
        return isPolicyPublic(accessPoint, policy);
    }

    boolean isPolicyPublic(S3AccessPoint accessPoint, String policy) {
        return S3PublicAccessEvaluator.accessPointPolicyIsPublic(
                objectMapper, policy, "VPC".equals(accessPoint.getNetworkOrigin()));
    }

    /**
     * Whether {@code RestrictPublicBuckets} withholds this access point's public policy from
     * {@code callerAccountId} (any anonymous or cross-account caller).
     */
    boolean isPolicyRestrictedForCaller(S3AccessPoint accessPoint, String callerAccountId) {
        if (accessPoint == null || accessPoint.getAccountId().equals(callerAccountId)) {
            return false;
        }
        String policy = accessPoint.getPolicy();
        return policy != null && !policy.isBlank()
                && effectivePublicAccessBlock(accessPoint).restrictPublicBuckets()
                && isPolicyPublic(accessPoint, policy);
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
        if (name == null || !ACCESS_POINT_NAME.matcher(name).matches()
                || name.length() < 3 || name.length() > 50
                || name.endsWith(ALIAS_SUFFIX) || name.endsWith(EXT_ALIAS_SUFFIX)) {
            throw new AwsException("InvalidAccessPointName",
                    "The access point name is invalid.", 400);
        }
    }

    private static void requireAccountId(String accountId) {
        if (!AccountResolver.isAccountId(accountId)) {
            throw new AwsException("InvalidRequest",
                    "A valid x-amz-account-id header is required.", 400);
        }
    }

    private static AwsException noSuchAccessPoint() {
        return new AwsException("NoSuchAccessPoint",
                "The specified access point does not exist.", 404);
    }

    @Override
    public void clear() {
        accessPointStore.clear();
        aliasIndex.clear();
    }
}
